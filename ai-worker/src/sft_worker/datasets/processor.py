from __future__ import annotations
from dataclasses import dataclass, asdict
from pathlib import Path
from typing import Any
import json


class DatasetValidationError(ValueError):
    """Raised when a dataset cannot be parsed or normalized."""


@dataclass
class ValidationReport:
    valid: bool
    sample_count: int
    duplicate_ratio: float
    average_character_length: float
    max_character_length: int
    anomaly_count: int
    errors: list[str]

    def to_dict(self) -> dict:
        return asdict(self)


def _read(path: Path) -> list[dict[str, Any]]:
    if not path.exists():
        raise DatasetValidationError("file does not exist")
    if path.stat().st_size == 0:
        raise DatasetValidationError("file is empty")
    try:
        if path.suffix.lower() == ".jsonl":
            return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]
        value = json.loads(path.read_text(encoding="utf-8"))
        return value if isinstance(value, list) else [value]
    except (json.JSONDecodeError, UnicodeDecodeError) as exc:
        raise DatasetValidationError(f"invalid JSON: {exc}") from exc


def _sharegpt_to_alpaca(sample: dict) -> dict:
    turns = sample.get("conversations") or sample.get("messages")
    if not isinstance(turns, list):
        raise DatasetValidationError("missing conversations")
    user, assistant = None, None
    for turn in turns:
        role = turn.get("from", turn.get("role", "")).lower()
        text = turn.get("value", turn.get("content", ""))
        if role in {"human", "user"} and user is None:
            user = text
        elif role in {"gpt", "assistant"} and user is not None:
            assistant = text
            break
    if not user or not assistant:
        raise DatasetValidationError("ShareGPT sample needs a user/assistant pair")
    return {"instruction": str(user), "input": "", "output": str(assistant)}


def normalize_sample(sample: dict) -> dict:
    if "conversations" in sample or "messages" in sample:
        return _sharegpt_to_alpaca(sample)
    instruction, output = sample.get("instruction"), sample.get("output")
    if not isinstance(instruction, str) or not instruction.strip():
        raise DatasetValidationError("missing instruction")
    if not isinstance(output, str) or not output.strip():
        raise DatasetValidationError("missing output")
    return {"instruction": instruction.strip(), "input": str(sample.get("input", "")), "output": output.strip()}


def validate_and_normalize(source: Path, output_dir: Path) -> tuple[Path, Path, ValidationReport]:
    raw = _read(source)
    if not raw:
        raise DatasetValidationError("dataset has no samples")
    normalized, errors = [], []
    for index, sample in enumerate(raw):
        try:
            if not isinstance(sample, dict):
                raise DatasetValidationError("sample is not an object")
            normalized.append(normalize_sample(sample))
        except DatasetValidationError as exc:
            errors.append(f"sample {index}: {exc}")
    if not normalized:
        raise DatasetValidationError("; ".join(errors))
    serialized = [json.dumps(x, ensure_ascii=False, sort_keys=True) for x in normalized]
    lengths = [len(x["instruction"] + x["input"] + x["output"]) for x in normalized]
    report = ValidationReport(
        valid=not errors, sample_count=len(normalized),
        duplicate_ratio=round(1 - len(set(serialized)) / len(serialized), 4),
        average_character_length=round(sum(lengths) / len(lengths), 2),
        max_character_length=max(lengths), anomaly_count=len(errors), errors=errors,
    )
    output_dir.mkdir(parents=True, exist_ok=True)
    normalized_path, report_path = output_dir / "normalized.jsonl", output_dir / "validation_report.json"
    normalized_path.write_text("\n".join(serialized) + "\n", encoding="utf-8")
    report_path.write_text(json.dumps(report.to_dict(), ensure_ascii=False, indent=2), encoding="utf-8")
    return normalized_path, report_path, report
