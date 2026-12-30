"""
Configuration module for AI Voice Commander.
Loads settings from environment variables and local .env file.
Secrets and credentials are never hardcoded or written to disk.
"""
import os
from pathlib import Path
from pydantic import BaseModel, Field
from dotenv import load_dotenv

# Load .env if present in root or config dir
env_path = Path(__file__).resolve().parent.parent / ".env"
if env_path.exists():
    load_dotenv(dotenv_path=env_path)
else:
    load_dotenv()


def _env_bool(key: str, default: bool) -> bool:
    val = os.getenv(key)
    if val is None:
        return default
    return val.strip().lower() in ("1", "true", "yes", "on")


def _env_float(key: str, default: float) -> float:
    val = os.getenv(key)
    if val is None:
        return default
    try:
        return float(val)
    except ValueError:
        return default


def _env_int(key: str, default: int) -> int:
    val = os.getenv(key)
    if val is None:
        return default
    try:
        return int(val)
    except ValueError:
        return default


class VoiceSettings(BaseModel):
    wake_phrase: str = Field(
        default_factory=lambda: os.getenv("WAKE_PHRASE", "Hey Commander"),
        description="Configurable local wake phrase",
    )
    enabled: bool = Field(
        default_factory=lambda: _env_bool("VOICE_ENABLED", True),
        description="Continuous listening switch",
    )
    sample_rate: int = 16000
    silence_threshold_sec: float = Field(
        default_factory=lambda: _env_float("SILENCE_THRESHOLD_SEC", 0.65)
    )
    speech_model_size: str = Field(
        default_factory=lambda: os.getenv("SPEECH_MODEL_SIZE", "tiny.en")
    )
    tts_rate: int = 180
    tts_volume: float = 0.9
    tts_enabled: bool = Field(
        default_factory=lambda: _env_bool("TTS_ENABLED", False),
        description="Speak replies aloud via TTS (False = quiet action-only mode, prevents self-echo)",
    )


class PerceptionSettings(BaseModel):
    max_screen_staleness_sec: float = Field(
        default_factory=lambda: _env_float("COORDINATE_FRESHNESS_SEC", 5.0)
    )
    preview_quality: int = 70
    capture_cursor: bool = False
    max_dimension: int = 1920


class SafetySettings(BaseModel):
    require_approval_for_high_risk: bool = Field(
        default_factory=lambda: _env_bool("REQUIRE_APPROVAL_HIGH_RISK", True)
    )
    approval_timeout_sec: float = 30.0
    allow_clipboard_paste: bool = True
    emergency_stop_key: str = "esc"


class ReasoningSettings(BaseModel):
    provider: str = Field(
        default_factory=lambda: os.getenv("REASONING_PROVIDER", "gemini"),
        description="AI reasoning provider (gemini, mock, local)",
    )
    gemini_api_key: str = Field(default_factory=lambda: os.getenv("GEMINI_API_KEY", ""))
    gemini_model: str = Field(
        default_factory=lambda: os.getenv("GEMINI_MODEL", "gemini-3.1-flash-lite")
    )
    temperature: float = Field(
        default_factory=lambda: _env_float("TEMPERATURE", 0.2)
    )
    max_tokens: int = 1024


class AppConfig(BaseModel):
    app_name: str = Field(default_factory=lambda: os.getenv("APP_NAME", "AI Voice Commander"))
    version: str = Field(default_factory=lambda: os.getenv("VERSION", "1.0.0"))
    host: str = Field(default_factory=lambda: os.getenv("HOST", "0.0.0.0"))
    port: int = Field(default_factory=lambda: _env_int("PORT", 8000))
    voice: VoiceSettings = Field(default_factory=VoiceSettings)
    perception: PerceptionSettings = Field(default_factory=PerceptionSettings)
    safety: SafetySettings = Field(default_factory=SafetySettings)
    reasoning: ReasoningSettings = Field(default_factory=ReasoningSettings)


config = AppConfig()

