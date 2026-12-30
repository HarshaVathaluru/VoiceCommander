"""
Mouse Controller module.
Executes mouse actions within verified screen boundaries with smooth human-like trajectories.
Checks emergency stop and cancellation before and during execution.
Supports Windows native WHEEL_DELTA scrolling with active window cursor centering.
"""

import math
import time
import logging
import ctypes
from typing import Optional, Tuple
import pyautogui
from ..safety import emergency_controller

logger = logging.getLogger(__name__)

# Safety settings: disable corner abort to avoid false positives in background sessions
pyautogui.FAILSAFE = False
pyautogui.PAUSE = 0.05

# Windows User32 Mouse Event Flags
MOUSEEVENTF_WHEEL = 0x0800
MOUSEEVENTF_HWHEEL = 0x1000
WHEEL_DELTA = 120


def _ease_out_quad(t: float) -> float:
    """Quadratic easing out curve for smooth human-like cursor deceleration."""
    return t * (2.0 - t)


class POINT(ctypes.Structure):
    _fields_ = [("x", ctypes.c_long), ("y", ctypes.c_long)]


class MouseController:
    def __init__(self):
        self._update_screen_size()

    def _update_screen_size(self):
        try:
            user32 = ctypes.windll.user32
            self.screen_width = user32.GetSystemMetrics(0)
            self.screen_height = user32.GetSystemMetrics(1)
        except Exception:
            self.screen_width, self.screen_height = 1920, 1080

    def get_position(self) -> Tuple[int, int]:
        try:
            pt = POINT()
            ctypes.windll.user32.GetCursorPos(ctypes.byref(pt))
            return int(pt.x), int(pt.y)
        except Exception:
            try:
                p = pyautogui.position()
                return int(p.x), int(p.y)
            except Exception:
                return 0, 0

    def move_to(self, x: int, y: int, duration: float = 0.25, smooth: bool = True) -> bool:
        """
        Moves cursor to (x, y) with bounds checking and smooth easing.
        Checks emergency stop before, during, and after motion.
        """
        if emergency_controller.check_should_abort():
            return False

        self._update_screen_size()
        x = int(round(float(x)))
        y = int(round(float(y)))
        if not (0 <= x <= self.screen_width and 0 <= y <= self.screen_height):
            raise ValueError(f"Coordinates ({x}, {y}) out of screen bounds ({self.screen_width}x{self.screen_height})")

        if not smooth or duration <= 0.05:
            pyautogui.moveTo(x, y)
            return not emergency_controller.check_should_abort()

        start_x, start_y = self.get_position()
        steps = max(5, int(duration * 60))
        sleep_interval = duration / steps

        for step in range(1, steps + 1):
            if emergency_controller.check_should_abort():
                return False

            t = float(step) / float(steps)
            eased_t = _ease_out_quad(t)
            cur_x = int(start_x + (x - start_x) * eased_t)
            cur_y = int(start_y + (y - start_y) * eased_t)
            pyautogui.moveTo(cur_x, cur_y)
            time.sleep(sleep_interval)

        return True

    def click(self, x: int, y: int, button: str = "left", clicks: int = 1, smooth: bool = True) -> bool:
        """Clicks at (x, y) after smooth movement and abort verification."""
        x = int(round(float(x)))
        y = int(round(float(y)))
        if not self.move_to(x, y, duration=0.2 if smooth else 0.0, smooth=smooth):
            return False

        if emergency_controller.check_should_abort():
            return False

        pyautogui.click(x=x, y=y, button=button, clicks=clicks)
        return True

    def double_click(self, x: int, y: int) -> bool:
        return self.click(x, y, button="left", clicks=2)

    def right_click(self, x: int, y: int) -> bool:
        return self.click(x, y, button="right", clicks=1)

    def hover(self, x: int, y: int, duration: float = 0.3) -> bool:
        """Moves cursor to target and lingers briefly for tooltip/menu hover."""
        if not self.move_to(x, y, duration=duration, smooth=True):
            return False
        time.sleep(0.2)
        return not emergency_controller.check_should_abort()

    def scroll(self, clicks: int, x: Optional[int] = None, y: Optional[int] = None) -> bool:
        """
        Scrolls vertically using native Windows mouse_event with WHEEL_DELTA.
        Negative clicks scroll down, positive scroll up.
        If no target coordinates given and cursor is at edge/corner, centers cursor in active window.
        """
        if emergency_controller.check_should_abort():
            return False

        # If coordinates provided, move there
        if x is not None and y is not None:
            ctypes.windll.user32.SetCursorPos(int(x), int(y))
        else:
            # Check where cursor is currently parked
            cur_x, cur_y = self.get_position()
            if cur_x <= 20 or cur_y <= 20 or cur_x >= self.screen_width - 10:
                # Parked near corner or screen edge - center over active window or desktop
                try:
                    from ..perception.uia_inspector import uia_inspector
                    win = uia_inspector.get_active_window_info()
                    rect = win.get("rect", {})
                    if rect.get("width", 0) > 100 and rect.get("height", 0) > 100:
                        target_x = rect["left"] + rect["width"] // 2
                        target_y = rect["top"] + rect["height"] // 2
                    else:
                        target_x = self.screen_width // 2
                        target_y = self.screen_height // 2
                    ctypes.windll.user32.SetCursorPos(int(target_x), int(target_y))
                except Exception:
                    ctypes.windll.user32.SetCursorPos(self.screen_width // 2, self.screen_height // 2)

        if emergency_controller.check_should_abort():
            return False

        # On Windows, mouse_event expects WHEEL_DELTA (120 per notch)
        # If clicks is in small notch counts (e.g. -5 to 5), scale by WHEEL_DELTA
        wheel_amount = clicks * WHEEL_DELTA if abs(clicks) < 50 else clicks

        # Send native Windows wheel event without mutating global user32.mouse_event.argtypes
        # (mutating argtypes globally breaks pyautogui.click() with TypeError on c_long vs c_ulong!)
        try:
            user32 = ctypes.windll.user32
            user32.mouse_event(
                ctypes.c_ulong(MOUSEEVENTF_WHEEL),
                ctypes.c_ulong(0),
                ctypes.c_ulong(0),
                ctypes.c_long(int(wheel_amount)),
                ctypes.c_ulong(0),
            )
        except Exception as e:
            logger.debug(f"User32 mouse_event notice: {e}, using pyautogui fallback")
            pyautogui.FAILSAFE = False
            pyautogui.scroll(int(wheel_amount))

        return not emergency_controller.check_should_abort()

    def drag_and_drop(self, start_x: int, start_y: int, end_x: int, end_y: int, duration: float = 0.5) -> bool:
        """Performs drag and drop from (start_x, start_y) to (end_x, end_y)."""
        if not self.move_to(start_x, start_y, duration=0.2):
            return False

        if emergency_controller.check_should_abort():
            return False

        pyautogui.mouseDown(button="left")
        try:
            ok = self.move_to(end_x, end_y, duration=duration, smooth=True)
            if not ok:
                return False
        finally:
            pyautogui.mouseUp(button="left")

        return not emergency_controller.check_should_abort()


mouse_controller = MouseController()
