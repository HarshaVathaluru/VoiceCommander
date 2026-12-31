"""
Deterministic Risk Classification Engine.
Independent of the AI model. Evaluates the intended action, target, and parameters
to assign LOW, MEDIUM, or HIGH risk.
High-risk operations strictly require single-use, cryptographically bound operator approval.
"""

from __future__ import annotations

import hashlib
import json
import logging
import re
import time
from enum import Enum
from typing import Any, Dict, Optional, Set, Tuple

logger = logging.getLogger(__name__)


class RiskLevel(str, Enum):
    LOW = "LOW"
    MEDIUM = "MEDIUM"
    HIGH = "HIGH"


ALLOWLISTED_ACTIONS = {
    "click",
    "double_click",
    "right_click",
    "hover",
    "drag_and_drop",
    "type_text",
    "press_key",
    "hotkey",
    "scroll",
    "launch_app",
    "activate_window",
    "minimize_window",
    "maximize_window",
    "close_window",
    "uia_click",
    "uia_type",
    "file_open",
    "file_find",
    "file_create",
    "file_read",
    "file_delete",
    "system_info",
    "clipboard_read",
    "lock_screen",
    "set_brightness",
    "wait",
    "ask_user",
    "respond",
}

# High-risk verbs and keywords in targets or parameters (matched on word boundaries)
HIGH_RISK_KEYWORDS = {
    "delete", "remove", "erase", "trash", "destroy", "format",
    "send", "publish", "broadcast", "email",
    "pay", "purchase", "checkout", "transfer", "credit card", "bank",
    "share", "export", "permission", "admin", "password",
    "shutdown", "restart", "reboot", "kill", "terminate",
}

SAFE_LAUNCH_APPS = {
    "notepad", "notepad.exe",
    "calculator", "calc.exe",
    "mspaint", "mspaint.exe",
    "explorer", "explorer.exe",
}


def _compute_target_hash(action: str, target: Dict[str, Any], parameters: Dict[str, Any]) -> str:
    payload = f"{action}:{target.get('description', '')}:{target.get('application', '')}:{json.dumps(parameters, sort_keys=True)}"
    return hashlib.sha256(payload.encode("utf-8")).hexdigest()[:16]


class RiskClassifier:
    def __init__(self, approval_validity_sec: float = 30.0):
        self.approval_validity_sec = approval_validity_sec
        self._consumed_token_ids: Set[str] = set()

    def classify_action(
        self, action: str, target: Dict[str, Any], parameters: Dict[str, Any]
    ) -> Tuple[RiskLevel, str, bool]:
        """
        Returns (RiskLevel, reason, requires_approval).
        """
        if action not in ALLOWLISTED_ACTIONS:
            return (
                RiskLevel.HIGH,
                f"Action '{action}' is not in the safe allowlist of computer operations.",
                True,
            )

        # Inspect target description and parameters for dangerous keywords
        target_desc = str(target.get("description", "")).lower()
        param_str = str(parameters).lower()
        combined_text = f"{target_desc} {param_str}"

        for keyword in HIGH_RISK_KEYWORDS:
            if action == "respond":
                break
            if re.search(r"\b" + re.escape(keyword) + r"\b", combined_text):
                return (
                    RiskLevel.HIGH,
                    f"Action involves sensitive operation/target containing '{keyword}'. Requires explicit operator approval.",
                    True,
                )

        # Action-specific classification
        if action == "launch_app":
            app_name = str(parameters.get("app_name", "")).lower().strip()
            if app_name in SAFE_LAUNCH_APPS:
                return (RiskLevel.LOW, f"Launching standard desktop utility: {app_name}", False)
            return (
                RiskLevel.MEDIUM,
                f"Launching non-default application: {app_name}",
                False,
            )

        if action in ("file_delete", "lock_screen"):
            return (
                RiskLevel.HIGH,
                f"Action '{action}' requires explicit operator confirmation.",
                True,
            )

        if action in (
            "click", "double_click", "right_click", "hover",
            "activate_window", "minimize_window", "maximize_window",
            "scroll", "wait", "ask_user", "respond",
            "uia_click", "file_open", "file_find", "file_read",
            "system_info", "clipboard_read", "set_brightness",
        ):
            return (RiskLevel.LOW, "Routine non-destructive interaction", False)

        if action in ("type_text", "uia_type", "file_create", "press_key", "hotkey", "drag_and_drop", "close_window"):
            return (RiskLevel.MEDIUM, "Standard input or local creation event", False)

        return (RiskLevel.MEDIUM, "Default interaction level", False)

    def create_approval_token(
        self, action: str, target: Dict[str, Any], parameters: Dict[str, Any]
    ) -> Dict[str, Any]:
        """Binds approval cryptographically to exact action, target, parameters, and validity window."""
        issued_at = time.time()
        token_hash = _compute_target_hash(action, target, parameters)
        token_id = f"appr_{int(issued_at * 1000)}_{token_hash}"

        return {
            "token_id": token_id,
            "token_hash": token_hash,
            "action": action,
            "target": target,
            "parameters": parameters,
            "issued_at": issued_at,
            "expires_at": issued_at + self.approval_validity_sec,
            "approved": False,
        }

    def validate_approval(
        self, approval_token: Dict[str, Any], current_action: str, current_target: Dict[str, Any], current_parameters: Optional[Dict[str, Any]] = None
    ) -> bool:
        """
        Verifies that approval:
        1. Was explicitly approved
        2. Has not expired
        3. Matches exact action and target description
        4. Has not already been consumed (replay prevention)
        """
        if not approval_token or not approval_token.get("approved"):
            return False

        token_id = approval_token.get("token_id", "")
        if token_id in self._consumed_token_ids:
            logger.warning(f"Replay attack prevented: token {token_id} has already been consumed.")
            return False

        if time.time() > approval_token.get("expires_at", 0):
            logger.info("Approval token has expired.")
            return False

        if approval_token.get("action") != current_action:
            logger.warning("Approval token action does not match current action.")
            return False

        # Any change to target invalidates approval
        token_target = approval_token.get("target", {})
        if token_target.get("description") != current_target.get("description"):
            logger.warning("Approval target changed: token invalidated.")
            return False

        # Verify hash match if current_parameters provided
        if current_parameters is not None:
            expected_hash = _compute_target_hash(current_action, current_target, current_parameters)
            if approval_token.get("token_hash") != expected_hash:
                logger.warning("Approval token parameter mismatch: token invalidated.")
                return False

        return True

    def consume_token(self, token_id: str) -> None:
        """Marks approval token as consumed so it cannot be reused."""
        self._consumed_token_ids.add(token_id)


risk_classifier = RiskClassifier()
