from __future__ import annotations
from dataclasses import dataclass, asdict
from pathlib import Path
from typing import Any
import hashlib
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
            return [
                json.loads(line)
                for line in path.read_text(encoding="utf-8").splitlines()
                if line.strip()
            ]
        value = json.loads(path.read_text(encoding="utf-8"))
        return value if isinstance(value, list) else [value]
    except (json.JSONDecodeError, UnicodeDecodeError) as exc:
        raise DatasetValidationError(f"invalid JSON: {exc}") from exc


def _sharegpt_to_alpaca(sample: dict) -> dict:
    turns = sample.get("conversations") or sample.get("messages")
    if not isinstance(turns, list):
        raise DatasetValidationError("missing conversations")
    roles = {
        "human": "user",
        "gpt": "assistant",
        "user": "user",
        "assistant": "assistant",
        "system": "system",
    }
    messages = []
    for turn in turns:
        if not isinstance(turn, dict):
            raise DatasetValidationError("turn must be an object")
        raw_role = turn.get("from", turn.get("role"))
        role = roles.get(raw_role.lower()) if isinstance(raw_role, str) else None
        content = turn.get("value", turn.get("content"))
        if role is None or not isinstance(content, str) or not content.strip():
            raise DatasetValidationError("invalid conversation role or content")
        messages.append((role, content))
    system = messages.pop(0)[1] if messages and messages[0][0] == "system" else None
    if (
        not messages
        or len(messages) % 2
        or any(
            role != ("assistant" if index % 2 else "user")
            for index, (role, _) in enumerate(messages)
        )
    ):
        raise DatasetValidationError("expected alternating user/assistant pairs")
    row = {"instruction": messages[-2][1], "input": "", "output": messages[-1][1]}
    if len(messages) > 2:
        row["history"] = [
            [q[1], a[1]] for q, a in zip(messages[:-2:2], messages[1:-2:2])
        ]
    if system:
        row["system"] = system
    return row


def normalize_sample(sample: dict) -> dict:
    if (
        "history" in sample
        and "messages" not in sample
        and "conversations" not in sample
    ):
        history = sample["history"]
        if not isinstance(history, list):
            raise DatasetValidationError("history must be a list of pairs")
        turns = []
        if sample.get("system"):
            turns.append({"role": "system", "content": sample["system"]})
        for pair in history:
            if not isinstance(pair, list) or len(pair) != 2:
                raise DatasetValidationError(
                    "history must contain question/answer pairs"
                )
            turns.extend(
                [
                    {"role": "user", "content": pair[0]},
                    {"role": "assistant", "content": pair[1]},
                ]
            )
        question = sample.get("instruction")
        if sample.get("input") and isinstance(question, str):
            question += "\n" + str(sample["input"])
        turns.append({"role": "user", "content": question})
        sample = {**sample, "messages": turns}

    if "messages" in sample and ("chosen" in sample or "output" in sample):
        answer = sample.get("chosen", sample.get("output"))
        if not isinstance(sample["messages"], list):
            raise DatasetValidationError("messages must be a list")
        row = _sharegpt_to_alpaca(
            {
                "messages": [
                    *sample["messages"],
                    {"role": "assistant", "content": answer},
                ]
            }
        )
        if "chosen" in sample:
            if (
                not isinstance(sample.get("rejected"), str)
                or not sample["rejected"].strip()
                or sample["rejected"] == answer
            ):
                raise DatasetValidationError("preference requires distinct answers")
            row["chosen"] = row.pop("output")
            row["rejected"] = sample["rejected"]
        return row
    if "chosen" in sample or "rejected" in sample:
        fields = {k: sample.get(k) for k in ("instruction", "chosen", "rejected")}
        if (
            not all(isinstance(v, str) and v.strip() for v in fields.values())
            or fields["chosen"] == fields["rejected"]
        ):
            raise DatasetValidationError(
                "preference requires a prompt and distinct answers"
            )
        return fields
    if "conversations" in sample or "messages" in sample:
        return _sharegpt_to_alpaca(sample)
    instruction, output = sample.get("instruction"), sample.get("output")
    if not isinstance(instruction, str) or not instruction.strip():
        raise DatasetValidationError("missing instruction")
    if not isinstance(output, str) or not output.strip():
        raise DatasetValidationError("missing output")
    return {
        "instruction": instruction.strip(),
        "input": str(sample.get("input", "")),
        "output": output.strip(),
    }


def validate_and_normalize(
    source: Path, output_dir: Path, split: bool = False, preference: bool = False
) -> tuple[Path, Path, ValidationReport]:
    raw = _read(source)
    if not raw:
        raise DatasetValidationError("dataset has no samples")
    normalized, errors = [], []
    for index, sample in enumerate(raw):
        try:
            if not isinstance(sample, dict):
                raise DatasetValidationError("sample is not an object")
            row = normalize_sample(sample)
            if ("chosen" in row) != preference:
                raise DatasetValidationError("sample does not match dataset type")
            if (
                sample.get("system")
                and "system" not in row
                and isinstance(sample["system"], str)
            ):
                row["system"] = sample["system"]
            if isinstance(sample.get("tag"), str):
                row["tag"] = sample["tag"]
            normalized.append(row)
        except DatasetValidationError as exc:
            errors.append(f"sample {index}: {exc}")
    if not normalized:
        raise DatasetValidationError("; ".join(errors))
    for field, default in (("history", []), ("system", "")):
        if any(field in row for row in normalized):
            for row in normalized:
                row.setdefault(field, default)
    serialized = [json.dumps(x, ensure_ascii=False, sort_keys=True) for x in normalized]
    lengths = [
        sum(
            len(value)
            for value in (
                x["instruction"],
                x.get("input", ""),
                x.get("output", ""),
                x.get("system", ""),
                x.get("chosen", ""),
                x.get("rejected", ""),
            )
        )
        + sum(len(q) + len(a) for q, a in x.get("history", []))
        for x in normalized
    ]
    report = ValidationReport(
        valid=not errors,
        sample_count=len(normalized),
        duplicate_ratio=round(1 - len(set(serialized)) / len(serialized), 4),
        average_character_length=round(sum(lengths) / len(lengths), 2),
        max_character_length=max(lengths),
        anomaly_count=len(errors),
        errors=errors,
    )
    output_dir.mkdir(parents=True, exist_ok=True)
    normalized_path, report_path = (
        output_dir / "normalized.jsonl",
        output_dir / "validation_report.json",
    )
    normalized_path.write_text("\n".join(serialized) + "\n", encoding="utf-8")
    report_path.write_text(
        json.dumps(report.to_dict(), ensure_ascii=False, indent=2), encoding="utf-8"
    )
    if errors:
        raise DatasetValidationError("; ".join(errors[:10]))
    preview = [
        {"original": original, "normalized": row}
        for original, row in zip(raw[:3], normalized[:3])
    ]
    (output_dir / "preview.json").write_text(
        json.dumps(preview, ensure_ascii=False), encoding="utf-8"
    )
    if split:
        groups = {}
        for line, row in zip(serialized, normalized):
            first_prompt = (
                row["history"][0][0] if row.get("history") else row["instruction"]
            )
            groups.setdefault(first_prompt, []).append(line)
        if len(groups) < 3:
            raise DatasetValidationError(
                "split requires at least three distinct initial prompts"
            )
        keys = sorted(
            groups, key=lambda k: hashlib.sha256(("42:" + k).encode()).digest()
        )
        size = max(1, len(keys) // 10)
        for name, subset in (
            ("test", keys[:size]),
            ("validation", keys[size : 2 * size]),
            ("train", keys[2 * size :]),
        ):
            (output_dir / f"{name}.jsonl").write_text(
                "\n".join(line for k in subset for line in groups[k]) + "\n",
                encoding="utf-8",
            )
        normalized_path = output_dir / "train.jsonl"
    return normalized_path, report_path, report
