"""
In-memory desktop screen capture using MSS with PIL ImageGrab fallback.
Supports multi-monitor capture, DPI scale factor detection, and targeted region crops.

NEVER saves screenshots to disk.
"""

from __future__ import annotations

import base64
import ctypes
import io
import logging
import time
from typing import Any, Dict, List, Optional, Tuple

import mss
from PIL import Image, ImageGrab

logger = logging.getLogger(__name__)


def get_system_dpi_scale() -> float:
    """Returns the Windows primary monitor display scaling ratio (e.g. 1.0, 1.25, 1.5)."""
    try:
        # DPI awareness context query
        dpi = ctypes.windll.user32.GetDpiForSystem()
        return round(float(dpi) / 96.0, 2)
    except Exception:
        return 1.0


class ScreenCaptureManager:
    def __init__(self):
        self._sct = None
        self._last_capture_time: float = 0.0
        self._last_frame_bytes: Optional[bytes] = None
        self._last_image: Optional[Image.Image] = None
        self._last_dimensions: Tuple[int, int] = (1920, 1080)
        self._current_monitor_index: int = 1

    def _get_sct(self):
        if self._sct is None:
            self._sct = mss.mss()
        return self._sct

    def get_available_monitors(self) -> List[Dict[str, Any]]:
        """Returns list of active monitors with their coordinates and dimensions."""
        try:
            sct = self._get_sct()
            monitors = []
            dpi_scale = get_system_dpi_scale()
            for idx, m in enumerate(sct.monitors):
                if idx == 0:
                    continue  # Index 0 is the virtual union of all monitors in MSS
                monitors.append({
                    "index": idx,
                    "left": m["left"],
                    "top": m["top"],
                    "width": m["width"],
                    "height": m["height"],
                    "is_primary": idx == 1,
                    "dpi_scale": dpi_scale,
                })
            return monitors
        except Exception as e:
            logger.debug(f"Error enumerating monitors: {e}")
            return [{
                "index": 1,
                "left": 0,
                "top": 0,
                "width": 1920,
                "height": 1080,
                "is_primary": True,
                "dpi_scale": 1.0,
            }]

    def set_monitor(self, monitor_index: int):
        self._current_monitor_index = monitor_index

    def capture_screen_in_memory(self, monitor_index: Optional[int] = None) -> Dict[str, Any]:
        """
        Captures the screen directly to RAM.
        Returns metadata and image in memory as PIL.Image and JPEG base64 string.
        Falls back to PIL ImageGrab if MSS BitBlt is unavailable.
        """
        if monitor_index is not None:
            self._current_monitor_index = monitor_index

        self._last_capture_time = time.time()
        img: Optional[Image.Image] = None
        width, height = self._last_dimensions
        left, top = 0, 0
        dpi_scale = get_system_dpi_scale()

        # Try MSS first
        try:
            sct = self._get_sct()
            monitors = sct.monitors
            m_idx = self._current_monitor_index
            target_mon = monitors[m_idx] if m_idx < len(monitors) else monitors[1] if len(monitors) > 1 else monitors[0]
            left, top = target_mon.get("left", 0), target_mon.get("top", 0)
            raw_capture = sct.grab(target_mon)
            width, height = raw_capture.width, raw_capture.height
            img = Image.frombytes("RGB", raw_capture.size, raw_capture.bgra, "raw", "BGRX")
        except Exception as e:
            logger.debug(f"MSS capture notice ({e}), resetting MSS and attempting ImageGrab...")
            try:
                self.close()
                img = ImageGrab.grab()
                width, height = img.size
            except Exception as e2:
                logger.debug(f"ImageGrab notice ({e2}), generating in-memory placeholder canvas.")
                img = Image.new("RGB", (1366, 768), color=(30, 30, 30))
                width, height = 1366, 768

        self._last_dimensions = (width, height)
        self._last_image = img

        # Encode to JPEG in memory for preview
        buffer = io.BytesIO()
        img.save(buffer, format="JPEG", quality=75)
        jpeg_bytes = buffer.getvalue()
        self._last_frame_bytes = jpeg_bytes

        base64_encoded = base64.b64encode(jpeg_bytes).decode("ascii")

        return {
            "timestamp": self._last_capture_time,
            "freshness_age_sec": 0.0,
            "width": width,
            "height": height,
            "left": left,
            "top": top,
            "dpi_scale": dpi_scale,
            "image": img,
            "base64_jpeg": f"data:image/jpeg;base64,{base64_encoded}",
        }

    def get_last_preview_base64(self) -> Optional[str]:
        if not self._last_frame_bytes or self.get_freshness_age() > 2.0:
            res = self.capture_screen_in_memory()
            return res["base64_jpeg"]
        base64_encoded = base64.b64encode(self._last_frame_bytes).decode("ascii")
        return f"data:image/jpeg;base64,{base64_encoded}"

    def get_last_image(self) -> Image.Image:
        if self._last_image is None or self.get_freshness_age() > 2.0:
            res = self.capture_screen_in_memory()
            return res["image"]
        return self._last_image

    def get_region_crop_base64(self, bbox: Dict[str, int]) -> Optional[str]:
        """
        Extracts only the minimum relevant crop for cloud vision.
        Prevents uploading full screen images unnecessarily.
        """
        img = self.get_last_image()
        if img is None:
            return None

        left = max(0, bbox.get("left", 0))
        top = max(0, bbox.get("top", 0))
        right = min(img.width, left + bbox.get("width", 100))
        bottom = min(img.height, top + bbox.get("height", 100))

        if right <= left or bottom <= top:
            return None

        crop = img.crop((left, top, right, bottom))
        buffer = io.BytesIO()
        crop.save(buffer, format="JPEG", quality=80)
        encoded = base64.b64encode(buffer.getvalue()).decode("ascii")
        return f"data:image/jpeg;base64,{encoded}"

    def get_freshness_age(self) -> float:
        if self._last_capture_time == 0:
            return 9999.0
        return time.time() - self._last_capture_time

    def close(self):
        if self._sct:
            try:
                self._sct.close()
            except Exception:
                pass
            self._sct = None


screen_capture_mgr = ScreenCaptureManager()
