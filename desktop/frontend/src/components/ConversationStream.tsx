import React, { useEffect, useRef } from 'react';
import { ConversationEntry } from '../types';

interface Props {
  entries: ConversationEntry[];
  interimTranscript: string;
}

export const ConversationStream: React.FC<Props> = ({ entries, interimTranscript }) => {
  const endRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    endRef.current?.scrollIntoView({ behavior: 'smooth', block: 'end' });
  }, [entries.length, interimTranscript]);

  if (entries.length === 0 && !interimTranscript) {
    return null;
  }

  return (
    <div className="conv-stream" role="log" aria-live="polite" aria-label="Conversation transcript">
      {entries.map((entry) => {
        const ver = entry.verificationStatus;
        const verClass =
          ver === 'SUCCESS'
            ? 'chip-success'
            : ver === 'FAILURE' || entry.status === 'FAILED' || entry.status === 'VALIDATION_FAILED'
            ? 'chip-error'
            : ver === 'INCONCLUSIVE'
            ? 'chip-warn'
            : 'chip-info';

        return (
          <div key={entry.id} className={`conv-bubble-row conv-row-${entry.role}`}>
            <div className={`conv-bubble conv-${entry.role}`}>
              <div className="conv-meta">
                <span className="conv-role-label">
                  {entry.role === 'user'
                    ? entry.source === 'text'
                      ? 'You'
                      : 'Voice'
                    : entry.role === 'assistant'
                    ? 'Commander'
                    : 'System'}
                </span>
                <span className="conv-time">
                  {new Date(entry.ts).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}
                </span>
              </div>
              <div className="conv-text">{entry.text}</div>

              {(entry.linkUrl || entry.fallbackLinkUrl) && (
                <div className="conv-badges">
                  {entry.linkUrl && (() => {
                    const isWebHttp = /^https?:\/\//i.test(entry.linkUrl);
                    const label = entry.linkUrl.startsWith('intent:') || !isWebHttp
                      ? entry.linkUrl.startsWith('tel:')
                        ? 'Dial Now ↗'
                        : entry.linkUrl.startsWith('sms:')
                        ? 'Open Messages ↗'
                        : entry.linkUrl.startsWith('mailto:')
                        ? 'Open Email ↗'
                        : 'Open App ↗'
                      : 'Open Link ↗';
                    return (
                      <a
                        href={entry.linkUrl}
                        target={isWebHttp ? '_blank' : undefined}
                        rel={isWebHttp ? 'noopener noreferrer' : undefined}
                        className="conv-link-btn"
                      >
                        {label}
                      </a>
                    );
                  })()}
                  {entry.fallbackLinkUrl && (
                    <a
                      href={entry.fallbackLinkUrl}
                      target="_blank"
                      rel="noopener noreferrer"
                      className="conv-link-btn conv-link-secondary"
                    >
                      Open Web ↗
                    </a>
                  )}
                </div>
              )}

              {(entry.intent || entry.verificationStatus) && (
                <div className="conv-badges">
                  {entry.intent && <span className="conv-chip chip-info">{entry.intent}</span>}
                  {entry.actionName && entry.actionName !== 'respond' && (
                    <span className="conv-chip chip-neutral">{entry.actionName}</span>
                  )}
                  {entry.verificationStatus && (
                    <span className={`conv-chip ${verClass}`}>
                      {entry.verificationStatus}
                    </span>
                  )}
                </div>
              )}
            </div>
          </div>
        );
      })}

      {interimTranscript && (
        <div className="conv-bubble-row conv-row-user">
          <div className="conv-bubble conv-user conv-interim">
            <div className="conv-meta">
              <span className="conv-role-label">Hearing live...</span>
              <span className="conv-live-dot" />
            </div>
            <div className="conv-text">{interimTranscript}</div>
          </div>
        </div>
      )}

      <div ref={endRef} />
    </div>
  );
};
