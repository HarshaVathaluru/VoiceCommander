import pytest
from backend.voice.wake_word import WakeWordDetector


def test_wake_phrase_default_detection():
    detector = WakeWordDetector(wake_phrase="Hey Commander")
    assert detector.check_wake_phrase("Hey Commander, open notepad") is True
    assert detector.check_wake_phrase("hey commander please click start") is True
    assert detector.check_wake_phrase("HEY COMMANDER") is True
    assert detector.check_wake_phrase("Good morning commander") is False


def test_custom_wake_phrase():
    detector = WakeWordDetector(wake_phrase="Jarvis")
    assert detector.check_wake_phrase("Jarvis, what is on my screen?") is True
    assert detector.check_wake_phrase("Hey Commander, open calculator") is False

    detector.set_wake_phrase("Assistant")
    assert detector.check_wake_phrase("Assistant, launch chrome") is True
    assert detector.check_wake_phrase("Jarvis, launch chrome") is False


def test_wake_phrase_strip():
    detector = WakeWordDetector(wake_phrase="Hey Commander")
    assert detector.strip_wake_phrase("Hey Commander, open Notepad") == "open Notepad"
    assert detector.strip_wake_phrase("Hey Commander: launch calculator") == "launch calculator"
    assert detector.strip_wake_phrase("hey commander   type hello") == "type hello"


def test_mute_suppresses_wake_word():
    detector = WakeWordDetector(wake_phrase="Hey Commander")
    assert detector.check_wake_phrase("Hey Commander, open Notepad") is True

    detector.set_muted(True)
    assert detector.is_muted() is True
    assert detector.check_wake_phrase("Hey Commander, open Notepad") is False

    detector.set_muted(False)
    assert detector.check_wake_phrase("Hey Commander, open Notepad") is True


def test_push_to_talk_bypass():
    detector = WakeWordDetector(wake_phrase="Hey Commander")
    assert detector.check_wake_phrase("open Notepad immediately") is False

    detector.push_to_talk_start()
    assert detector.ptt_active is True
    # Any text accepted while PTT is active
    assert detector.check_wake_phrase("open Notepad immediately") is True

    detector.push_to_talk_stop()
    assert detector.ptt_active is False
    assert detector.check_wake_phrase("open Notepad immediately") is False

