import hashlib


class MockJudge:
    prompt_version = "pairwise-v1"
    model = "mock-judge"

    def compare(self, prompt: str, base_answer: str, candidate_answer: str) -> dict:
        swapped = int(hashlib.sha256(prompt.encode()).hexdigest(), 16) % 2 == 0
        a, b = (candidate_answer, base_answer) if swapped else (base_answer, candidate_answer)
        winner = "A" if len(a.strip()) >= len(b.strip()) else "B"
        logical = ("CANDIDATE" if winner == "A" else "BASE") if swapped else ("BASE" if winner == "A" else "CANDIDATE")
        return {"winner": logical, "displayWinner": winner, "swapped": swapped, "judgeModel": self.model,
                "promptVersion": self.prompt_version,
                "scores": {"correctness": {"A": 4 if winner == "A" else 3, "B": 4 if winner == "B" else 3},
                           "relevance": {"A": 4, "B": 4}},
                "reason": "Deterministic mock comparison", "rawResponse": f'{{"winner":"{winner}"}}'}
