"""
Commander Task Orchestration and Planning Loop.
Implements the core Observe -> Plan -> Validate -> Act -> Observe -> Verify cycle.
"""
import time
import logging
from typing import Dict, Any, Optional
from ..perception import screen_capture_mgr, visual_processor, uia_inspector
from ..reasoning import gemini_provider, CommandPlan, ActionProposal
from ..safety import emergency_controller, action_validator, risk_classifier, RiskLevel, AgentState
from ..computer import action_executor
from ..verification import action_verifier
from ..session import session_store
from ..voice import tts_mgr
from ..voice.event_bus import event_bus, VoiceEvent

logger = logging.getLogger(__name__)


def _emit_stage(stage: str, detail: str = "") -> None:
    try:
        event_bus.publish(VoiceEvent.PIPELINE_STAGE, {"stage": stage, "detail": detail})
    except Exception:
        pass


class TaskOrchestrator:
    def __init__(self):
        pass

    async def execute_command(
        self,
        user_utterance: str,
        approval_token: Optional[Dict[str, Any]] = None,
    ) -> Dict[str, Any]:
        """
        Executes a natural-language commander instruction end-to-end.
        """
        if emergency_controller.check_should_abort():
            return {
                "status": "STOPPED",
                "message": "Emergency stop or cancellation is active. Actions blocked.",
                "proposals": [],
            }

        # 0. Voice Yes/No handling when a confirmation/approval dialog is pending
        pending = session_store.get_pending_approval()
        if pending and not approval_token:
            u_low = user_utterance.strip().lower().rstrip(".!?,")
            if u_low in ("yes", "yes do it", "confirm", "ok", "okay", "do it", "go ahead", "sure", "proceed", "yep", "yeah"):
                session_store.set_pending_approval(None)
                pending["approved"] = True
                p_prop = {
                    "action": pending.get("action"),
                    "target": pending.get("target", {}),
                    "parameters": pending.get("parameters", {}),
                    "expected_result": "Confirmed action executed",
                }
                # Ensure screen timestamp is fresh right before confirmed click
                fresh_obs = screen_capture_mgr.capture_screen_in_memory()
                success, exec_msg, details = action_executor.execute_proposal(
                    p_prop,
                    approval_token=pending,
                    last_observation_timestamp=fresh_obs["timestamp"],
                )
                ver = action_verifier.verify_outcome(p_prop["action"], p_prop["expected_result"], details)
                emergency_controller.set_state(AgentState.IDLE)
                _emit_stage("IDLE", "Ready")
                res = {
                    "status": "COMPLETED" if success else "FAILED",
                    "user_intent": f"Confirmed: {p_prop['target'].get('description', p_prop['action'])}",
                    "actions": [{"action": p_prop["action"], "execution_success": success, "message": exec_msg, "verification": ver}],
                    "confirmation_resolved": True,
                }
                event_bus.publish(VoiceEvent.COMMAND_RESULT, res)
                return res
            if u_low in ("no", "cancel", "reject", "stop", "nope", "don't", "dont", "never mind", "nevermind"):
                session_store.set_pending_approval(None)
                emergency_controller.set_state(AgentState.IDLE)
                _emit_stage("IDLE", "Cancelled")
                res = {
                    "status": "COMPLETED",
                    "user_intent": "Cancelled pending action",
                    "actions": [{"action": "respond", "execution_success": True, "message": "Cancelled.", "verification": {"status": "SUCCESS", "message": "Cancelled by user"}}],
                    "confirmation_resolved": True,
                }
                event_bus.publish(VoiceEvent.COMMAND_RESULT, res)
                return res

        # 1. Observe: Capture current desktop state in RAM (fast metadata first)
        emergency_controller.set_state(AgentState.OBSERVING)
        _emit_stage("OBSERVING", "Capturing desktop state in RAM")
        screen_obs = screen_capture_mgr.capture_screen_in_memory()
        active_win = uia_inspector.get_active_window_info()
        regions = None  # lazily extracted only when click/hover needs coordinates

        # If a working browser window exists and we're looking at Voice Commander dashboard,
        # give planner awareness of the real browser window title (so "mute" / "search" target YouTube!)
        from ..computer.window_controller import window_controller as _wc
        obs_title = active_win.get("title", "")
        if "ai voice commander" in obs_title.lower():
            wb_hwnd = _wc._find_working_browser_hwnd()
            if wb_hwnd:
                try:
                    import ctypes
                    l = ctypes.windll.user32.GetWindowTextLengthW(wb_hwnd)
                    b = ctypes.create_unicode_buffer(l + 1)
                    ctypes.windll.user32.GetWindowTextW(wb_hwnd, b, l + 1)
                    if b.value:
                        obs_title = b.value
                except Exception:
                    pass

        from ..computer.window_controller import list_installed_app_names
        observation_context = {
            "timestamp": screen_obs["timestamp"],
            "active_window_title": obs_title,
            "candidate_regions_count": 0,
            "ocr_texts": [f"Window: {obs_title}"],
            "installed_apps": list_installed_app_names(120),
        }
        session_store.set_last_observation_metadata(observation_context)

        # 2. Plan: Dynamic AI-first understanding via Gemini (with real installed apps + UIA controls + OCR text)
        emergency_controller.set_state(AgentState.PLANNING)
        _emit_stage("PLANNING", f"Understanding: {user_utterance}")
        recent_turns = session_store.get_recent_context()
        u_low_cmd = user_utterance.lower()
        if any(k in u_low_cmd for k in ("click", "tap", "press", "select", "skip", "play this", "play that", "first", "second", "third", "song", "video", "button", "link", "cart", "visible", "visual", "screen", "type", "search", "write", "enter", "field")):
            try:
                from ..perception.ocr_engine import ocr_engine
                ocr_lines = ocr_engine.extract_text_and_boxes(screen_obs["image"])
                visible_texts = [ln.text.strip() for ln in ocr_lines if ln.text and ln.text.strip() and "[Visual Text Region]" not in ln.text]
                observation_context["ocr_texts"] = [f"Window: {obs_title}"] + visible_texts[:35]
            except Exception:
                pass
            if "ai voice commander" not in obs_title.lower():
                try:
                    from ..computer.uia_operator import list_interactive_elements
                    observation_context["uia_elements"] = list_interactive_elements(obs_title, limit=30)
                except Exception:
                    pass
        plan: CommandPlan = await gemini_provider.plan_command(
            user_utterance=user_utterance,
            screen_observation=observation_context,
            recent_context=recent_turns,
        )

        executed_actions = []
        spoken_summary: Optional[str] = None

        # 3. Process proposals in plan
        for step_idx, proposal in enumerate(plan.proposals):
            if emergency_controller.check_should_abort():
                break

            # Refresh screen state between multi-step actions; after launch_app wait for real window readiness!
            if step_idx > 0 and proposal.action in ("click", "double_click", "right_click", "hover", "type_text", "uia_click", "uia_type", "press_key", "hotkey"):
                prev_act = plan.proposals[step_idx - 1]
                if prev_act.action == "launch_app" and not prev_act.parameters.get("url"):
                    app_hint = str(prev_act.parameters.get("app_name", "")).lower().strip()
                    deadline = time.monotonic() + 4.5
                    while time.monotonic() < deadline and not emergency_controller.check_should_abort():
                        cur_win = uia_inspector.get_active_window_info().get("title", "").lower()
                        if app_hint and any(tok in cur_win for tok in app_hint.split() if len(tok) >= 3):
                            break
                        time.sleep(0.25)
                screen_obs = screen_capture_mgr.capture_screen_in_memory()
                active_win = uia_inspector.get_active_window_info()
                regions = None

            prop_dict = proposal.model_dump()

            # Check if model asks for clarification
            if proposal.requires_clarification:
                question = proposal.clarification_question or "Could you clarify that instruction?"
                tts_mgr.speak(question)
                emergency_controller.set_state(AgentState.IDLE)
                _emit_stage("IDLE", "Awaiting clarification")
                result = {
                    "status": "AWAITING_CLARIFICATION",
                    "user_intent": plan.user_intent,
                    "clarification_question": question,
                    "plan": plan.model_dump(),
                }
                event_bus.publish(VoiceEvent.COMMAND_RESULT, result)
                return result

            # Auto-resolve target coordinates from perception if missing
            window_bounds: Optional[Dict[str, Any]] = None
            target_win_title = active_win.get("title", "")
            if prop_dict.get("action") in ("click", "double_click", "right_click", "hover"):
                coords = prop_dict.get("target", {}).get("coordinates")
                if not coords or not coords.get("x"):
                    desc_low = (proposal.target.description or "").lower()
                    is_browser_target = bool(prop_dict.get("parameters", {}).get("ordinal")) or any(
                        k in desc_low
                        for k in (
                            "song", "video", "result", "product", "item",
                            "add to cart", "add to bag", "buy now", "first", "second", "third",
                            "skip", "subscribe", "like", "watch", "next", "login", "sign in", "unmute", "mute",
                        )
                    )
                    # If speaking from Voice Commander dashboard or non-browser window, focus working browser FIRST
                    # so we ALWAYS click inside YouTube/Flipkart/Chrome with exact window bounds!
                    is_already_browser = any(b in target_win_title.lower() for b in ("youtube", "flipkart", "amazon", "chrome", "edge")) and "ai voice commander" not in target_win_title.lower()
                    if is_browser_target:
                        from ..computer.window_controller import window_controller
                        wb = window_controller.focus_working_browser()
                        if wb:
                            window_bounds = wb
                            target_win_title = wb.get("title", "") or target_win_title
                            if not is_already_browser:
                                time.sleep(0.28)
                                screen_obs = screen_capture_mgr.capture_screen_in_memory()
                                regions = None

                    if regions is None:
                        regions = visual_processor.extract_interactive_regions(screen_obs["image"])
                    resolved = visual_processor.find_target_region(
                        proposal.target.description,
                        regions,
                        (screen_obs["width"], screen_obs["height"]),
                        screen_obs["image"],
                        window_bounds=window_bounds,
                        window_title=target_win_title,
                        ordinal=prop_dict.get("parameters", {}).get("ordinal"),
                    )
                    if resolved:
                        if "target" not in prop_dict or not isinstance(prop_dict["target"], dict):
                            prop_dict["target"] = {}
                        prop_dict["target"]["coordinates"] = {
                            "x": resolved.get("center_x", resolved.get("left", 100)),
                            "y": resolved.get("center_y", resolved.get("top", 100)),
                        }
                        matched_text = resolved.get("matched_text")
                        match_score = float(resolved.get("match_score", 1.0) or 1.0)
                        if matched_text:
                            logger.info(
                                "Resolved '%s' via %s (score=%.2f) -> '%s' at (%s, %s)",
                                proposal.target.description,
                                resolved.get("source"),
                                match_score,
                                matched_text,
                                prop_dict["target"]["coordinates"]["x"],
                                prop_dict["target"]["coordinates"]["y"],
                            )
                        # Smart confirmation when fuzzy STT correction matched an uncertain title (score < 0.78)
                        if (
                            resolved.get("source") == "ocr_fuzzy"
                            and match_score < 0.78
                            and matched_text
                            and not approval_token
                        ):
                            confirm_target = dict(prop_dict["target"])
                            confirm_target["description"] = matched_text
                            token = risk_classifier.create_approval_token(
                                proposal.action,
                                confirm_target,
                                prop_dict.get("parameters", {}),
                            )
                            reason_msg = f"I heard '{user_utterance}'. Did you mean: click '{matched_text}'? Say 'yes' or click Confirm."
                            token["is_confirmation"] = True
                            token["risk_level"] = "confirm"
                            token["reason"] = reason_msg
                            session_store.set_pending_approval(token)
                            _emit_stage("AWAITING_APPROVAL", reason_msg)
                            event_bus.publish(VoiceEvent.APPROVAL_REQUIRED, {"token": token})
                            return {
                                "status": "APPROVAL_REQUIRED",
                                "risk_level": "confirm",
                                "risk_reason": reason_msg,
                                "approval_token": token,
                                "proposal": prop_dict,
                            }
                    else:
                        fail_msg = f"I couldn't find '{proposal.target.description}' on the screen. Please make sure the page is visible or tell me the visible text."
                        executed_actions.append({
                            "action": proposal.action,
                            "execution_success": False,
                            "message": fail_msg,
                            "verification": {"status": "FAILURE", "message": fail_msg, "active_window": target_win_title},
                        })
                        spoken_summary = fail_msg
                        continue

            # Pre-execution validation
            valid, reason = action_validator.validate_proposal(
                prop_dict,
                last_observation_timestamp=screen_obs["timestamp"],
            )
            if not valid:
                tts_mgr.speak("Action rejected for safety reasons.")
                emergency_controller.set_state(AgentState.IDLE)
                _emit_stage("IDLE", "Blocked by validator")
                result = {
                    "status": "VALIDATION_FAILED",
                    "reason": reason,
                    "proposal": prop_dict,
                }
                event_bus.publish(VoiceEvent.COMMAND_RESULT, result)
                return result

            # Risk check and approval gate
            risk_level, risk_reason, req_approval = risk_classifier.classify_action(
                proposal.action,
                prop_dict.get("target", {}),
                prop_dict.get("parameters", {}),
            )

            if req_approval:
                if not approval_token or not risk_classifier.validate_approval(
                    approval_token, proposal.action, prop_dict.get("target", {})
                ):
                    token = risk_classifier.create_approval_token(
                        proposal.action,
                        prop_dict.get("target", {}),
                        prop_dict.get("parameters", {}),
                    )
                    session_store.set_pending_approval(token)
                    prompt_msg = f"Approval required to {proposal.action} on {proposal.target.description}. Confirm?"
                    tts_mgr.speak(prompt_msg)
                    _emit_stage("AWAITING_APPROVAL", risk_reason)
                    event_bus.publish(VoiceEvent.APPROVAL_REQUIRED, {"token": token})
                    return {
                        "status": "APPROVAL_REQUIRED",
                        "risk_level": risk_level.value,
                        "risk_reason": risk_reason,
                        "approval_token": token,
                        "proposal": prop_dict,
                    }

            # 4. Act: Execute bounded action
            _emit_stage("EXECUTING", plan.user_intent)
            success, exec_msg, details = action_executor.execute_proposal(
                proposal=prop_dict,
                approval_token=approval_token,
                last_observation_timestamp=screen_obs["timestamp"],
            )

            # 5. Observe & Verify
            if not success:
                verification = {
                    "status": "FAILURE",
                    "message": exec_msg,
                    "active_window": "",
                    "recovery_recommended": "check_command",
                }
            else:
                if proposal.action != "respond":
                    _emit_stage("VERIFYING", f"Checking {proposal.action} outcome")
                verification = action_verifier.verify_outcome(
                    action=proposal.action,
                    expected_result=proposal.expected_result,
                    execution_details=details,
                )

            executed_actions.append({
                "action": proposal.action,
                "execution_success": success,
                "message": exec_msg,
                "verification": verification,
            })

            # Record turn in short-lived in-memory session
            session_store.add_turn(
                user_text=user_utterance,
                agent_action=prop_dict,
                outcome=verification.get("message", exec_msg),
            )

            # Remember concise spoken summary (speak ONCE at end of multi-step plan)
            if proposal.action == "respond":
                spoken_summary = exec_msg
            elif success and verification.get("status") == "SUCCESS" and proposal.action != "wait":
                spoken_summary = f"Done. {exec_msg}"
            elif success and verification.get("status") == "INCONCLUSIVE" and proposal.action != "wait":
                spoken_summary = f"Launched. {verification.get('message')}"
            elif not success:
                spoken_summary = f"Action failed. {exec_msg}"

        if spoken_summary and not emergency_controller.check_should_abort():
            tts_mgr.speak(spoken_summary)

        emergency_controller.set_state(AgentState.IDLE)
        _emit_stage("IDLE", "Ready")

        all_ok = all(
            a.get("execution_success") and a.get("verification", {}).get("status") in ("SUCCESS", "INCONCLUSIVE")
            for a in executed_actions
        )

        final_result = {
            "status": "COMPLETED" if all_ok else "FAILED",
            "user_intent": plan.user_intent,
            "actions": executed_actions,
            "session": session_store.get_session_info(),
        }
        event_bus.publish(VoiceEvent.COMMAND_RESULT, final_result)
        event_bus.publish(VoiceEvent.AGENT_STATE_CHANGED, {"state": "IDLE"})
        return final_result


orchestrator = TaskOrchestrator()

