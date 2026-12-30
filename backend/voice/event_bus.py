"""
Event Bus — thread-safe publish/subscribe for real-time voice and agent events.

Events published here are:
1. Consumed by the WebSocket broadcaster (async side)
2. Logged for debugging

Design:
- Synchronous publish from any thread
- Async subscribers poll a per-connection asyncio.Queue
- No persistent storage of events
"""

from __future__ import annotations

import asyncio
import logging
import threading
import time
from enum import Enum, auto
from typing import Any, Dict, List, Optional

logger = logging.getLogger(__name__)


# ---------------------------------------------------------------------------
# Event types
# ---------------------------------------------------------------------------
class VoiceEvent(Enum):
    MIC_LEVEL = "mic_level"
    VOICE_STATE_CHANGED = "voice_state_changed"
    TRANSCRIPTION = "transcription"
    INTERIM_TRANSCRIPTION = "interim_transcription"
    ASSISTANT_MESSAGE = "assistant_message"
    PIPELINE_STAGE = "pipeline_stage"
    WAKE_DETECTED = "wake_detected"
    MIC_MUTED = "mic_muted"
    MIC_UNMUTED = "mic_unmuted"
    PTT_START = "ptt_start"
    PTT_STOP = "ptt_stop"
    AGENT_STATE_CHANGED = "agent_state_changed"
    APPROVAL_REQUIRED = "approval_required"
    COMMAND_RESULT = "command_result"
    ERROR = "error"


# ---------------------------------------------------------------------------
# Bus implementation
# ---------------------------------------------------------------------------
class EventBus:
    """
    Simple pub/sub bus.

    Synchronous publishers call publish().
    Async WebSocket handlers call subscribe() to get a queue,
    and unsubscribe() when the WebSocket disconnects.
    """

    def __init__(self) -> None:
        self._lock = threading.Lock()
        # List of (asyncio.Queue, asyncio.AbstractEventLoop) tuples
        self._subscribers: List[tuple] = []

    def publish(self, event: VoiceEvent, payload: Optional[Dict[str, Any]] = None) -> None:
        """
        Publish an event to all active subscribers.
        Thread-safe — may be called from any thread.
        """
        message = {
            "event": event.value,
            "ts": round(time.time(), 3),
            "data": payload or {},
        }
        with self._lock:
            dead = []
            for entry in self._subscribers:
                q, loop = entry
                try:
                    # Schedule put_nowait on the subscriber's event loop
                    asyncio.run_coroutine_threadsafe(
                        self._put(q, message), loop
                    )
                except Exception as exc:
                    logger.debug("EventBus: subscriber error — removing: %s", exc)
                    dead.append(entry)
            for d in dead:
                self._subscribers.remove(d)

    def subscribe(self, loop: asyncio.AbstractEventLoop) -> asyncio.Queue:
        """
        Register a new subscriber and return its queue.
        Call from an async context (the WebSocket handler).
        """
        q: asyncio.Queue = asyncio.Queue(maxsize=200)
        with self._lock:
            self._subscribers.append((q, loop))
        logger.debug("EventBus: subscriber added (total=%d)", len(self._subscribers))
        return q

    def unsubscribe(self, q: asyncio.Queue) -> None:
        """Remove a subscriber queue."""
        with self._lock:
            self._subscribers = [
                entry for entry in self._subscribers if entry[0] is not q
            ]
        logger.debug("EventBus: subscriber removed (total=%d)", len(self._subscribers))

    @staticmethod
    async def _put(q: asyncio.Queue, message: dict) -> None:
        try:
            q.put_nowait(message)
        except asyncio.QueueFull:
            # Discard oldest message to make room (drop head, keep tail)
            try:
                q.get_nowait()
                q.put_nowait(message)
            except (asyncio.QueueEmpty, asyncio.QueueFull):
                pass


# ---------------------------------------------------------------------------
# Module-level singleton
# ---------------------------------------------------------------------------
event_bus = EventBus()

