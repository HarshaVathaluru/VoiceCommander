"""
Text-to-Speech (TTS) module.
Uses Windows SAPI.SpVoice with true same-thread async polling so barge-in
interruption halts speech within ~80ms cleanly across Windows COM apartments.
"""
import sys
import threading
import logging
from typing import Optional
from ..safety import emergency_controller
from ..config import config

logger = logging.getLogger(__name__)

SVS_FLAGS_ASYNC = 1
SVS_FLAGS_PURGE_BEFORE_SPEAK = 2


class TextToSpeechManager:
    def __init__(self):
        self._enabled: bool = True
        self._lock = threading.Lock()
        self._audio_available: Optional[bool] = None
        self._is_speaking: bool = False
        self._abort_event = threading.Event()
        self._utterance_gen: int = 0
        self._gen_lock = threading.Lock()

    @property
    def is_speaking(self) -> bool:
        return self._is_speaking

    def set_enabled(self, enabled: bool) -> None:
        self._enabled = bool(enabled)
        if not self._enabled:
            self.stop()

    def stop(self) -> None:
        """Immediately interrupts ongoing speech (Astra-style barge-in)."""
        with self._gen_lock:
            self._utterance_gen += 1
        self._abort_event.set()
        self._is_speaking = False

    def speak(self, text: str, non_blocking: bool = True) -> None:
        """Speaks a concise status or confirmation phrase, purging any prior speech."""
        if not config.voice.tts_enabled or not self._enabled or not text:
            return

        if emergency_controller.check_should_abort():
            return

        if "pytest" in sys.modules:
            logger.debug(f"[Test Spoken Text]: {text}")
            return

        # Cancel any currently playing utterance before starting the new one
        with self._gen_lock:
            self._utterance_gen += 1
            my_gen = self._utterance_gen
        self._abort_event.set()

        if non_blocking:
            t = threading.Thread(target=self._speak_worker, args=(text, my_gen), daemon=True)
            t.start()
        else:
            self._speak_worker(text, my_gen)

    def _speak_worker(self, text: str, my_gen: int) -> None:
        if self._audio_available is False:
            logger.debug(f"[Simulated Speech]: {text}")
            return

        with self._lock:
            # Skip if superseded or interrupted while waiting for lock
            with self._gen_lock:
                if my_gen != self._utterance_gen:
                    return
            self._abort_event.clear()

            co_initialized = False
            self._is_speaking = True
            try:
                from .event_bus import event_bus, VoiceEvent
                event_bus.publish(VoiceEvent.VOICE_STATE_CHANGED, {"state": "SPEAKING"})
                event_bus.publish(VoiceEvent.ASSISTANT_MESSAGE, {"text": text, "kind": "speech"})
            except Exception:
                pass

            try:
                import pythoncom
                pythoncom.CoInitialize()
                co_initialized = True
            except Exception:
                pass

            speaker = None
            try:
                import win32com.client
                speaker = win32com.client.Dispatch("SAPI.SpVoice")
                speaker.Rate = 1
                speaker.Volume = int(config.voice.tts_volume * 100)

                # Start non-blocking async speech on THIS owning COM thread
                speaker.Speak(text, SVS_FLAGS_ASYNC | SVS_FLAGS_PURGE_BEFORE_SPEAK)
                self._audio_available = True

                # Poll every 60ms on the SAME COM thread so purge/stop ALWAYS works reliably!
                while True:
                    if self._abort_event.is_set() or emergency_controller.check_should_abort():
                        try:
                            speaker.Speak("", SVS_FLAGS_ASYNC | SVS_FLAGS_PURGE_BEFORE_SPEAK)
                        except Exception:
                            pass
                        break
                    with self._gen_lock:
                        if my_gen != self._utterance_gen:
                            try:
                                speaker.Speak("", SVS_FLAGS_ASYNC | SVS_FLAGS_PURGE_BEFORE_SPEAK)
                            except Exception:
                                pass
                            break
                    try:
                        done = speaker.WaitUntilDone(60)
                        if done:
                            break
                    except Exception:
                        break
            except Exception as e:
                self._audio_available = False
                logger.debug(f"Audio device not available ({e}); speech logged: {text}")
            finally:
                speaker = None
                self._is_speaking = False
                try:
                    from .event_bus import event_bus, VoiceEvent
                    # Only emit LISTENING if no newer utterance has taken over
                    with self._gen_lock:
                        still_latest = (my_gen == self._utterance_gen)
                    if still_latest or self._abort_event.is_set():
                        event_bus.publish(VoiceEvent.VOICE_STATE_CHANGED, {"state": "LISTENING"})
                except Exception:
                    pass
                if co_initialized:
                    try:
                        import pythoncom
                        pythoncom.CoUninitialize()
                    except Exception:
                        pass

    def set_enabled(self, enabled: bool) -> None:
        self._enabled = enabled
        if not enabled:
            self.stop()


tts_mgr = TextToSpeechManager()
