"""
Computer Action Executor.
Executes bounded, allowlisted actions using mouse, keyboard, and window controllers.
Ensures cancellation and emergency stop take immediate precedence.
Enforces coordinate freshness and focus validation immediately before execution.
"""

import time
import logging
from typing import Dict, Any, Tuple, Optional
from ..safety import emergency_controller, action_validator, risk_classifier, RiskLevel, AgentState
from ..perception.screen_capture import screen_capture_mgr
from .mouse_controller import mouse_controller
from .keyboard_controller import keyboard_controller
from .window_controller import window_controller

logger = logging.getLogger(__name__)


class ActionExecutor:
    def __init__(self):
        pass

    def execute_proposal(
        self,
        proposal: Dict[str, Any],
        approval_token: Optional[Dict[str, Any]] = None,
        last_observation_timestamp: float = 0.0,
    ) -> Tuple[bool, str, Dict[str, Any]]:
        """
        Executes a validated action proposal.
        Returns (success: bool, message: str, execution_details: dict).
        """
        if emergency_controller.check_should_abort():
            emergency_controller.set_state(AgentState.STOPPED)
            return False, "Aborted: Emergency stop or cancellation is active.", {}

        # 1. Deterministic validation
        valid, reason = action_validator.validate_proposal(proposal, last_observation_timestamp)
        if not valid:
            return False, f"Validation rejected: {reason}", {}

        # 2. Risk check & approval enforcement
        action = proposal["action"]
        target = proposal.get("target", {})
        params = proposal.get("parameters", {})

        risk_level, risk_reason, req_approval = risk_classifier.classify_action(action, target, params)

        if req_approval:
            if not approval_token or not risk_classifier.validate_approval(approval_token, action, target):
                emergency_controller.set_state(AgentState.AWAITING_APPROVAL)
                return False, f"Requires operator approval: {risk_reason}", {
                    "requires_approval": True,
                    "risk": risk_level.value,
                    "risk_reason": risk_reason,
                }

        # 3. Freshness check right before interactive clicking actions
        if action in ("click", "double_click", "right_click", "hover", "drag_and_drop"):
            freshness = screen_capture_mgr.get_freshness_age()
            if freshness > 5.0:
                logger.info(f"Screen observation age ({freshness:.1f}s) > 5.0s, refreshing screen in memory before action")
                screen_capture_mgr.capture_screen_in_memory()

        emergency_controller.set_state(AgentState.EXECUTING)

        try:
            if action == "launch_app":
                res = window_controller.launch_app(
                    params["app_name"],
                    url=params.get("url"),
                    new_tab=bool(params.get("new_tab", False)),
                )
                status = res.get("status", "")
                if status in ("not_found", "failed"):
                    return False, res.get("message", f"Could not launch {params['app_name']}"), res
                if status == "opened_url":
                    mode_lbl = "in new tab" if res.get("mode") == "new_tab" else "in existing tab" if res.get("mode") == "existing_tab" else "in browser"
                    return True, f"Opened {res.get('url')} {mode_lbl}", res
                return True, f"Launched {res.get('app_name') or params['app_name']}", res

            elif action == "activate_window":
                ok = window_controller.activate_window(params.get("title", ""))
                return ok, f"Window '{params.get('title')}' activated" if ok else "Window not found", {}

            elif action in ("click", "double_click", "right_click"):
                coords = target.get("coordinates")
                if not coords or coords.get("x") is None or coords.get("y") is None:
                    return False, "Click action requires target coordinates", {}
                x, y = int(round(float(coords["x"]))), int(round(float(coords["y"])))
                if action == "click":
                    ok = mouse_controller.click(x, y, smooth=True)
                elif action == "double_click":
                    ok = mouse_controller.double_click(x, y)
                else:
                    ok = mouse_controller.right_click(x, y)
                return ok, f"Performed {action} at ({x}, {y})", {"x": x, "y": y}

            elif action == "hover":
                coords = target.get("coordinates")
                if not coords or coords.get("x") is None or coords.get("y") is None:
                    return False, "Hover action requires coordinates", {}
                x, y = int(round(float(coords["x"]))), int(round(float(coords["y"])))
                ok = mouse_controller.hover(x, y)
                return ok, f"Hovered over ({x}, {y})", {"x": x, "y": y}

            elif action == "drag_and_drop":
                start = target.get("start_coordinates", {})
                end = target.get("end_coordinates", {})
                if not start or not end:
                    return False, "drag_and_drop requires start and end coordinates", {}
                ok = mouse_controller.drag_and_drop(
                    start["x"], start["y"], end["x"], end["y"]
                )
                return ok, f"Dragged from ({start['x']},{start['y']}) to ({end['x']},{end['y']})", {}

            elif action == "type_text":
                expected_win = target.get("application") or params.get("target_window")
                ok = keyboard_controller.type_text(
                    params["text"],
                    expected_window_title=expected_win,
                )
                if not ok:
                    return False, "Typing failed (target focus mismatch or aborted)", {}
                return True, f"Typed text into active window", {"length": len(params["text"])}

            elif action == "press_key":
                if params.get("focus_browser"):
                    window_controller.focus_working_browser()
                    time.sleep(0.14)
                ok = keyboard_controller.press_key(params["key"])
                return ok, f"Pressed key '{params['key']}'", {"key": params["key"]}

            elif action == "hotkey":
                if params.get("focus_browser"):
                    window_controller.focus_working_browser()
                    time.sleep(0.14)
                keys = params.get("keys", [])
                ok = keyboard_controller.hotkey(keys)
                return ok, f"Pressed hotkey {'+'.join(keys)}", {"keys": keys}

            elif action == "scroll":
                clicks = params.get("clicks", -5)
                direction = str(params.get("direction", "")).lower()
                if direction == "up" and clicks < 0:
                    clicks = abs(clicks)
                elif direction == "down" and clicks > 0:
                    clicks = -abs(clicks)
                ok = mouse_controller.scroll(clicks)
                return ok, f"Scrolled {clicks} units vertically", {"clicks": clicks}

            elif action == "minimize_window":
                ok = window_controller.minimize_window(params.get("title", ""))
                return ok, f"Minimized window '{params.get('title')}'", {}

            elif action == "maximize_window":
                ok = window_controller.maximize_window(params.get("title", ""))
                return ok, f"Maximized window '{params.get('title')}'", {}

            elif action == "close_window":
                ok = window_controller.close_window(params.get("title", ""))
                return ok, f"Closed window '{params.get('title')}'", {}

            elif action == "wait":
                secs = min(float(params.get("seconds", 1.0)), 10.0)
                time.sleep(secs)
                return True, f"Waited {secs} seconds", {}

            elif action == "ask_user":
                return True, "Clarification requested from commander", {"clarification": proposal.get("clarification_question")}

            elif action == "respond":
                reply_text = str(params.get("text", "") or proposal.get("expected_result", ""))
                return True, reply_text, {"reply": reply_text}

            elif action == "uia_click":
                from .uia_operator import uia_operator
                return uia_operator.click_element(
                    element_name=str(params.get("element_name", "")),
                    window_title=params.get("window_title") or target.get("application"),
                )

            elif action == "uia_type":
                from .uia_operator import uia_operator
                return uia_operator.type_into_element(
                    element_name=str(params.get("element_name", "input")),
                    text=str(params.get("text", "")),
                    window_title=params.get("window_title") or target.get("application"),
                    press_enter=bool(params.get("press_enter", False)),
                )

            elif action == "file_open":
                from .file_operator import file_operator
                return file_operator.open_path(str(params.get("query", "")))

            elif action == "file_find":
                from .file_operator import file_operator
                return file_operator.find_files(
                    query=str(params.get("query", "")),
                    folder=params.get("folder"),
                )

            elif action == "file_create":
                from .file_operator import file_operator
                return file_operator.create_path(
                    raw_path=str(params.get("path", "")),
                    content=str(params.get("content", "")),
                    is_folder=bool(params.get("is_folder", False)),
                )

            elif action == "file_read":
                from .file_operator import file_operator
                return file_operator.read_file_preview(str(params.get("path", "")))

            elif action == "file_delete":
                from .file_operator import file_operator
                return file_operator.delete_path(str(params.get("path", "")))

            elif action == "system_info":
                from .system_operator import system_operator
                return system_operator.get_system_info(str(params.get("metric", "all")))

            elif action == "clipboard_read":
                from .system_operator import system_operator
                return system_operator.read_clipboard()

            elif action == "lock_screen":
                from .system_operator import system_operator
                return system_operator.lock_screen()

            elif action == "set_brightness":
                from .system_operator import system_operator
                return system_operator.set_brightness(int(round(float(params.get("level", 50)))))

            else:
                return False, f"Unhandled action type '{action}'", {}

        except Exception as e:
            logger.error(f"Executor error running {action}: {e}")
            return False, f"Execution failed: {str(e)}", {}


action_executor = ActionExecutor()
