from __future__ import annotations

import hashlib
import json
from typing import Any

from ..clients.openai import OpenAICompatibleClient


class OpenAIJudge:
    prompt_version = "pairwise-v1"

    def __init__(self, config: dict[str, Any], client: OpenAICompatibleClient | None = None):
        self.config = config
        self.client = client or OpenAICompatibleClient(float(config.get("timeoutSeconds", 60)))

    async def compare(self, prompt: str, base_answer: str, candidate_answer: str) -> dict:
        swapped = int(hashlib.sha256(prompt.encode()).hexdigest(), 16) % 2 == 0
        a, b = (candidate_answer, base_answer) if swapped else (base_answer, candidate_answer)
        rubric = self.config.get("rubric", "Judge correctness, relevance, completeness, and clarity.")
        system = (
            "You are an impartial evaluator. Return only one JSON object with keys winner "
            "(A, B, TIE, or BOTH_BAD), reason, and scores. scores must contain correctness, "
            "relevance, completeness, and clarity, each with numeric A and B values from 1 to 5."
        )
        user = f"Rubric: {rubric}\n\nPrompt:\n{prompt}\n\nAnswer A:\n{a}\n\nAnswer B:\n{b}"
        response = await self.client.chat(
            self.config,
            [{"role": "system", "content": system}, {"role": "user", "content": user}],
            temperature=0,
            response_format={"type": "json_object"},
        )
        raw = self.client.content(response)
        try:
            parsed = json.loads(raw)
        except json.JSONDecodeError as exc:
            raise ValueError("judge did not return valid JSON") from exc
        display = str(parsed.get("winner", "")).upper()
        if display not in {"A", "B", "TIE", "BOTH_BAD"}:
            raise ValueError("judge winner must be A, B, TIE, or BOTH_BAD")
        if display in {"TIE", "BOTH_BAD"}:
            logical = display
        elif swapped:
            logical = "CANDIDATE" if display == "A" else "BASE"
        else:
            logical = "BASE" if display == "A" else "CANDIDATE"
        return {
            "winner": logical, "displayWinner": display, "swapped": swapped,
            "judgeModel": self.config.get("modelName"), "promptVersion": self.prompt_version,
            "scores": parsed.get("scores", {}), "reason": str(parsed.get("reason", "")),
            "rawResponse": raw,
        }
