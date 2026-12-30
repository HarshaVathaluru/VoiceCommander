import pytest
from backend.reasoning.gemini_provider import gemini_provider
from backend.reasoning.local_provider import local_provider
from backend.reasoning.schema import CommandPlan, ActionProposal, TargetSpec


@pytest.mark.asyncio
async def test_equivalent_phrasings_produce_equivalent_plans():
    phrasings = [
        "open notepad",
        "launch a text editor",
        "can you start notepad",
        "bring up notepad",
        "fire up notepad",
    ]
    for phrase in phrasings:
        plan = await gemini_provider.plan_command(user_utterance=phrase)
        assert isinstance(plan, CommandPlan)
        assert len(plan.proposals) >= 1
        assert plan.proposals[0].action == "launch_app"
        assert plan.proposals[0].parameters.get("app_name") == "notepad"


@pytest.mark.asyncio
async def test_ambiguous_instructions_trigger_clarification():
    ambiguous_commands = [
        "click that",
        "click it",
        "select this",
        "open that",
        "do it",
    ]
    for cmd in ambiguous_commands:
        plan = await gemini_provider.plan_command(user_utterance=cmd)
        assert len(plan.proposals) >= 1
        prop = plan.proposals[0]
        assert prop.action == "ask_user"
        assert prop.requires_clarification is True
        assert prop.clarification_question is not None
        assert len(prop.clarification_question) > 5


@pytest.mark.asyncio
async def test_follow_up_relative_command_uses_context():
    # Context where user previously opened calculator
    mock_context = [
        {
            "user_text": "open calc",
            "target_app": "calc",
            "outcome": "Calculator window opened",
        }
    ]
    # Follow-up: "close it"
    plan = await gemini_provider.plan_command(
        user_utterance="close it",
        recent_context=mock_context,
    )
    assert len(plan.proposals) >= 1
    assert plan.proposals[0].action == "close_window"
    assert plan.proposals[0].target.application == "calc"


@pytest.mark.asyncio
async def test_type_that_resolves_previous_text():
    mock_context = [
        {
            "user_text": "Hello World from Voice Commander",
            "target_app": "notepad",
            "outcome": "Saved",
        }
    ]
    plan = await gemini_provider.plan_command(
        user_utterance="type that",
        recent_context=mock_context,
    )
    assert len(plan.proposals) >= 1
    assert plan.proposals[0].action == "type_text"
    assert plan.proposals[0].parameters.get("text") == "Hello World from Voice Commander"


def test_schema_rejects_unallowlisted_action():
    bad_plan = CommandPlan(
        user_intent="Run malicious script",
        proposals=[
            ActionProposal(
                action="execute_arbitrary_shell_script",
                target=TargetSpec(description="shell"),
                parameters={"code": "del /f *"},
                expected_result="files deleted",
            )
        ],
    )
    validated = gemini_provider._validate_and_sanitize_plan(bad_plan, "run script")
    assert validated is None  # Must be rejected completely


def test_low_confidence_converts_to_clarification():
    uncertain_plan = CommandPlan(
        user_intent="Unsure intent",
        proposals=[
            ActionProposal(
                action="click",
                target=TargetSpec(description="uncertain button"),
                expected_result="clicked",
                confidence=0.45,  # Low confidence (< 0.65)
            )
        ],
    )
    sanitized = gemini_provider._validate_and_sanitize_plan(uncertain_plan, "click the icon")
    assert sanitized is not None
    assert sanitized.proposals[0].action == "ask_user"
    assert sanitized.proposals[0].requires_clarification is True

