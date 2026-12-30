"""
Emergency controls module.
Provides pause, resume, cancel, and global emergency stop.
Halts the executor immediately and drops all pending/queued operations.
"""
from enum import Enum
import threading
from typing import Dict, Any


class AgentState(str, Enum):
    IDLE = "IDLE"
    LISTENING = "LISTENING"
    OBSERVING = "OBSERVING"
    PLANNING = "PLANNING"
    AWAITING_APPROVAL = "AWAITING_APPROVAL"
    EXECUTING = "EXECUTING"
    VERIFYING = "VERIFYING"
    PAUSED = "PAUSED"
    STOPPED = "STOPPED"


class EmergencyController:
    def __init__(self):
        self._lock = threading.Lock()
        self._state: AgentState = AgentState.IDLE
        self._emergency_stop_triggered: bool = False
        self._cancellation_requested: bool = False
        self._last_event: str = "Initialized"

    def get_status(self) -> Dict[str, Any]:
        with self._lock:
            return {
                "state": self._state.value,
                "is_emergency_stopped": self._emergency_stop_triggered,
                "is_cancelled": self._cancellation_requested,
                "is_paused": self._state == AgentState.PAUSED,
                "last_event": self._last_event,
            }

    def set_state(self, new_state: AgentState) -> None:
        with self._lock:
            if self._emergency_stop_triggered and new_state != AgentState.STOPPED:
                # Do not transition out of emergency stop without explicit reset
                return
            self._state = new_state

    def pause(self) -> None:
        with self._lock:
            if not self._emergency_stop_triggered:
                self._state = AgentState.PAUSED
                self._last_event = "Execution paused by user"

    def resume(self) -> None:
        with self._lock:
            if self._state == AgentState.PAUSED and not self._emergency_stop_triggered:
                self._state = AgentState.IDLE
                self._last_event = "Execution resumed"

    def cancel(self) -> None:
        with self._lock:
            self._cancellation_requested = True
            self._state = AgentState.IDLE
            self._last_event = "Task cancelled by user"

    def emergency_stop(self) -> None:
        """Global emergency stop takes precedence over all other activity."""
        with self._lock:
            self._emergency_stop_triggered = True
            self._cancellation_requested = True
            self._state = AgentState.STOPPED
            self._last_event = "EMERGENCY STOP TRIGGERED - ALL ACTIONS HALTED"

    def reset_emergency_stop(self) -> None:
        """Explicit operator action to recover from emergency stop."""
        with self._lock:
            self._emergency_stop_triggered = False
            self._cancellation_requested = False
            self._state = AgentState.IDLE
            self._last_event = "Emergency stop cleared. Agent ready."

    def check_should_abort(self) -> bool:
        """Called between individual execution micro-steps."""
        with self._lock:
            return self._emergency_stop_triggered or self._cancellation_requested


emergency_controller = EmergencyController()

