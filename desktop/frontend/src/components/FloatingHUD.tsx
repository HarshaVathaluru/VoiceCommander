import React, { useState } from 'react';
import { VoiceState } from '../types';
import { ASTRA_THEMES, AstraOrb } from './AstraOrb';

interface Props {
  liveLevelDbfs: number;
  liveVoiceState: VoiceState | string;
  liveTranscript: string;
  isMuted: boolean;
  isLiveActive: boolean;
  isPipActive?: boolean;
  onTogglePip?: () => void;
  onOrbClick: () => void;
  onToggleMute: () => void;
  onEmergencyStop: () => void;
}

export const FloatingHUD: React.FC<Props> = ({
  liveLevelDbfs,
  liveVoiceState,
  liveTranscript,
  isMuted,
  isLiveActive,
  isPipActive = false,
  onTogglePip,
  onOrbClick,
  onToggleMute,
  onEmergencyStop,
}) => {
  const [isExpanded, setIsExpanded] = useState<boolean>(false);
  const theme = ASTRA_THEMES[isMuted && liveVoiceState !== 'SPEAKING' ? 'MUTED' : liveVoiceState] || ASTRA_THEMES.LISTENING;

  return (
    <div className="floating-hud-dock">
      {isExpanded ? (
        <div className="floating-hud-card" style={{ borderColor: `${theme.color}55` }}>
          <div className="floating-hud-header">
            <div className="hud-status-pill" style={{ color: theme.color, backgroundColor: `${theme.color}1a` }}>
              <span className="hud-dot" style={{ backgroundColor: theme.color }} />
              <span>{theme.label}</span>
            </div>
            <div className="floating-hud-actions">
              {onTogglePip && (
                <button
                  type="button"
                  className={`hud-icon-btn ${isPipActive ? 'hud-icon-btn-active' : ''}`}
                  onClick={onTogglePip}
                  title="Pin Always on Top"
                >
                  {isPipActive ? 'Unpin' : 'Pin PiP'}
                </button>
              )}
              <button
                type="button"
                className="hud-icon-btn"
                onClick={() => setIsExpanded(false)}
                aria-label="Collapse floating HUD"
              >
                —
              </button>
            </div>
          </div>

          <div className="hud-orb-row">
            <AstraOrb
              voiceState={liveVoiceState}
              levelDbfs={liveLevelDbfs}
              isMuted={isMuted}
              isLiveActive={isLiveActive}
              onClick={onOrbClick}
              size="sm"
            />
            <div className="hud-caption">
              {liveTranscript || theme.hint}
            </div>
          </div>

          <div className="floating-hud-controls">
            <button type="button" className={`pill-btn ${isMuted ? 'pill-btn-danger' : ''}`} onClick={onToggleMute}>
              {isMuted ? 'Unmute' : 'Mute'}
            </button>
            <button type="button" className="pill-btn pill-btn-stop" onClick={onEmergencyStop}>
              Stop
            </button>
          </div>
        </div>
      ) : (
        <button
          type="button"
          className="hud-fab"
          style={{ borderColor: `${theme.color}88`, boxShadow: `0 0 24px ${theme.glow}` }}
          onClick={() => setIsExpanded(true)}
          aria-label="Open mini voice dock"
          title="Open mini voice dock"
        >
          <span className="hud-fab-core" style={{ background: `linear-gradient(135deg, ${theme.color}, ${theme.secondary})` }} />
        </button>
      )}
    </div>
  );
};
