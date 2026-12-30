import pytest
import numpy as np
from backend.voice.microphone import AudioFrame, _rms_dbfs
from backend.voice.vad import VoiceActivityDetector, UtteranceBuffer, VADState


def test_rms_dbfs_calculation():
    # True zero is -100 dBFS
    silence = np.zeros(480, dtype=np.float32)
    assert _rms_dbfs(silence) == -100.0

    # Full scale sine/square wave (amplitude 1.0)
    full_scale = np.ones(480, dtype=np.float32)
    assert abs(_rms_dbfs(full_scale) - 0.0) < 0.1


def test_utterance_buffer_pcm_conversion():
    buf = UtteranceBuffer()
    assert buf.frame_count == 0
    assert buf.to_pcm_bytes() == b""

    # Add 2 frames of 480 samples each
    frame1 = AudioFrame(data=np.full(480, 0.5, dtype=np.float32), rms_dbfs=-6.0)
    frame2 = AudioFrame(data=np.full(480, -0.5, dtype=np.float32), rms_dbfs=-6.0)
    buf.add(frame1)
    buf.add(frame2)

    assert buf.frame_count == 2
    pcm = buf.to_pcm_bytes()
    # 960 samples * 2 bytes/sample (int16) = 1920 bytes
    assert len(pcm) == 1920

    float_arr = buf.to_float32_array()
    assert len(float_arr) == 960


def test_vad_speech_start_and_end_lifecycle():
    speech_started = []
    utterances_ended = []

    vad = VoiceActivityDetector(
        energy_threshold_dbfs=-30.0,
        speech_pad_frames=2,
        silence_pad_frames=3,
        min_utterance_frames=2,
        use_webrtc=False,
        on_speech_start=lambda: speech_started.append(True),
        on_utterance_end=lambda u: utterances_ended.append(u),
    )

    # 1. Send silence: should remain silent
    quiet_frame = AudioFrame(data=np.zeros(480, dtype=np.float32), rms_dbfs=-60.0)
    for _ in range(5):
        vad.process(quiet_frame)
    assert len(speech_started) == 0

    # 2. Send loud speech frames: after 2 consecutive frames, speech starts
    loud_frame = AudioFrame(data=np.full(480, 0.8, dtype=np.float32), rms_dbfs=-10.0)
    vad.process(loud_frame)
    assert len(speech_started) == 0  # needs 2 frames
    vad.process(loud_frame)
    assert len(speech_started) == 1  # now fired!

    # 3. Keep speaking
    for _ in range(4):
        vad.process(loud_frame)
    assert len(utterances_ended) == 0

    # 4. Silence frames: after 3 consecutive frames, utterance finishes
    for _ in range(2):
        vad.process(quiet_frame)
    assert len(utterances_ended) == 0
    vad.process(quiet_frame)
    assert len(utterances_ended) == 1
    assert utterances_ended[0].frame_count >= 6


def test_vad_discards_short_bursts():
    utterances_ended = []
    vad = VoiceActivityDetector(
        energy_threshold_dbfs=-30.0,
        speech_pad_frames=1,
        silence_pad_frames=2,
        min_utterance_frames=5,  # Require at least 5 frames
        use_webrtc=False,
        on_utterance_end=lambda u: utterances_ended.append(u),
    )

    loud_frame = AudioFrame(data=np.full(480, 0.8, dtype=np.float32), rms_dbfs=-10.0)
    quiet_frame = AudioFrame(data=np.zeros(480, dtype=np.float32), rms_dbfs=-60.0)

    # Only 2 loud frames (burst/click)
    vad.process(loud_frame)
    vad.process(loud_frame)
    vad.process(quiet_frame)
    vad.process(quiet_frame)

    # Should have been discarded because 2 frames < min_utterance_frames (5)
    assert len(utterances_ended) == 0


def test_repeated_transcript_suppression():
    vad = VoiceActivityDetector()
    phrase = "open notepad and type hello"

    assert vad.is_repeated_transcript(phrase) is False
    vad.register_transcript(phrase)
    # Immediate repeat is detected
    assert vad.is_repeated_transcript(phrase) is True
    # Different case/whitespace also matches
    assert vad.is_repeated_transcript("  Open   Notepad and Type HELLO ") is True
    assert vad.is_repeated_transcript("open calculator") is False
