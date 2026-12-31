"""
Deterministic action and proposal validator.
Ensures no arbitrary shell code, Python, cmd, or powershell is executed.
Validates parameters against bounds and verifies freshness of observation.
"""
import re
import time
from typing import Dict, Any, Tuple
from .risk_classifier import ALLOWLISTED_ACTIONS


# Use regex patterns with word boundaries so ordinary English words
# like "photoshop", "dashboard", "show", "shift", or "flash" are never blocked.
FORBIDDEN_PATTERNS = [
    ("cmd.exe", re.compile(r"\bcmd\.exe\b", re.IGNORECASE)),
    ("powershell", re.compile(r"\bpowershell(?:\.exe)?\b", re.IGNORECASE)),
    ("bash", re.compile(r"\bbash\b", re.IGNORECASE)),
    ("sh", re.compile(r"(?:^|[\s;/|&])sh(?:\s+-[ce]|\s|$)", re.IGNORECASE)),
    ("eval(", re.compile(r"\beval\s*\(", re.IGNORECASE)),
    ("exec(", re.compile(r"\bexec\s*\(", re.IGNORECASE)),
    ("subprocess", re.compile(r"\bsubprocess\b", re.IGNORECASE)),
    ("os.system", re.compile(r"\bos\.system\b", re.IGNORECASE)),
    ("rmdir", re.compile(r"\brmdir\b", re.IGNORECASE)),
    ("del /f", re.compile(r"\bdel\s+/[fsq]", re.IGNORECASE)),
    ("format c:", re.compile(r"\bformat\s+[a-z]:", re.IGNORECASE)),
    ("reg add", re.compile(r"\breg\s+(?:add|delete)\b", re.IGNORECASE)),
    ("Invoke-Expression", re.compile(r"\binvoke-expression\b", re.IGNORECASE)),
    ("iex ", re.compile(r"\biex\s+", re.IGNORECASE)),
    ("curl ", re.compile(r"\bcurl\s+", re.IGNORECASE)),
    ("wget ", re.compile(r"\bwget\s+", re.IGNORECASE)),
    ("certutil", re.compile(r"\bcertutil\b", re.IGNORECASE)),
]


class ActionValidator:
    def __init__(self, max_staleness_sec: float = 5.0):
        self.max_staleness_sec = max_staleness_sec

    def validate_proposal(
        self,
        proposal: Dict[str, Any],
        last_observation_timestamp: float = 0.0,
    ) -> Tuple[bool, str]:
        """
        Validates an action proposal against strict structural and safety constraints.
        """
        action = proposal.get("action")
        if not action or action not in ALLOWLISTED_ACTIONS:
            return False, f"Action '{action}' is not permitted. Allowed: {sorted(list(ALLOWLISTED_ACTIONS))}"

        target = proposal.get("target", {})
        if not isinstance(target, dict):
            return False, "Target must be a structured dictionary"

        params = proposal.get("parameters", {})
        if not isinstance(params, dict):
            return False, "Parameters must be a structured dictionary"

        # Check for forbidden shell execution patterns anywhere in proposal
        proposal_text = str(proposal)
        for label, pattern in FORBIDDEN_PATTERNS:
            if pattern.search(proposal_text):
                return False, f"Dangerous command injection detected matching '{label}'. Blocked."

        # Check freshness of observation when action relies on coordinates
        if action in ("click", "double_click", "right_click", "hover"):
            coords = target.get("coordinates")
            if coords:
                staleness = time.time() - last_observation_timestamp
                if last_observation_timestamp > 0 and staleness > self.max_staleness_sec:
                    return False, f"Screen observation is stale ({staleness:.1f}s > {self.max_staleness_sec}s). Re-observation required before clicking."

        # Validate parameters for specific actions
        if action == "type_text":
            text = params.get("text")
            if text is None or not isinstance(text, str):
                return False, "Action 'type_text' requires string parameter 'text'"

        if action == "press_key":
            key = params.get("key")
            if not key or not isinstance(key, str):
                return False, "Action 'press_key' requires string parameter 'key'"

        if action == "launch_app":
            app_name = params.get("app_name")
            if not app_name or not isinstance(app_name, str):
                return False, "Action 'launch_app' requires string parameter 'app_name'"
            # Allowlist check for launchable app identifiers
            clean_name = app_name.strip().lower()
            if any(c in clean_name for c in [";", "&", "|", ">", "<", "`", "$"]):
                return False, "Disallowed characters in application name."

        if action == "uia_click":
            if not isinstance(params.get("element_name"), str) or not params["element_name"].strip():
                return False, "Action 'uia_click' requires non-empty string 'element_name'"

        if action == "uia_type":
            if not isinstance(params.get("text"), str):
                return False, "Action 'uia_type' requires string parameter 'text'"

        if action in ("file_open", "file_find"):
            if not isinstance(params.get("query"), str) or not params["query"].strip():
                return False, f"Action '{action}' requires non-empty string 'query'"

        if action in ("file_create", "file_read", "file_delete"):
            if not isinstance(params.get("path"), str) or not params["path"].strip():
                return False, f"Action '{action}' requires non-empty string 'path'"

        if action == "set_brightness":
            try:
                lvl = float(params.get("level"))
                if not (0 <= lvl <= 100):
                    return False, "Brightness 'level' must be between 0 and 100."
            except Exception:
                return False, "Action 'set_brightness' requires numeric 'level' (0-100)."

        return True, "Valid proposal"


action_validator = ActionValidator()

