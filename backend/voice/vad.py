"""
Voice Activity Detection (VAD) module.

Implements a two-stage VAD pipeline:
  1. Energy-based pre-filter  — cheap, runs on every 30 ms frame
  2. WebRTC VAD (optional)    — higher accuracy, same 30 ms frames

State machine:
  SILENCE  → (speech frames ≥ SPEECH_PAD_FRAMES)  → SPEAKING
  SPEAKING → (silence frames ≥ SILENCE_PAD_FRAMES) → END_OF_UTTERANCE

Design goals:
- No persistent storage — audio bytes stay in RAM
- Configurable thresholds
- Repeated-phrase detection to prevent feedback loops
- Minimum utterance duration guard (ignore very short bursts)
"""

from __future__ import annotations

import hashlib
import logging
import time
from collections import deque
from enum import Enum, auto
from typing import Callable, Deque, List, Optional

import numpy as np

from .microphone import AudioFrame, SAMPLE_RATE

logger = logging.getLogger(__name__)


# ---------------------------------------------------------------------------
# Constants / defaults  (overridden by Config)
# ---------------------------------------------------------------------------
ENERGY_THRESHOLD_DBFS: float = -36.0   # Clear speech threshold; suppresses background ambient room noise
SPEECH_PAD_FRAMES: int = 3             # 3 frames (~90 ms) to trigger speech start
SILENCE_PAD_FRAMES: int = 14           # ~420 ms silence to naturally capture full sentences without cutting words
MIN_UTTERANCE_FRAMES: int = 8          # ~240 ms minimum utterance duration
MAX_UTTERANCE_SECONDS: float = 3.5     # 3.5 s maximum command duration (keeps CPU transcription instant)
REPEAT_WINDOW: int = 5                 # compare against last N transcripts
REPEAT_HASH_SIMILARITY: float = 0.9   # fraction identical for "repeated" flag


# ---------------------------------------------------------------------------
# State machine
# ---------------------------------------------------------------------------
class VADState(Enum):
    SILENCE = auto()
    SPEAKING = auto()


# ---------------------------------------------------------------------------
# Result container
# ---------------------------------------------------------------------------
class UtteranceBuffer:
    """Collects audio frames that form a single utterance."""

    def __init__(self, is_ptt: bool = False) -> None:
        self._frames: List[AudioFrame] = []
        self._start_time: float = time.monotonic()
        self.is_ptt: bool = is_ptt

    def add(self, frame: AudioFrame) -> None:
        self._frames.append(frame)

    @property
    def duration_seconds(self) -> float:
        return time.monotonic() - self._start_time

    @property
    def frame_count(self) -> int:
        return len(self._frames)

    def to_pcm_bytes(self) -> bytes:
        """
        Return raw 16-bit little-endian PCM bytes suitable for Whisper.
        Converts float32 → int16.
        """
        if not self._frames:
            return b""
        audio = np.concatenate([f.data for f in self._frames])
        # Clamp to [-1, 1] then scale to int16
        audio = np.clip(audio, -1.0, 1.0)
        int16_audio = (audio * 32767).astype(np.int16)
        return int16_audio.tobytes()

    def to_float32_array(self) -> np.ndarray:
        """Return concatenated float32 array (Whisper's preferred input)."""
        if not self._frames:
            return np.zeros(0, dtype=np.float32)
        return np.concatenate([f.data for f in self._frames])

    def clear(self) -> None:
        self._frames.clear()
        self._start_time = time.monotonic()


# ---------------------------------------------------------------------------
# WebRTC VAD wrapper (optional — gracefully degrades to energy-only)
# ---------------------------------------------------------------------------
class _WebRTCVAD:
    """Thin wrapper around webrtcvad.Vad with graceful fallback."""

    def __init__(self, aggressiveness: int = 2) -> None:
        self._vad = None
        try:
            import webrtcvad  # type: ignore
            self._vad = webrtcvad.Vad(aggressiveness)
            logger.info("WebRTC VAD initialised (aggressiveness=%d)", aggressiveness)
        except ImportError:
            logger.info("webrtcvad not available — using energy-only VAD")
        except Exception as exc:
            logger.warning("WebRTC VAD init failed: %s — energy-only fallback", exc)

    @property
    def available(self) -> bool:
        return self._vad is not None

    def is_speech(self, pcm_bytes: bytes, sample_rate: int = SAMPLE_RATE) -> bool:
        """Return True if the frame contains speech (always True if unavailable)."""
        if self._vad is None:
            return True
        try:
            return self._vad.is_speech(pcm_bytes, sample_rate)
        except Exception:
            return True


# ---------------------------------------------------------------------------
# Main VAD class
# ---------------------------------------------------------------------------
class VoiceActivityDetector:
    """
    Stateful VAD that processes one AudioFrame at a time and fires callbacks
    for speech start, end-of-utterance, and energy level.

    Thread-safety: process() must be called from a single thread.
    """

    def __init__(
        self,
        energy_threshold_dbfs: float = ENERGY_THRESHOLD_DBFS,
        speech_pad_frames: int = SPEECH_PAD_FRAMES,
        silence_pad_frames: int = SILENCE_PAD_FRAMES,
        min_utterance_frames: int = MIN_UTTERANCE_FRAMES,
        max_utterance_seconds: float = MAX_UTTERANCE_SECONDS,
        webrtc_aggressiveness: int = 3,
        use_webrtc: bool = True,
        on_speech_start: Optional[Callable[[], None]] = None,
        on_utterance_end: Optional[Callable[[UtteranceBuffer], None]] = None,
        on_energy: Optional[Callable[[float], None]] = None,
    ) -> None:
        self._energy_threshold = energy_threshold_dbfs
        self._speech_pad = speech_pad_frames
        self._silence_pad = silence_pad_frames
        self._min_utterance = min_utterance_frames
        self._max_utterance_s = max_utterance_seconds
        self._use_webrtc = use_webrtc

        self._on_speech_start = on_speech_start
        self._on_utterance_end = on_utterance_end
        self._on_energy = on_energy

        self._webrtc = _WebRTCVAD(webrtc_aggressiveness) if use_webrtc else None

        self._state = VADState.SILENCE
        self._consecutive_speech: int = 0
        self._consecutive_silence: int = 0
        self._utterance = UtteranceBuffer()
        self._ptt_active: bool = False

        # Repeated-phrase detection (short cooldown prevents TTS echo loops
        # while still letting the user intentionally repeat a command later)
        self._recent_hashes: Deque[tuple] = deque(maxlen=REPEAT_WINDOW)
        self._repeat_cooldown_s: float = 4.0

    # ------------------------------------------------------------------
    # Public API
    # ------------------------------------------------------------------
    def set_ptt_active(self, active: bool) -> None:
        """Enables/disables explicit Push-to-Talk capture override."""
        self._ptt_active = active
        if active:
            self._state = VADState.SPEAKING
            self._utterance = UtteranceBuffer(is_ptt=True)
            logger.info("VAD: PTT recording started")
        else:
            logger.info("VAD: PTT released — finishing utterance")
            self.force_end_utterance()

    def force_end_utterance(self) -> None:
        """Immediately delivers captured audio buffer to STT."""
        if self._utterance.frame_count >= 5:  # at least ~150 ms
            utterance = self._utterance
            utterance.is_ptt = True
            self._state = VADState.SILENCE
            self._consecutive_speech = 0
            self._consecutive_silence = 0
            self._utterance = UtteranceBuffer()
            if self._on_utterance_end:
                try:
                    self._on_utterance_end(utterance)
                except Exception as exc:
                    logger.error("force_end_utterance callback error: %s", exc)
        else:
            self.reset()

    def process(self, frame: AudioFrame) -> None:
        """
        Feed one AudioFrame into the VAD state machine.
        Callbacks are fired synchronously; keep them fast.
        """
        rms = frame.rms_dbfs

        if self._on_energy:
            try:
                self._on_energy(rms)
            except Exception:
                pass

        # In Push-to-Talk mode, unconditionally collect all incoming audio
        if self._ptt_active:
            self._utterance.add(frame)
            return

        is_loud = rms > self._energy_threshold

        # Optional WebRTC confirmation
        if is_loud and self._webrtc is not None and self._webrtc.available:
            pcm = (np.clip(frame.data, -1.0, 1.0) * 32767).astype(np.int16).tobytes()
            is_loud = self._webrtc.is_speech(pcm)

        if self._state == VADState.SILENCE:
            self._handle_silence_state(frame, is_loud)
        else:
            self._handle_speaking_state(frame, is_loud)

    def reset(self) -> None:
        """Reset state machine — discard current utterance."""
        self._state = VADState.SILENCE
        self._consecutive_speech = 0
        self._consecutive_silence = 0
        self._utterance.clear()

    def is_repeated_transcript(self, transcript: str) -> bool:
        """
        Return True if the exact same transcript was heard within the short
        echo-suppression cooldown window (prevents TTS feedback loops while
        allowing intentional repeated commands like 'scroll down' after a pause).
        """
        now = time.monotonic()
        h = _text_hash(transcript)
        for prev_hash, ts in self._recent_hashes:
            if prev_hash == h and (now - ts) < self._repeat_cooldown_s:
                return True
        return False

    def register_transcript(self, transcript: str) -> None:
        """Mark a transcript as seen (with timestamp) for echo-loop suppression."""
        self._recent_hashes.append((_text_hash(transcript), time.monotonic()))

    # ------------------------------------------------------------------
    # State machine
    # ------------------------------------------------------------------
    def _handle_silence_state(self, frame: AudioFrame, is_loud: bool) -> None:
        if is_loud:
            self._consecutive_speech += 1
            self._utterance.add(frame)
        else:
            self._consecutive_speech = 0
            # Pre-roll: keep a small look-back window for padding
            self._utterance.add(frame)
            if self._utterance.frame_count > SPEECH_PAD_FRAMES + 5:
                # Trim old silence from pre-roll buffer
                self._utterance.clear()
                self._utterance.add(frame)

        if self._consecutive_speech >= self._speech_pad:
            self._state = VADState.SPEAKING
            self._consecutive_silence = 0
            logger.debug("VAD: speech start")
            if self._on_speech_start:
                try:
                    self._on_speech_start()
                except Exception:
                    pass

    def _handle_speaking_state(self, frame: AudioFrame, is_loud: bool) -> None:
        self._utterance.add(frame)

        # Hard cap
        if self._utterance.duration_seconds > self._max_utterance_s:
            logger.debug("VAD: utterance hard cap reached")
            self._fire_utterance_end()
            return

        if is_loud:
            self._consecutive_silence = 0
        else:
            self._consecutive_silence += 1

        if self._consecutive_silence >= self._silence_pad:
            logger.debug("VAD: end of utterance (silence)")
            self._fire_utterance_end()

    def _fire_utterance_end(self) -> None:
        utterance = self._utterance
        frame_count = utterance.frame_count

        self._state = VADState.SILENCE
        self._consecutive_speech = 0
        self._consecutive_silence = 0
        self._utterance = UtteranceBuffer()

        if frame_count < self._min_utterance:
            logger.debug(
                "VAD: utterance too short (%d frames < %d) — discarded",
                frame_count, self._min_utterance,
            )
            return

        if self._on_utterance_end:
            try:
                self._on_utterance_end(utterance)
            except Exception as exc:
                logger.error("on_utterance_end callback error: %s", exc)


# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------
def _text_hash(text: str) -> str:
    """Normalise + hash a transcript for repeat comparison."""
    normalised = " ".join(text.lower().split())
    return hashlib.sha256(normalised.encode()).hexdigest()

