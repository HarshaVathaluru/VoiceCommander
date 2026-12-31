"""
Window and Process Controller module.
Controlled application launching, dynamic fuzzy Windows app discovery,
and existing-tab browser navigation (never spams new tabs unless requested).
Provides focus guard, window state management (minimize, maximize, close).
"""

import ctypes
import difflib
import logging
import os
import re
import shutil
import subprocess
import time
import winreg
from typing import Any, Dict, List, Optional, Tuple

logger = logging.getLogger(__name__)

SAFE_APP_PATHS = {
    "notepad": "notepad.exe",
    "notepad.exe": "notepad.exe",
    "calc": "calc.exe",
    "calculator": "calc.exe",
    "mspaint": "mspaint.exe",
    "paint": "mspaint.exe",
    "explorer": "explorer.exe",
    "cmd": "cmd.exe",
    "command prompt": "cmd.exe",
    "powershell": "powershell.exe",
    "terminal": "wt.exe",
    "chrome": "chrome.exe",
    "google chrome": "chrome.exe",
    "edge": "msedge.exe",
    "msedge": "msedge.exe",
    "browser": "chrome.exe",
    "excel": "excel.exe",
    "word": "winword.exe",
    "winword": "winword.exe",
    "powerpoint": "powerpnt.exe",
    "ppt": "powerpnt.exe",
    "calendar": "outlookcal:",
    "calender": "outlookcal:",
    "settings": "ms-settings:",
    "camera": "microsoft.windows.camera:",
    "clock": "ms-clock:",
    "store": "ms-windows-store:",
    "spotify": "spotify.exe",
    "vlc": "vlc.exe",
}

_APP_NOISE_WORDS = {
    "open", "launch", "start", "run", "the", "a", "an", "my", "this", "that",
    "app", "apps", "application", "applications", "program", "software",
    "desktop", "local", "locally", "installed", "from", "in", "on", "to",
    "pc", "laptop", "computer", "windows", "system", "please", "bro", "hey",
}


def _clean_app_query(raw: str) -> str:
    """Extracts the core app name by stripping conversational filler words."""
    tokens = re.findall(r"[a-zA-Z0-9]+", raw.lower())
    filtered = [t for t in tokens if t not in _APP_NOISE_WORDS]
    if filtered:
        return " ".join(filtered)
    return " ".join(tokens)


def _normalize_compact(text: str) -> str:
    return re.sub(r"[^a-z0-9]", "", text.lower())


def _resolve_binary(binary: str) -> str:
    """Resolves binary using system PATH or Windows App Paths registry."""
    found = shutil.which(binary)
    if found:
        return found

    for hive in [winreg.HKEY_LOCAL_MACHINE, winreg.HKEY_CURRENT_USER]:
        for key_name in [
            f"SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\App Paths\\{binary}",
            f"SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\App Paths\\{binary}.exe",
        ]:
            try:
                k = winreg.OpenKey(hive, key_name)
                val, _ = winreg.QueryValueEx(k, "")
                val = val.replace('"', "").strip()
                if os.path.exists(val):
                    return val
            except Exception:
                pass
    return binary


def _resolve_shortcut(lnk_path: str) -> str:
    """Extracts actual executable target from a Windows .lnk shortcut if it exists."""
    try:
        import pythoncom
        pythoncom.CoInitialize()
        import win32com.client
        shell = win32com.client.Dispatch("WScript.Shell")
        sc = shell.CreateShortCut(lnk_path)
        target = getattr(sc, "TargetPath", "") or getattr(sc, "Targetpath", "")
        if target and os.path.exists(target):
            return target
    except Exception as e:
        logger.debug("Shortcut resolution notice: %s", e)
    return lnk_path


def _collect_installed_shortcuts() -> List[Tuple[str, str]]:
    """
    Collects (display_stem, full_path) for installed Windows Start Menu,
    Desktop, and LocalAppData/Programs apps (fast 2-level scan).
    """
    entries: List[Tuple[str, str]] = []
    seen_paths = set()

    shortcut_dirs = [
        os.path.join(os.environ.get("PROGRAMDATA", r"C:\ProgramData"), r"Microsoft\Windows\Start Menu\Programs"),
        os.path.join(os.environ.get("APPDATA", ""), r"Microsoft\Windows\Start Menu\Programs"),
        os.path.join(os.environ.get("LOCALAPPDATA", ""), r"Programs"),
        os.path.join(os.environ.get("USERPROFILE", ""), "Desktop"),
        os.path.join(os.environ.get("PUBLIC", r"C:\Users\Public"), "Desktop"),
    ]

    def add_file(path: str, fname: str) -> None:
        low = fname.lower()
        if not (low.endswith(".lnk") or low.endswith(".url") or low.endswith(".exe")):
            return
        # Skip uninstallers / helpers
        if any(skip in low for skip in ("uninstall", "updater", "setup", "install", "crashpad", "helper", "redist")):
            return
        norm_p = os.path.normcase(path)
        if norm_p in seen_paths:
            return
        seen_paths.add(norm_p)
        stem = os.path.splitext(fname)[0]
        entries.append((stem, path))

    for sdir in shortcut_dirs:
        if not sdir or not os.path.isdir(sdir):
            continue
        try:
            for item in os.listdir(sdir):
                full = os.path.join(sdir, item)
                if os.path.isfile(full):
                    add_file(full, item)
                elif os.path.isdir(full):
                    try:
                        for sub in os.listdir(full):
                            subfull = os.path.join(full, sub)
                            if os.path.isfile(subfull):
                                add_file(subfull, sub)
                    except Exception:
                        pass
        except Exception:
            pass

    # Also scan 1-level subfolders of %LOCALAPPDATA% for per-user apps (e.g. vizeDraw, Slack, Discord, Postman)
    local_app_data = os.environ.get("LOCALAPPDATA", "")
    _skip_local_dirs = {
        "microsoft", "packages", "temp", "cache", "caches", "google", "mozilla",
        "pip", "npm-cache", "electron", "crashdumps", "d3dscache", "comms",
        "connecteddevicesplatform", "diagnostics", "fontcache", "iconcache",
        "nvidia", "amd", "intel", "programs", "assembly", "publishers",
    }
    if local_app_data and os.path.isdir(local_app_data):
        try:
            for item in os.listdir(local_app_data):
                if item.lower() in _skip_local_dirs or item.startswith("."):
                    continue
                sub = os.path.join(local_app_data, item)
                if os.path.isdir(sub):
                    try:
                        for f in os.listdir(sub):
                            if f.lower().endswith(".exe"):
                                add_file(os.path.join(sub, f), f)
                    except Exception:
                        pass
        except Exception:
            pass

    return entries


_START_APPS_CACHE: Tuple[float, List[Tuple[str, str]]] = (0.0, [])


def _collect_start_apps() -> List[Tuple[str, str]]:
    """
    Dynamically discovers ALL installed Windows Desktop & Microsoft Store (UWP/MSIX) apps
    via PowerShell Get-StartApps (cached in RAM for 120s, zero hardcoded app lists).
    Returns list of (display_name, 'shell:AppsFolder\\<AppID>').
    """
    global _START_APPS_CACHE
    now = time.time()
    if _START_APPS_CACHE[1] and (now - _START_APPS_CACHE[0]) < 120.0:
        return _START_APPS_CACHE[1]

    entries: List[Tuple[str, str]] = []
    try:
        import json
        proc = subprocess.run(
            [
                "powershell",
                "-NoProfile",
                "-NonInteractive",
                "-ExecutionPolicy",
                "Bypass",
                "-Command",
                "Get-StartApps | Select-Object Name, AppID | ConvertTo-Json -Compress",
            ],
            capture_output=True,
            text=True,
            timeout=18,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        if proc.returncode == 0 and proc.stdout.strip():
            data = json.loads(proc.stdout)
            if isinstance(data, dict):
                data = [data]
            for item in data:
                name = str(item.get("Name") or "").strip()
                app_id = str(item.get("AppID") or "").strip()
                if name and app_id and not any(skip in name.lower() for skip in ("uninstall", "updater", "setup")):
                    entries.append((name, f"shell:AppsFolder\\{app_id}"))
        if entries:
            _START_APPS_CACHE = (now, entries)
            logger.info("Indexed %d installed Windows Start apps.", len(entries))
    except Exception as e:
        logger.warning("Get-StartApps discovery skipped: %s", e)
    return entries


def find_and_resolve_app(app_name: str) -> Optional[str]:
    """
    Dynamically finds any executable or shortcut on the user's Windows PC.
    Supports noise stripping ("vizedraw desktop application in the laptop" -> "vizedraw")
    AND fuzzy matching ("wise draw" / "voice draw" -> "vizeDraw.lnk").
    """
    raw_clean = app_name.lower().strip()
    core_query = _clean_app_query(raw_clean)
    compact_query = _normalize_compact(core_query)
    if not compact_query:
        return None

    # 1. Exact alias or PATH/Registry lookup
    alias_bin = SAFE_APP_PATHS.get(core_query) or SAFE_APP_PATHS.get(raw_clean)
    if alias_bin:
        if alias_bin.endswith(":"):
            return alias_bin
        resolved = _resolve_binary(alias_bin)
        if os.path.exists(resolved) or shutil.which(resolved):
            return resolved

    for candidate in (core_query, compact_query, f"{compact_query}.exe"):
        found = shutil.which(candidate)
        if found:
            return found

    for hive in (winreg.HKEY_LOCAL_MACHINE, winreg.HKEY_CURRENT_USER):
        for key_name in (
            f"SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\App Paths\\{compact_query}",
            f"SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\App Paths\\{compact_query}.exe",
        ):
            try:
                k = winreg.OpenKey(hive, key_name)
                val, _ = winreg.QueryValueEx(k, "")
                val = val.replace('"', "").strip()
                if os.path.exists(val):
                    return val
            except Exception:
                pass

    # 2. Scan installed Start Menu / Desktop / Programs shortcuts + UWP/Store StartApps
    shortcuts = _collect_installed_shortcuts() + _collect_start_apps()
    query_tokens = [t for t in core_query.split() if len(t) >= 2]

    best_path: Optional[str] = None
    best_score: float = 0.0

    for stem, path in shortcuts:
        compact_stem = _normalize_compact(stem)
        # Also compare against core stem without "desktop"/"app" (e.g. "vizedraw-desktop" -> "vizedraw")
        core_stem = _normalize_compact(re.sub(r"[-_\s]*(?:desktop|app|application|client|win64|x64)$", "", stem.lower()))
        if not compact_stem:
            continue

        # Exact normalized match (e.g. "vize draw" == "vizedraw", "whatsapp" == "WhatsApp")
        if compact_query in (compact_stem, core_stem):
            return _resolve_shortcut(path) if path.lower().endswith(".lnk") else path

        score = 0.0
        target_stem = core_stem if core_stem else compact_stem
        stem_words = [w for w in re.findall(r"[a-z0-9]+", stem.lower()) if len(w) >= 2]
        # Substring match in either direction (guarded so partial generic words like "voice" don't match "voiceaccess")
        query_cover = len(compact_query) / max(len(target_stem), 1)
        stem_cover = len(target_stem) / max(len(compact_query), 1)
        if len(compact_query) >= 3 and compact_query in compact_stem and (
            query_cover >= 0.65 or compact_query in stem_words
        ):
            score = 0.90 + min(query_cover, 1.0) * 0.07
        elif len(target_stem) >= 4 and target_stem in compact_query and (
            stem_cover >= 0.60 or target_stem in query_tokens
        ):
            score = 0.88 + min(stem_cover, 1.0) * 0.07
        elif query_tokens and all(tok in stem_words for tok in query_tokens):
            score = 0.88
        elif len(query_tokens) >= 2 and all(tok in compact_stem for tok in query_tokens):
            score = 0.84
        else:
            # Fuzzy similarity for voice STT misrecognitions ("wise draw" / "voice draw" -> "vizedraw")
            ratio = max(
                difflib.SequenceMatcher(None, compact_query, compact_stem).ratio(),
                difflib.SequenceMatcher(None, compact_query, target_stem).ratio(),
            )
            if len(query_tokens) >= 2:
                pair_compact = _normalize_compact("".join(query_tokens[:2]))
                ratio = max(
                    ratio,
                    difflib.SequenceMatcher(None, pair_compact, compact_stem).ratio(),
                    difflib.SequenceMatcher(None, pair_compact, target_stem).ratio(),
                )
            if ratio >= 0.68:
                score = ratio

        # Slightly prefer .lnk/.exe over .url
        if score > 0 and (path.lower().endswith(".lnk") or path.lower().endswith(".exe")):
            score += 0.01

        if score > best_score:
            best_score = score
            best_path = path

    if best_path and best_score >= 0.68:
        logger.info("Matched app query '%s' -> '%s' (score=%.2f)", app_name, best_path, best_score)
        return _resolve_shortcut(best_path) if best_path.lower().endswith(".lnk") else best_path

    # 3. Direct targeted check in LocalAppData & Program Files
    for base in (
        os.environ.get("LOCALAPPDATA", ""),
        os.environ.get("ProgramFiles", r"C:\Program Files"),
        os.environ.get("ProgramFiles(x86)", r"C:\Program Files (x86)"),
    ):
        if base and os.path.isdir(base):
            for candidate in (
                os.path.join(base, compact_query, f"{compact_query}.exe"),
                os.path.join(base, compact_query, f"{compact_query}-desktop.exe"),
                os.path.join(base, compact_query, f"{compact_query}_desktop.exe"),
                os.path.join(base, f"{compact_query}.exe"),
            ):
                if os.path.exists(candidate):
                    return candidate

    return None


class WindowController:
    def __init__(self):
        self._last_active_window: Optional[str] = None
        self._working_browser_hwnd: Optional[int] = None

    def _focus_hwnd(self, hwnd: int) -> bool:
        """Reliably restores and focuses a window handle, bypassing Windows foreground lock."""
        try:
            user32 = ctypes.windll.user32
            if not user32.IsWindow(hwnd):
                return False
            cur_fg = user32.GetForegroundWindow()
            cur_tid = user32.GetWindowThreadProcessId(cur_fg, None)
            target_tid = user32.GetWindowThreadProcessId(hwnd, None)
            if cur_tid != target_tid:
                user32.AttachThreadInput(cur_tid, target_tid, True)
            if user32.IsIconic(hwnd):
                user32.ShowWindow(hwnd, 9)  # SW_RESTORE
            user32.SetForegroundWindow(hwnd)
            user32.BringWindowToTop(hwnd)
            if cur_tid != target_tid:
                user32.AttachThreadInput(cur_tid, target_tid, False)
            time.sleep(0.18)
            return True
        except Exception as e:
            logger.debug("_focus_hwnd error: %s", e)
            return False

    def _find_working_browser_hwnd(self) -> Optional[int]:
        """
        Finds an existing Chrome/Edge window that is NOT the AI Voice Commander
        dashboard tab itself, preferring our remembered working window handle.
        """
        user32 = ctypes.windll.user32
        if self._working_browser_hwnd and user32.IsWindow(self._working_browser_hwnd):
            try:
                length = user32.GetWindowTextLengthW(self._working_browser_hwnd)
                buff = ctypes.create_unicode_buffer(length + 1)
                user32.GetWindowTextW(self._working_browser_hwnd, buff, length + 1)
                title = (buff.value or "").lower()
                if "ai voice commander" not in title and ("chrome" in title or "edge" in title):
                    return self._working_browser_hwnd
            except Exception:
                pass

        try:
            import pygetwindow as gw
            for win in gw.getAllWindows():
                title = (win.title or "").strip()
                tlow = title.lower()
                if not title or "ai voice commander" in tlow or "127.0.0.1:8000" in tlow:
                    continue
                if "google chrome" in tlow or "microsoft edge" in tlow or tlow.endswith(" - chrome") or tlow.endswith(" - edge"):
                    hwnd = getattr(win, "_hWnd", None)
                    if hwnd and user32.IsWindowVisible(hwnd):
                        self._working_browser_hwnd = hwnd
                        return hwnd
        except Exception as e:
            logger.debug("Error finding working browser window: %s", e)
        return None

    def focus_working_browser(self) -> Optional[Dict[str, Any]]:
        """Brings the working browser window (non-dashboard Chrome/Edge) to front and returns its bounds."""
        hwnd = self._find_working_browser_hwnd()
        if not hwnd:
            return None
        if not self._focus_hwnd(hwnd):
            return None
        try:
            import ctypes.wintypes as wt
            rect = wt.RECT()
            ctypes.windll.user32.GetWindowRect(hwnd, ctypes.byref(rect))
            length = ctypes.windll.user32.GetWindowTextLengthW(hwnd)
            buff = ctypes.create_unicode_buffer(length + 1)
            ctypes.windll.user32.GetWindowTextW(hwnd, buff, length + 1)
            return {
                "hwnd": hwnd,
                "title": buff.value or "",
                "left": max(0, rect.left),
                "top": max(0, rect.top),
                "width": max(0, rect.right - rect.left),
                "height": max(0, rect.bottom - rect.top),
            }
        except Exception:
            return {"hwnd": hwnd, "title": "", "left": 0, "top": 0, "width": 0, "height": 0}

    def _navigate_in_hwnd(self, hwnd: int, url: str, new_tab: bool = False) -> bool:
        """Navigates inside an existing browser window using Ctrl+L (same tab) or Ctrl+T (new tab)."""
        import pyautogui
        import pyperclip

        if not self._focus_hwnd(hwnd):
            return False

        orig_clip = ""
        try:
            orig_clip = pyperclip.paste()
        except Exception:
            pass

        try:
            pyperclip.copy(url)
            time.sleep(0.05)
            if new_tab:
                pyautogui.hotkey("ctrl", "t")
                time.sleep(0.18)
            else:
                pyautogui.hotkey("ctrl", "l")
                time.sleep(0.12)
            pyautogui.hotkey("ctrl", "v")
            time.sleep(0.06)
            pyautogui.press("enter")
            return True
        except Exception as e:
            logger.warning("Browser address-bar navigation failed: %s", e)
            return False
        finally:
            try:
                time.sleep(0.08)
                pyperclip.copy(orig_clip)
            except Exception:
                pass

    def _open_url(self, url: str, new_tab: bool = False) -> Dict[str, Any]:
        """
        Opens a URL in the EXISTING working browser tab by default (`new_tab=False`).
        Only opens a new tab when `new_tab=True` (user explicitly asked for a new tab).
        Never overwrites the AI Voice Commander dashboard tab itself.
        """
        existing_hwnd = self._find_working_browser_hwnd()
        if existing_hwnd:
            ok = self._navigate_in_hwnd(existing_hwnd, url, new_tab=new_tab)
            if ok:
                mode = "new_tab" if new_tab else "existing_tab"
                logger.info("Navigated URL in %s (hwnd=%s): %s", mode, existing_hwnd, url)
                return {"status": "opened_url", "url": url, "app": "browser", "mode": mode}

        # No separate working browser window yet: open ONE dedicated working browser window
        chrome_path = _resolve_binary("chrome.exe")
        edge_path = _resolve_binary("msedge.exe")
        for browser in (chrome_path, edge_path):
            if browser and os.path.exists(browser):
                try:
                    # --new-window keeps the AI Voice Commander dashboard tab untouched
                    args = [browser, "--new-window", url] if not new_tab else [browser, url]
                    subprocess.Popen(args, shell=False)
                    time.sleep(0.9)
                    new_hwnd = self._find_working_browser_hwnd()
                    if new_hwnd:
                        self._working_browser_hwnd = new_hwnd
                    return {"status": "opened_url", "url": url, "app": "browser", "mode": "new_window"}
                except Exception:
                    pass

        try:
            subprocess.Popen(["explorer.exe", url], shell=False)
        except Exception:
            try:
                os.startfile(url)
            except Exception:
                pass
        return {"status": "opened_url", "url": url, "app": "browser", "mode": "shell"}

    def _launch_target(self, target: str) -> bool:
        """Reliably launches a local binary, shortcut (.lnk), UWP shell:AppsFolder, or Windows protocol."""
        if target.startswith("shell:AppsFolder\\") or target.endswith(":"):
            try:
                subprocess.Popen(["explorer.exe", target], shell=False)
                return True
            except Exception:
                pass

        if target.lower().endswith(".lnk") or target.lower().endswith(".url"):
            try:
                os.startfile(target)
                return True
            except Exception:
                try:
                    subprocess.Popen(["explorer.exe", target], shell=False)
                    return True
                except Exception:
                    pass

        if os.path.exists(target) or shutil.which(target):
            try:
                subprocess.Popen([target], shell=False)
                return True
            except Exception:
                try:
                    os.startfile(target)
                    return True
                except Exception:
                    pass

        try:
            os.startfile(target)
            return True
        except Exception as e:
            logger.warning("Failed to launch '%s': %s", target, e)
            return False

    def launch_app(
        self,
        app_name: str,
        url: Optional[str] = None,
        new_tab: bool = False,
    ) -> Dict[str, Any]:
        """
        Dynamically launches any installed Windows app OR navigates to a URL
        in the existing working browser tab (unless new_tab=True).
        """
        app_key = app_name.lower().strip()

        # Strictly reject shell metacharacters in app_name
        if not url and any(ch in app_key for ch in (";", "&", "|", ">", "<", "`", "$", "\n", "\r")):
            raise ValueError(f"Illegal characters in application name: {app_name!r}")

        # 1. URL navigation: reuse existing working tab unless new_tab=True
        if url:
            res = self._open_url(url, new_tab=new_tab)
            self._last_active_window = "Browser"
            return res

        # 2. Direct web domain (e.g. "flipkart.com")
        if (
            app_key.startswith("http://")
            or app_key.startswith("https://")
            or (
                " " not in app_key
                and any(app_key.endswith(ext) for ext in (".com", ".org", ".io", ".net", ".ai", ".co", ".app", ".in"))
            )
        ):
            target_url = app_key if "://" in app_key else f"https://{app_key}"
            return self._open_url(target_url, new_tab=new_tab)

        # 3. Local installed Windows app lookup (exact + noise-stripped + fuzzy match!)
        resolved = find_and_resolve_app(app_key)
        if resolved:
            logger.info("Launching local application: %s (from query '%s')", resolved, app_name)
            ok = self._launch_target(resolved)
            if not ok:
                return {
                    "status": "failed",
                    "app": resolved,
                    "message": f"Found '{os.path.basename(resolved)}' but failed to start it.",
                }
            time.sleep(0.8)
            core = _clean_app_query(app_key)
            self.activate_window(core or app_name)
            self._last_active_window = core or app_name
            return {"status": "launched", "app": resolved, "app_name": core or app_name, "pid": 0}

        # 4. Do NOT spam new Chrome search tabs when a local app isn't found!
        clean_label = _clean_app_query(app_name) or app_name
        logger.warning("Local application '%s' (cleaned='%s') not found on system.", app_name, clean_label)
        return {
            "status": "not_found",
            "app_name": clean_label,
            "message": f"I couldn't find an installed app matching '{clean_label}' on your PC.",
        }

    def activate_window(self, title_pattern: str, max_retries: int = 3) -> bool:
        """Finds and brings matching window to foreground with verification."""
        for attempt in range(max_retries):
            try:
                import pygetwindow as gw
                windows = gw.getAllWindows()
                for win in windows:
                    if win.title and title_pattern.lower() in win.title.lower():
                        hwnd = getattr(win, "_hWnd", None)
                        if hwnd:
                            if self._focus_hwnd(hwnd):
                                self._last_active_window = win.title
                                return True
                        else:
                            win.activate()
                            time.sleep(0.25)
                            self._last_active_window = win.title
                            return True
            except Exception as e:
                logger.debug(f"Attempt {attempt + 1} activating '{title_pattern}' failed: {e}")
            time.sleep(0.25)

        return False

    def ensure_focus(self, target_title: str) -> bool:
        from ..perception.uia_inspector import uia_inspector
        info = uia_inspector.get_active_window_info()
        cur_title = info.get("title", "").lower()
        if target_title.lower() in cur_title:
            return True
        logger.info(f"Focus stolen by '{cur_title}', restoring focus to '{target_title}'")
        return self.activate_window(target_title)

    def minimize_window(self, title_pattern: str) -> bool:
        try:
            if not title_pattern:
                hwnd = ctypes.windll.user32.GetForegroundWindow()
                if hwnd:
                    ctypes.windll.user32.ShowWindow(hwnd, 6)  # SW_MINIMIZE
                    return True
            import pygetwindow as gw
            for win in gw.getAllWindows():
                if win.title and title_pattern.lower() in win.title.lower():
                    win.minimize()
                    return True
        except Exception as e:
            logger.warning(f"Error minimizing window: {e}")
        return False

    def maximize_window(self, title_pattern: str) -> bool:
        try:
            if not title_pattern:
                hwnd = ctypes.windll.user32.GetForegroundWindow()
                if hwnd:
                    ctypes.windll.user32.ShowWindow(hwnd, 3)  # SW_MAXIMIZE
                    return True
            import pygetwindow as gw
            for win in gw.getAllWindows():
                if win.title and title_pattern.lower() in win.title.lower():
                    win.maximize()
                    return True
        except Exception as e:
            logger.warning(f"Error maximizing window: {e}")
        return False

    def close_window(self, title_pattern: str) -> bool:
        try:
            import pygetwindow as gw
            import win32gui, win32con
            if not title_pattern:
                hwnd = ctypes.windll.user32.GetForegroundWindow()
                if hwnd:
                    win32gui.PostMessage(hwnd, win32con.WM_CLOSE, 0, 0)
                    return True
            for win in gw.getAllWindows():
                if win.title and title_pattern.lower() in win.title.lower():
                    hwnd = getattr(win, "_hWnd", None)
                    if hwnd:
                        win32gui.PostMessage(hwnd, win32con.WM_CLOSE, 0, 0)
                    else:
                        win.close()
                    return True
        except Exception as e:
            logger.warning(f"Error closing window: {e}")
        return False


window_controller = WindowController()
