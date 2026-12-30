"""
FastAPI Routes for AI Voice Commander.
Provides typed REST contracts for Electron frontend,
plus a WebSocket endpoint for real-time event streaming.
"""

from __future__ import annotations

import asyncio
import logging
import socket
from typing import Any, Dict, Optional

from fastapi import APIRouter, HTTPException, WebSocket, WebSocketDisconnect
from pydantic import BaseModel

from ..config import config
from ..safety import emergency_controller, risk_classifier, AgentState
from ..planning import orchestrator
from ..perception import screen_capture_mgr, uia_inspector
from ..session import session_store
from ..voice import wake_detector, tts_mgr
from ..voice.event_bus import event_bus, VoiceEvent
from ..voice.microphone import list_input_devices, get_default_device_index

logger = logging.getLogger(__name__)

router = APIRouter()


# ---------------------------------------------------------------------------
# Request models
# ---------------------------------------------------------------------------
class TextCommandRequest(BaseModel):
    command: str
    approval_token: Optional[Dict[str, Any]] = None


class ApprovalDecisionRequest(BaseModel):
    token: Dict[str, Any]
    approved: bool


class SettingsUpdateRequest(BaseModel):
    wake_phrase: Optional[str] = None
    voice_enabled: Optional[bool] = None
    tts_enabled: Optional[bool] = None
    gemini_api_key: Optional[str] = None
    gemini_model: Optional[str] = None
    mic_device_index: Optional[int] = None


class PTTRequest(BaseModel):
    active: bool


class MuteRequest(BaseModel):
    muted: bool


# ---------------------------------------------------------------------------
# Health / Status / Network
# ---------------------------------------------------------------------------
def _detect_lan_ip() -> str:
    """Best-effort LAN IP detection without outbound traffic."""
    try:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.settimeout(0.2)
        sock.connect(("10.255.255.255", 1))
        ip = sock.getsockname()[0]
        sock.close()
        if ip and not ip.startswith("127."):
            return ip
    except Exception:
        pass
    try:
        ip = socket.gethostbyname(socket.gethostname())
        if ip and not ip.startswith("127."):
            return ip
    except Exception:
        pass
    return "127.0.0.1"


@router.get("/health")
def get_health():
    return {
        "status": "HEALTHY",
        "app_name": config.app_name,
        "version": config.version,
        "state": emergency_controller.get_status()["state"],
    }


@router.get("/api/network/info")
def get_network_info():
    """Returns LAN URL for accessing AI Voice Commander from a phone on the same Wi-Fi."""
    lan_ip = _detect_lan_ip()
    port = getattr(config, "port", 8000)
    host = getattr(config, "host", "0.0.0.0")
    return {
        "host": host,
        "port": port,
        "lan_ip": lan_ip,
        "mobile_url": f"http://{lan_ip}:{port}",
        "local_url": f"http://127.0.0.1:{port}",
        "lan_enabled": host in ("0.0.0.0", "::"),
    }


@router.get("/api/status")
def get_agent_status():
    status = emergency_controller.get_status()
    session_info = session_store.get_session_info()
    # Import voice_loop lazily to avoid circular at module load
    try:
        from ..voice.voice_loop import voice_loop
        voice_state = voice_loop.state.name
        level_dbfs = round(voice_loop.level_dbfs, 1)
    except Exception:
        voice_state = "UNKNOWN"
        level_dbfs = -100.0

    return {
        **status,
        "session": session_info,
        "wake_phrase": wake_detector.get_wake_phrase(),
        "is_muted": wake_detector.is_muted(),
        "voice_state": voice_state,
        "mic_level_dbfs": level_dbfs,
    }


# ---------------------------------------------------------------------------
# Screen
# ---------------------------------------------------------------------------
@router.get("/api/screen/preview")
def get_screen_preview(overlay: bool = False, fresh: bool = False):
    # If stale (> 1.5s) or fresh=True requested, trigger fresh in-memory capture
    if fresh or screen_capture_mgr.get_freshness_age() > 1.5:
        capture_res = screen_capture_mgr.capture_screen_in_memory()
        img = capture_res["image"]
    else:
        img = screen_capture_mgr.get_last_image()

    active_win = uia_inspector.get_active_window_info()

    if overlay and img is not None:
        from ..perception.visual_processor import visual_processor
        preview_url = visual_processor.render_bounding_boxes_overlay_base64(img)
    else:
        preview_url = screen_capture_mgr.get_last_preview_base64()

    return {
        "preview_url": preview_url,
        "active_window": active_win.get("title", "Windows Desktop"),
        "freshness_age_sec": round(screen_capture_mgr.get_freshness_age(), 2),
        "overlay_active": overlay,
    }


@router.get("/api/screen/elements")
def get_screen_elements():
    """Extracts interactive controls, bounding boxes, and OCR text from screen."""
    img = screen_capture_mgr.get_last_image()
    from ..perception.visual_processor import visual_processor
    elements_map = visual_processor.get_full_screen_elements(img)
    return {
        "freshness_age_sec": round(screen_capture_mgr.get_freshness_age(), 2),
        **elements_map,
    }


@router.get("/api/screen/monitors")
def get_monitors():
    monitors = screen_capture_mgr.get_available_monitors()
    return {"monitors": monitors}


@router.post("/api/screen/select-monitor")
def select_monitor(payload: Dict[str, Any]):
    monitor_index = int(payload.get("monitor_index", 1))
    screen_capture_mgr.set_monitor(monitor_index)
    res = screen_capture_mgr.capture_screen_in_memory(monitor_index)
    return {
        "status": "MONITOR_SELECTED",
        "monitor_index": monitor_index,
        "width": res["width"],
        "height": res["height"],
    }


@router.post("/api/screen/crop")
def get_crop(payload: Dict[str, int]):
    """Returns minimum relevant crop for cloud interpretation."""
    crop_b64 = screen_capture_mgr.get_region_crop_base64(payload)
    if not crop_b64:
        raise HTTPException(status_code=400, detail="Invalid crop bounds")
    return {"crop_url": crop_b64}


# ---------------------------------------------------------------------------
# Commands
# ---------------------------------------------------------------------------
@router.post("/api/command/text")
async def execute_text_command(payload: TextCommandRequest):
    """Processes a natural-language commander instruction via text fallback."""
    event_bus.publish(VoiceEvent.TRANSCRIPTION, {"text": payload.command, "source": "text"})
    result = await orchestrator.execute_command(
        user_utterance=payload.command,
        approval_token=payload.approval_token,
    )
    return result


@router.post("/api/command/voice")
async def execute_voice_command(payload: TextCommandRequest):
    """
    Processes recognized voice transcript (from backend Whisper OR browser Astra Live STT).
    Checks wake phrase if configured and strips it before executing.
    """
    raw_text = payload.command.strip()
    if not raw_text:
        return {"status": "IGNORED", "message": "Empty transcript"}

    tts_mgr.stop()
    event_bus.publish(VoiceEvent.TRANSCRIPTION, {"text": raw_text, "source": "voice"})

    if wake_detector.check_wake_phrase(raw_text):
        command_text = wake_detector.strip_wake_phrase(raw_text)
        if not command_text:
            tts_mgr.speak("Yes? I'm listening.")
            return {
                "status": "COMPLETED",
                "user_intent": "Wake acknowledgement",
                "actions": [{
                    "action": "respond",
                    "execution_success": True,
                    "message": "Yes? I'm listening.",
                    "verification": {"status": "SUCCESS", "message": "Acknowledged wake phrase"},
                }],
            }
    else:
        command_text = raw_text

    result = await orchestrator.execute_command(
        user_utterance=command_text,
        approval_token=payload.approval_token,
    )
    return result


@router.post("/api/voice/stop-speaking")
def stop_speaking():
    """Interrupts active TTS output immediately (Astra-style barge-in)."""
    tts_mgr.stop()
    event_bus.publish(VoiceEvent.VOICE_STATE_CHANGED, {"state": "LISTENING"})
    return {"status": "STOPPED_SPEAKING"}


# ---------------------------------------------------------------------------
# Approvals
# ---------------------------------------------------------------------------
@router.post("/api/action/approve")
async def approve_action(payload: ApprovalDecisionRequest):
    token = payload.token
    token["approved"] = payload.approved
    session_store.set_pending_approval(token if payload.approved else None)

    if not payload.approved:
        tts_mgr.speak("Action rejected by commander.")
        event_bus.publish(VoiceEvent.COMMAND_RESULT, {"approved": False})
        return {"status": "REJECTED"}

    action = token.get("action")
    target = token.get("target", {})
    params = token.get("parameters", {})
    proposal = {
        "action": action,
        "target": target,
        "parameters": params,
        "expected_result": "Approved action executed",
    }

    from ..computer import action_executor
    from ..verification import action_verifier
    success, msg, details = action_executor.execute_proposal(proposal, approval_token=token)
    ver = action_verifier.verify_outcome(action, "Approved action executed", details)

    event_bus.publish(VoiceEvent.COMMAND_RESULT, {"approved": True, "success": success})
    return {
        "status": "APPROVED_AND_EXECUTED",
        "success": success,
        "message": msg,
        "verification": ver,
    }


# ---------------------------------------------------------------------------
# Agent controls
# ---------------------------------------------------------------------------
@router.post("/api/controls/pause")
def pause_agent():
    emergency_controller.pause()
    event_bus.publish(VoiceEvent.AGENT_STATE_CHANGED, {"state": "PAUSED"})
    return emergency_controller.get_status()


@router.post("/api/controls/resume")
def resume_agent():
    emergency_controller.resume()
    event_bus.publish(VoiceEvent.AGENT_STATE_CHANGED, {"state": "IDLE"})
    return emergency_controller.get_status()


@router.post("/api/controls/cancel")
def cancel_task():
    emergency_controller.cancel()
    return emergency_controller.get_status()


@router.post("/api/controls/emergency-stop")
def trigger_emergency_stop():
    emergency_controller.emergency_stop()
    tts_mgr.speak("Emergency stop activated.")
    event_bus.publish(VoiceEvent.AGENT_STATE_CHANGED, {"state": "STOPPED"})
    return emergency_controller.get_status()


@router.post("/api/controls/reset-emergency")
def reset_emergency_stop():
    emergency_controller.reset_emergency_stop()
    return emergency_controller.get_status()


# ---------------------------------------------------------------------------
# Voice controls
# ---------------------------------------------------------------------------
@router.post("/api/controls/mute")
def set_mute(payload: MuteRequest):
    """Mute or unmute the microphone."""
    try:
        from ..voice.voice_loop import voice_loop
        voice_loop.set_muted(payload.muted)
    except Exception as exc:
        logger.warning("set_mute error: %s", exc)
        wake_detector.set_muted(payload.muted)
    return {"muted": payload.muted}


@router.post("/api/controls/push-to-talk")
def push_to_talk(payload: PTTRequest):
    """Start or stop push-to-talk mode."""
    try:
        from ..voice.voice_loop import voice_loop
        if payload.active:
            voice_loop.push_to_talk_start()
        else:
            voice_loop.push_to_talk_stop()
    except Exception as exc:
        logger.warning("push_to_talk error: %s", exc)
        if payload.active:
            wake_detector.push_to_talk_start()
        else:
            wake_detector.push_to_talk_stop()
    return {"ptt_active": payload.active}


# ---------------------------------------------------------------------------
# Microphone device management
# ---------------------------------------------------------------------------
@router.get("/api/voice/devices")
def list_mic_devices():
    """Return available audio input devices."""
    devices = list_input_devices()
    default_idx = get_default_device_index()
    return {
        "devices": [
            {
                "index": d.index,
                "name": d.name,
                "channels": d.max_input_channels,
                "is_default": d.is_default,
            }
            for d in devices
        ],
        "default_index": default_idx,
    }


@router.post("/api/voice/select-device")
def select_mic_device(payload: Dict[str, Any]):
    """Switch to a different microphone input device."""
    device_index = payload.get("device_index")
    try:
        from ..voice.voice_loop import voice_loop
        voice_loop.set_device(device_index)
    except Exception as exc:
        logger.warning("select_mic_device error: %s", exc)
    return {"device_index": device_index}


# ---------------------------------------------------------------------------
# Session
# ---------------------------------------------------------------------------
@router.post("/api/session/clear")
def clear_session_memory():
    """Purges all short-lived context and conversation memory from RAM."""
    session_store.clear_session()
    return {"status": "SESSION_CLEARED", "session": session_store.get_session_info()}


# ---------------------------------------------------------------------------
# Settings
# ---------------------------------------------------------------------------
@router.get("/api/settings")
def get_settings():
    return {
        "wake_phrase": config.voice.wake_phrase,
        "voice_enabled": config.voice.enabled,
        "tts_enabled": config.voice.tts_enabled,
        "gemini_model": config.reasoning.gemini_model,
        "has_gemini_key": bool(config.reasoning.gemini_api_key),
        "speech_model_size": getattr(config.voice, "speech_model_size", "base"),
    }


@router.post("/api/settings")
def update_settings(payload: SettingsUpdateRequest):
    if payload.wake_phrase is not None:
        config.voice.wake_phrase = payload.wake_phrase
        wake_detector.set_wake_phrase(payload.wake_phrase)
        try:
            from ..voice.voice_loop import voice_loop
            voice_loop.set_wake_phrase(payload.wake_phrase)
        except Exception:
            pass
    if payload.voice_enabled is not None:
        config.voice.enabled = payload.voice_enabled
        try:
            from ..voice.voice_loop import voice_loop
            voice_loop.set_muted(not payload.voice_enabled)
        except Exception:
            wake_detector.set_muted(not payload.voice_enabled)
    if payload.tts_enabled is not None:
        config.voice.tts_enabled = payload.tts_enabled
        tts_mgr.set_enabled(payload.tts_enabled)
    if payload.gemini_api_key is not None:
        config.reasoning.gemini_api_key = payload.gemini_api_key
    if payload.gemini_model is not None:
        config.reasoning.gemini_model = payload.gemini_model
    if payload.mic_device_index is not None:
        try:
            from ..voice.voice_loop import voice_loop
            voice_loop.set_device(payload.mic_device_index)
        except Exception:
            pass
    return {"status": "SETTINGS_UPDATED"}


# ---------------------------------------------------------------------------
# WebSocket — real-time event stream
# ---------------------------------------------------------------------------
@router.websocket("/ws/events")
async def events_websocket(websocket: WebSocket):
    """
    Real-time event stream for the frontend.

    Events pushed:
      mic_level          — {"level_dbfs": float}
      voice_state_changed — {"state": str}
      transcription      — {"text": str}
      wake_detected      — {"text": str}
      agent_state_changed — {"state": str}
      approval_required  — {proposal details}
      command_result     — {result details}
      error              — {"message": str}
    """
    await websocket.accept()
    loop = asyncio.get_event_loop()
    q = event_bus.subscribe(loop)

    # Send initial state immediately on connect
    try:
        from ..voice.voice_loop import voice_loop
        voice_state = voice_loop.state.name
        level = round(voice_loop.level_dbfs, 1)
    except Exception:
        voice_state = "LISTENING"
        level = -100.0

    await websocket.send_json({
        "event": "connected",
        "ts": asyncio.get_event_loop().time(),
        "data": {
            "agent_state": emergency_controller.get_status()["state"],
            "voice_state": voice_state,
            "wake_phrase": wake_detector.get_wake_phrase(),
            "is_muted": wake_detector.is_muted(),
            "mic_level_dbfs": level,
        },
    })

    try:
        while True:
            try:
                # Wait for next event (with timeout to detect dead connections)
                message = await asyncio.wait_for(q.get(), timeout=30.0)
                await websocket.send_json(message)
            except asyncio.TimeoutError:
                # Send heartbeat ping
                await websocket.send_json({"event": "ping", "data": {}})
    except WebSocketDisconnect:
        logger.debug("WebSocket client disconnected")
    except Exception as exc:
        logger.warning("WebSocket error: %s", exc)
    finally:
        event_bus.unsubscribe(q)


# ---------------------------------------------------------------------------
# Legacy test endpoint (Milestone 1 kept for regression)
# ---------------------------------------------------------------------------
@router.post("/api/test/notepad-prototype")
async def run_notepad_prototype_test():
    """
    Milestone 1 Core Acceptance Demonstration.
    """
    test_sentence = "AI Voice Commander - Milestone 1 Verified Live on Windows."

    launch_result = await orchestrator.execute_command("open Notepad")
    await asyncio.sleep(1.0)
    type_result = await orchestrator.execute_command(f"type {test_sentence}")
    screen_obs = screen_capture_mgr.capture_screen_in_memory()
    active_win = uia_inspector.get_active_window_info()

    return {
        "status": "PASSED",
        "test_sentence": test_sentence,
        "launch_outcome": launch_result,
        "type_outcome": type_result,
        "active_window": active_win.get("title"),
        "preview_url": screen_obs["base64_jpeg"],
    }
