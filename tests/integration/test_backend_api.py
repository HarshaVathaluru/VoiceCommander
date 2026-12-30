"""
Integration tests for API routes.
Verifies health, status, controls, screen preview, session, and command execution logic.
"""
import pytest
from backend.api.routes import (
    get_health,
    get_agent_status,
    get_screen_preview,
    pause_agent,
    resume_agent,
    trigger_emergency_stop,
    reset_emergency_stop,
    clear_session_memory,
    execute_text_command,
    TextCommandRequest,
)


def test_health_endpoint():
    data = get_health()
    assert data["status"] == "HEALTHY"
    assert data["app_name"] == "AI Voice Commander"
    assert "state" in data


def test_status_endpoint():
    data = get_agent_status()
    assert "state" in data
    assert "session" in data
    assert "wake_phrase" in data


def test_screen_preview_endpoint():
    data = get_screen_preview()
    assert "preview_url" in data
    assert data["preview_url"].startswith("data:image/jpeg;base64,")


def test_pause_resume_emergency_stop_endpoints():
    # Pause
    r_pause = pause_agent()
    assert r_pause["is_paused"] is True

    # Resume
    r_resume = resume_agent()
    assert r_resume["is_paused"] is False

    # Emergency Stop
    r_stop = trigger_emergency_stop()
    assert r_stop["is_emergency_stopped"] is True

    # Reset
    r_reset = reset_emergency_stop()
    assert r_reset["is_emergency_stopped"] is False


def test_session_clear_endpoint():
    res = clear_session_memory()
    assert res["status"] == "SESSION_CLEARED"
    assert res["session"]["turn_count"] == 0


@pytest.mark.asyncio
async def test_ambiguous_command_requests_clarification():
    req = TextCommandRequest(command="click that")
    res = await execute_text_command(req)
    assert res["status"] == "AWAITING_CLARIFICATION"
    assert "clarification_question" in res
