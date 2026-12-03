from __future__ import annotations
import json


def exact_match(prediction: str, reference: str) -> float:
    return float(prediction.strip() == reference.strip())


def json_validity(text: str) -> float:
    try:
        json.loads(text)
        return 1.0
    except (json.JSONDecodeError, TypeError):
        return 0.0


def keyword_coverage(prediction: str, keywords: list[str]) -> float:
    return sum(k.lower() in prediction.lower() for k in keywords) / len(keywords) if keywords else 1.0


def length_ratio(prediction: str, reference: str) -> float | None:
    return len(prediction) / len(reference) if reference else None


def rouge_l(prediction: str, reference: str) -> float:
    if not prediction or not reference:
        return 0.0
    previous = [0] * (len(reference) + 1)
    for predicted in prediction:
        current = [0]
        for index, expected in enumerate(reference, 1):
            current.append(previous[index - 1] + 1 if predicted == expected else max(previous[index], current[-1]))
        previous = current
    lcs = previous[-1]
    precision, recall = lcs / len(prediction), lcs / len(reference)
    return 2 * precision * recall / (precision + recall) if precision + recall else 0.0


def structured_json_metrics(text: str, reference: str | None, required_fields: list[str]) -> dict:
    try:
        parsed = json.loads(text)
    except (json.JSONDecodeError, TypeError):
        return {"jsonValidity": 0.0, "requiredFieldHitRate": 0.0, "fieldValueAccuracy": 0.0}
    if not isinstance(parsed, dict):
        return {"jsonValidity": 1.0, "requiredFieldHitRate": 0.0, "fieldValueAccuracy": 0.0}
    hit = sum(field in parsed for field in required_fields) / len(required_fields) if required_fields else 1.0
    accuracy = 0.0
    if reference:
        try:
            expected = json.loads(reference)
            if not isinstance(expected, dict):
                return {"jsonValidity": 1.0, "requiredFieldHitRate": hit, "fieldValueAccuracy": 0.0}
            fields = required_fields or list(expected)
            accuracy = sum(f in parsed and f in expected and parsed[f] == expected[f] for f in fields) / len(fields) if fields else 1.0
        except json.JSONDecodeError:
            accuracy = 0.0
    return {"jsonValidity": 1.0, "requiredFieldHitRate": hit, "fieldValueAccuracy": accuracy}


def percentile(values: list[float], p: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    position = (len(ordered) - 1) * p
    low, high = int(position), min(int(position) + 1, len(ordered)-1)
    return ordered[low] + (ordered[high] - ordered[low]) * (position-low)
