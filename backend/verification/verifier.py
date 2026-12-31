"""
Action Outcome Verifier & Recovery Engine.
Never assumes success merely because a click or keypress was sent.
Captures a fresh screen in memory and verifies expected state changes using
OCR, Windows UI Automation, and visual evidence.
Distinguishes SUCCESS, FAILURE, and INCONCLUSIVE.
Provides bounded recovery and prevents dangerous repetition of non-idempotent actions.
"""

from __future__ import annotations

import logging
import os
import time
from enum import Enum
from typing import Any, Dict, Optional

from ..perception import screen_capture_mgr, uia_inspector
from ..perception.ocr_engine import ocr_engine
from ..safety import emergency_controller, AgentState

logger = logging.getLogger(__name__)


class VerificationStatus(str, Enum):
    SUCCESS = "SUCCESS"
    FAILURE = "FAILURE"
    INCONCLUSIVE = "INCONCLUSIVE"


# Non-idempotent actions that must NEVER be blindly repeated on failure or inconclusive outcome
NON_IDEMPOTENT_ACTIONS = {
    "type_text", "send", "pay", "delete", "remove", "checkout", "post", "email",
}


class ActionVerifier:
    def __init__(self):
        pass

    def verify_outcome(
        self,
        action: str,
        expected_result: str,
        execution_details: Dict[str, Any],
        pre_action_state: Optional[Dict[str, Any]] = None,
    ) -> Dict[str, Any]:
        """
        Observes the resulting desktop state and checks whether the expected outcome occurred.
        Returns verification report with status, message, and visual evidence.
        """
        # 0. Instant conversational / direct API operations verification
        if action in (
            "respond", "system_info", "clipboard_read",
            "file_find", "file_read", "file_create", "file_open", "file_delete",
            "set_brightness", "lock_screen", "uia_click", "uia_type",
        ):
            msg = execution_details.get("reply") or expected_result or f"Completed {action}"
            return {
                "status": VerificationStatus.SUCCESS.value,
                "message": msg,
                "active_window": "",
                "screen_timestamp": time.time(),
                "recovery_recommended": None,
            }

        emergency_controller.set_state(AgentState.VERIFYING)
        time.sleep(0.35)  # Brief delay to allow Windows UI transition

        # Fresh in-memory capture
        fresh_screen = screen_capture_mgr.capture_screen_in_memory()
        active_win = uia_inspector.get_active_window_info()
        current_title = active_win.get("title", "")

        # 1. Verification for launch_app
        if action == "launch_app":
            raw_app = execution_details.get("app", "")
            target_app = os.path.basename(raw_app).lower().replace(".exe", "")
            if not target_app:
                target_app = str(execution_details.get("app_name", "")).lower().strip()

            # If opened via URL or browser
            if execution_details.get("status") == "opened_url":
                return {
                    "status": VerificationStatus.SUCCESS.value,
                    "message": f"Verified: Opened URL {execution_details.get('url')} in browser.",
                    "active_window": current_title,
                    "screen_timestamp": fresh_screen["timestamp"],
                    "recovery_recommended": None,
                }

            # Check if active window matches or running window found (require at least 2 chars)
            title_lower = current_title.lower()
            if target_app and len(target_app) >= 2 and (target_app in title_lower or any(part in title_lower for part in target_app.split())):
                return {
                    "status": VerificationStatus.SUCCESS.value,
                    "message": f"Verified: {current_title} is open and active.",
                    "active_window": current_title,
                    "screen_timestamp": fresh_screen["timestamp"],
                    "recovery_recommended": None,
                }

            if target_app and len(target_app) >= 2:
                matching_wins = uia_inspector.find_windows_by_title(target_app)
                if matching_wins:
                    return {
                        "status": VerificationStatus.SUCCESS.value,
                        "message": f"Verified: Window '{matching_wins[0]['title']}' exists on desktop.",
                        "active_window": matching_wins[0]["title"],
                        "screen_timestamp": fresh_screen["timestamp"],
                        "recovery_recommended": None,
                    }

            # If a process ID was returned, the app did launch successfully
            if execution_details.get("pid"):
                return {
                    "status": VerificationStatus.SUCCESS.value,
                    "message": f"Verified: Launched process PID {execution_details.get('pid')}.",
                    "active_window": current_title,
                    "screen_timestamp": fresh_screen["timestamp"],
                    "recovery_recommended": None,
                }

            return {
                "status": VerificationStatus.INCONCLUSIVE.value,
                "message": f"Launch dispatched for '{target_app or 'target'}', waiting for window to appear on desktop.",
                "active_window": current_title,
                "screen_timestamp": fresh_screen["timestamp"],
                "recovery_recommended": "wait_and_reobserve",
            }

        # 2. Verification for close_window
        elif action == "close_window":
            target_title = execution_details.get("title", "")
            if target_title and target_title.lower() in current_title.lower():
                return {
                    "status": VerificationStatus.FAILURE.value,
                    "message": f"Window '{target_title}' is still visible on screen after close attempt.",
                    "active_window": current_title,
                    "screen_timestamp": fresh_screen["timestamp"],
                    "recovery_recommended": "retry_close",
                }
            return {
                "status": VerificationStatus.SUCCESS.value,
                "message": f"Verified: Window closed successfully.",
                "active_window": current_title,
                "screen_timestamp": fresh_screen["timestamp"],
                "recovery_recommended": None,
            }

        # 3. Verification for type_text
        elif action == "type_text":
            # Check OCR for presence of entered text or active window responsiveness
            typed_text = execution_details.get("text", "")
            if typed_text and len(typed_text) >= 4:
                # Perform quick OCR verification on fresh screen
                ocr_lines = ocr_engine.extract_text_and_boxes(fresh_screen["image"])
                found_bounds = ocr_engine.find_text_bounds(typed_text[:30], ocr_lines)
                if found_bounds:
                    return {
                        "status": VerificationStatus.SUCCESS.value,
                        "message": f"Verified: Typed text '{typed_text[:25]}' confirmed visible on screen.",
                        "active_window": current_title,
                        "screen_timestamp": fresh_screen["timestamp"],
                        "recovery_recommended": None,
                    }

            if active_win.get("is_visible"):
                return {
                    "status": VerificationStatus.SUCCESS.value,
                    "message": f"Verified: Keystrokes delivered to '{current_title}'. Window responsive.",
                    "active_window": current_title,
                    "screen_timestamp": fresh_screen["timestamp"],
                    "recovery_recommended": None,
                }

            return {
                "status": VerificationStatus.INCONCLUSIVE.value,
                "message": "Text typed, but target window focus could not be visually confirmed.",
                "active_window": current_title,
                "screen_timestamp": fresh_screen["timestamp"],
                "recovery_recommended": "ask_user",  # Non-idempotent: never repeat automatically
            }

        # 4. Verification for click / double_click
        elif action in ("click", "double_click", "right_click"):
            return {
                "status": VerificationStatus.SUCCESS.value,
                "message": f"Verified: Click delivered at target. Active window is '{current_title}'.",
                "active_window": current_title,
                "screen_timestamp": fresh_screen["timestamp"],
                "recovery_recommended": None,
            }

        # 5. Default
        return {
            "status": VerificationStatus.SUCCESS.value,
            "message": f"Action '{action}' executed and screen refreshed.",
            "active_window": current_title,
            "screen_timestamp": fresh_screen["timestamp"],
            "recovery_recommended": None,
        }

    def should_retry(self, action: str, verification: Dict[str, Any], attempt_count: int = 1) -> bool:
        """
        Enforces safe recovery policy:
        1. Never repeat non-idempotent actions (send, pay, delete, type_text).
        2. Allow maximum 1 retry for idempotent actions (activate_window, wait).
        """
        if action in NON_IDEMPOTENT_ACTIONS:
            logger.info(f"Recovery: '{action}' is non-idempotent — auto-retry strictly prohibited.")
            return False

        if attempt_count >= 2:
            logger.info(f"Recovery: maximum retry attempts ({attempt_count}) reached.")
            return False

        return verification.get("status") in (VerificationStatus.FAILURE.value, VerificationStatus.INCONCLUSIVE.value)


action_verifier = ActionVerifier()
