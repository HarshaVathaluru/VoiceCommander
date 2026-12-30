"""
Unit tests for RiskClassifier and Operator Approval binding.
"""
import pytest
import time
from backend.safety.risk_classifier import risk_classifier, RiskLevel


def test_low_risk_classification():
    level, reason, req_appr = risk_classifier.classify_action(
        action="click",
        target={"description": "Close button"},
        parameters={},
    )
    assert level == RiskLevel.LOW
    assert req_appr is False


def test_high_risk_classification_keywords():
    sensitive_targets = [
        {"description": "Delete customer database file"},
        {"description": "Send confirmation email to all users"},
        {"description": "Pay invoice balance via credit card"},
        {"description": "Transfer funds to bank account"},
        {"description": "Shutdown computer system"},
    ]
    for target in sensitive_targets:
        level, reason, req_appr = risk_classifier.classify_action(
            action="click",
            target=target,
            parameters={},
        )
        assert level == RiskLevel.HIGH, f"Failed for target: {target}"
        assert req_appr is True


def test_approval_token_validation_and_expiration():
    target = {"description": "Delete all notes"}
    token = risk_classifier.create_approval_token("click", target, {})
    assert token["approved"] is False

    # Simulate user approval
    token["approved"] = True
    assert risk_classifier.validate_approval(token, "click", target) is True

    # Target tampering invalidates approval
    tampered_target = {"description": "Delete system files"}
    assert risk_classifier.validate_approval(token, "click", tampered_target) is False

    # Action tampering invalidates approval
    assert risk_classifier.validate_approval(token, "launch_app", target) is False

    # Expiration invalidates approval
    token["expires_at"] = time.time() - 1.0
    assert risk_classifier.validate_approval(token, "click", target) is False

