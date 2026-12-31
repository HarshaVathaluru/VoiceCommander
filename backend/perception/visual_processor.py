"""
Visual processing module.
Processes in-memory frames using OpenCV to extract candidate interactive regions,
contours, bounding boxes, and generates visual overlays with OCR and UIA correlation.

NEVER writes images to disk.
"""

from __future__ import annotations

import base64
import io
import logging
from typing import Any, Dict, List, Optional, Tuple

import cv2
import numpy as np
from PIL import Image

from .ocr_engine import ocr_engine, OCRLine
from .uia_inspector import uia_inspector

logger = logging.getLogger(__name__)


class VisualProcessor:
    def __init__(self):
        pass

    def extract_interactive_regions(self, pil_image: Image.Image) -> List[Dict[str, Any]]:
        """
        Analyzes the screen frame in memory using OpenCV to locate clickable
        controls, buttons, inputs, and window regions.
        """
        rgb_array = np.array(pil_image)
        bgr_array = cv2.cvtColor(rgb_array, cv2.COLOR_RGB2BGR)
        gray = cv2.cvtColor(bgr_array, cv2.COLOR_BGR2GRAY)

        # Morphological gradient to detect sharp element edges and button borders
        kernel = cv2.getStructuringElement(cv2.MORPH_RECT, (5, 5))
        gradient = cv2.morphologyEx(gray, cv2.MORPH_GRADIENT, kernel)
        _, thresh = cv2.threshold(gradient, 40, 255, cv2.THRESH_BINARY)

        contours, _ = cv2.findContours(thresh, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)

        regions = []
        img_h, img_w = gray.shape
        min_area = 200
        max_area = (img_w * img_h) * 0.8

        for c in contours:
            area = cv2.contourArea(c)
            if min_area < area < max_area:
                x, y, w, h = cv2.boundingRect(c)
                # Filter out extreme aspect ratios
                if 12 <= h <= 400 and 20 <= w <= 800:
                    aspect_ratio = float(w) / max(1, h)
                    elem_type = "BUTTON" if 1.5 <= aspect_ratio <= 6.0 and h <= 50 else "INPUT" if aspect_ratio > 4.0 else "CONTAINER"
                    regions.append({
                        "type": elem_type,
                        "left": int(x),
                        "top": int(y),
                        "width": int(w),
                        "height": int(h),
                        "center_x": int(x + w / 2),
                        "center_y": int(y + h / 2),
                        "area": float(area),
                    })

        return regions

    def get_full_screen_elements(self, pil_image: Image.Image) -> Dict[str, Any]:
        """
        Combines Visual contours, Windows UI Automation metadata, and OCR text
        into a unified perception map of the screen.
        """
        ocr_lines = ocr_engine.extract_text_and_boxes(pil_image)
        visual_regions = self.extract_interactive_regions(pil_image)
        active_window = uia_inspector.get_active_window_info()

        elements = []

        # 1. Add OCR text elements
        for line in ocr_lines:
            elements.append({
                "type": "TEXT",
                "text": line.text,
                "left": line.left,
                "top": line.top,
                "width": line.width,
                "height": line.height,
                "center_x": line.left + line.width // 2,
                "center_y": line.top + line.height // 2,
                "confidence": 0.95,
            })

        # 2. Add visual interactive controls
        for r in visual_regions:
            elements.append({
                "type": r["type"],
                "text": "",
                "left": r["left"],
                "top": r["top"],
                "width": r["width"],
                "height": r["height"],
                "center_x": r["center_x"],
                "center_y": r["center_y"],
                "confidence": 0.85,
            })

        return {
            "active_window": active_window,
            "elements": elements,
            "element_count": len(elements),
            "text_count": len(ocr_lines),
        }

    def render_bounding_boxes_overlay_base64(
        self,
        pil_image: Image.Image,
        elements: Optional[List[Dict[str, Any]]] = None,
    ) -> str:
        """
        Draws colored bounding boxes over detected interactive elements and text
        directly in memory and returns a base64 JPEG data URL for live preview.
        """
        if elements is None:
            elements_map = self.get_full_screen_elements(pil_image)
            elements = elements_map["elements"]

        img_bgr = cv2.cvtColor(np.array(pil_image), cv2.COLOR_RGB2BGR)

        colors = {
            "BUTTON": (50, 205, 50),     # Lime green
            "INPUT": (255, 165, 0),      # Cyan/Orange
            "TEXT": (255, 255, 0),       # Yellow
            "CONTAINER": (180, 105, 255),# Pink
        }

        for elem in elements[:100]:  # Limit overlay to top 100 elements to keep view clean
            x, y, w, h = elem["left"], elem["top"], elem["width"], elem["height"]
            etype = elem.get("type", "BUTTON")
            color = colors.get(etype, (0, 255, 255))

            # Draw rectangle
            cv2.rectangle(img_bgr, (x, y), (x + w, y + h), color, 1)

            # Draw small tag label if text or button
            tag = elem.get("text") or etype
            if tag and len(tag) > 0:
                short_tag = tag[:18]
                cv2.putText(
                    img_bgr,
                    short_tag,
                    (x, max(12, y - 4)),
                    cv2.FONT_HERSHEY_SIMPLEX,
                    0.35,
                    color,
                    1,
                    cv2.LINE_AA,
                )

        # Encode to JPEG in memory
        _, encoded_buf = cv2.imencode(".jpg", img_bgr, [int(cv2.IMWRITE_JPEG_QUALITY), 75])
        b64 = base64.b64encode(encoded_buf.tobytes()).decode("ascii")
        return f"data:image/jpeg;base64,{b64}"

    def find_target_region(
        self,
        target_description: str,
        regions: List[Dict[str, Any]],
        screen_size: Tuple[int, int],
        pil_image: Optional[Image.Image] = None,
        window_bounds: Optional[Dict[str, Any]] = None,
        window_title: str = "",
        ordinal: Optional[int] = None,
    ) -> Optional[Dict[str, Any]]:
        """
        Multi-modal spatial & textual target resolver:
        1. Excludes Windows taskbar unless user explicitly asks for it.
        2. Handles ordinal result clicks ("first song", "first video", "second result", "first product")
           strictly inside the browser content area, skipping Sponsored/Ad cards on YouTube/shopping sites.
        3. Checks OCR for exact or partial text match.
        4. Checks spatial keywords (center, top, bottom).
        5. Returns None instead of blindly clicking regions[0] (bottom-right taskbar clock!).
        """
        import re

        desc = (target_description or "").lower().strip()
        w, h = screen_size
        tlow = (window_title or "").lower()

        # Protect Windows taskbar (bottom strip) unless explicitly requested
        allow_taskbar = any(k in desc for k in ("taskbar", "clock", "date", "time", "notification", "system tray", "tray"))
        taskbar_top = h - 56 if not allow_taskbar else h
        safe_regions = [r for r in regions if r["center_y"] < taskbar_top]

        # Extract OCR once if image available
        ocr_lines = ocr_engine.extract_text_and_boxes(pil_image) if pil_image is not None else []
        if not allow_taskbar and ocr_lines:
            ocr_lines = [ln for ln in ocr_lines if (ln.top + ln.height // 2) < taskbar_top]

        # Detect ordinal target ("first", "second", "third", "1st", "2nd", ...)
        ord_map = {"first": 1, "1st": 1, "one": 1, "second": 2, "2nd": 2, "third": 3, "3rd": 3, "fourth": 4, "4th": 4, "fifth": 5, "5th": 5}
        if ordinal is None:
            for word, idx in ord_map.items():
                if re.search(rf"\b{word}\b", desc):
                    ordinal = idx
                    break

        # Strip descriptive filler words to isolate the real visible title/name for OCR fuzzy matching
        _filler_click_words = {
            "first", "1st", "second", "2nd", "third", "3rd", "fourth", "4th", "fifth", "5th",
            "the", "a", "an", "visible", "visual", "shown", "song", "video", "track", "title",
            "lyrics", "lyric", "official", "named", "called", "with", "that", "says", "saying",
            "result", "item", "product", "link", "one", "button", "click", "on", "in", "from",
        }
        title_query_tokens = [t for t in re.findall(r"[a-z0-9]+", desc) if t not in _filler_click_words]
        title_query = " ".join(title_query_tokens).strip()

        is_result_item = ordinal is not None and (
            any(k in desc for k in ("song", "video", "result", "item", "product", "track", "movie", "link", "thumbnail", "card"))
            or desc.strip() in ("first", "1st", "second", "2nd", "third", "3rd", "fourth", "4th", "the first", "first one")
        )

        # Compute browser content bounds once (protects toolbar, left rail, filter chips, right sidebar, taskbar)
        win_l = int((window_bounds or {}).get("left", 0) or 0)
        win_t = int((window_bounds or {}).get("top", 0) or 0)
        win_w = int((window_bounds or {}).get("width", w) or w)
        win_h = int((window_bounds or {}).get("height", h) or h)
        win_r = min(w, win_l + win_w)
        win_b = min(taskbar_top, win_t + win_h)
        is_youtube = "youtube" in tlow
        content_l = win_l + (80 if is_youtube else 24)
        content_r = win_r - 20
        content_t = win_t + (248 if is_youtube else 145)
        content_b = win_b - 12

        # Identify y-bands containing "Sponsored" / "Ad" / "Learn more" badges so BOTH fuzzy & ordinal clicks skip ads!
        ad_bands: List[Tuple[int, int]] = []
        for ln in ocr_lines:
            txt = (ln.text or "").lower()
            if "sponsored" in txt or "promoted" in txt or re.search(r"\b(?:learn\s+more|visit\s+site|shop\s+now|install\s+now|sign\s+up)\b", txt):
                ad_bands.append((max(content_t, ln.top - 180), min(content_b, ln.top + ln.height + 80)))

        def in_ad_band(cy: int) -> bool:
            return any(top_y <= cy <= bot_y for top_y, bot_y in ad_bands)

        content_ocr_lines = [
            ln for ln in ocr_lines
            if ln.left >= content_l - 20
            and ln.left < content_r
            and (ln.top + ln.height // 2) <= content_b
            and (ln.top + ln.height // 2) >= (win_t + 120 if not is_result_item else content_t)
            and not (is_result_item and in_ad_band(ln.top + ln.height // 2))
        ] if ocr_lines else []

        # 0. Strict handling for "skip" / "skip ad" / "skip ads" (NEVER click own chat bubble or unrelated text!)
        if desc in ("skip", "skip ad", "skip ads", "skip button"):
            skip_candidates = []
            for ln in ocr_lines:
                raw_t = (ln.text or "").strip()
                low_t = raw_t.lower()
                if "skip" not in low_t:
                    continue
                # Ignore chat transcript lines like "Click on Skip." or long sentences
                if len(low_t) > 16 or any(bad in low_t for bad in ("click on", "clicked", "commander", "performed", "voice")):
                    continue
                if not re.match(r"^(?:skip(?:\s+ads?)?|skip\s*[>|⏭▸▶\]]*)$", re.sub(r"[^a-z0-9\s>|]", "", low_t).strip()):
                    continue
                if ln.left >= win_l and ln.left < win_r and (ln.top + ln.height // 2) < win_b:
                    skip_candidates.append(ln)
            if skip_candidates:
                # Prefer bottom-rightmost "Skip" / "Skip Ad" button inside the video player
                skip_candidates.sort(key=lambda ln: (ln.left + ln.width, ln.top), reverse=True)
                chosen_ln = skip_candidates[0]
                return {
                    "left": chosen_ln.left,
                    "top": chosen_ln.top,
                    "width": chosen_ln.width,
                    "height": chosen_ln.height,
                    "center_x": chosen_ln.left + chosen_ln.width // 2,
                    "center_y": chosen_ln.top + chosen_ln.height // 2,
                    "source": "ocr_exact_skip",
                    "matched_text": chosen_ln.text,
                    "match_score": 1.0,
                }
            return None

        # 1. Exact/substring/fuzzy OCR match (handles "first visual song om pa wapa lyrics" -> "O.M - FA FA FA...")
        if title_query and ocr_lines:
            search_pool = content_ocr_lines if (is_youtube or window_bounds) and content_ocr_lines else ocr_lines
            match = ocr_engine.find_text_match(title_query, search_pool, min_fuzzy_score=0.58)
            if match:
                bx, by, bw, bh = match["bounds"]
                return {
                    "left": bx,
                    "top": by,
                    "width": bw,
                    "height": bh,
                    "center_x": bx + bw // 2,
                    "center_y": by + bh // 2,
                    "source": "ocr_fuzzy" if match["match_type"] == "fuzzy" else "ocr",
                    "matched_text": match["text"],
                    "match_score": match["score"],
                }

        # Fallback exact/fuzzy on raw desc for non-result targets (like "Add to cart", "Login", "Submit")
        if not is_result_item and ocr_lines and desc:
            match = ocr_engine.find_text_match(desc, ocr_lines, min_fuzzy_score=0.72)
            if match:
                bx, by, bw, bh = match["bounds"]
                return {
                    "left": bx,
                    "top": by,
                    "width": bw,
                    "height": bh,
                    "center_x": bx + bw // 2,
                    "center_y": by + bh // 2,
                    "source": "ocr_fuzzy" if match["match_type"] == "fuzzy" else "ocr",
                    "matched_text": match["text"],
                    "match_score": match["score"],
                }

        # 2. Positional/ordinal result clicking (e.g. YouTube "first song", Flipkart "first product")
        if is_result_item:
            # Strategy A: Look at large thumbnail/card regions (sorted top-to-bottom)
            thumb_candidates = [
                r for r in safe_regions
                if r["left"] >= content_l - 20
                and r["left"] + r["width"] <= content_r + 20
                and r["center_y"] >= content_t
                and r["center_y"] <= content_b
                and r["width"] >= 140
                and r["height"] >= 70
                and not in_ad_band(r["center_y"])
            ]
            # Sort strictly top-to-bottom, then left-to-right
            thumb_candidates.sort(key=lambda r: (r["top"], r["left"]))

            # Deduplicate overlapping boxes belonging to the same card row (within 90px vertically)
            card_rows: List[Dict[str, Any]] = []
            for cand in thumb_candidates:
                if not card_rows or abs(cand["center_y"] - card_rows[-1]["center_y"]) > 90:
                    card_rows.append(cand)
                elif cand["area"] > card_rows[-1]["area"]:
                    card_rows[-1] = cand

            target_idx = max(0, (ordinal or 1) - 1)
            if target_idx < len(card_rows):
                chosen = dict(card_rows[target_idx])
                chosen["source"] = "ordinal_thumbnail"
                return chosen

            # Strategy B: Look at OCR video/product title lines in the main results area
            skip_ui = {
                "all", "shorts", "unwatched", "watched", "videos", "recently uploaded",
                "live", "filters", "watch", "learn more", "sponsored", "search", "create",
                "home", "subscriptions", "you", "music", "mixes", "telugu cinema", "telugu cinana",
                "custom feed", "new to you", "gaming", "news", "podcasts",
            }
            title_lines = [
                ln for ln in ocr_lines
                if ln.left >= content_l
                and ln.left < content_r
                and (ln.left + ln.width) <= content_r + 40
                and (ln.top + ln.height // 2) >= content_t
                and (ln.top + ln.height // 2) <= content_b
                and len((ln.text or "").strip()) >= 14
                and (ln.text or "").strip().lower() not in skip_ui
                and not in_ad_band(ln.top + ln.height // 2)
                and not re.match(r"^\d+[\.,]?\d*[kmb]?\s*(views?|days?|weeks?|months?|years?)", (ln.text or "").strip().lower())
            ]
            title_lines.sort(key=lambda ln: (ln.top, ln.left))

            title_rows: List[OCRLine] = []
            for ln in title_lines:
                if not title_rows or abs((ln.top + ln.height // 2) - (title_rows[-1].top + title_rows[-1].height // 2)) > 95:
                    title_rows.append(ln)

            if target_idx < len(title_rows):
                ln = title_rows[target_idx]
                return {
                    "left": ln.left,
                    "top": ln.top,
                    "width": ln.width,
                    "height": ln.height,
                    "center_x": ln.left + ln.width // 2,
                    "center_y": ln.top + ln.height // 2,
                    "source": "ordinal_ocr",
                    "matched_text": ln.text,
                }

            return None

        # 3. Spatial qualifiers (strictly excluding taskbar)
        if "center" in desc or "middle" in desc:
            cx, cy = w // 2, h // 2
            sorted_by_dist = sorted(
                safe_regions,
                key=lambda r: (r["center_x"] - cx) ** 2 + (r["center_y"] - cy) ** 2,
            )
            return sorted_by_dist[0] if sorted_by_dist else None

        if "top" in desc or "upper" in desc:
            top_regions = [r for r in safe_regions if r["center_y"] < h * 0.3]
            top_regions.sort(key=lambda r: (r["top"], r["left"]))
            return top_regions[0] if top_regions else None

        if "bottom" in desc or "lower" in desc:
            bottom_regions = [r for r in safe_regions if h * 0.65 < r["center_y"] < taskbar_top]
            bottom_regions.sort(key=lambda r: (r["top"], r["left"]))
            return bottom_regions[0] if bottom_regions else None

        # Never blindly click regions[0] (OpenCV returns bottom-right taskbar clock first!)
        return None


visual_processor = VisualProcessor()
