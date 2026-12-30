"""
Unit tests for In-Memory Session Lifecycle and Emergency Controls.
"""
import pytest
from backend.session.in_memory_store import InMemorySessionStore
from backend.safety.emergency import EmergencyController, AgentState


def test_session_memory_boundedness():
    session = InMemorySessionStore()
    for i in range(10):
        session.add_turn(f"Command {i}", {"action": "click"}, f"Outcome {i}")

    # Maximum in-memory turns is bounded to 5
    assert len(session.get_recent_context()) == 5
    # Context should contain the most recent turns
    assert session.get_recent_context()[-1]["user_text"] == "Command 9"


def test_session_clear_purges_ram():
    session = InMemorySessionStore()
    session.set_active_task("Active demo")
    session.add_turn("User instruction", {}, "Done")
    session.set_pending_approval({"token_id": "test_123"})

    session.clear_session()
    info = session.get_session_info()
    assert info["active_task"] is None
    assert info["turn_count"] == 0
    assert info["has_pending_approval"] is False
    assert len(session.get_recent_context()) == 0


def test_emergency_controls_transitions():
    ctrl = EmergencyController()
    assert ctrl.get_status()["state"] == AgentState.IDLE.value

    ctrl.pause()
    assert ctrl.get_status()["is_paused"] is True
    assert ctrl.get_status()["state"] == AgentState.PAUSED.value

    ctrl.resume()
    assert ctrl.get_status()["is_paused"] is False

    ctrl.emergency_stop()
    assert ctrl.get_status()["is_emergency_stopped"] is True
    assert ctrl.get_status()["state"] == AgentState.STOPPED.value
    assert ctrl.check_should_abort() is True

    # State cannot be changed while emergency stop is active
    ctrl.set_state(AgentState.EXECUTING)
    assert ctrl.get_status()["state"] == AgentState.STOPPED.value

    # Reset recovers
    ctrl.reset_emergency_stop()
    assert ctrl.get_status()["is_emergency_stopped"] is False
    assert ctrl.check_should_abort() is False

