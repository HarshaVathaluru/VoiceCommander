"""
OCR Engine module.
Uses native Windows.Media.Ocr for hardware-accelerated, high-accuracy in-memory OCR.
Falls back to OpenCV morphological word/line region extraction if WinRT is unavailable.

NEVER writes images to disk.
"""

from __future__ import annotations

import io
import logging
from dataclasses import dataclass
from typing import List, Optional, Tuple

import numpy as np
from PIL import Image

logger = logging.getLogger(__name__)


@dataclass
class OCRWord:
    text: str
    left: int
    top: int
    width: int
    height: int
    confidence: float = 1.0


@dataclass
class OCRLine:
    text: str
    left: int
    top: int
    width: int
    height: int
    words: List[OCRWord]


class OCREngine:
    def __init__(self):
        self._winrt_engine = None
        self._initialized = False

    def _get_winrt_engine(self):
        if not self._initialized:
            self._initialized = True
            try:
                import winrt.windows.media.ocr as win_ocr
                self._winrt_engine = win_ocr.OcrEngine.try_create_from_user_profile_languages()
                if self._winrt_engine:
                    logger.info("Windows Native WinRT OCR engine initialized successfully.")
            except Exception as e:
                logger.warning(f"Windows Native OCR unavailable: {e}. Using OpenCV visual fallback.")
                self._winrt_engine = None
        return self._winrt_engine

    def extract_text_and_boxes(self, pil_image: Image.Image) -> List[OCRLine]:
        """
        Extracts visible text and bounding boxes from an in-memory PIL image.
        """
        engine = self._get_winrt_engine()
        if engine is not None:
            try:
                return self._extract_via_winrt(engine, pil_image)
            except Exception as e:
                logger.debug(f"WinRT OCR runtime error ({e}) — falling back to OpenCV visual detector.")

        return self._extract_via_opencv_fallback(pil_image)

    def _extract_via_winrt(self, engine, pil_image: Image.Image) -> List[OCRLine]:
        """Runs Windows Media OCR on in-memory SoftwareBitmap synchronously (no asyncio loop conflicts)."""
        import time
        import winrt.windows.graphics.imaging as imaging
        import winrt.windows.security.cryptography as crypto
        from winrt.windows.foundation import AsyncStatus

        # Convert PIL Image to RGBA in-memory bytes
        rgba_img = pil_image.convert("RGBA")
        width, height = rgba_img.size
        raw_bytes = rgba_img.tobytes()

        # Create WinRT SoftwareBitmap from buffer in memory
        ibuffer = crypto.CryptographicBuffer.create_from_byte_array(raw_bytes)
        bitmap = imaging.SoftwareBitmap.create_copy_from_buffer(
            ibuffer,
            imaging.BitmapPixelFormat.RGBA8,
            width,
            height,
            imaging.BitmapAlphaMode.PREMULTIPLIED,
        )

        # Poll WinRT IAsyncOperation directly — works inside OR outside asyncio event loops
        op = engine.recognize_async(bitmap)
        deadline = time.monotonic() + 4.0
        while op.status == AsyncStatus.STARTED:
            if time.monotonic() > deadline:
                try:
                    op.cancel()
                except Exception:
                    pass
                raise TimeoutError("WinRT OCR timed out")
            time.sleep(0.01)
        if op.status != AsyncStatus.COMPLETED:
            raise RuntimeError(f"WinRT OCR did not complete: status={op.status}")
        ocr_result = op.get_results()

        lines: List[OCRLine] = []
        for line in ocr_result.lines:
            words: List[OCRWord] = []
            for word in line.words:
                rect = word.bounding_rect
                words.append(OCRWord(
                    text=word.text,
                    left=int(rect.x),
                    top=int(rect.y),
                    width=int(rect.width),
                    height=int(rect.height),
                ))

            line_text = " ".join([w.text for w in words]).strip()
            if words:
                min_x = min(w.left for w in words)
                min_y = min(w.top for w in words)
                max_x = max(w.left + w.width for w in words)
                max_y = max(w.top + w.height for w in words)
                lines.append(OCRLine(
                    text=line_text,
                    left=min_x,
                    top=min_y,
                    width=max_x - min_x,
                    height=max_y - min_y,
                    words=words,
                ))

        return lines

    def _extract_via_opencv_fallback(self, pil_image: Image.Image) -> List[OCRLine]:
        """
        Lightweight OpenCV morphological text line candidate detector.
        Identifies compact text clusters and high-contrast word boxes.
        """
        import cv2

        rgb = np.array(pil_image)
        gray = cv2.cvtColor(rgb, cv2.COLOR_RGB2GRAY)

        # Morphological filter tuned for text horizontal grouping
        kernel = cv2.getStructuringElement(cv2.MORPH_RECT, (15, 3))
        grad = cv2.morphologyEx(gray, cv2.MORPH_GRADIENT, kernel)
        _, thresh = cv2.threshold(grad, 0, 255, cv2.THRESH_BINARY | cv2.THRESH_OTSU)

        contours, _ = cv2.findContours(thresh, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)

        lines: List[OCRLine] = []
        for c in contours:
            x, y, w, h = cv2.boundingRect(c)
            # Filter typical text bounding boxes (height 8-60px, width >= 15px)
            if 8 <= h <= 60 and w >= 15:
                lines.append(OCRLine(
                    text="[Visual Text Region]",
                    left=int(x),
                    top=int(y),
                    width=int(w),
                    height=int(h),
                    words=[OCRWord(
                        text="[Visual Text Region]",
                        left=int(x),
                        top=int(y),
                        width=int(w),
                        height=int(h),
                    )],
                ))

        return lines

    def find_text_bounds(
        self,
        query: str,
        lines: List[OCRLine],
        min_fuzzy_score: float = 0.56,
    ) -> Optional[Tuple[int, int, int, int]]:
        match = self.find_text_match(query, lines, min_fuzzy_score=min_fuzzy_score)
        if not match:
            return None
        return match["bounds"]

    def find_text_match(
        self,
        query: str,
        lines: List[OCRLine],
        min_fuzzy_score: float = 0.56,
    ) -> Optional[dict]:
        """
        Searches detected OCR lines for exact, substring, OR fuzzy/token match
        (handles STT errors like 'om pa wapa' -> 'O.M - FA FA FA Official Video Song').
        Returns {"bounds": (left, top, width, height), "text": str, "score": float, "match_type": str}.
        """
        import difflib
        import re

        clean_query = re.sub(r"[^a-z0-9\s]", " ", (query or "").lower())
        clean_query = re.sub(r"\s+", " ", clean_query).strip()
        if not clean_query or not lines:
            return None

        # 1. Exact match on full line
        for line in lines:
            norm_line = re.sub(r"[^a-z0-9\s]", " ", line.text.lower())
            norm_line = re.sub(r"\s+", " ", norm_line).strip()
            if clean_query == norm_line:
                return {"bounds": (line.left, line.top, line.width, line.height), "text": line.text, "score": 1.0, "match_type": "exact"}

        # 2. Substring match on line (prefer exact matching word when single token)
        for line in lines:
            norm_line = re.sub(r"[^a-z0-9\s]", " ", line.text.lower())
            norm_line = re.sub(r"\s+", " ", norm_line).strip()
            if clean_query in norm_line:
                if " " not in clean_query:
                    for word in line.words:
                        nw = re.sub(r"[^a-z0-9]", "", word.text.lower())
                        if clean_query == nw:
                            return {"bounds": (word.left, word.top, word.width, word.height), "text": word.text, "score": 0.98, "match_type": "word"}
                return {"bounds": (line.left, line.top, line.width, line.height), "text": line.text, "score": 0.94, "match_type": "substring"}

        # 3. Fuzzy token + sliding-window SequenceMatcher match for voice STT errors
        q_tokens = [t for t in clean_query.split() if len(t) >= 2]
        if not q_tokens:
            return None
        q_compact = "".join(q_tokens)

        best_score = 0.0
        best_line: Optional[OCRLine] = None
        for line in lines:
            norm_line = re.sub(r"[^a-z0-9\s]", " ", line.text.lower())
            l_tokens = [t for t in norm_line.split() if len(t) >= 1]
            if not l_tokens:
                continue
            tok_scores = [
                max((difflib.SequenceMatcher(None, qt, lt).ratio() for lt in l_tokens), default=0.0)
                for qt in q_tokens
            ]
            avg_tok = sum(tok_scores) / len(tok_scores)

            line_compact = "".join(l_tokens)
            win_len = max(len(q_compact), 4)
            best_win = difflib.SequenceMatcher(None, q_compact, line_compact).ratio()
            if len(line_compact) > win_len:
                step = max(1, win_len // 3)
                for i in range(0, len(line_compact) - win_len + 1, step):
                    seg = line_compact[i : i + win_len + 2]
                    r = difflib.SequenceMatcher(None, q_compact, seg).ratio()
                    if r > best_win:
                        best_win = r

            score = max(avg_tok * 0.92, best_win)
            exact_hits = sum(1 for qt in q_tokens if qt in l_tokens)
            if exact_hits:
                score += 0.08 * (exact_hits / len(q_tokens))

            if score > best_score:
                best_score = score
                best_line = line

        if best_line and best_score >= min_fuzzy_score:
            logger.info("Fuzzy OCR matched %r -> %r (score=%.2f)", query, best_line.text, best_score)
            return {"bounds": (best_line.left, best_line.top, best_line.width, best_line.height), "text": best_line.text, "score": round(min(best_score, 1.0), 3), "match_type": "fuzzy"}

        return None


ocr_engine = OCREngine()

