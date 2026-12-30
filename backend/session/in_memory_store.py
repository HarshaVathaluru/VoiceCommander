"""
Temporary in-memory session manager.
Maintains active task context in RAM only.
NEVER writes audio buffers, screenshots, transcripts or history to disk.
Enforces 5-turn bounded memory and inactivity auto-purge policy.
"""

from __future__ import annotations

import logging
import threading
import time
from datetime import datetime
from typing import Any, Dict, List, Optional

logger = logging.getLogger(__name__)

INACTIVITY_TIMEOUT_SEC: float = 900.0  # 15 minutes


class InMemorySessionStore:
    def __init__(self, max_turns: int = 5):
        self._lock = threading.Lock()
        self._session_id: str = datetime.utcnow().strftime("%Y%m%d_%H%M%S")
        self._active_task: Optional[str] = None
        self._conversation_turns: List[Dict[str, Any]] = []
        self._last_observation_metadata: Optional[Dict[str, Any]] = None
        self._pending_approval: Optional[Dict[str, Any]] = None
        self._last_activity_time: float = time.time()
        self._max_in_memory_turns: int = max_turns

    def _check_inactivity_expiry(self) -> None:
        """Purges memory automatically if inactive beyond policy timeout."""
        if time.time() - self._last_activity_time > INACTIVITY_TIMEOUT_SEC:
            logger.info("Session expired due to inactivity. Purging in-memory context.")
            self._do_clear()

    def get_session_info(self) -> Dict[str, Any]:
        with self._lock:
            self._check_inactivity_expiry()
            return {
                "session_id": self._session_id,
                "active_task": self._active_task,
                "turn_count": len(self._conversation_turns),
                "has_pending_approval": self._pending_approval is not None,
                "last_observation_timestamp": (
                    self._last_observation_metadata.get("timestamp")
                    if self._last_observation_metadata
                    else None
                ),
            }

    def set_active_task(self, task_description: str) -> None:
        with self._lock:
            self._last_activity_time = time.time()
            self._active_task = task_description

    def add_turn(self, user_text: str, agent_action: Dict[str, Any], outcome: str) -> None:
        with self._lock:
            self._last_activity_time = time.time()
            turn = {
                "timestamp": datetime.utcnow().isoformat(),
                "user_text": user_text,
                "action": agent_action,
                "outcome": outcome,
            }
            self._conversation_turns.append(turn)
            # Strict 5-turn bounded context
            if len(self._conversation_turns) > self._max_in_memory_turns:
                self._conversation_turns = self._conversation_turns[-self._max_in_memory_turns:]

    def append_turn(self, role: str, text: str) -> None:
        """Convenience method for voice loop turns."""
        self.add_turn(
            user_text=text if role == "user" else "",
            agent_action={"role": role},
            outcome=text if role == "assistant" else "",
        )

    def get_or_create(self, session_id: Optional[str] = None) -> InMemorySessionStore:
        return self

    def get_recent_context(self) -> List[Dict[str, Any]]:
        with self._lock:
            self._check_inactivity_expiry()
            return list(self._conversation_turns)

    def set_last_observation_metadata(self, metadata: Dict[str, Any]) -> None:
        with self._lock:
            self._last_activity_time = time.time()
            self._last_observation_metadata = metadata

    def get_last_observation_metadata(self) -> Optional[Dict[str, Any]]:
        with self._lock:
            return self._last_observation_metadata

    def set_pending_approval(self, approval_data: Optional[Dict[str, Any]]) -> None:
        with self._lock:
            self._last_activity_time = time.time()
            self._pending_approval = approval_data

    def get_pending_approval(self) -> Optional[Dict[str, Any]]:
        with self._lock:
            return self._pending_approval

    def clear_session(self) -> None:
        """Completely purges all short-lived context from RAM."""
        with self._lock:
            self._do_clear()

    def _do_clear(self) -> None:
        self._session_id = datetime.utcnow().strftime("%Y%m%d_%H%M%S")
        self._active_task = None
        self._conversation_turns.clear()
        self._last_observation_metadata = None
        self._pending_approval = None
        self._last_activity_time = time.time()


# Global singleton in-memory session
session_store = InMemorySessionStore()
