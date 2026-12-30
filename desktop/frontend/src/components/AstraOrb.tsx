import React from 'react';
import { VoiceState } from '../types';

interface Props {
  voiceState: VoiceState | string;
  levelDbfs: number;
  isMuted: boolean;
  isLiveActive: boolean;
  onClick: () => void;
  size?: 'lg' | 'sm';
}

export const ASTRA_THEMES: Record<string, { label: string; color: string; secondary: string; tertiary: string; glow: string; hint: string }> = {
  IDLE: {
    label: 'Ready',
    color: '#22d3ee',
    secondary: '#6366f1',
    tertiary: '#38bdf8',
    glow: 'rgba(34, 211, 238, 0.35)',
    hint: 'Tap orb or press SPACE to speak',
  },
  LISTENING: {
    label: 'Listening',
    color: '#22d3ee',
    secondary: '#10b981',
    tertiary: '#38bdf8',
    glow: 'rgba(34, 211, 238, 0.5)',
    hint: 'Listening — pauses automatically when you finish',
  },
  CAPTURING: {
    label: 'Hearing you',
    color: '#3b82f6',
    secondary: '#06b6d4',
    tertiary: '#818cf8',
    glow: 'rgba(59, 130, 246, 0.65)',
    hint: 'Receiving live voice transmission',
  },
  TRANSCRIBING: {
    label: 'Thinking',
    color: '#a855f7',
    secondary: '#6366f1',
    tertiary: '#ec4899',
    glow: 'rgba(168, 85, 247, 0.6)',
    hint: 'Processing your instruction',
  },
  PLANNING: {
    label: 'Thinking',
    color: '#a855f7',
    secondary: '#6366f1',
    tertiary: '#22d3ee',
    glow: 'rgba(168, 85, 247, 0.6)',
    hint: 'Planning desktop action',
  },
  OBSERVING: {
    label: 'Seeing screen',
    color: '#06b6d4',
    secondary: '#8b5cf6',
    tertiary: '#34d399',
    glow: 'rgba(6, 182, 212, 0.55)',
    hint: 'Analyzing active desktop context',
  },
  EXECUTING: {
    label: 'Acting',
    color: '#f59e0b',
    secondary: '#fb7185',
    tertiary: '#fbbf24',
    glow: 'rgba(245, 158, 11, 0.6)',
    hint: 'Operating your Windows desktop',
  },
  VERIFYING: {
    label: 'Verifying',
    color: '#10b981',
    secondary: '#22d3ee',
    tertiary: '#34d399',
    glow: 'rgba(16, 185, 129, 0.55)',
    hint: 'Confirming real-time outcome',
  },
  SPEAKING: {
    label: 'Speaking',
    color: '#38bdf8',
    secondary: '#a78bfa',
    tertiary: '#2dd4bf',
    glow: 'rgba(56, 189, 248, 0.7)',
    hint: 'Click orb to interrupt',
  },
  PAUSED: {
    label: 'Paused',
    color: '#f59e0b',
    secondary: '#64748b',
    tertiary: '#f59e0b',
    glow: 'rgba(245, 158, 11, 0.3)',
    hint: 'Assistant paused',
  },
  STOPPED: {
    label: 'Stopped',
    color: '#ef4444',
    secondary: '#991b1b',
    tertiary: '#f43f5e',
    glow: 'rgba(239, 68, 68, 0.45)',
    hint: 'Emergency stop active',
  },
  MUTED: {
    label: 'Mic Muted',
    color: '#64748b',
    secondary: '#475569',
    tertiary: '#94a3b8',
    glow: 'rgba(100, 116, 139, 0.25)',
    hint: 'Click orb to start listening',
  },
};

export const AstraOrb: React.FC<Props> = ({
  voiceState,
  levelDbfs,
  isMuted,
  isLiveActive,
  onClick,
  size = 'lg',
}) => {
  const effectiveKey = isMuted && voiceState !== 'SPEAKING' && voiceState !== 'EXECUTING' && voiceState !== 'STOPPED'
    ? 'MUTED'
    : voiceState;
  const theme = ASTRA_THEMES[effectiveKey] || ASTRA_THEMES.LISTENING;

  // Normalize dBFS (-55..-8) → 0..1
  const normalized = isMuted ? 0 : Math.max(0, Math.min(1, (levelDbfs + 55) / 45));
  const isEnergetic = effectiveKey === 'CAPTURING' || effectiveKey === 'SPEAKING' || effectiveKey === 'TRANSCRIBING' || effectiveKey === 'EXECUTING';
  const energyScale = 1 + normalized * 0.16 + (isEnergetic ? 0.04 : 0);

  const cssVars = {
    '--orb-c1': theme.color,
    '--orb-c2': theme.secondary,
    '--orb-c3': theme.tertiary,
    '--orb-glow': theme.glow,
    '--orb-scale': energyScale.toFixed(3),
  } as React.CSSProperties;

  const isSmall = size === 'sm';

  return (
    <button
      type="button"
      className={`astra-orb-stage ${isSmall ? 'astra-orb-sm' : 'astra-orb-lg'} astra-state-${effectiveKey.toLowerCase()}`}
      style={cssVars}
      onClick={onClick}
      aria-label={`${theme.label}. ${theme.hint}`}
      title={theme.hint}
    >
      {/* Expanding concentric transmission sonar waves */}
      {!isMuted && (isLiveActive || isEnergetic) && (
        <>
          <span className="astra-ring astra-ring-1" />
          <span className="astra-ring astra-ring-2" />
          <span className="astra-ring astra-ring-3" />
        </>
      )}

      {/* Soft spinning chromatic aurora halo */}
      <span className="astra-aurora-halo" />
      <span className="astra-aurora-halo astra-aurora-halo-rev" />

      {/* Outer glass containment ring */}
      <span className="astra-glass-shell">
        {/* Fluid morphing plasma sphere */}
        <span className="astra-plasma-core">
          <span className="astra-plasma-sheen" />
          {/* Live embedded equalizer wave */}
          <span className="astra-core-wave" aria-hidden="true">
            {[0, 1, 2, 3, 4].map((idx) => {
              const weight = idx === 2 ? 1.0 : idx === 1 || idx === 3 ? 0.72 : 0.45;
              const base = isMuted ? 16 : isEnergetic ? 32 : 20;
              const dyn = isMuted ? 0 : normalized * 60 * weight;
              return (
                <span
                  key={idx}
                  className="astra-core-bar"
                  style={{
                    height: `${Math.min(86, base + dyn)}%`,
                    animationDelay: `${idx * 0.11}s`,
                  }}
                />
              );
            })}
          </span>
        </span>
      </span>
    </button>
  );
};
