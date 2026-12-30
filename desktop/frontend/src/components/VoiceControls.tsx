import React, { useState, useEffect } from 'react';
import { AgentStatus, MicDevice, VoiceState } from '../types';
import { ApiService } from '../services/api';

interface Props {
  status: AgentStatus | null;
  onRefresh: () => void;
  liveLevelDbfs?: number;
  liveVoiceState?: VoiceState | string;
  liveTranscript?: string;
}

export const VoiceControls: React.FC<Props> = ({
  status,
  onRefresh,
  liveLevelDbfs = -100,
  liveVoiceState,
  liveTranscript,
}) => {
  const isMuted = status?.is_muted ?? false;
  const currentVoiceState = liveVoiceState || status?.voice_state || 'LISTENING';
  const [devices, setDevices] = useState<MicDevice[]>([]);
  const [selectedDevice, setSelectedDevice] = useState<number | null>(null);
  const [isPttPressed, setIsPttPressed] = useState<boolean>(false);
  const [isEditingWake, setIsEditingWake] = useState<boolean>(false);
  const [wakePhraseInput, setWakePhraseInput] = useState<string>(status?.wake_phrase || 'Hey Commander');

  // Spacebar = Push to Talk (global keyboard shortcut)
  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.code === 'Space' && !e.repeat && !(e.target instanceof HTMLInputElement) && !(e.target instanceof HTMLTextAreaElement)) {
        e.preventDefault();
        setIsPttPressed(true);
        ApiService.setPushToTalk(true).catch(() => {});
      }
    };
    const onKeyUp = (e: KeyboardEvent) => {
      if (e.code === 'Space' && !(e.target instanceof HTMLInputElement) && !(e.target instanceof HTMLTextAreaElement)) {
        e.preventDefault();
        setIsPttPressed(false);
        ApiService.setPushToTalk(false).catch(() => {});
      }
    };
    window.addEventListener('keydown', onKeyDown);
    window.addEventListener('keyup', onKeyUp);
    return () => {
      window.removeEventListener('keydown', onKeyDown);
      window.removeEventListener('keyup', onKeyUp);
    };
  }, []);

  useEffect(() => {
    if (status?.wake_phrase) {
      setWakePhraseInput(status.wake_phrase);
    }
  }, [status?.wake_phrase]);

  useEffect(() => {
    ApiService.listMicDevices()
      .then((res) => {
        setDevices(res.devices);
        setSelectedDevice(res.default_index);
      })
      .catch(() => {});
  }, []);

  const toggleMute = async () => {
    const nextMuted = !isMuted;
    await ApiService.setMute(nextMuted);
    onRefresh();
  };

  const handleDeviceChange = async (e: React.ChangeEvent<HTMLSelectElement>) => {
    const idx = e.target.value === '' ? null : parseInt(e.target.value, 10);
    setSelectedDevice(idx);
    await ApiService.selectMicDevice(idx);
  };

  const handlePttDown = async () => {
    setIsPttPressed(true);
    await ApiService.setPushToTalk(true);
  };

  const handlePttUp = async () => {
    setIsPttPressed(false);
    await ApiService.setPushToTalk(false);
  };

  const saveWakePhrase = async () => {
    if (wakePhraseInput.trim()) {
      await ApiService.updateSettings({ wake_phrase: wakePhraseInput.trim() });
      setIsEditingWake(false);
      onRefresh();
    }
  };

  // Convert dBFS (-60 to 0) to percentage 0..100
  const normalizedLevel = Math.max(0, Math.min(100, ((liveLevelDbfs + 60) / 60) * 100));

  const stateDetails: Record<string, { color: string; desc: string; glow: string }> = {
    LISTENING: { color: '#10b981', desc: '🎙️ Say "Hey Commander" or hold SPACEBAR to talk', glow: 'rgba(16, 185, 129, 0.4)' },
    CAPTURING: { color: '#3b82f6', desc: 'Capturing speech in memory buffer...', glow: 'rgba(59, 130, 246, 0.5)' },
    TRANSCRIBING: { color: '#8b5cf6', desc: 'Faster-Whisper high-speed transcription...', glow: 'rgba(139, 92, 246, 0.6)' },
    EXECUTING: { color: '#f59e0b', desc: 'Orchestrator executing desktop action...', glow: 'rgba(245, 158, 11, 0.6)' },
    SPEAKING: { color: '#00d2ff', desc: 'Spoken confirmation in progress...', glow: 'rgba(0, 210, 255, 0.6)' },
    STOPPED: { color: '#ef4444', desc: 'Voice loop paused or stopped', glow: 'rgba(239, 68, 68, 0.4)' },
  };

  const currentTheme = stateDetails[currentVoiceState] || {
    color: '#8b9bb4',
    desc: currentVoiceState,
    glow: 'transparent',
  };

  return (
    <div className="panel voice-panel-card" style={{ borderColor: currentTheme.color }}>
      {/* Voice State Header & Transmission Aura */}
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: '12px' }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: '12px' }}>
          <div className="transmission-orb" style={{ borderColor: currentTheme.color, boxShadow: `0 0 16px ${currentTheme.glow}` }}>
            <div className="orb-center" style={{ backgroundColor: currentTheme.color }} />
          </div>
          <div>
            <div style={{ display: 'flex', alignItems: 'center', gap: '8px' }}>
              <span style={{ fontWeight: 700, fontSize: '0.95rem', letterSpacing: '0.5px' }}>Voice Engine:</span>
              <span className="state-badge" style={{ backgroundColor: `${currentTheme.color}22`, color: currentTheme.color, border: `1px solid ${currentTheme.color}` }}>
                {currentVoiceState}
              </span>
            </div>
            <div style={{ fontSize: '0.72rem', color: 'var(--text-muted)', marginTop: '2px' }}>
              {currentTheme.desc} • Wake: <strong style={{ color: 'var(--accent-cyan)' }}>"{status?.wake_phrase || 'Hey Commander'}"</strong>
            </div>
          </div>
        </div>

        {/* Action Controls */}
        <div style={{ display: 'flex', gap: '8px', alignItems: 'center' }}>
          <button
            className="btn btn-secondary btn-transmission"
            onClick={() => setIsEditingWake(!isEditingWake)}
            style={{ padding: '6px 12px', fontSize: '0.78rem' }}
          >
            ✏️ Wake Word
          </button>
          <button
            className={`btn btn-transmission ${isMuted ? 'btn-danger' : 'btn-secondary'}`}
            onClick={toggleMute}
            style={{ padding: '6px 12px', fontSize: '0.78rem' }}
          >
            {isMuted ? '🔊 Unmute Mic' : '🔇 Mute Mic'}
          </button>
          <button
            className={`btn btn-transmission ${isPttPressed ? 'btn-ptt-active' : 'btn-primary'}`}
            onMouseDown={handlePttDown}
            onMouseUp={handlePttUp}
            onTouchStart={handlePttDown}
            onTouchEnd={handlePttUp}
            style={{ padding: '8px 20px', fontSize: '0.85rem', fontWeight: 700, letterSpacing: '0.3px', minWidth: '160px' }}
          >
            {isPttPressed ? '🔴 Transmitting...' : '🎙️ HOLD to Talk  [SPACE]'}
          </button>
        </div>
      </div>

      {isEditingWake && (
        <div className="wake-editor-box">
          <input
            type="text"
            className="input-text"
            value={wakePhraseInput}
            onChange={(e) => setWakePhraseInput(e.target.value)}
            placeholder="e.g. Hey Commander, Jarvis, Assistant"
            style={{ flex: 1, padding: '6px 10px', fontSize: '0.85rem' }}
          />
          <button className="btn btn-primary" onClick={saveWakePhrase} style={{ padding: '6px 14px', fontSize: '0.8rem' }}>
            Save
          </button>
          <button className="btn btn-secondary" onClick={() => setIsEditingWake(false)} style={{ padding: '6px 12px', fontSize: '0.8rem' }}>
            Cancel
          </button>
        </div>
      )}

      {/* Real-time Frequency Waveform Audio Visualizer */}
      <div className="audio-visualizer-container">
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: '6px' }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: '6px' }}>
            <span style={{ fontSize: '0.72rem', color: 'var(--text-muted)', textTransform: 'uppercase', letterSpacing: '0.5px' }}>Audio Resonance:</span>
            <span style={{ fontSize: '0.75rem', fontWeight: 600, color: currentTheme.color }}>
              {isMuted ? 'MUTED' : `${liveLevelDbfs.toFixed(0)} dBFS`}
            </span>
          </div>
          {devices.length > 0 && (
            <div style={{ display: 'flex', alignItems: 'center', gap: '6px' }}>
              <span style={{ fontSize: '0.7rem', color: 'var(--text-muted)' }}>Input:</span>
              <select
                value={selectedDevice ?? ''}
                onChange={handleDeviceChange}
                className="device-select"
              >
                <option value="">Default System Device</option>
                {devices.map((d) => (
                  <option key={d.index} value={d.index}>
                    {d.name.length > 25 ? `${d.name.substring(0, 25)}…` : d.name}
                  </option>
                ))}
              </select>
            </div>
          )}
        </div>

        {/* 16 Dynamic Frequency Soundwave Bars */}
        <div className="soundwave-bar-row">
          {[...Array(16)].map((_, i) => {
            const harmonic = Math.sin(i * 0.45) * 0.35 + 0.65;
            const barHeight = isMuted ? 4 : Math.max(4, normalizedLevel * harmonic * 0.7);
            return (
              <div
                key={i}
                className="soundwave-bar"
                style={{
                  height: `${barHeight}px`,
                  backgroundColor: currentTheme.color,
                  boxShadow: `0 0 8px ${currentTheme.glow}`,
                  animationDelay: `${i * 0.05}s`,
                }}
              />
            );
          })}
        </div>
      </div>

      {/* Live Recognized Speech Banner with Transmission Animation */}
      {liveTranscript && (
        <div className="live-transcript-banner">
          <div className="transcript-sparkle">✦</div>
          <div style={{ flex: 1 }}>
            <span style={{ color: 'var(--text-muted)', marginRight: '6px', fontSize: '0.75rem', textTransform: 'uppercase', letterSpacing: '0.5px' }}>
              Heard Transmission:
            </span>
            <strong style={{ color: '#fff', fontSize: '0.9rem' }}>"{liveTranscript}"</strong>
          </div>
          <div className="live-pill">LIVE</div>
        </div>
      )}

      {/* PTT tip when listening (TV/noise environment hint) */}
      {!isPttPressed && currentVoiceState === 'LISTENING' && (
        <div style={{
          marginTop: '6px',
          padding: '8px 14px',
          background: 'rgba(59,130,246,0.08)',
          border: '1px solid rgba(59,130,246,0.25)',
          borderRadius: '8px',
          fontSize: '0.75rem',
          color: 'var(--text-muted)',
          display: 'flex',
          alignItems: 'center',
          gap: '10px',
        }}>
          <span style={{ fontSize: '1rem' }}>💡</span>
          <span>
            <strong style={{ color: 'var(--accent-cyan)' }}>If TV/speakers are on:</strong>{' '}
            Hold the <strong style={{ color: '#fff' }}>🎙️ HOLD to Talk</strong> button (or press{' '}
            <kbd style={{ background: 'rgba(255,255,255,0.1)', padding: '1px 6px', borderRadius: '4px', border: '1px solid rgba(255,255,255,0.2)' }}>SPACE</kbd>),
            speak your command, then release. This prevents mic from picking up speakers.
          </span>
        </div>
      )}
    </div>
  );
};
