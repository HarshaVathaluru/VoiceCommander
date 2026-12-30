import React, { useEffect } from 'react';
import { ApprovalToken } from '../types';
import { ApiService } from '../services/api';

interface Props {
  token: ApprovalToken;
  onDecision: (approved: boolean) => void;
}

export const ApprovalDialog: React.FC<Props> = ({ token, onDecision }) => {
  const isConfirmMatch = Boolean((token as any).is_confirmation || (token as any).risk_level === 'confirm');
  const reason = (token as any).reason || '';

  const handleApprove = async () => {
    await ApiService.sendApprovalDecision(token, true);
    onDecision(true);
  };

  const handleReject = async () => {
    await ApiService.sendApprovalDecision(token, false);
    onDecision(false);
  };

  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === 'Escape') handleReject();
      if (e.key === 'Enter' && isConfirmMatch) handleApprove();
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  });

  return (
    <div className="modal-overlay" role="dialog" aria-modal="true" aria-labelledby="approval-title">
      <div className="modal-card">
        <div className="modal-header">
          <span className={`modal-badge ${isConfirmMatch ? 'badge-idle' : ''}`}>
            {isConfirmMatch ? 'CONFIRM ACTION' : 'HIGH RISK'}
          </span>
          <h3 id="approval-title" className="modal-title">
            {isConfirmMatch ? 'Did you mean this?' : 'Operator Confirmation Required'}
          </h3>
        </div>

        <p className="modal-desc">
          {reason || 'Confirm before executing this action. You can also say "yes" or "no" by voice.'}
        </p>

        <div className="modal-detail-box">
          <div className="modal-detail-row">
            <span className="modal-label">Action</span>
            <strong className="text-cyan">{token.action.toUpperCase()}</strong>
          </div>
          <div className="modal-detail-row">
            <span className="modal-label">Target</span>
            <span>{token.target.description}</span>
          </div>
          {token.parameters && Object.keys(token.parameters).length > 0 && (
            <div className="modal-detail-row">
              <span className="modal-label">Details</span>
              <code className="modal-code">{JSON.stringify(token.parameters)}</code>
            </div>
          )}
        </div>

        <div className="modal-actions">
          <button type="button" className="pill-btn pill-btn-lg" onClick={handleReject}>
            {isConfirmMatch ? 'Cancel' : 'Reject'}
          </button>
          <button
            type="button"
            className={`pill-btn pill-btn-lg ${isConfirmMatch ? 'pill-btn-active' : 'pill-btn-amber'}`}
            onClick={handleApprove}
          >
            {isConfirmMatch ? 'Yes, Execute' : 'Confirm & Execute'}
          </button>
        </div>
      </div>
    </div>
  );
};
