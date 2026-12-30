import React, { useState, useEffect, useCallback } from 'react';
import { ScreenPreviewData, MonitorInfo } from '../types';
import { ApiService } from '../services/api';

interface Props {
  active?: boolean;
}

export const ScreenPreview: React.FC<Props> = ({ active = true }) => {
  const [preview, setPreview] = useState<ScreenPreviewData | null>(null);
  const [loading, setLoading] = useState<boolean>(false);
  const [showOverlay, setShowOverlay] = useState<boolean>(false);
  const [monitors, setMonitors] = useState<MonitorInfo[]>([]);
  const [selectedMonitor, setSelectedMonitor] = useState<number>(1);
  const [elementStats, setElementStats] = useState<{ element_count: number; text_count: number } | null>(null);

  const fetchPreview = useCallback(async (forceFresh: boolean = false) => {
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
  }, [showOverlay]);

  useEffect(() => {
    if (!active) return;
    ApiService.getMonitors()
      .then((res) => {
        setMonitors(res.monitors);
        const primary = res.monitors.find((m: any) => m.is_primary);
        if (primary) setSelectedMonitor(primary.index);
      })
      .catch(() => {});
  }, [active]);

  useEffect(() => {
    if (!active) return;
    fetchPreview(false);
    const interval = setInterval(() => fetchPreview(false), 3000);
    return () => clearInterval(interval);
  }, [active, fetchPreview, selectedMonitor]);

  const handleMonitorChange = async (e: React.ChangeEvent<HTMLSelectElement>) => {
    const idx = parseInt(e.target.value, 10);
    setSelectedMonitor(idx);
    await ApiService.selectMonitor(idx).catch(() => {});
    fetchPreview(true);
  };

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
