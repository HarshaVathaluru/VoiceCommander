import React, { useState, useEffect, useCallback, useRef } from 'react';
import { ScreenPreviewData, MonitorInfo } from '../types';
import { ApiService } from '../services/api';

interface Props {
  active?: boolean;
  isConnected?: boolean;
}

export const ScreenPreview: React.FC<Props> = ({ active = true, isConnected = false }) => {
  const [preview, setPreview] = useState<ScreenPreviewData | null>(null);
  const [loading, setLoading] = useState<boolean>(false);
  const [showOverlay, setShowOverlay] = useState<boolean>(false);
  const [monitors, setMonitors] = useState<MonitorInfo[]>([]);
  const [selectedMonitor, setSelectedMonitor] = useState<number>(1);
  const [elementStats, setElementStats] = useState<{ element_count: number; text_count: number } | null>(null);

  // Mobile / Web Mode live Camera & Screen Share viewer (no PC backend required)
  const videoRef = useRef<HTMLVideoElement | null>(null);
  const streamRef = useRef<MediaStream | null>(null);
  const [localMode, setLocalMode] = useState<'none' | 'camera' | 'screen'>('none');
  const [facingMode, setFacingMode] = useState<'environment' | 'user'>('environment');
  const [viewerError, setViewerError] = useState<string | null>(null);

  const stopLocalStream = useCallback(() => {
    if (streamRef.current) {
      streamRef.current.getTracks().forEach((t) => t.stop());
      streamRef.current = null;
    }
    if (videoRef.current) {
      videoRef.current.srcObject = null;
    }
    setLocalMode('none');
  }, []);

  const startCamera = useCallback(async (facing: 'environment' | 'user' = facingMode) => {
    setViewerError(null);
    stopLocalStream();
    if (!navigator.mediaDevices?.getUserMedia) {
      setViewerError('Camera preview is not supported in this browser.');
      return;
    }
    try {
      const stream = await navigator.mediaDevices.getUserMedia({
        video: { facingMode: { ideal: facing } },
        audio: false,
      });
      streamRef.current = stream;
      setFacingMode(facing);
      setLocalMode('camera');
      if (videoRef.current) {
        videoRef.current.srcObject = stream;
        videoRef.current.play().catch(() => {});
      }
      stream.getVideoTracks()[0]?.addEventListener('ended', stopLocalStream);
    } catch (e: any) {
      setViewerError(e?.name === 'NotAllowedError' ? 'Camera permission denied.' : `Camera unavailable: ${e?.message || 'error'}`);
    }
  }, [facingMode, stopLocalStream]);

  const startScreenShare = useCallback(async () => {
    setViewerError(null);
    stopLocalStream();
    const md = navigator.mediaDevices as any;
    if (!md?.getDisplayMedia) {
      setViewerError('Screen sharing is not supported on this mobile browser. Use Start Camera instead.');
      return;
    }
    try {
      const stream: MediaStream = await md.getDisplayMedia({ video: true, audio: false });
      streamRef.current = stream;
      setLocalMode('screen');
      if (videoRef.current) {
        videoRef.current.srcObject = stream;
        videoRef.current.play().catch(() => {});
      }
      stream.getVideoTracks()[0]?.addEventListener('ended', stopLocalStream);
    } catch (e: any) {
      if (e?.name !== 'AbortError' && e?.name !== 'NotAllowedError') {
        setViewerError(`Screen share failed: ${e?.message || 'error'}`);
      }
    }
  }, [stopLocalStream]);

  // Attach stream whenever video element mounts
  useEffect(() => {
    if (localMode !== 'none' && videoRef.current && streamRef.current) {
      videoRef.current.srcObject = streamRef.current;
      videoRef.current.play().catch(() => {});
    }
  }, [localMode]);

  // Stop local camera/screen cleanly whenever drawer closes or switches to PC backend
  useEffect(() => {
    if (!active || isConnected) {
      stopLocalStream();
    }
    return () => stopLocalStream();
  }, [active, isConnected, stopLocalStream]);

  const fetchPreview = useCallback(async (forceFresh: boolean = false) => {
    if (!isConnected) return;
    if (typeof document !== 'undefined' && document.hidden) return;
    try {
      setLoading(true);
      const data = await ApiService.getScreenPreview(showOverlay, forceFresh);
      setPreview(data);

      if (showOverlay) {
        const elems = await ApiService.getScreenElements();
        setElementStats({
          element_count: elems.element_count,
          text_count: elems.text_count,
        });
      }
    } catch {
      // ignore transient network errors
    } finally {
      setLoading(false);
    }
  }, [isConnected, showOverlay]);

  useEffect(() => {
    if (!active || !isConnected) return;
    ApiService.getMonitors()
      .then((res) => {
        setMonitors(res.monitors);
        const primary = res.monitors.find((m: any) => m.is_primary);
        if (primary) setSelectedMonitor(primary.index);
      })
      .catch(() => {});
  }, [active, isConnected]);

  useEffect(() => {
    if (!active || !isConnected) return;
    fetchPreview(false);
    const interval = setInterval(() => fetchPreview(false), 3000);
    return () => clearInterval(interval);
  }, [active, isConnected, fetchPreview, selectedMonitor]);

  const handleMonitorChange = async (e: React.ChangeEvent<HTMLSelectElement>) => {
    const idx = parseInt(e.target.value, 10);
    setSelectedMonitor(idx);
    await ApiService.selectMonitor(idx).catch(() => {});
    fetchPreview(true);
  };

  // --- Mobile / Web Mode viewer (no Windows PC backend connected) ---
  if (!isConnected) {
    const canDisplayShare = typeof navigator !== 'undefined' && Boolean((navigator.mediaDevices as any)?.getDisplayMedia);
    return (
      <div className="drawer-section">
        <div className="drawer-toolbar">
          <span className="drawer-title">Live Camera & Screen Viewer</span>
          <div className="drawer-actions">
            {localMode === 'none' ? (
              <>
                <button type="button" className="pill-btn pill-btn-active" onClick={() => startCamera('environment')}>
                  Start Camera
                </button>
                {canDisplayShare && (
                  <button type="button" className="pill-btn" onClick={startScreenShare}>
                    Share Screen
                  </button>
                )}
              </>
            ) : (
              <>
                {localMode === 'camera' && (
                  <button
                    type="button"
                    className="pill-btn"
                    onClick={() => startCamera(facingMode === 'environment' ? 'user' : 'environment')}
                  >
                    Flip Camera
                  </button>
                )}
                <button type="button" className="pill-btn pill-btn-danger" onClick={stopLocalStream}>
                  Stop
                </button>
              </>
            )}
          </div>
        </div>

        <div className="screen-preview-container">
          {localMode !== 'none' ? (
            <video
              ref={videoRef}
              autoPlay
              playsInline
              muted
              className="screen-preview-img"
            />
          ) : (
            <div className="screen-empty" style={{ textAlign: 'center', padding: '18px' }}>
              {viewerError || 'Tap Start Camera for live phone/webcam preview. Live Desktop Vision activates automatically when a Windows PC backend is connected in Settings.'}
            </div>
          )}
        </div>

        <div className="screen-meta">
          <span>
            Mode: <strong>{localMode === 'camera' ? 'Live Camera' : localMode === 'screen' ? 'Screen Share' : 'Web Mode'}</strong>
          </span>
          <span>Local only · Never uploaded</span>
        </div>
      </div>
    );
  }

  // --- Connected Windows PC Desktop Vision ---
  const isStale = (preview?.freshness_age_sec ?? 0) > 5.0;

  return (
    <div className="drawer-section">
      <div className="drawer-toolbar">
        <span className="drawer-title">Live Desktop Vision</span>
        <div className="drawer-actions">
          {monitors.length > 1 && (
            <select
              value={selectedMonitor}
              onChange={handleMonitorChange}
              className="glass-select"
              aria-label="Select monitor"
            >
              {monitors.map((m) => (
                <option key={m.index} value={m.index}>
                  Display {m.index} ({m.width}×{m.height})
                </option>
              ))}
            </select>
          )}
          <button
            type="button"
            className={`pill-btn ${showOverlay ? 'pill-btn-active' : ''}`}
            onClick={() => setShowOverlay(!showOverlay)}
          >
            {showOverlay ? 'Hide Boxes' : 'Show Elements'}
          </button>
          <button
            type="button"
            className="pill-btn"
            onClick={() => fetchPreview(true)}
            disabled={loading}
          >
            {loading ? '...' : 'Refresh'}
          </button>
        </div>
      </div>

      <div className="screen-preview-container">
        {preview?.preview_url ? (
          <img
            src={preview.preview_url}
            alt="Live desktop observation"
            className="screen-preview-img"
          />
        ) : (
          <div className="screen-empty">Waiting for desktop frame...</div>
        )}
      </div>

      <div className="screen-meta">
        <span>
          Window: <strong>{preview?.active_window || 'Desktop'}</strong>
        </span>
        {showOverlay && elementStats && (
          <span className="text-emerald">
            {elementStats.element_count} elements · {elementStats.text_count} text
          </span>
        )}
        <span className={isStale ? 'text-amber' : ''}>
          {preview ? `${preview.freshness_age_sec.toFixed(1)}s` : '—'} · RAM only
        </span>
      </div>
    </div>
  );
};
