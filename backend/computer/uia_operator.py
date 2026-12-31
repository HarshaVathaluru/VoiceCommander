"""
Windows UI Automation (UIA) Operator using pywinauto.
Dynamically inspects and operates real named controls inside ANY Windows desktop
or Microsoft Store app (Notepad, Calculator, Word, WhatsApp, File Explorer, Settings, etc.)
— far more accurate than pixel-only clicking, with ZERO hardcoded app lists.
"""

from __future__ import annotations

import ctypes
import difflib
import logging
import time
from typing import Any, Dict, List, Optional, Tuple

logger = logging.getLogger(__name__)

INTERACTIVE_CONTROL_TYPES = {
    "Button", "Edit", "Document", "ComboBox", "CheckBox", "RadioButton",
    "Hyperlink", "ListItem", "MenuItem", "TabItem", "TreeItem", "SplitButton",
}

INPUT_CONTROL_TYPES = {"Edit", "Document", "ComboBox"}


def _get_target_hwnd(window_title: Optional[str] = None) -> Optional[int]:
    """Finds the target window handle by partial title, or falls back to foreground window."""
    user32 = ctypes.windll.user32
    if window_title and window_title.strip():
        q = window_title.strip().lower()
        try:
            import pygetwindow as gw
            for win in gw.getAllWindows():
                t = (win.title or "").strip()
                if t and q in t.lower() and "ai voice commander" not in t.lower():
                    hwnd = getattr(win, "_hWnd", None)
                    if hwnd and user32.IsWindow(hwnd):
                        return int(hwnd)
        except Exception as e:
            logger.debug("Window lookup error: %s", e)

    hwnd = user32.GetForegroundWindow()
    if hwnd and user32.IsWindow(hwnd):
        return int(hwnd)
    return None


def _connect_window(window_title: Optional[str] = None):
    """Connects pywinauto UIA backend to the target window handle."""
    from pywinauto import Application
    hwnd = _get_target_hwnd(window_title)
    if not hwnd:
        return None
    app = Application(backend="uia").connect(handle=hwnd, timeout=3.0)
    win = app.window(handle=hwnd)
    try:
        win.set_focus()
        time.sleep(0.1)
    except Exception:
        pass
    return win


def list_interactive_elements(window_title: Optional[str] = None, limit: int = 40) -> List[Dict[str, str]]:
    """
    Lists real named interactive UI controls inside the target/active window
    so Gemini can operate any local Windows app dynamically.
    """
    results: List[Dict[str, str]] = []
    seen = set()
    try:
        win = _connect_window(window_title)
        if win is None:
            return []
        for ctrl in win.descendants():
            if len(results) >= limit:
                break
            try:
                ctype = ctrl.element_info.control_type or ""
                if ctype not in INTERACTIVE_CONTROL_TYPES:
                    continue
                name = (ctrl.element_info.name or "").strip()
                if not name and ctype not in ("Edit", "Document"):
                    continue
                if len(name) > 80:
                    name = name[:80]
                key = (ctype, name.lower())
                if key in seen:
                    continue
                seen.add(key)
                results.append({"type": ctype, "name": name or f"({ctype})"})
            except Exception:
                continue
    except Exception as e:
        logger.debug("UIA list_interactive_elements skipped: %s", e)
    return results


def _find_best_control(win, query: str, prefer_types: Optional[set] = None) -> Tuple[Any, float, str]:
    """Finds the best-matching UIA control by exact, substring, or fuzzy name."""
    q = (query or "").strip().lower()
    best_ctrl = None
    best_score = 0.0
    best_name = ""

    for ctrl in win.descendants():
        try:
            ctype = ctrl.element_info.control_type or ""
            if ctype not in INTERACTIVE_CONTROL_TYPES:
                continue
            name = (ctrl.element_info.name or "").strip()
            low = name.lower()

            # Allow anonymous editor when user asks for "text area"/"editor"/"input"/"document"
            if not low:
                if prefer_types and ctype in prefer_types and q in ("", "input", "editor", "document", "text area", "text box", "box", "field"):
                    return ctrl, 0.90, ctype
                continue

            if low == q:
                score = 1.0
            elif q and q in low:
                score = 0.90 + (len(q) / max(len(low), 1)) * 0.06
            elif q and low in q:
                score = 0.85
            else:
                score = difflib.SequenceMatcher(None, q, low).ratio() if q else 0.0

            if prefer_types and ctype in prefer_types:
                score += 0.06

            if score > best_score:
                best_score = score
                best_ctrl = ctrl
                best_name = name
        except Exception:
            continue

    return best_ctrl, best_score, best_name


class UIAOperator:
    def click_element(self, element_name: str, window_title: Optional[str] = None) -> Tuple[bool, str, Dict[str, Any]]:
        """Invokes or clicks a real named UI control inside the target/active Windows app."""
        try:
            win = _connect_window(window_title)
            if win is None:
                return False, "No active window found for UI Automation.", {}
            ctrl, score, matched = _find_best_control(win, element_name)
            if not ctrl or score < 0.58:
                return False, f"Control '{element_name}' not found via UI Automation.", {}

            # Prefer InvokePattern (works cleanly even without moving the mouse cursor)
            try:
                ctrl.invoke()
            except Exception:
                ctrl.click_input()

            return True, f"Clicked '{matched}' via UI Automation", {"element": matched, "score": round(score, 2)}
        except Exception as e:
            logger.warning("UIA click_element error for '%s': %s", element_name, e)
            return False, f"UI Automation click failed: {e}", {}

    def type_into_element(
        self,
        element_name: str,
        text: str,
        window_title: Optional[str] = None,
        press_enter: bool = False,
    ) -> Tuple[bool, str, Dict[str, Any]]:
        """Focuses a real named input/editor/search box and types text into it."""
        try:
            import pyautogui
            import pyperclip

            win = _connect_window(window_title)
            if win is None:
                return False, "No active window found for UI Automation.", {}
            ctrl, score, matched = _find_best_control(win, element_name, prefer_types=INPUT_CONTROL_TYPES)
            if not ctrl or score < 0.52:
                return False, f"Input field '{element_name}' not found via UI Automation.", {}

            try:
                ctrl.set_focus()
            except Exception:
                pass
            try:
                ctrl.click_input()
            except Exception:
                pass
            time.sleep(0.08)

            # Clipboard paste supports Unicode/newlines/emojis reliably across Electron, WinUI & Win32 apps
            orig = ""
            try:
                orig = pyperclip.paste()
            except Exception:
                pass
            try:
                pyperclip.copy(text)
                pyautogui.hotkey("ctrl", "v")
                time.sleep(0.06)
                if press_enter:
                    pyautogui.press("enter")
            finally:
                try:
                    time.sleep(0.08)
                    pyperclip.copy(orig)
                except Exception:
                    pass

            return True, f"Typed into '{matched}'", {"element": matched, "length": len(text), "press_enter": press_enter}
        except Exception as e:
            logger.warning("UIA type_into_element error for '%s': %s", element_name, e)
            return False, f"UI Automation typing failed: {e}", {}


uia_operator = UIAOperator()
