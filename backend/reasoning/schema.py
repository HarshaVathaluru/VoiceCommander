"""
Structured Action Contract schema.
AI reasoning produces proposals conforming strictly to this format.
Never accepts arbitrary executable code from LLM.
"""
from typing import Dict, Any, Optional, List
from pydantic import BaseModel, Field


class TargetCoordinates(BaseModel):
    x: int
    y: int


class BoundingBox(BaseModel):
    left: int
    top: int
    width: int
    height: int


class TargetSpec(BaseModel):
    description: str = Field(description="Natural language description of the target on screen")
    application: Optional[str] = Field(default=None, description="Active application name if known")
    coordinates: Optional[TargetCoordinates] = Field(default=None, description="Estimated (x, y) target coordinates")
    bounding_box: Optional[BoundingBox] = Field(default=None, description="Estimated bounding box")


class ActionProposal(BaseModel):
    action: str = Field(description="Allowlisted action verb: click, double_click, right_click, type_text, press_key, hotkey, scroll, launch_app, activate_window, wait, ask_user")
    target: TargetSpec = Field(description="Structured target details")
    parameters: Dict[str, Any] = Field(default_factory=dict, description="Action specific parameters, e.g. text or key")
    expected_result: str = Field(description="What visual outcome confirms this action succeeded")
    confidence: float = Field(ge=0.0, le=1.0, default=0.9, description="Confidence score between 0.0 and 1.0")
    risk: str = Field(default="low", description="Advisory risk label from reasoning")
    requires_clarification: bool = Field(default=False, description="True if target or intent is ambiguous")
    clarification_question: Optional[str] = Field(default=None, description="Concise question to ask user if ambiguous")


class CommandPlan(BaseModel):
    user_intent: str = Field(description="Interpreted commander intent")
    proposals: List[ActionProposal] = Field(description="Sequential bounded actions to execute")
    notes: Optional[str] = None

