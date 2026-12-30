"""
Speech-to-Text Manager — Faster-Whisper integration.

Design:
- Load model lazily on first call (configurable model size from config)
- Accept raw float32 numpy array OR WAV bytes in memory — no temp files
- Return transcribed text with language tag and no_speech_prob guard
- Thread-safe singleton (model loading is once)
- Graceful fallback to empty string when faster-whisper not installed

NEVER saves audio to disk.  All buffers are discarded after transcription.
"""

from __future__ import annotations

import os
os.environ.setdefault("CT2_VERBOSE", "0")

import logging
import struct
import threading
import wave
import io
from typing import Optional, Tuple

import numpy as np

from ..config import config

logger = logging.getLogger(__name__)


# ---------------------------------------------------------------------------
# WAV encoding helper (in-memory, no disk I/O)
# ---------------------------------------------------------------------------
def _float32_to_wav_bytes(audio: np.ndarray, sample_rate: int = 16_000) -> bytes:
    """
    Encode a float32 numpy array as a 16-bit PCM WAV in memory.
    Returns raw bytes; no temporary files are created.
    """
    buf = io.BytesIO()
    int16 = (np.clip(audio, -1.0, 1.0) * 32767).astype(np.int16)
    with wave.open(buf, "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)        # 16-bit
        wf.setframerate(sample_rate)
        wf.writeframes(int16.tobytes())
    return buf.getvalue()


# ---------------------------------------------------------------------------
# STT result
# ---------------------------------------------------------------------------
class TranscriptionResult:
    __slots__ = ("text", "language", "no_speech_prob", "segments")

    def __init__(
        self,
        text: str,
        language: str = "en",
        no_speech_prob: float = 0.0,
        segments: int = 0,
    ) -> None:
        self.text = text
        self.language = language
        self.no_speech_prob = no_speech_prob
        self.segments = segments

    def __repr__(self) -> str:
        return (
            f"TranscriptionResult(text={self.text!r}, lang={self.language}, "
            f"no_speech_prob={self.no_speech_prob:.2f})"
        )


_EMPTY = TranscriptionResult(text="")


# ---------------------------------------------------------------------------
# Manager
# ---------------------------------------------------------------------------
class SpeechToTextManager:
    """
    Thread-safe wrapper around faster-whisper WhisperModel.

    Public entry points:
      transcribe_float32(audio: np.ndarray) -> TranscriptionResult
      transcribe_bytes(audio_bytes: bytes)   -> str   (backward compat)
    """

    def __init__(self) -> None:
        self._model = None
        self._model_size: str = getattr(config.voice, "speech_model_size", "base")
        self._lock = threading.Lock()
        self._no_speech_threshold: float = 0.75  # discard if definitely silence/noise

    # ------------------------------------------------------------------
    # Public API
    # ------------------------------------------------------------------
    def transcribe_float32(self, audio: np.ndarray) -> TranscriptionResult:
        """
        Transcribe a float32 numpy array (shape: [N], dtype float32, range ±1).
        Returns TranscriptionResult.  Audio array is consumed and may be GC'd.
        """
        if audio is None or len(audio) == 0:
            return _EMPTY

        # Minimum ~0.3 s of audio before attempting transcription
        min_samples = int(16_000 * 0.3)
        if len(audio) < min_samples:
            logger.debug("Audio too short (%d samples) — skipping transcription", len(audio))
            return _EMPTY

        # Hard cap to 3.5 seconds to prevent exponential CPU attention latency on long background audio
        max_samples = int(16_000 * 3.5)
        if len(audio) > max_samples:
            audio = audio[-max_samples:]

        # Remove DC offset & normalize volume gently for quiet laptop microphones
        audio = audio.astype(np.float32)
        audio = audio - float(np.mean(audio))
        max_abs = float(np.max(np.abs(audio)))
        if 0.001 < max_abs < 0.7:
            gain = min(0.7 / max_abs, 8.0)
            audio = audio * gain

        try:
            model = self._get_model()
            if model is None:
                return _EMPTY

            # Vocabulary hint drastically improves accuracy on short desktop commands
            vocab_prompt = (
                "Hey Commander. Open Notepad, Calculator, Chrome, Edge, YouTube, Flipkart, "
                "Amazon, Instagram, vizeDraw, Excel, Word, PowerPoint, VS Code, Calendar, "
                "Camera, Settings. Search latest songs in YouTube. Play music. Scroll down, "
                "scroll up, open new tab, close tab, minimize, maximize, add to cart, login."
            )

            # Use greedy decoding, no beam search, and no timestamps for snappy CPU latency
            segments_gen, info = model.transcribe(
                audio,
                language="en",
                initial_prompt=vocab_prompt,
                beam_size=1,
                best_of=1,
                temperature=0.0,
                vad_filter=False,
                word_timestamps=False,
                without_timestamps=True,
                condition_on_previous_text=False,
            )

            parts = []
            avg_no_speech = 0.0
            count = 0
            for seg in segments_gen:
                parts.append(seg.text)
                avg_no_speech += getattr(seg, "no_speech_prob", 0.0)
                count += 1

            if count == 0:
                return _EMPTY

            avg_no_speech /= count
            full_text = " ".join(parts).strip()

            if not full_text:
                return _EMPTY

            # Suppress classic Whisper silence/noise hallucinations
            lower_stripped = full_text.lower().strip(" .,!?;:\"'()-")
            hallucinations = {
                "", "you", "thank you", "thanks for watching", "thank you for watching",
                "bye", "bye bye", "goodbye", "subtitles by", "amara.org",
                "oh", "uh", "um", "hmm", "mm", "ah", "huh", "okay", "the",
            }
            if avg_no_speech > 0.65:
                logger.debug(
                    "STT discarded high no_speech_prob=%.2f: %r", avg_no_speech, full_text
                )
                return _EMPTY
            if lower_stripped in hallucinations and avg_no_speech > 0.35:
                logger.debug(
                    "STT discarded likely hallucination (no_speech=%.2f): %r", avg_no_speech, full_text
                )
                return _EMPTY

            result = TranscriptionResult(
                text=full_text,
                language=info.language,
                no_speech_prob=avg_no_speech,
                segments=count,
            )
            logger.info("STT: %r (lang=%s, no_speech=%.2f)", full_text, info.language, avg_no_speech)
            return result

        except Exception as exc:
            logger.warning("Transcription error: %s", exc)
            return _EMPTY

    def transcribe_bytes(self, audio_bytes: bytes) -> str:
        """
        Backward-compatible wrapper — accepts raw 16-bit PCM bytes.
        Returns plain text string.
        """
        if not audio_bytes:
            return ""
        try:
            # Decode int16 PCM → float32
            int16 = np.frombuffer(audio_bytes, dtype=np.int16)
            audio = int16.astype(np.float32) / 32767.0
            return self.transcribe_float32(audio).text
        except Exception as exc:
            logger.warning("transcribe_bytes error: %s", exc)
            return ""

    def preload(self) -> bool:
        """
        Eagerly load the Whisper model.
        Returns True on success.  Call from application startup
        so the first real transcription doesn't incur load latency.
        """
        return self._get_model() is not None

    # ------------------------------------------------------------------
    # Internal
    # ------------------------------------------------------------------
    def _get_model(self):
        """Return (and lazily load) the WhisperModel.  Thread-safe."""
        if self._model is not None:
            return self._model
        with self._lock:
            if self._model is not None:  # double-checked
                return self._model
            try:
                from faster_whisper import WhisperModel  # type: ignore
                logger.info(
                    "Loading Whisper model '%s' (CPU / int8) …", self._model_size
                )
                cpu_threads = max(1, min(4, os.cpu_count() or 2))
                self._model = WhisperModel(
                    self._model_size,
                    device="cpu",
                    compute_type="int8",
                    cpu_threads=cpu_threads,
                )
                logger.info("Whisper model loaded")
                return self._model
            except ImportError:
                logger.warning(
                    "faster-whisper not installed — STT unavailable. "
                    "Install with: pip install faster-whisper"
                )
                return None
            except Exception as exc:
                logger.error("Failed to load Whisper model: %s", exc)
                return None


# ---------------------------------------------------------------------------
# Module-level singleton
# ---------------------------------------------------------------------------
stt_mgr = SpeechToTextManager()
