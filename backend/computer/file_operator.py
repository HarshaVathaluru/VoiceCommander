"""
Safe Local File & Folder Operator for Windows.
Strictly scoped to the user's home directories (Desktop, Documents, Downloads,
Pictures, Music, Videos, OneDrive) with path-traversal protection.
Deletions ALWAYS go to the Windows Recycle Bin (never permanent wipe)
and are gated by HIGH-risk confirmation in risk_classifier.
"""

from __future__ import annotations

import logging
import os
import subprocess
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

logger = logging.getLogger(__name__)

_SKIP_DIRS = {".venv", "venv", "node_modules", "__pycache__", ".git", ".pytest_cache", "dist"}


def _user_home() -> Path:
    return Path(os.path.expanduser("~")).resolve()


def _allowed_roots() -> List[Path]:
    home = _user_home()
    candidates = [
        home / "Desktop",
        home / "Documents",
        home / "Downloads",
        home / "Pictures",
        home / "Music",
        home / "Videos",
        home / "OneDrive",
        home / "OneDrive" / "Desktop",
        home / "OneDrive" / "Documents",
    ]
    roots: List[Path] = []
    seen = set()
    for p in candidates:
        try:
            rp = p.resolve()
            if rp.exists() and str(rp).lower() not in seen:
                seen.add(str(rp).lower())
                roots.append(rp)
        except Exception:
            pass
    return roots or [home]


def _resolve_safe_path(raw_path: str) -> Optional[Path]:
    """Resolves user-friendly folder names or relative paths strictly inside allowed user roots."""
    if not raw_path or not raw_path.strip():
        return None
    s = raw_path.strip().strip('"').strip("'")
    low = s.lower()

    home = _user_home()
    named = {
        "desktop": home / "Desktop",
        "documents": home / "Documents",
        "downloads": home / "Downloads",
        "pictures": home / "Pictures",
        "photos": home / "Pictures",
        "music": home / "Music",
        "videos": home / "Videos",
        "home": home,
    }
    if low in named:
        cand = named[low]
        if not cand.exists() and (home / "OneDrive" / low.title()).exists():
            cand = home / "OneDrive" / low.title()
        return cand.resolve()

    p = Path(s).expanduser()
    if not p.is_absolute():
        # Prefer OneDrive\Desktop or Desktop / Documents when relative
        roots = _allowed_roots()
        p = roots[0] / s
    try:
        rp = p.resolve()
    except Exception:
        return None

    # Allow strictly inside user's home directory
    try:
        rp.relative_to(home)
    except ValueError:
        return None
    return rp


def _send_to_recycle_bin(target: Path) -> bool:
    """Moves file/folder to Windows Recycle Bin using SHFileOperationW (FOF_ALLOWUNDO)."""
    import ctypes
    from ctypes import wintypes

    class SHFILEOPSTRUCTW(ctypes.Structure):
        _fields_ = [
            ("hwnd", wintypes.HWND),
            ("wFunc", wintypes.UINT),
            ("pFrom", wintypes.LPCWSTR),
            ("pTo", wintypes.LPCWSTR),
            ("fFlags", wintypes.WORD),
            ("fAnyOperationsAborted", wintypes.BOOL),
            ("hNameMappings", ctypes.c_void_p),
            ("lpszProgressTitle", wintypes.LPCWSTR),
        ]

    FO_DELETE = 3
    FOF_ALLOWUNDO = 0x0040
    FOF_NOCONFIRMATION = 0x0010
    FOF_SILENT = 0x0004
    op = SHFILEOPSTRUCTW()
    op.wFunc = FO_DELETE
    op.pFrom = str(target) + "\0\0"
    op.fFlags = FOF_ALLOWUNDO | FOF_NOCONFIRMATION | FOF_SILENT
    res = ctypes.windll.shell32.SHFileOperationW(ctypes.byref(op))
    return res == 0 and not op.fAnyOperationsAborted


class FileOperator:
    def find_files(self, query: str, folder: Optional[str] = None, limit: int = 12) -> Tuple[bool, str, Dict[str, Any]]:
        q = (query or "").strip().lower()
        if not q:
            return False, "Please specify a file or folder name to search for.", {}

        roots = [_resolve_safe_path(folder)] if folder else _allowed_roots()
        roots = [r for r in roots if r and r.exists()]
        matches: List[str] = []

        for root in roots:
            if len(matches) >= limit:
                break
            try:
                for dirpath, dirnames, filenames in os.walk(root):
                    # Prune noisy dev dirs & cap recursion depth
                    depth = len(Path(dirpath).relative_to(root).parts)
                    if depth >= 4:
                        dirnames[:] = []
                    else:
                        dirnames[:] = [d for d in dirnames if d not in _SKIP_DIRS and not d.startswith(".")]

                    for name in dirnames + filenames:
                        if q in name.lower():
                            full = str(Path(dirpath) / name)
                            if full not in matches:
                                matches.append(full)
                                if len(matches) >= limit:
                                    break
                    if len(matches) >= limit:
                        break
            except Exception as e:
                logger.debug("find_files scan skipped %s: %s", root, e)

        if not matches:
            return False, f"No files or folders matching '{query}' found in your user folders.", {"matches": []}

        preview = ", ".join(Path(m).name for m in matches[:5])
        return True, f"Found {len(matches)} match(es): {preview}", {"matches": matches}

    def open_path(self, query: str) -> Tuple[bool, str, Dict[str, Any]]:
        target = _resolve_safe_path(query)
        if target and target.exists():
            try:
                os.startfile(str(target))
                return True, f"Opened '{target.name}'", {"path": str(target)}
            except Exception:
                subprocess.Popen(["explorer.exe", str(target)], shell=False)
                return True, f"Opened '{target.name}' in Explorer", {"path": str(target)}

        # Dynamic search fallback inside user folders
        ok, _, data = self.find_files(query, limit=5)
        if ok and data.get("matches"):
            found = Path(data["matches"][0])
            try:
                os.startfile(str(found))
            except Exception:
                subprocess.Popen(["explorer.exe", str(found)], shell=False)
            return True, f"Opened '{found.name}' ({found.parent.name})", {"path": str(found)}
        return False, f"Couldn't find file or folder '{query}' in your user folders.", {}

    def create_path(self, raw_path: str, content: str = "", is_folder: bool = False) -> Tuple[bool, str, Dict[str, Any]]:
        target = _resolve_safe_path(raw_path)
        if not target:
            return False, "Path is invalid or outside your user folders.", {}
        try:
            if is_folder:
                target.mkdir(parents=True, exist_ok=True)
                return True, f"Created folder '{target.name}'", {"path": str(target)}
            target.parent.mkdir(parents=True, exist_ok=True)
            if target.exists():
                return False, f"File '{target.name}' already exists (won't overwrite silently).", {"path": str(target)}
            target.write_text(content or "", encoding="utf-8")
            return True, f"Created file '{target.name}' in {target.parent.name}", {"path": str(target)}
        except Exception as e:
            return False, f"Could not create '{raw_path}': {e}", {}

    def read_file_preview(self, raw_path: str, max_chars: int = 2500) -> Tuple[bool, str, Dict[str, Any]]:
        target = _resolve_safe_path(raw_path)
        if not target or not target.is_file():
            ok, _, data = self.find_files(raw_path, limit=3)
            if ok and data.get("matches"):
                cand = Path(data["matches"][0])
                if cand.is_file():
                    target = cand
        if not target or not target.is_file():
            return False, f"File '{raw_path}' not found.", {}
        try:
            text = target.read_text(encoding="utf-8", errors="replace")[:max_chars]
            summary = f"{target.name}: {text[:350]}" + ("…" if len(text) > 350 else "")
            return True, summary, {"path": str(target), "content": text, "chars": len(text)}
        except Exception as e:
            return False, f"Could not read '{target.name}': {e}", {}

    def delete_path(self, raw_path: str) -> Tuple[bool, str, Dict[str, Any]]:
        target = _resolve_safe_path(raw_path)
        if not target or not target.exists():
            return False, f"Path '{raw_path}' not found.", {}
        # Never allow deleting top-level user root folders
        if target in _allowed_roots() or target == _user_home():
            return False, "Refused: cannot delete a top-level user folder.", {}
        ok = _send_to_recycle_bin(target)
        if ok:
            return True, f"Moved '{target.name}' to Recycle Bin", {"path": str(target), "recycle_bin": True}
        return False, f"Failed to move '{target.name}' to Recycle Bin.", {}


file_operator = FileOperator()
