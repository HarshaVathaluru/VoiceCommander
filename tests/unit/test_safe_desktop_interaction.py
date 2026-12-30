import time
import pytest
from backend.computer.mouse_controller import mouse_controller
from backend.computer.keyboard_controller import keyboard_controller
from backend.computer.window_controller import window_controller
from backend.computer.executor import action_executor
from backend.safety import emergency_controller, AgentState


def test_mouse_out_of_bounds_validation():
    # Negative coordinates
    with pytest.raises(ValueError):
        mouse_controller.click(-100, 500)

    # Coordinates exceeding screen size
    with pytest.raises(ValueError):
        mouse_controller.click(99999, 99999)


def test_restricted_hotkeys_are_blocked():
    with pytest.raises(ValueError) as exc:
        keyboard_controller.hotkey(["win", "r"])
    assert "restricted for safety" in str(exc.value)

    with pytest.raises(ValueError) as exc2:
        keyboard_controller.hotkey(["alt", "f4"])
    assert "restricted for safety" in str(exc2.value)


def test_focus_mismatch_prevents_misdirected_typing():
    # Target window is a non-existent window title
    ok = keyboard_controller.type_text(
        text="secret information",
        expected_window_title="NonExistentSuperSecureWindowXYZ_12345",
    )
    # Must fail to type because focus does not match
    assert ok is False


def test_window_launch_illegal_characters_rejected():
    with pytest.raises(ValueError):
        window_controller.launch_app("malicious_app; rm -rf /")


def test_executor_aborts_on_emergency_stop():
    emergency_controller.emergency_stop()
    try:
        proposal = {
            "action": "click",
            "target": {"coordinates": {"x": 100, "y": 100}},
            "parameters": {},
        }
        success, msg, _ = action_executor.execute_proposal(proposal)
        assert success is False
        assert "Aborted" in msg
    finally:
        emergency_controller.reset_emergency_stop()


def test_executor_handles_hover_and_wait():
    hover_proposal = {
        "action": "hover",
        "target": {"coordinates": {"x": 200, "y": 200}},
        "parameters": {},
    }
    success, msg, _ = action_executor.execute_proposal(hover_proposal, last_observation_timestamp=time.time())
    assert success is True

    wait_proposal = {
        "action": "wait",
        "target": {},
        "parameters": {"seconds": 0.1},
    }
    success, msg, _ = action_executor.execute_proposal(wait_proposal, last_observation_timestamp=time.time())
    assert success is True


def test_scroll_intent_and_execution():
    from backend.reasoning.local_provider import local_provider
    # 1. Scroll down intent
    plan_down = local_provider.resolve_intent("scroll down")
    assert len(plan_down.proposals) == 1
    assert plan_down.proposals[0].action == "scroll"
    assert plan_down.proposals[0].parameters["clicks"] < 0  # Negative = scroll down

    # 2. Scroll up intent
    plan_up = local_provider.resolve_intent("scroll up")
    assert len(plan_up.proposals) == 1
    assert plan_up.proposals[0].action == "scroll"
    assert plan_up.proposals[0].parameters["clicks"] > 0  # Positive = scroll up

    # 3. Direct execution of scroll action
    scroll_proposal = {
        "action": "scroll",
        "target": {"description": "page"},
        "parameters": {"clicks": -5, "direction": "down"},
    }
    ok, msg, _ = action_executor.execute_proposal(scroll_proposal, last_observation_timestamp=time.time())
    assert ok is True

