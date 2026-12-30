import time
import pytest
import numpy as np
from PIL import Image, ImageDraw

from backend.perception.screen_capture import screen_capture_mgr, get_system_dpi_scale
from backend.perception.visual_processor import visual_processor
from backend.perception.ocr_engine import ocr_engine, OCRLine, OCRWord
from backend.perception.uia_inspector import uia_inspector


def test_system_dpi_scale_returns_positive_float():
    scale = get_system_dpi_scale()
    assert isinstance(scale, float)
    assert scale >= 1.0


def test_monitor_enumeration():
    monitors = screen_capture_mgr.get_available_monitors()
    assert isinstance(monitors, list)
    assert len(monitors) >= 1
    m = monitors[0]
    assert "index" in m
    assert "width" in m and m["width"] > 0
    assert "height" in m and m["height"] > 0
    assert "dpi_scale" in m


def test_in_memory_capture_freshness():
    res = screen_capture_mgr.capture_screen_in_memory()
    assert res is not None
    assert "timestamp" in res
    assert "base64_jpeg" in res
    assert res["base64_jpeg"].startswith("data:image/jpeg;base64,")
    assert res["width"] > 0 and res["height"] > 0
    assert screen_capture_mgr.get_freshness_age() < 2.0


def test_region_crop_extraction_in_memory():
    # Capture fresh screen
    screen_capture_mgr.capture_screen_in_memory()
    crop_b64 = screen_capture_mgr.get_region_crop_base64({"left": 10, "top": 10, "width": 100, "height": 50})
    assert crop_b64 is not None
    assert crop_b64.startswith("data:image/jpeg;base64,")


def test_ocr_engine_search_text_bounds():
    words = [
        OCRWord(text="File", left=20, top=10, width=40, height=20),
        OCRWord(text="Edit", left=70, top=10, width=40, height=20),
        OCRWord(text="View", left=120, top=10, width=40, height=20),
    ]
    line = OCRLine(text="File Edit View", left=20, top=10, width=140, height=20, words=words)

    # Search for "Edit"
    bounds = ocr_engine.find_text_bounds("Edit", [line])
    assert bounds is not None
    assert bounds[0] == 70  # left = 70
    assert bounds[1] == 10  # top = 10

    # Search non-existent
    assert ocr_engine.find_text_bounds("NonExistentButton", [line]) is None


def test_visual_processor_extract_and_overlay():
    # Create synthetic test image with button shapes
    img = Image.new("RGB", (600, 400), color=(40, 40, 40))
    draw = ImageDraw.Draw(img)
    # Draw button 1
    draw.rectangle([50, 50, 150, 90], fill=(80, 80, 80), outline=(200, 200, 200), width=2)
    # Draw button 2
    draw.rectangle([200, 50, 350, 90], fill=(80, 80, 80), outline=(200, 200, 200), width=2)

    regions = visual_processor.extract_interactive_regions(img)
    assert isinstance(regions, list)
    assert len(regions) >= 1

    # Render bounding boxes overlay
    overlay_b64 = visual_processor.render_bounding_boxes_overlay_base64(img, regions)
    assert overlay_b64.startswith("data:image/jpeg;base64,")


def test_multi_modal_target_resolution():
    img = Image.new("RGB", (800, 600), color=(30, 30, 30))
    draw = ImageDraw.Draw(img)
    # Top region
    draw.rectangle([300, 50, 500, 100], fill=(70, 70, 70), outline=(255, 255, 255), width=2)
    # Center region
    draw.rectangle([350, 260, 450, 320], fill=(70, 70, 70), outline=(255, 255, 255), width=2)

    regions = visual_processor.extract_interactive_regions(img)

    # Resolve "center button"
    target_center = visual_processor.find_target_region("center button", regions, (800, 600), img)
    assert target_center is not None

    # Resolve "top element"
    target_top = visual_processor.find_target_region("top element", regions, (800, 600), img)
    assert target_top is not None
    assert target_top["center_y"] < 200

