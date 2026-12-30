import React, { useState } from 'react';
import { ApiService } from '../services/api';
import { CommandExecutionResult, ApprovalToken } from '../types';

interface Props {
  onApprovalNeeded: (token: ApprovalToken) => void;
  onCommandComplete: () => void;
}

export const CommandPanel: React.FC<Props> = ({ onApprovalNeeded, onCommandComplete }) => {
  const [commandInput, setCommandInput] = useState('');
  const [isExecuting, setIsExecuting] = useState(false);
  const [lastResult, setLastResult] = useState<CommandExecutionResult | null>(null);
  const [clarification, setClarification] = useState<string | null>(null);

  const handleSubmit = async (e?: React.FormEvent) => {
    if (e) e.preventDefault();
    if (!commandInput.trim() || isExecuting) return;

    try {
      setIsExecuting(true);
      setClarification(null);
      const res = await ApiService.sendCommand(commandInput);
      setLastResult(res);

      if (res.status === 'AWAITING_CLARIFICATION' && res.clarification_question) {
        setClarification(res.clarification_question);
      } else if (res.status === 'APPROVAL_REQUIRED' && res.approval_token) {
        onApprovalNeeded(res.approval_token);
      }

      setCommandInput('');
      onCommandComplete();
    } catch (err: any) {
      alert(`Command Error: ${err.message}`);
    } finally {
      setIsExecuting(false);
    }
  };

  return (
    <div className="panel">
      <div className="panel-header">
        <span>COMMAND INTERACTION & EXECUTION</span>
      </div>

      <div className="panel-body">
        {clarification && (
          <div style={{ background: '#1e293b', border: '1px solid var(--accent-cyan)', padding: '12px', borderRadius: '6px' }}>
            <div style={{ fontSize: '0.75rem', color: 'var(--accent-cyan)', fontWeight: 700 }}>CLARIFICATION NEEDED</div>
            <div style={{ fontSize: '0.9rem', marginTop: '4px' }}>{clarification}</div>
          </div>
        )}

        <form onSubmit={handleSubmit} className="input-group">
          <input
            type="text"
            className="input-text"
            placeholder="Speak or type natural command (e.g., 'Open Notepad', 'type Hello world')..."
            value={commandInput}
            onChange={(e) => setCommandInput(e.target.value)}
            disabled={isExecuting}
          />
          <button type="submit" className="btn btn-secondary" disabled={isExecuting}>
            {isExecuting ? 'Processing...' : 'Send'}
          </button>
        </form>

        {lastResult && (
          <div className="status-card" style={{ fontSize: '0.85rem' }}>
            <div className="status-label">Last Execution Outcome</div>
            <div style={{ fontWeight: 600, color: lastResult.status === 'COMPLETED' ? 'var(--accent-emerald)' : 'var(--accent-amber)' }}>
              Status: {lastResult.status} {lastResult.user_intent && `• Intent: ${lastResult.user_intent}`}
            </div>
            {lastResult.actions?.map((act, idx) => (
              <div key={idx} style={{ marginTop: '8px', paddingLeft: '8px', borderLeft: '2px solid var(--accent-blue)' }}>
                <div><strong>Action:</strong> {act.action} - {act.message}</div>
                <div style={{ color: 'var(--text-muted)', fontSize: '0.78rem' }}>Verification: {act.verification.status} - {act.verification.message}</div>
              </div>
            ))}
          </div>
        )}
      </div>
    </div>
  );
};

