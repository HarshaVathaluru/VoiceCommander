"""
Windows UI Automation Inspector.
Reads window titles, bounding boxes, active process names, and accessibility controls.
"""
import ctypes
from ctypes import wintypes
import logging
from typing import List, Dict, Any, Optional

logger = logging.getLogger(__name__)


class UIAInspector:
    def __init__(self):
        pass

    def get_active_window_info(self) -> Dict[str, Any]:
        """Returns details about the currently focused desktop window using Win32 API."""
        try:
            user32 = ctypes.windll.user32
            hwnd = user32.GetForegroundWindow()
            if hwnd:
                length = user32.GetWindowTextLengthW(hwnd)
                buff = ctypes.create_unicode_buffer(length + 1)
                user32.GetWindowTextW(hwnd, buff, length + 1)
                title = buff.value or "Active Window"

                rect = wintypes.RECT()
                user32.GetWindowRect(hwnd, ctypes.byref(rect))

                pid = wintypes.DWORD()
                user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))

                return {
                    "title": title,
                    "process_id": pid.value,
                    "rect": {
                        "left": rect.left,
                        "top": rect.top,
                        "right": rect.right,
                        "bottom": rect.bottom,
                        "width": max(0, rect.right - rect.left),
                        "height": max(0, rect.bottom - rect.top),
                    },
                    "is_visible": bool(user32.IsWindowVisible(hwnd)),
                }
        except Exception as e:
            logger.debug(f"User32 window info notice: {e}")

        return {
            "title": "Windows Desktop",
            "process_id": 0,
            "rect": {"left": 0, "top": 0, "right": 1920, "bottom": 1080, "width": 1920, "height": 1080},
            "is_visible": True,
        }

    def find_windows_by_title(self, partial_title: str) -> List[Dict[str, Any]]:
        """Finds running top-level windows matching a title pattern quickly without hanging."""
        matches = []
        try:
            import pygetwindow as gw
            windows = gw.getAllWindows()
            for win in windows:
                try:
                    text = win.title
                    if text and partial_title.lower() in text.lower():
                        matches.append({
                            "title": text,
                            "process_id": 0,
                            "rect": {
                                "left": win.left,
                                "top": win.top,
                                "width": win.width,
                                "height": win.height,
                            },
                        })
                except Exception:
                    continue
        except Exception as e:
            logger.debug(f"Error enumerating windows: {e}")
        return matches


uia_inspector = UIAInspector()

