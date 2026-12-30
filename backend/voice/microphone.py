"""
Microphone capture module — continuous audio input pipeline.

Responsibilities:
- Enumerate and select audio input devices
- Continuous background capture into a thread-safe ring buffer
- Real-time RMS level metering (dBFS)
- Mute/unmute control
- Mic disconnect / reconnect detection and recovery
- Zero persistent storage — all audio stays in RAM
"""

from __future__ import annotations

import logging
import math
import queue
import threading
import time
from dataclasses import dataclass, field
from typing import Callable, List, Optional

import numpy as np

logger = logging.getLogger(__name__)

# ---------------------------------------------------------------------------
# Constants
# ---------------------------------------------------------------------------
SAMPLE_RATE: int = 16_000          # 16 kHz — Whisper requirement
CHANNELS: int = 1                   # Mono
DTYPE: str = "float32"              # sounddevice native float32
FRAME_DURATION_MS: int = 30         # 30 ms frames (480 samples at 16 kHz)
FRAME_SAMPLES: int = int(SAMPLE_RATE * FRAME_DURATION_MS / 1000)  # 480
RING_BUFFER_SECONDS: float = 10.0   # max buffered audio (ring keeps last N seconds)
MAX_QUEUE_FRAMES: int = int(RING_BUFFER_SECONDS * 1000 / FRAME_DURATION_MS)


# ---------------------------------------------------------------------------
# Data types
# ---------------------------------------------------------------------------
@dataclass
class AudioFrame:
    """Single audio frame produced by the microphone capture loop."""
    data: np.ndarray          # shape (FRAME_SAMPLES,), float32, range [-1, 1]
    timestamp: float = field(default_factory=time.monotonic)
    rms_dbfs: float = 0.0     # dBFS level for this frame


@dataclass
class DeviceInfo:
    index: int
    name: str
    max_input_channels: int
    default_samplerate: float
    is_default: bool = False


# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------
def _rms_dbfs(audio: np.ndarray) -> float:
    """Return RMS level in dBFS.  Silence ≈ -100 dBFS."""
    rms = float(np.sqrt(np.mean(audio ** 2)))
    if rms < 1e-9:
        return -100.0
    return 20.0 * math.log10(rms)


# ---------------------------------------------------------------------------
# Public API
# ---------------------------------------------------------------------------
def list_input_devices() -> List[DeviceInfo]:
    """Return all available audio input devices.  Empty list if sounddevice unavailable."""
    try:
        import sounddevice as sd  # type: ignore
        devices: List[DeviceInfo] = []
        default_idx = sd.default.device[0]
        for i, dev in enumerate(sd.query_devices()):
            if dev["max_input_channels"] > 0:
                devices.append(DeviceInfo(
                    index=i,
                    name=dev["name"],
                    max_input_channels=dev["max_input_channels"],
                    default_samplerate=dev["default_samplerate"],
                    is_default=(i == default_idx),
                ))
        return devices
    except Exception as exc:
        logger.warning("sounddevice unavailable — cannot list devices: %s", exc)
        return []


def get_default_device_index() -> Optional[int]:
    """Return the system default input device index, or None."""
    try:
        import sounddevice as sd  # type: ignore
        return sd.default.device[0]
    except Exception:
        return None


class MicrophoneCapture:
    """
    Continuous background microphone capture thread.

    Usage::

        mic = MicrophoneCapture(device_index=None)
        mic.start()

        while True:
            frame = mic.get_frame(timeout=0.5)
            if frame:
                process(frame)

        mic.stop()
    """

    def __init__(
        self,
        device_index: Optional[int] = None,
        sample_rate: int = SAMPLE_RATE,
        frame_samples: int = FRAME_SAMPLES,
        on_level: Optional[Callable[[float], None]] = None,
        on_error: Optional[Callable[[Exception], None]] = None,
    ) -> None:
        self._device_index = device_index
        self._sample_rate = sample_rate
        self._frame_samples = frame_samples
        self._on_level = on_level        # callback(rms_dbfs: float)
        self._on_error = on_error        # callback(exc: Exception)

        self._muted = False
        self._running = False
        self._thread: Optional[threading.Thread] = None
        self._frame_queue: queue.Queue[AudioFrame] = queue.Queue(maxsize=MAX_QUEUE_FRAMES)
        self._lock = threading.Lock()

        # Reconnect
        self._reconnect_delay_s: float = 2.0
        self._max_reconnect_attempts: int = 30  # ~1 minute of retries

        # Level smoothing (exponential moving average)
        self._level_dbfs: float = -100.0
        self._level_alpha: float = 0.3

    # ------------------------------------------------------------------
    # Properties
    # ------------------------------------------------------------------
    @property
    def is_running(self) -> bool:
        return self._running

    @property
    def is_muted(self) -> bool:
        return self._muted

    @property
    def level_dbfs(self) -> float:
        """Smoothed RMS level of the last captured frame."""
        return self._level_dbfs

    @property
    def device_index(self) -> Optional[int]:
        return self._device_index

    # ------------------------------------------------------------------
    # Control
    # ------------------------------------------------------------------
    def start(self) -> None:
        """Start the background capture thread."""
        if self._running:
            return
        self._running = True
        self._thread = threading.Thread(
            target=self._capture_loop, name="MicCapture", daemon=True
        )
        self._thread.start()
        logger.info("MicrophoneCapture started (device=%s)", self._device_index)

    def stop(self) -> None:
        """Signal the background thread to stop and wait for it."""
        self._running = False
        if self._thread and self._thread.is_alive():
            self._thread.join(timeout=5.0)
        logger.info("MicrophoneCapture stopped")

    def mute(self) -> None:
        """Suppress audio delivery — frames are still captured but not queued."""
        with self._lock:
            self._muted = True
        logger.debug("Microphone muted")

    def unmute(self) -> None:
        """Resume audio delivery."""
        with self._lock:
            self._muted = False
        logger.debug("Microphone unmuted")

    def set_device(self, device_index: Optional[int]) -> None:
        """Switch input device.  Restarts the capture stream if running."""
        was_running = self._running
        if was_running:
            self.stop()
        self._device_index = device_index
        if was_running:
            self.start()

    def get_frame(self, timeout: float = 0.5) -> Optional[AudioFrame]:
        """Return the next frame from the queue, or None on timeout."""
        try:
            return self._frame_queue.get(timeout=timeout)
        except queue.Empty:
            return None

    def drain_frames(self) -> List[AudioFrame]:
        """Drain and return all frames currently in the queue."""
        frames: List[AudioFrame] = []
        while True:
            try:
                frames.append(self._frame_queue.get_nowait())
            except queue.Empty:
                break
        return frames

    # ------------------------------------------------------------------
    # Internal — capture loop
    # ------------------------------------------------------------------
    def _capture_loop(self) -> None:
        """Main background thread: open stream, read frames, reconnect on error."""
        attempt = 0
        while self._running:
            try:
                self._open_and_stream()
                attempt = 0  # successful run — reset counter
            except Exception as exc:
                attempt += 1
                logger.warning(
                    "Microphone stream error (attempt %d/%d): %s",
                    attempt, self._max_reconnect_attempts, exc,
                )
                if self._on_error:
                    try:
                        self._on_error(exc)
                    except Exception:
                        pass
                if attempt >= self._max_reconnect_attempts:
                    logger.error("Mic reconnect exhausted — capture loop exiting.")
                    self._running = False
                    break
                time.sleep(self._reconnect_delay_s)

    def _open_and_stream(self) -> None:
        """Open a sounddevice InputStream and push frames until stopped."""
        try:
            import sounddevice as sd  # type: ignore
        except ImportError:
            logger.warning("sounddevice not installed — running in silent mode")
            self._silent_loop()
            return

        buffer: List[np.ndarray] = []
        accumulated = 0

        def _callback(indata: np.ndarray, frames: int, time_info, status) -> None:
            """Called by sounddevice on the audio thread."""
            if status:
                logger.debug("sounddevice status: %s", status)
            chunk = indata[:, 0].copy()   # mono — shape (frames,)
            buffer.append(chunk)
            nonlocal accumulated
            accumulated += len(chunk)

        with sd.InputStream(
            device=self._device_index,
            samplerate=self._sample_rate,
            channels=CHANNELS,
            dtype=DTYPE,
            blocksize=self._frame_samples,
            callback=_callback,
            latency="low",
        ):
            logger.info(
                "Mic stream open: device=%s, rate=%d Hz",
                self._device_index, self._sample_rate,
            )
            while self._running:
                # Drain from local buffer every 30 ms
                time.sleep(FRAME_DURATION_MS / 1000)
                if not buffer:
                    continue
                chunk = np.concatenate(buffer)
                buffer.clear()
                accumulated = 0
                self._process_chunk(chunk)

    def _silent_loop(self) -> None:
        """Fallback: produce silent frames so the pipeline stays alive."""
        while self._running:
            time.sleep(FRAME_DURATION_MS / 1000)
            silence = np.zeros(self._frame_samples, dtype=np.float32)
            frame = AudioFrame(data=silence, rms_dbfs=-100.0)
            self._update_level(-100.0)
            if not self._muted:
                self._enqueue_frame(frame)

    def _process_chunk(self, chunk: np.ndarray) -> None:
        """Split a raw chunk into fixed-size frames and enqueue them."""
        pos = 0
        while pos + self._frame_samples <= len(chunk):
            frame_data = chunk[pos: pos + self._frame_samples]
            rms = _rms_dbfs(frame_data)
            frame = AudioFrame(data=frame_data, rms_dbfs=rms)
            self._update_level(rms)
            with self._lock:
                is_muted = self._muted
            if not is_muted:
                self._enqueue_frame(frame)
            pos += self._frame_samples

    def _enqueue_frame(self, frame: AudioFrame) -> None:
        try:
            self._frame_queue.put_nowait(frame)
        except queue.Full:
            # Drop oldest to make room
            try:
                self._frame_queue.get_nowait()
                self._frame_queue.put_nowait(frame)
            except queue.Empty:
                pass

    def _update_level(self, rms_dbfs: float) -> None:
        """EMA-smooth the level and fire the level callback."""
        self._level_dbfs = (
            self._level_alpha * rms_dbfs
            + (1 - self._level_alpha) * self._level_dbfs
        )
        if self._on_level:
            try:
                self._on_level(self._level_dbfs)
            except Exception:
                pass

