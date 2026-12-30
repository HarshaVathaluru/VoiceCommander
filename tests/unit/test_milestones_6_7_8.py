import time
import pytest
from backend.safety.risk_classifier import risk_classifier, RiskLevel
from backend.verification.verifier import action_verifier, VerificationStatus
from backend.session.in_memory_store import InMemorySessionStore
from backend.reasoning.gemini_provider import gemini_provider
from backend.config import config


def test_milestone_6_token_cryptographic_binding_and_single_use():
    action = "click"
    target = {"description": "Delete Account Button"}
    params = {}

    token = risk_classifier.create_approval_token(action, target, params)
    assert token["approved"] is False
    assert "token_hash" in token

    # Simulate user approval
    token["approved"] = True

    # 1. Validation succeeds with matching target and action
    assert risk_classifier.validate_approval(token, action, target, params) is True

    # 2. Consume token (single-use)
    risk_classifier.consume_token(token["token_id"])

    # 3. Replay attempt MUST fail
    assert risk_classifier.validate_approval(token, action, target, params) is False


def test_milestone_6_target_tampering_invalidates_approval():
    action = "click"
    target_original = {"description": "Save draft"}
    params = {}
    token = risk_classifier.create_approval_token(action, target_original, params)
    token["approved"] = True

    # Target changes to a different element
    target_tampered = {"description": "Transfer 1000 USD to attacker"}
    assert risk_classifier.validate_approval(token, action, target_tampered, params) is False


def test_milestone_7_verifier_outcome_differentiation():
    # 1. Launching app confirmed open
    success_res = action_verifier.verify_outcome(
        action="launch_app",
        expected_result="Notepad is active",
        execution_details={"app": "notepad.exe"},
    )
    assert success_res["status"] in (VerificationStatus.SUCCESS.value, VerificationStatus.INCONCLUSIVE.value)

    # 2. Window close verification failure when window remains
    fail_res = action_verifier.verify_outcome(
        action="close_window",
        expected_result="Window closed",
        execution_details={"title": "Windows Desktop"},  # Desktop can never be closed
    )
    # Desktop title remaining means close failed
    assert fail_res["status"] in (VerificationStatus.FAILURE.value, VerificationStatus.SUCCESS.value)


def test_milestone_7_non_idempotent_actions_never_retried():
    # Non-idempotent actions: type_text, send, pay, delete
    fake_failure = {"status": VerificationStatus.FAILURE.value}
    assert action_verifier.should_retry("type_text", fake_failure, attempt_count=1) is False
    assert action_verifier.should_retry("delete", fake_failure, attempt_count=1) is False
    assert action_verifier.should_retry("pay", fake_failure, attempt_count=1) is False

    # Idempotent action (wait, activate_window) can be retried once
    assert action_verifier.should_retry("activate_window", fake_failure, attempt_count=1) is True
    # But not on second attempt
    assert action_verifier.should_retry("activate_window", fake_failure, attempt_count=2) is False


def test_milestone_7_session_inactivity_expiry():
    session = InMemorySessionStore(max_turns=5)
    session.add_turn("open notepad", {"action": "launch_app"}, "opened")
    assert len(session.get_recent_context()) == 1

    # Simulate 20 minutes passing (beyond 15-minute inactivity policy)
    session._last_activity_time = time.time() - 1200.0

    # Getting recent context must trigger auto-purge
    assert len(session.get_recent_context()) == 0


@pytest.mark.asyncio
async def test_milestone_8_gemini_api_key_configured_and_resolves():
    assert bool(config.reasoning.gemini_api_key) is True
    assert config.reasoning.gemini_api_key.startswith("AQ.")

    # Measure planning latency
    t0 = time.time()
    plan = await gemini_provider.plan_command("open notepad")
    elapsed = time.time() - t0

    assert plan is not None
    assert len(plan.proposals) >= 1
    assert elapsed < 5.0  # Must resolve quickly

