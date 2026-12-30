"""
Base reasoning provider abstraction.
Decouples the planning and execution layers from specific AI model endpoints.
"""

from __future__ import annotations

from abc import ABC, abstractmethod
from typing import Any, Dict, List, Optional
from .schema import CommandPlan


class AIReasoningProvider(ABC):
    @abstractmethod
    async def plan_command(
        self,
        user_utterance: str,
        screen_observation: Optional[Dict[str, Any]] = None,
        recent_context: Optional[List[Dict[str, Any]]] = None,
    ) -> CommandPlan:
        """
        Translates a natural language user instruction into a structured, bounded CommandPlan.
        """
        pass

