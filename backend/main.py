"""
AI Voice Commander Backend Orchestrator.
FastAPI Application Entry Point.
"""

import logging
import os
from contextlib import asynccontextmanager

from fastapi import FastAPI
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse
from fastapi.staticfiles import StaticFiles
import uvicorn

from .config import config
from .api import router
from .perception import screen_capture_mgr

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
)
logger = logging.getLogger("VoiceCommander")


@asynccontextmanager
async def lifespan(app: FastAPI):
    logger.info("Initializing AI Voice Commander Backend …")

    # --- Screen perception ---
    try:
        screen_capture_mgr.capture_screen_in_memory()
        logger.info("Screen perception initialised.")
    except Exception as exc:
        logger.warning("Screen capture warning at startup: %s", exc)

    # --- Voice loop (Milestone 2) ---
    voice_loop = None
    try:
        from .voice.voice_loop import voice_loop as _vl
        voice_loop = _vl
        if config.voice.enabled:
            voice_loop.start()
            logger.info("Voice loop started.")
        else:
            logger.info("Voice disabled in config — voice loop not started.")
    except Exception as exc:
        logger.warning("Voice loop startup warning: %s", exc)

    # --- Whisper model pre-load (optional, background) ---
    try:
        from .voice.speech_to_text import stt_mgr
        import threading
        threading.Thread(target=stt_mgr.preload, daemon=True, name="WhisperPreload").start()
    except Exception:
        pass

    # --- Pre-warm installed Windows StartApps cache in background (zero blocking on first command) ---
    try:
        from .computer.window_controller import list_installed_app_names
        import threading
        threading.Thread(target=list_installed_app_names, args=(150,), daemon=True, name="StartAppsPrewarm").start()
    except Exception:
        pass

    yield  # ← application runs here

    # --- Shutdown ---
    logger.info("Shutting down AI Voice Commander Backend …")
    if voice_loop:
        try:
            voice_loop.stop()
        except Exception as exc:
            logger.warning("Voice loop shutdown error: %s", exc)
    screen_capture_mgr.close()


app = FastAPI(
    title=config.app_name,
    version=config.version,
    lifespan=lifespan,
)

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=False,
    allow_methods=["*"],
    allow_headers=["*"],
    allow_private_network=True,
)

# API routes must be included before static fallback
app.include_router(router)

# Mount frontend production build if available
frontend_dist = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "dist", "frontend"))
assets_dir = os.path.join(frontend_dist, "assets")

if os.path.exists(assets_dir):
    app.mount("/assets", StaticFiles(directory=assets_dir), name="assets")

@app.get("/")
def serve_index():
    index_file = os.path.join(frontend_dist, "index.html")
    if os.path.exists(index_file):
        return FileResponse(
            index_file,
            headers={"Cache-Control": "no-store, no-cache, must-revalidate, max-age=0"},
        )
    return {
        "status": "RUNNING",
        "app_name": config.app_name,
        "message": "AI Voice Commander API active. Build frontend with 'npm run build:frontend' to view dashboard.",
    }

@app.get("/{full_path:path}")
def catch_all(full_path: str):
    # Only fallback to index.html if not an API route
    if not full_path.startswith("api") and not full_path.startswith("ws"):
        # Serve real static files inside dist/frontend (e.g. manifest.webmanifest, favicon, icons)
        if full_path:
            dist_real = os.path.realpath(frontend_dist)
            candidate = os.path.realpath(os.path.join(frontend_dist, full_path))
            if candidate.startswith(dist_real + os.sep) and os.path.isfile(candidate):
                media_type = "application/manifest+json" if candidate.endswith(".webmanifest") else None
                return FileResponse(candidate, media_type=media_type)
        index_file = os.path.join(frontend_dist, "index.html")
        if os.path.exists(index_file):
            return FileResponse(
                index_file,
                headers={"Cache-Control": "no-store, no-cache, must-revalidate, max-age=0"},
            )
    return {"detail": "Not Found"}


def start():
    uvicorn.run("backend.main:app", host=config.host, port=config.port, reload=False)


if __name__ == "__main__":
    start()
