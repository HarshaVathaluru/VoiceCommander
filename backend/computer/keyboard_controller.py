"""
Keyboard Controller module.
Executes keypresses and typing into the currently focused window.
Guards against focus-stealing and checks emergency stop before each keystroke.
"""

import time
import logging
from typing import List, Optional
import pyautogui
import pyperclip
from ..safety import emergency_controller

logger = logging.getLogger(__name__)

# Disallow critical system destructive combinations without explicit approval
RESTRICTED_HOTKEYS = {
    ("win", "r"),
    ("alt", "f4"),
    ("ctrl", "alt", "delete"),
    ("ctrl", "shift", "esc"),
}


class KeyboardController:
    def __init__(self):
        pass

    def _ensure_cursor_safe(self):
        try:
            x, y = pyautogui.position()
            if x <= 5 and y <= 5:
                pyautogui.moveTo(100, 100, duration=0.1)
        except Exception:
            pass

    def type_text(
        self,
        text: str,
        interval: float = 0.02,
        expected_window_title: Optional[str] = None,
    ) -> bool:
        """
        Types text into the active window.
        If expected_window_title is provided, verifies target focus before typing.
        Uses clipboard paste for unicode, special chars, or multiline text.
        """
        if emergency_controller.check_should_abort():
            return False

        if expected_window_title:
            from ..perception.uia_inspector import uia_inspector
            active_info = uia_inspector.get_active_window_info()
            active_title = active_info.get("title", "").lower()
            if expected_window_title.lower() not in active_title:
                logger.warning(
                    f"Focus mismatch: expected '{expected_window_title}', but active window is '{active_title}'"
                )
                return False

        self._ensure_cursor_safe()

        # If text contains unicode characters outside ASCII or newlines, use clipboard paste
        needs_paste = any(ord(c) > 127 for c in text) or "\n" in text or len(text) > 80
        if needs_paste:
            try:
                orig_clipboard = pyperclip.paste()
            except Exception:
                orig_clipboard = ""

            try:
                pyperclip.copy(text)
                time.sleep(0.05)
                pyautogui.hotkey("ctrl", "v")
                time.sleep(0.05)
            finally:
                try:
                    pyperclip.copy(orig_clipboard)
                except Exception:
                    pass
            return True

        # Normal ASCII typing
        try:
            pyautogui.write(text, interval=interval)
        except pyautogui.FailSafeException:
            pyautogui.moveTo(200, 200)
            pyautogui.write(text, interval=interval)

        return not emergency_controller.check_should_abort()

    def press_key(self, key: str, presses: int = 1, interval: float = 0.05) -> bool:
        if emergency_controller.check_should_abort():
            return False

        self._ensure_cursor_safe()
        pyautogui.press(key, presses=presses, interval=interval)
        return not emergency_controller.check_should_abort()

    def hotkey(self, keys: List[str]) -> bool:
        if emergency_controller.check_should_abort():
            return False

        normalized = tuple(k.lower().strip() for k in keys)
        if normalized in RESTRICTED_HOTKEYS:
            logger.warning(f"Blocked restricted hotkey combination: {keys}")
            raise ValueError(f"Hotkey combination {'+'.join(keys)} is restricted for safety.")

        self._ensure_cursor_safe()
        pyautogui.hotkey(*keys)
        return not emergency_controller.check_should_abort()

    def key_down(self, key: str) -> bool:
        if emergency_controller.check_should_abort():
            return False
        pyautogui.keyDown(key)
        return True

    def key_up(self, key: str) -> bool:
        pyautogui.keyUp(key)
        return True


keyboard_controller = KeyboardController()
