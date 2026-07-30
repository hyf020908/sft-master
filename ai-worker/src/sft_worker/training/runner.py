from __future__ import annotations
from dataclasses import dataclass
from enum import StrEnum
from pathlib import Path
from typing import Callable
import json, math, random, subprocess, time
from .config import TrainingConfig


class ErrorCategory(StrEnum):
    CUDA_OOM = "CUDA_OOM"; NCCL_ERROR = "NCCL_ERROR"
    DEPENDENCY_ERROR = "DEPENDENCY_ERROR"; INVALID_CONFIG = "INVALID_CONFIG"
    DATASET_ERROR = "DATASET_ERROR"; PROCESS_EXIT_ERROR = "PROCESS_EXIT_ERROR"
    CANCELED = "CANCELED"; UNKNOWN = "UNKNOWN"


class TrainingLogParser:
    @staticmethod
    def classify(text: str) -> ErrorCategory:
        value = text.lower()
        if "out of memory" in value or "cuda oom" in value: return ErrorCategory.CUDA_OOM
        if "nccl" in value: return ErrorCategory.NCCL_ERROR
        if "no module named" in value or "command not found" in value: return ErrorCategory.DEPENDENCY_ERROR
        if "invalid config" in value: return ErrorCategory.INVALID_CONFIG
        if "dataset" in value and ("invalid" in value or "not found" in value): return ErrorCategory.DATASET_ERROR
        if "cancel" in value: return ErrorCategory.CANCELED
        return ErrorCategory.UNKNOWN


class LlamaFactoryCommandRunner:
    def __init__(self, executable: str = "llamafactory-cli"): self.executable = executable
    def run(self, config_path: Path, log_path: Path) -> int:
        if config_path.suffix not in {".yaml", ".yml"} or not config_path.is_file():
            raise ValueError("a generated YAML config is required")
        with log_path.open("w", encoding="utf-8") as log:
            result = subprocess.run([self.executable, "train", str(config_path.resolve())],
                                    stdout=log, stderr=subprocess.STDOUT, check=False)
        return result.returncode


@dataclass
class TrainingResult:
    output_path: Path
    log_path: Path
    metrics: list[dict]
    attempts: list[dict]


class MockTrainer:
    def __init__(self, steps: int = 12, delay_ms: int = 10):
        self.steps, self.delay_ms = steps, delay_ms

    def train(self, config: TrainingConfig, progress: Callable[[dict], None] | None = None,
              fail_first_oom: bool = False) -> TrainingResult:
        output = Path(config.output_dir); output.mkdir(parents=True, exist_ok=True)
        log_path, attempts, current = output / "trainer.log", [], config.model_copy(deep=True)
        for attempt in range(1, config.max_retries + 2):
            started = time.time()
            if fail_first_oom and attempt == 1:
                attempts.append({"attempt": attempt, "config": current.model_dump(),
                                 "error": "CUDA_OOM", "startedAt": started, "finishedAt": time.time()})
                if attempt > config.max_retries: raise RuntimeError("CUDA out of memory")
                current.per_device_train_batch_size = max(1, current.per_device_train_batch_size // 2)
                current.gradient_accumulation_steps *= 2
                current.gradient_checkpointing = True
                continue
            rng, metrics = random.Random(42 + attempt), []
            with log_path.open("w", encoding="utf-8") as log:
                for step in range(1, self.steps + 1):
                    loss = round(2.4 * math.exp(-step / self.steps) + rng.uniform(-.025, .025), 4)
                    metric = {"step": step, "totalSteps": self.steps, "progress": round(step * 100 / self.steps, 2),
                              "trainLoss": loss, "evalLoss": round(loss + .12, 4),
                              "learningRate": current.learning_rate * (1-step/(self.steps+1)),
                              "tokensPerSecond": 1000 + step * 4, "samplesPerSecond": 12 + step / 10}
                    metrics.append(metric); log.write(json.dumps(metric) + "\n")
                    if progress: progress(metric)
                    if self.delay_ms: time.sleep(self.delay_ms / 1000)
            checkpoint = output / f"checkpoint-{self.steps}"; checkpoint.mkdir(exist_ok=True)
            (checkpoint / "adapter_model.safetensors").write_bytes(b"MOCK")
            (output / "model_metadata.json").write_text(json.dumps({"mock": True, "steps": self.steps}), encoding="utf-8")
            attempts.append({"attempt": attempt, "config": current.model_dump(), "error": None,
                             "startedAt": started, "finishedAt": time.time()})
            return TrainingResult(output, log_path, metrics, attempts)
        raise RuntimeError("training exhausted retries")
