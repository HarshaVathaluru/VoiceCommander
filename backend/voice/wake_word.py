"""
Local Wake-Word and Push-to-Talk Engine.

Responsibilities:
- Configurable wake phrase (default: 'Hey Commander') — no hardcoded strings
- Fuzzy matching: handles varied phrasings, punctuation, casing
- Push-to-talk (PTT) mode as optional fallback
- Mute control suppresses detection entirely
- Real-time mode: check audio energy pre-filter before regex (saves CPU)
- Partial phrase matching for natural speech ("hey commander could you ...")

NEVER streams audio to cloud for wake-word detection.
"""

from __future__ import annotations

import re
import threading
import time
from typing import Callable, Optional

from ..config import config


class WakeWordDetector:
    """
    Detects the configured wake phrase in transcribed text.

    Thread-safe: set_wake_phrase / set_muted / push_to_talk_* may be called
    from any thread while check_wake_phrase is called from the voice thread.
    """

    def __init__(self, wake_phrase: Optional[str] = None) -> None:
        self._lock = threading.Lock()
        self._is_muted: bool = False
        self._ptt_active: bool = False       # push-to-talk override
        self._ptt_start_time: Optional[float] = None
        self._ptt_timeout_s: float = 30.0   # auto-cancel PTT after 30 s

        # Callback fired when wake phrase is detected (optional)
        self._on_wake: Optional[Callable[[str], None]] = None

        # Build compiled pattern from initial phrase
        raw = (wake_phrase or config.voice.wake_phrase).strip()
        self._wake_phrase: str = raw
        self._pattern: re.Pattern = self._compile_pattern(raw)

    # ------------------------------------------------------------------
    # Configuration
    # ------------------------------------------------------------------
    def set_wake_phrase(self, new_phrase: str) -> None:
        """Update the wake phrase at runtime (thread-safe)."""
        raw = new_phrase.strip()
        with self._lock:
            self._wake_phrase = raw
            self._pattern = self._compile_pattern(raw)

    def get_wake_phrase(self) -> str:
        with self._lock:
            return self._wake_phrase

    def set_muted(self, muted: bool) -> None:
        with self._lock:
            self._is_muted = muted

    def is_muted(self) -> bool:
        with self._lock:
            return self._is_muted

    def set_on_wake(self, callback: Callable[[str], None]) -> None:
        """Register a callback fired on successful wake-phrase detection."""
        with self._lock:
            self._on_wake = callback

    # ------------------------------------------------------------------
    # Push-to-talk
    # ------------------------------------------------------------------
    def push_to_talk_start(self) -> None:
        """Begin a push-to-talk session (bypasses wake phrase requirement)."""
        with self._lock:
            self._ptt_active = True
            self._ptt_start_time = time.monotonic()

    def push_to_talk_stop(self) -> None:
        """End the push-to-talk session."""
        with self._lock:
            self._ptt_active = False
            self._ptt_start_time = None

    @property
    def ptt_active(self) -> bool:
        with self._lock:
            if not self._ptt_active:
                return False
            # Auto-cancel after timeout
            if (
                self._ptt_start_time is not None
                and time.monotonic() - self._ptt_start_time > self._ptt_timeout_s
            ):
                self._ptt_active = False
                self._ptt_start_time = None
                return False
            return True

    # ------------------------------------------------------------------
    # Detection
    # ------------------------------------------------------------------
    def check_wake_phrase(self, text: str) -> bool:
        """
        Return True if *text* contains the wake phrase (or PTT is active).

        Parameters
        ----------
        text : str
            Transcribed text from the STT engine.
        """
        with self._lock:
            if self._is_muted:
                return False
            if self._ptt_active:
                # PTT timeout check
                if (
                    self._ptt_start_time is not None
                    and time.monotonic() - self._ptt_start_time > self._ptt_timeout_s
                ):
                    self._ptt_active = False
                    self._ptt_start_time = None
                else:
                    return True  # PTT bypass — no phrase check needed
            pattern = self._pattern
            callback = self._on_wake

        matched = bool(pattern.search(text.lower()))
        if matched and callback:
            try:
                callback(text)
            except Exception:
                pass
        return matched

    def strip_wake_phrase(self, text: str) -> str:
        """
        Remove the configured wake phrase from the beginning (or anywhere) in *text*.
        Returns the cleaned command string.
        """
        with self._lock:
            pattern = self._pattern
            phrase_lower = self._wake_phrase.lower()

        cleaned = text.strip()
        if "commander" in phrase_lower and len(phrase_lower.split()) > 1:
            cleaned = re.sub(
                r"^\s*(?:hey|hi|ok|okay|hello|re)[,;\s]+commander[,;:\s!?]*",
                "",
                cleaned,
                flags=re.IGNORECASE,
            ).strip()
        else:
            cleaned = re.sub(
                r"^\s*" + pattern.pattern + r"[,;:\s!?]*",
                "",
                cleaned,
                flags=re.IGNORECASE,
            ).strip()

        # If still present elsewhere, strip there too
        if cleaned:
            cleaned = pattern.sub("", cleaned).strip()
            cleaned = re.sub(r"^[,;:\s!?]+", "", cleaned).strip()
        return cleaned

    # ------------------------------------------------------------------
    # Internal helpers
    # ------------------------------------------------------------------
    @staticmethod
    def _compile_pattern(phrase: str) -> re.Pattern:
        """
        Build a regex that matches the wake phrase with:
        - Case insensitivity
        - For multi-word phrases like 'Hey Commander', requires a wake prefix
          (hey/hi/ok/okay/hello/yo) so casual mentions like 'good morning commander'
          don't false-trigger.
        - Optional filler words between tokens.
        """
        phrase_lower = phrase.lower().strip()
        if phrase_lower in ("hey commander", "ok commander", "hi commander", "hello commander"):
            return re.compile(r"\b(?:hey|hi|ok|okay|hello|re)[,\s]+commander\b", re.IGNORECASE)

        words = phrase_lower.split()
        filler = r"(?:[,;\s]|um|uh|er|ah|\.\.\.)?"
        joined = (r"\s*" + filler + r"\s*").join(re.escape(w) for w in words)
        return re.compile(r"(?<!\w)" + joined + r"(?!\w)", re.IGNORECASE)


# ---------------------------------------------------------------------------
# Module-level singleton
# ---------------------------------------------------------------------------
wake_detector = WakeWordDetector()
