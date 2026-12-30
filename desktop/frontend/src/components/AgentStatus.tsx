import React from 'react';
import { AgentStatus } from '../types';

interface Props {
  status: AgentStatus | null;
  isConnected: boolean;
}

export const AgentStatusComponent: React.FC<Props> = ({ status, isConnected }) => {
  const getStateBadgeClass = (state?: string) => {
    switch (state) {
      case 'LISTENING': return 'badge badge-listening';
      case 'EXECUTING': return 'badge badge-executing';
      case 'PAUSED': return 'badge badge-paused';
      case 'STOPPED': return 'badge badge-stopped';
      default: return 'badge badge-idle';
    }
  };

  return (
    <div className="panel">
      <div className="panel-header">
        <span>AGENT OPERATION STATUS</span>
        <span className={isConnected ? 'badge badge-listening' : 'badge badge-stopped'}>
          {isConnected ? '● Connected' : '○ Offline'}
        </span>
      </div>
      <div className="panel-body">
        <div className="status-grid">
          <div className="status-card">
            <div className="status-label">Operational State</div>
            <div className="status-value">
              <span className={getStateBadgeClass(status?.state)}>
                {status?.state || 'CONNECTING...'}
              </span>
            </div>
          </div>

          <div className="status-card">
            <div className="status-label">Wake Phrase</div>
            <div className="status-value" style={{ color: 'var(--accent-cyan)' }}>
              "{status?.wake_phrase || 'Hey Commander'}"
            </div>
          </div>

          <div className="status-card">
            <div className="status-label">Active Session ID</div>
            <div className="status-value" style={{ fontSize: '0.8rem', fontFamily: 'var(--font-mono)' }}>
              {status?.session?.session_id || 'None'}
            </div>
          </div>

          <div className="status-card">
            <div className="status-label">In-Memory Turns</div>
            <div className="status-value">
              {status?.session?.turn_count || 0} / 5
            </div>
          </div>
        </div>

        <div className="status-card" style={{ marginTop: '4px' }}>
          <div className="status-label">Last Agent Event</div>
          <div className="status-value" style={{ fontSize: '0.85rem', color: '#94a3b8' }}>
            {status?.last_event || 'Waiting for system...'}
          </div>
        </div>
      </div>
    </div>
  );
};

