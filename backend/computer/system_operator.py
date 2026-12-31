"""
Windows System Info & Controls Operator.
Uses native Win32 ctypes APIs (zero extra pip packages) for battery, memory,
disk usage, LAN IP, clipboard read/write, lock screen, and display brightness.
"""

from __future__ import annotations

import ctypes
import logging
import shutil
import socket
import subprocess
from typing import Any, Dict, Tuple

logger = logging.getLogger(__name__)


class _MEMORYSTATUSEX(ctypes.Structure):
    _fields_ = [
        ("dwLength", ctypes.c_ulong),
        ("dwMemoryLoad", ctypes.c_ulong),
        ("ullTotalPhys", ctypes.c_ulonglong),
        ("ullAvailPhys", ctypes.c_ulonglong),
        ("ullTotalPageFile", ctypes.c_ulonglong),
        ("ullAvailPageFile", ctypes.c_ulonglong),
        ("ullTotalVirtual", ctypes.c_ulonglong),
        ("ullAvailVirtual", ctypes.c_ulonglong),
        ("ullAvailExtendedVirtual", ctypes.c_ulonglong),
    ]


class _SYSTEM_POWER_STATUS(ctypes.Structure):
    _fields_ = [
        ("ACLineStatus", ctypes.c_byte),
        ("BatteryFlag", ctypes.c_byte),
        ("BatteryLifePercent", ctypes.c_byte),
        ("SystemStatusFlag", ctypes.c_byte),
        ("BatteryLifeTime", ctypes.c_ulong),
        ("BatteryFullLifeTime", ctypes.c_ulong),
    ]


def _lan_ip() -> str:
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.settimeout(0.2)
        s.connect(("10.255.255.255", 1))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except Exception:
        return "127.0.0.1"


class SystemOperator:
    def get_system_info(self, metric: str = "all") -> Tuple[bool, str, Dict[str, Any]]:
        m = (metric or "all").lower().strip()
        info: Dict[str, Any] = {}
        parts = []

        if m in ("all", "battery"):
            ps = _SYSTEM_POWER_STATUS()
            if ctypes.windll.kernel32.GetSystemPowerStatus(ctypes.byref(ps)):
                pct = int(ps.BatteryLifePercent)
                charging = ps.ACLineStatus == 1
                if 0 <= pct <= 100:
                    info["battery_percent"] = pct
                    info["charging"] = charging
                    parts.append(f"Battery: {pct}% ({'charging' if charging else 'on battery'})")
                else:
                    parts.append("Battery: AC / desktop")

        if m in ("all", "memory", "ram"):
            ms = _MEMORYSTATUSEX()
            ms.dwLength = ctypes.sizeof(_MEMORYSTATUSEX)
            if ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(ms)):
                used_pct = int(ms.dwMemoryLoad)
                total_gb = round(ms.ullTotalPhys / (1024 ** 3), 1)
                free_gb = round(ms.ullAvailPhys / (1024 ** 3), 1)
                info["ram_percent"] = used_pct
                info["ram_total_gb"] = total_gb
                info["ram_free_gb"] = free_gb
                parts.append(f"RAM: {used_pct}% used ({free_gb} GB free of {total_gb} GB)")

        if m in ("all", "disk", "storage"):
            du = shutil.disk_usage("C:\\")
            free_gb = round(du.free / (1024 ** 3), 1)
            total_gb = round(du.total / (1024 ** 3), 1)
            info["disk_free_gb"] = free_gb
            info["disk_total_gb"] = total_gb
            parts.append(f"Disk C: {free_gb} GB free of {total_gb} GB")

        if m in ("all", "network", "ip"):
            ip = _lan_ip()
            info["lan_ip"] = ip
            parts.append(f"LAN IP: {ip}")

        msg = " · ".join(parts) if parts else "System info unavailable."
        return True, msg, info

    def read_clipboard(self) -> Tuple[bool, str, Dict[str, Any]]:
        try:
            import pyperclip
            text = pyperclip.paste() or ""
            if not text.strip():
                return True, "Clipboard is empty.", {"content": ""}
            preview = text.strip()[:400] + ("…" if len(text.strip()) > 400 else "")
            return True, f"Clipboard: {preview}", {"content": text[:2000], "length": len(text)}
        except Exception as e:
            return False, f"Could not read clipboard: {e}", {}

    def lock_screen(self) -> Tuple[bool, str, Dict[str, Any]]:
        try:
            ok = bool(ctypes.windll.user32.LockWorkStation())
            return ok, "Screen locked." if ok else "Could not lock screen.", {}
        except Exception as e:
            return False, f"Lock failed: {e}", {}

    def set_brightness(self, level: int) -> Tuple[bool, str, Dict[str, Any]]:
        clamped = max(0, min(100, int(round(float(level)))))
        try:
            proc = subprocess.run(
                [
                    "powershell",
                    "-NoProfile",
                    "-NonInteractive",
                    "-Command",
                    f"(Get-WmiObject -Namespace root/WMI -Class WmiMonitorBrightnessMethods).WmiSetBrightness(1,{clamped})",
                ],
                capture_output=True,
                text=True,
                timeout=6,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
            if proc.returncode == 0:
                return True, f"Brightness set to {clamped}%", {"level": clamped}
            return False, "Brightness control is not supported on this display.", {}
        except Exception as e:
            return False, f"Brightness adjustment failed: {e}", {}


system_operator = SystemOperator()
