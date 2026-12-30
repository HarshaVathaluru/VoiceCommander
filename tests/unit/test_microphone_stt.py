import asyncio
import numpy as np
import pytest

from backend.voice.speech_to_text import stt_mgr, _float32_to_wav_bytes
from backend.voice.event_bus import event_bus, VoiceEvent
from backend.voice.microphone import list_input_devices, MicrophoneCapture


def test_float32_to_wav_bytes_in_memory():
    audio = np.full(1600, 0.5, dtype=np.float32)  # 0.1s at 16kHz
    wav_bytes = _float32_to_wav_bytes(audio, sample_rate=16000)
    assert len(wav_bytes) > 44  # WAV header is 44 bytes
    assert wav_bytes.startswith(b"RIFF")
    assert b"WAVE" in wav_bytes[:12]


def test_stt_transcribe_empty_audio_returns_empty():
    assert stt_mgr.transcribe_bytes(b"") == ""
    res = stt_mgr.transcribe_float32(np.zeros(0, dtype=np.float32))
    assert res.text == ""


def test_mic_devices_enumeration_does_not_crash():
    devices = list_input_devices()
    assert isinstance(devices, list)


def test_event_bus_publish_and_subscribe():
    loop = asyncio.new_event_loop()
    try:
        q = event_bus.subscribe(loop)
        event_bus.publish(VoiceEvent.MIC_LEVEL, {"level_dbfs": -25.5})

        # Run loop briefly to deliver the scheduled item
        async def fetch():
            return await q.get()

        msg = loop.run_until_complete(fetch())
        assert msg["event"] == "mic_level"
        assert msg["data"]["level_dbfs"] == -25.5
    finally:
        event_bus.unsubscribe(q)
        loop.close()

