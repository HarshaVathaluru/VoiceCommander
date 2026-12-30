import React from 'react';
import { VoiceState } from '../types';
import { ASTRA_THEMES, AstraOrb } from './AstraOrb';

interface Props {
  liveLevelDbfs: number;
  liveVoiceState: VoiceState | string;
  liveTranscript: string;
  isMuted: boolean;
  isLiveActive: boolean;
  onOrbClick: () => void;
  onToggleMute: () => void;
  onEmergencyStop: () => void;
  onClose: () => void;
}

export const PipWidget: React.FC<Props> = ({
  liveLevelDbfs,
  liveVoiceState,
  liveTranscript,
  isMuted,
  isLiveActive,
  onOrbClick,
  onToggleMute,
  onEmergencyStop,
  onClose,
}) => {
  const theme = ASTRA_THEMES[isMuted && liveVoiceState !== 'SPEAKING' ? 'MUTED' : liveVoiceState] || ASTRA_THEMES.LISTENING;

  return (
    <div
      style={{
        boxSizing: 'border-box',
        width: '100%',
        height: '100vh',
        padding: '16px',
        display: 'flex',
        flexDirection: 'column',
        justifyContent: 'space-between',
        background: `radial-gradient(circle at 50% 25%, ${theme.glow} 0%, #05070d 72%)`,
        color: '#f4f7ff',
        fontFamily: "'Inter', -apple-system, sans-serif",
        overflow: 'hidden',
        border: `1px solid ${theme.color}44`,
      }}
    >
      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
        <span style={{ fontSize: '0.78rem', fontWeight: 700, letterSpacing: '0.06em', color: theme.color }}>
          {theme.label.toUpperCase()}
        </span>
        <button
          type="button"
          onClick={onClose}
          style={{
            background: 'rgba(255,255,255,0.08)',
            border: '1px solid rgba(255,255,255,0.14)',
            borderRadius: '999px',
            color: '#cbd5e1',
            padding: '2px 10px',
            fontSize: '0.7rem',
            cursor: 'pointer',
          }}
        >
          Close
        </button>
      </div>

      <div style={{ display: 'flex', flexDirection: 'column', alignItems: 'center', gap: '10px', flex: 1, justifyContent: 'center' }}>
        <AstraOrb
          voiceState={liveVoiceState}
          levelDbfs={liveLevelDbfs}
          isMuted={isMuted}
          isLiveActive={isLiveActive}
          onClick={onOrbClick}
          size="sm"
        />
        <div
          style={{
            fontSize: '0.82rem',
            color: liveTranscript ? '#fff' : '#94a3b8',
            textAlign: 'center',
            maxWidth: '92%',
            overflow: 'hidden',
            textOverflow: 'ellipsis',
            display: '-webkit-box',
            WebkitLineClamp: 2,
            WebkitBoxOrient: 'vertical',
          }}
        >
          {liveTranscript || theme.hint}
        </div>
      </div>

      <div style={{ display: 'flex', justifyContent: 'center', gap: '8px' }}>
        <button
          type="button"
          onClick={onToggleMute}
          style={{
            padding: '6px 14px',
            borderRadius: '999px',
            border: '1px solid rgba(255,255,255,0.16)',
            background: isMuted ? 'rgba(239,68,68,0.22)' : 'rgba(255,255,255,0.08)',
            color: isMuted ? '#fca5a5' : '#e2e8f0',
            fontSize: '0.75rem',
            fontWeight: 600,
            cursor: 'pointer',
          }}
        >
          {isMuted ? 'Unmute' : 'Mute'}
        </button>
        <button
          type="button"
          onClick={onEmergencyStop}
          style={{
            padding: '6px 14px',
            borderRadius: '999px',
            border: '1px solid rgba(239,68,68,0.45)',
            background: 'rgba(220,38,38,0.35)',
            color: '#fff',
            fontSize: '0.75rem',
            fontWeight: 600,
            cursor: 'pointer',
          }}
        >
          Stop
        </button>
      </div>
    </div>
  );
};
