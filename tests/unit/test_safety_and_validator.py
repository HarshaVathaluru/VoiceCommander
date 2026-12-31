"""
Unit tests for ActionValidator and Safety boundaries.
Verifies no arbitrary shell, cmd, or python code can be executed.
"""
import pytest
import time
from backend.safety.validator import action_validator
from backend.safety.risk_classifier import ALLOWLISTED_ACTIONS


def test_allowlisted_actions_accepted():
    for action in ALLOWLISTED_ACTIONS:
        proposal = {
            "action": action,
            "target": {"description": "Test target"},
            "parameters": {
                "text": "sample" if action in ("type_text", "uia_type") else None,
                "key": "enter" if action == "press_key" else None,
                "app_name": "notepad" if action == "launch_app" else None,
                "element_name": "Save" if action in ("uia_click", "uia_type") else None,
                "query": "Downloads" if action in ("file_open", "file_find") else None,
                "path": "Desktop/test.txt" if action in ("file_create", "file_read", "file_delete") else None,
                "level": 50 if action == "set_brightness" else None,
            },
        }
        # Filter None values in params
        proposal["parameters"] = {k: v for k, v in proposal["parameters"].items() if v is not None}
        valid, msg = action_validator.validate_proposal(proposal, last_observation_timestamp=time.time())
        assert valid is True, f"Action '{action}' should be valid: {msg}"


def test_reject_arbitrary_unallowlisted_action():
    proposal = {
        "action": "execute_shell_script",
        "target": {"description": "System"},
        "parameters": {"command": "dir"},
    }
    valid, msg = action_validator.validate_proposal(proposal)
    assert valid is False
    assert "not permitted" in msg


def test_reject_dangerous_command_injection():
    injections = [
        "powershell -c Get-Process",
        "cmd.exe /c del c:\\temp",
        "eval('__import__(\"os\").system(\"calc\")')",
        "rmdir /s /q test",
    ]
    for inj in injections:
        proposal = {
            "action": "type_text",
            "target": {"description": f"Input field {inj}"},
            "parameters": {"text": inj},
        }
        valid, msg = action_validator.validate_proposal(proposal)
        assert valid is False
        assert "command injection detected" in msg


def test_stale_screen_coordinates_rejected():
    proposal = {
        "action": "click",
        "target": {"description": "Submit button", "coordinates": {"x": 500, "y": 400}},
        "parameters": {},
    }
    # Observation is 10 seconds old (max is 5s)
    stale_timestamp = time.time() - 10.0
    valid, msg = action_validator.validate_proposal(proposal, last_observation_timestamp=stale_timestamp)
    assert valid is False
    assert "stale" in msg

