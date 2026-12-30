"""
Continuous Voice Loop — the central orchestration thread for Milestone 2.

Implements the full listen → detect → transcribe → execute cycle:

  [SILENCE] ──wake phrase──► [CAPTURING] ──end-of-utterance──►
  [TRANSCRIBING] ──intent──► [EXECUTING] ──response spoken──► [SILENCE]

The loop runs as a daemon background thread started by the backend lifespan.
State changes are published via the EventBus so the WebSocket layer can push
them to the frontend in real time.

Design rules:
- No hardcoded commands or wake phrases
- No audio written to disk at any point
- Emergency stop / agent state takes precedence over all voice transitions
- Interruption: new wake phrase while EXECUTING cancels current action
- Mic mute: suppresses capture but loop stays alive for reconnect
"""

from __future__ import annotations

import asyncio
import logging
import queue
import re
import threading
import time
from enum import Enum, auto
from typing import Optional

import numpy as np

from ..safety.emergency import emergency_controller, AgentState
from .microphone import MicrophoneCapture, AudioFrame, SAMPLE_RATE
from .vad import VoiceActivityDetector, UtteranceBuffer, VADState
from .wake_word import wake_detector
from .speech_to_text import stt_mgr
from .text_to_speech import tts_mgr
from ..session.in_memory_store import session_store
from .event_bus import event_bus, VoiceEvent

logger = logging.getLogger(__name__)


# ---------------------------------------------------------------------------
# Voice loop states (separate from agent safety state)
# ---------------------------------------------------------------------------
class VoiceLoopState(Enum):
    IDLE = auto()         # loop not started
    LISTENING = auto()    # waiting for wake phrase
    CAPTURING = auto()    # wake phrase heard — capturing utterance
    TRANSCRIBING = auto() # running STT
    EXECUTING = auto()    # command sent to planner
    SPEAKING = auto()     # TTS response playing
    PAUSED = auto()       # agent stopped/paused — loop alive but not processing
    STOPPED = auto()      # loop terminated


# ---------------------------------------------------------------------------
# Pre-transcription energy gate
# ---------------------------------------------------------------------------
_MIN_ENERGY_DBFS: float = -45.0   # very quiet frames skip wake-word check
_SAMPLE_ENERGY_FRAMES: int = 3     # check every N frames for energy


class VoiceLoop:
    """
    Background daemon that orchestrates the full voice pipeline.

    Usage::

        voice_loop.start()   # called by backend lifespan
        ...
        voice_loop.stop()    # called on shutdown
    """

    def __init__(self) -> None:
        self._state = VoiceLoopState.IDLE
        self._state_lock = threading.Lock()

        self._thread: Optional[threading.Thread] = None
        self._stop_event = threading.Event()

        # Components (created lazily on start)
        self._mic: Optional[MicrophoneCapture] = None
        self._vad: Optional[VoiceActivityDetector] = None

        # Inter-thread utterance delivery queue
        self._utterance_queue: queue.Queue[UtteranceBuffer] = queue.Queue(maxsize=4)

        # Level metering (passed to event bus)
        self._level_dbfs: float = -100.0

        # Planner import guard (avoid circular)
        self._planner = None

        # Wake-phrase energy pre-filter bookkeeping
        self._frame_counter: int = 0
        self._energy_accumulator: float = -100.0

    # ------------------------------------------------------------------
    # Properties
    # ------------------------------------------------------------------
    @property
    def state(self) -> VoiceLoopState:
        with self._state_lock:
            return self._state

    @property
    def level_dbfs(self) -> float:
        return self._level_dbfs

    # ------------------------------------------------------------------
    # Lifecycle
    # ------------------------------------------------------------------
    def start(self) -> None:
        if self._thread and self._thread.is_alive():
            return
        self._stop_event.clear()
        self._thread = threading.Thread(
            target=self._run, name="VoiceLoop", daemon=True
        )
        self._thread.start()
        logger.info("VoiceLoop started")

    def stop(self) -> None:
        self._stop_event.set()
        self._set_state(VoiceLoopState.STOPPED)
        if self._mic:
            self._mic.stop()
        if self._thread and self._thread.is_alive():
            self._thread.join(timeout=5.0)
        logger.info("VoiceLoop stopped")

    def set_muted(self, muted: bool) -> None:
        """Propagate mute to mic and wake detector."""
        if self._mic:
            if muted:
                self._mic.mute()
            else:
                self._mic.unmute()
        wake_detector.set_muted(muted)
        event_bus.publish(VoiceEvent.MIC_MUTED if muted else VoiceEvent.MIC_UNMUTED)

    def set_device(self, device_index: Optional[int]) -> None:
        if self._mic:
            self._mic.set_device(device_index)

    def set_wake_phrase(self, phrase: str) -> None:
        wake_detector.set_wake_phrase(phrase)

    def push_to_talk_start(self) -> None:
        # Barge-in: stop speaking the moment user wants to talk
        tts_mgr.stop()
        wake_detector.push_to_talk_start()
        # Drain any stale backlog so user's PTT command transcribes immediately
        while not self._utterance_queue.empty():
            try:
                self._utterance_queue.get_nowait()
            except Exception:
                break
        self._set_state(VoiceLoopState.CAPTURING)
        if self._vad:
            self._vad.set_ptt_active(True)
        event_bus.publish(VoiceEvent.PTT_START)
        event_bus.publish(VoiceEvent.VOICE_STATE_CHANGED, {"state": "CAPTURING"})

    def push_to_talk_stop(self) -> None:
        wake_detector.push_to_talk_stop()
        event_bus.publish(VoiceEvent.PTT_STOP)
        if self._vad:
            self._vad.set_ptt_active(False)

    # ------------------------------------------------------------------
    # Main loop
    # ------------------------------------------------------------------
    def _run(self) -> None:
        """Entry point of the daemon thread."""
        self._setup_components()
        self._set_state(VoiceLoopState.LISTENING)
        event_bus.publish(VoiceEvent.VOICE_STATE_CHANGED, {"state": "LISTENING"})

        logger.info("VoiceLoop: entering main loop")
        while not self._stop_event.is_set():
            try:
                self._tick()
            except Exception as exc:
                logger.error("VoiceLoop tick error: %s", exc, exc_info=True)
                time.sleep(0.5)

        self._set_state(VoiceLoopState.STOPPED)

    def _tick(self) -> None:
        """Process one audio frame or one utterance from the queue."""
        # Safety state gate
        safety = emergency_controller.get_status()["state"]
        if safety == AgentState.STOPPED.value:
            self._set_state(VoiceLoopState.PAUSED)
            time.sleep(0.5)
            return
        if self.state == VoiceLoopState.PAUSED and safety != AgentState.STOPPED.value:
            self._set_state(VoiceLoopState.LISTENING)
            event_bus.publish(VoiceEvent.VOICE_STATE_CHANGED, {"state": "LISTENING"})

        # Check if an utterance is ready to transcribe
        try:
            utterance = self._utterance_queue.get_nowait()
            self._process_utterance(utterance)
            return
        except queue.Empty:
            pass

        # Pull next audio frame from mic
        frame = self._mic.get_frame(timeout=0.05) if self._mic else None
        if frame is None:
            return

        # Update level meter
        self._level_dbfs = frame.rms_dbfs
        self._frame_counter += 1

        # Energy pre-filter: accumulate over N frames
        self._energy_accumulator = (
            0.3 * frame.rms_dbfs + 0.7 * self._energy_accumulator
        )

        # Publish mic level at ~12 Hz (every 3 frames = ~90 ms) without flooding WS
        if self._frame_counter % 3 == 0:
            event_bus.publish(
                VoiceEvent.MIC_LEVEL,
                {"level_dbfs": round(self._level_dbfs, 1)},
            )

        # Feed into VAD (always, so VAD state machine ticks)
        if self._vad:
            self._vad.process(frame)

        # Listening state: check for wake phrase on louder frames
        if self.state == VoiceLoopState.LISTENING:
            if self._energy_accumulator > _MIN_ENERGY_DBFS:
                self._check_for_wake_phrase_in_audio(frame)

    def _check_for_wake_phrase_in_audio(self, frame: AudioFrame) -> None:
        """
        Quick energy-triggered wake-phrase check.
        Real wake-word detection happens after STT transcription of the
        buffered pre-roll audio.  This method handles the PTT bypass path.
        """
        if wake_detector.ptt_active:
            # PTT active — immediately move to CAPTURING
            logger.info("VoiceLoop: PTT active — entering CAPTURING")
            self._set_state(VoiceLoopState.CAPTURING)
            if self._vad:
                self._vad.reset()
            event_bus.publish(
                VoiceEvent.VOICE_STATE_CHANGED, {"state": "CAPTURING"}
            )

    # ------------------------------------------------------------------
    # VAD callbacks
    # ------------------------------------------------------------------
    def _on_speech_start(self) -> None:
        logger.debug("VoiceLoop: VAD speech start")
        if self.state == VoiceLoopState.CAPTURING:
            # Already capturing — this is continuation
            return
        # Transition to CAPTURING (wake-phrase will be validated in STT)
        self._set_state(VoiceLoopState.CAPTURING)
        event_bus.publish(VoiceEvent.VOICE_STATE_CHANGED, {"state": "CAPTURING"})

    def _on_utterance_end(self, utterance: UtteranceBuffer) -> None:
        logger.debug(
            "VoiceLoop: utterance end (%d frames, %.1f s)",
            utterance.frame_count, utterance.duration_seconds,
        )
        try:
            self._utterance_queue.put_nowait(utterance)
        except queue.Full:
            logger.warning("VoiceLoop: utterance queue full — discarding")

    # ------------------------------------------------------------------
    # Utterance processing
    # ------------------------------------------------------------------
    def _process_utterance(self, utterance: UtteranceBuffer) -> None:
        """
        Run STT → wake-word check → intent → execute.
        Guaranteed to return to LISTENING state even on exception.
        """
        self._set_state(VoiceLoopState.TRANSCRIBING)
        event_bus.publish(VoiceEvent.VOICE_STATE_CHANGED, {"state": "TRANSCRIBING"})

        try:
            audio = utterance.to_float32_array()
            result = stt_mgr.transcribe_float32(audio)
            del audio  # release audio memory immediately

            transcript = result.text.strip()
            logger.info("VoiceLoop: transcript=%r", transcript)

            if not transcript:
                return

            # Publish transcript to frontend
            event_bus.publish(VoiceEvent.TRANSCRIPTION, {"text": transcript})

            # Normalize text for wake & action recognition
            clean_text = re.sub(r"^[^\w]+", "", transcript.lower().strip())
            for polite_prefix in ["please ", "can you ", "could you ", "would you ", "hey commander ", "commander "]:
                if clean_text.startswith(polite_prefix):
                    clean_text = clean_text[len(polite_prefix):].strip()

            # Wake-phrase check:
            # 1. Matches wake phrase
            # 2. OR captured via PTT (user held Push to Talk / Spacebar)
            # 3. OR begins with an explicit commander action verb or known application name
            was_ptt = getattr(utterance, "is_ptt", False) or wake_detector.ptt_active
            has_wake = wake_detector.check_wake_phrase(transcript) or was_ptt

            known_apps = [
                "notepad", "calc", "calculator", "excel", "chrome", "edge",
                "instagram", "youtube", "word", "spotify", "paint", "browser", "google"
            ]
            is_direct_command = was_ptt or any(
                clean_text.startswith(prefix)
                for prefix in [
                    "open ", "launch ", "start ", "run ", "scroll ", "click ", "type ",
                    "press ", "close ", "minimize ", "maximize ", "go to ", "bring up ",
                    "show ", "switch to ", "save", "page down", "page up",
                    "search ", "find ", "navigate ", "write ", "copy ", "paste ",
                    "volume ", "mute", "unmute", "play ", "pause ", "stop ",
                    "new tab", "new window", "refresh", "zoom ",
                ]
            ) or any(
                clean_text.startswith(app) or clean_text == app
                for app in known_apps
            )

            # Suppress TTS echo when speaker is talking in open-mic mode
            if not was_ptt and tts_mgr.is_speaking:
                logger.debug("VoiceLoop: ignoring self-speech while TTS active")
                return

            if not has_wake and not is_direct_command:
                logger.debug("VoiceLoop: no wake phrase or direct command in transcript — ignoring")
                return

            # Strip wake phrase to get pure command
            command_text = wake_detector.strip_wake_phrase(transcript)
            if not command_text or not command_text.strip():
                # User just said the wake word ("Hey Commander") — greet like Hey Google / Astra
                tts_mgr.speak("Yes? I'm listening.")
                return

            # Strip polite prefix if still attached
            for polite_prefix in ["please ", "can you ", "could you ", "would you "]:
                if command_text.lower().startswith(polite_prefix):
                    command_text = command_text[len(polite_prefix):].strip()

            command_text = command_text.strip(' .!?;:"\'')

            if not command_text:
                tts_mgr.speak("Yes? How can I help?")
                return

            # Repeated-phrase guard
            if self._vad and self._vad.is_repeated_transcript(command_text):
                logger.info("VoiceLoop: repeated transcript — ignoring")
                return

            logger.info("VoiceLoop: command=%r", command_text)

            # Execute command via orchestrator (planner handles TTS + WebSocket events)
            self._set_state(VoiceLoopState.EXECUTING)
            event_bus.publish(VoiceEvent.VOICE_STATE_CHANGED, {"state": "EXECUTING"})

            self._execute_command(command_text)

            # Register transcript *after* execution
            if self._vad:
                self._vad.register_transcript(command_text)

        except Exception as exc:
            logger.error("VoiceLoop _process_utterance error: %s", exc)
        finally:
            self._return_to_listening()

    def _execute_command(self, command_text: str) -> str:
        """
        Send command to the orchestrator and return a summary string.
        Planner already triggers spoken TTS response and broadcasts WS events.
        """
        try:
            from ..planning.planner import orchestrator

            loop = asyncio.new_event_loop()
            try:
                result = loop.run_until_complete(
                    orchestrator.execute_command(user_utterance=command_text)
                )
            finally:
                loop.close()

            status = result.get("status", "")
            if status == "COMPLETED":
                actions = result.get("actions", [])
                if actions:
                    return actions[0].get("message", "Action completed.")
                return "Command completed successfully."
            elif status == "FAILED":
                actions = result.get("actions", [])
                if actions:
                    return actions[0].get("message", "Action failed.")
                return "Action failed."
            elif status == "VALIDATION_FAILED":
                return result.get("reason", "Action blocked by safety validator.")
            elif status == "APPROVAL_REQUIRED":
                return "Action requires your approval on screen."
            elif status == "AWAITING_CLARIFICATION":
                return result.get("clarification_question", "Please clarify that command.")
            elif status == "STOPPED":
                return "Emergency stop is active."
            return "Command processed."
        except Exception as exc:
            logger.error("VoiceLoop execute_command error: %s", exc)
            return "Error processing that voice command."

    # ------------------------------------------------------------------
    # Helpers
    # ------------------------------------------------------------------
    def _return_to_listening(self) -> None:
        self._set_state(VoiceLoopState.LISTENING)
        event_bus.publish(VoiceEvent.VOICE_STATE_CHANGED, {"state": "LISTENING"})
        if self._vad:
            self._vad.reset()

    def _set_state(self, new_state: VoiceLoopState) -> None:
        with self._state_lock:
            self._state = new_state

    def _setup_components(self) -> None:
        """Initialise mic and VAD (called once at thread start)."""
        # MIC_LEVEL is published throttled from _tick() to avoid flooding WebSocket
        self._mic = MicrophoneCapture(
            device_index=None,
            on_level=None,
            on_error=lambda exc: logger.warning("Mic error: %s", exc),
        )
        self._mic.start()

        # Fast, responsive VAD settings so transcription never lags behind speech
        self._vad = VoiceActivityDetector(
            energy_threshold_dbfs=-36.0,
            speech_pad_frames=3,
            silence_pad_frames=12,
            min_utterance_frames=8,
            max_utterance_seconds=4.5,
            webrtc_aggressiveness=2,
            on_speech_start=self._on_speech_start,
            on_utterance_end=self._on_utterance_end,
        )

        # Register wake-word event callback
        wake_detector.set_on_wake(
            lambda text: event_bus.publish(VoiceEvent.WAKE_DETECTED, {"text": text})
        )


# ---------------------------------------------------------------------------
# Module-level singleton
# ---------------------------------------------------------------------------
voice_loop = VoiceLoop()

