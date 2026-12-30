import React from 'react';
import { PipelineStage, VoiceState } from '../types';

interface Props {
  stage: PipelineStage | string;
  voiceState: VoiceState | string;
  detail?: string;
}

const STEPS: Array<{ key: string; label: string }> = [
  { key: 'LISTEN', label: 'Listen' },
  { key: 'OBSERVING', label: 'Observe' },
  { key: 'PLANNING', label: 'Think' },
  { key: 'EXECUTING', label: 'Act' },
  { key: 'VERIFYING', label: 'Verify' },
  { key: 'SPEAKING', label: 'Speak' },
];

function resolveActiveIndex(stage: string, voiceState: string): number {
  if (stage === 'OBSERVING' || voiceState === 'OBSERVING') return 1;
  if (stage === 'PLANNING' || voiceState === 'TRANSCRIBING' || voiceState === 'PLANNING') return 2;
  if (stage === 'EXECUTING' || stage === 'AWAITING_APPROVAL' || voiceState === 'EXECUTING') return 3;
  if (stage === 'VERIFYING' || voiceState === 'VERIFYING') return 4;
  if (stage === 'SPEAKING' || voiceState === 'SPEAKING') return 5;
  if (voiceState === 'LISTENING' || voiceState === 'CAPTURING') return 0;
  return -1;
}

export const TransmissionStrip: React.FC<Props> = ({ stage, voiceState, detail }) => {
  const activeIdx = resolveActiveIndex(stage, voiceState);

  return (
    <div className="tx-strip-wrap" aria-label="Live assistant transmission pipeline">
      <div className="tx-strip">
        {STEPS.map((step, idx) => {
          const isActive = idx === activeIdx;
          const isPast = activeIdx > idx;
          return (
            <React.Fragment key={step.key}>
              <div className={`tx-node ${isActive ? 'tx-node-active' : ''} ${isPast ? 'tx-node-done' : ''}`}>
                <span className="tx-node-dot" />
                <span className="tx-node-label">{step.label}</span>
              </div>
              {idx < STEPS.length - 1 && (
                <div className={`tx-beam ${isPast ? 'tx-beam-filled' : ''} ${isActive ? 'tx-beam-flowing' : ''}`}>
                  <span className="tx-beam-pulse" />
                </div>
              )}
            </React.Fragment>
          );
        })}
      </div>
      {detail && stage !== 'IDLE' && stage !== 'LISTENING' && (
        <div className="tx-detail">{detail}</div>
      )}
    </div>
  );
};
