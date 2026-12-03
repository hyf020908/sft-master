from __future__ import annotations

import asyncio
from dataclasses import dataclass
from enum import StrEnum
import hashlib
import importlib.metadata
import json
from pathlib import Path
import re
import os
import signal
import time
from typing import Awaitable, Callable

from .resources import assigned_devices
from .config import LlamaFactoryConfigBuilder, TrainingConfig


class ErrorCategory(StrEnum):
    CUDA_OOM = "CUDA_OOM"
    NCCL_ERROR = "NCCL_ERROR"
    DEPENDENCY_ERROR = "DEPENDENCY_ERROR"
    INVALID_CONFIG = "INVALID_CONFIG"
    DATASET_ERROR = "DATASET_ERROR"
    PROCESS_EXIT_ERROR = "PROCESS_EXIT_ERROR"
    CANCELED = "CANCELED"
    UNKNOWN = "UNKNOWN"


class TrainingLogParser:
    @staticmethod
    def classify(text: str) -> ErrorCategory:
        value = text.lower()
        if "out of memory" in value or "cuda oom" in value:
            return ErrorCategory.CUDA_OOM
        if "nccl" in value:
            return ErrorCategory.NCCL_ERROR
        if "no module named" in value or "command not found" in value or "no such file or directory" in value:
            return ErrorCategory.DEPENDENCY_ERROR
        if "invalid config" in value or "validation error" in value:
            return ErrorCategory.INVALID_CONFIG
        if "dataset" in value and ("invalid" in value or "not found" in value):
            return ErrorCategory.DATASET_ERROR
        if "cancel" in value or "terminated" in value:
            return ErrorCategory.CANCELED
        return ErrorCategory.PROCESS_EXIT_ERROR

    @staticmethod
    def metric(line: str) -> dict | None:
        # Transformers/LLaMA-Factory prints Python dicts or JSON log records.
        candidates = re.findall(r"\{[^{}]+\}", line)
        for raw in reversed(candidates):
            try:
                value = json.loads(raw.replace("'", '"'))
            except json.JSONDecodeError:
                continue
            if not isinstance(value, dict) or not any(k in value for k in ("loss", "eval_loss", "train_loss")):
                continue
            result = {
                "step": int(value.get("step", 0)),
                "trainLoss": value.get("loss", value.get("train_loss")),
                "evalLoss": value.get("eval_loss"),
                "learningRate": value.get("learning_rate"),
                "epoch": value.get("epoch"),
            }
            return {k: v for k, v in result.items() if v is not None}
        return None


@dataclass
class TrainingResult:
    output_path: Path
    log_path: Path
    generated_config_path: Path
    metrics: list[dict]
    attempts: list[dict]


ProgressCallback = Callable[[dict], Awaitable[None]]
CancelChecker = Callable[[], Awaitable[bool]]


class TrainingCanceled(RuntimeError):
    pass


class LlamaFactoryTrainer:
    def __init__(self, executable: str = "llamafactory-cli"):
        self.executable = executable

    async def train(
        self,
        config: TrainingConfig,
        generated_dir: Path,
        progress: ProgressCallback | None = None,
        canceled: CancelChecker | None = None,
    ) -> TrainingResult:
        current = config.model_copy(deep=True)
        def digest():
            with Path(config.dataset).open("rb") as file:
                return hashlib.file_digest(file, "sha256").hexdigest()
        provenance = {"datasetSha256": await asyncio.to_thread(digest)}
        try:
            provenance["llamafactoryVersion"] = importlib.metadata.version("llamafactory")
        except importlib.metadata.PackageNotFoundError:
            provenance["llamafactoryVersion"] = None
        attempts: list[dict] = []
        all_metrics: list[dict] = []
        log_path = generated_dir / "trainer.log"
        yaml_path = generated_dir / "training.yaml"
        for attempt in range(1, config.max_retries + 2):
            yaml_path, _ = await asyncio.to_thread(LlamaFactoryConfigBuilder().build, current, generated_dir)
            started = time.time()
            outcome = await self._run_once(yaml_path, log_path, progress, canceled)
            all_metrics.extend(outcome[1])
            if outcome[0] == 0:
                attempts.append({"attempt": attempt, "config": {**current.model_dump(mode="json"), **provenance},
                                 "error": None, "startedAt": started, "finishedAt": time.time()})
                metrics = await asyncio.to_thread(self._trainer_state_metrics, Path(current.output_dir)) or all_metrics
                return TrainingResult(Path(current.output_dir), log_path, yaml_path, metrics, attempts)
            category, tail = outcome[2], outcome[3]
            attempts.append({"attempt": attempt, "config": {**current.model_dump(mode="json"), **provenance},
                             "error": category.value, "startedAt": started, "finishedAt": time.time()})
            if category != ErrorCategory.CUDA_OOM or attempt > config.max_retries:
                raise RuntimeError(f"LLaMA-Factory failed ({category.value}): {tail[-2000:]}")
            current.per_device_train_batch_size = max(1, current.per_device_train_batch_size // 2)
            current.gradient_accumulation_steps *= 2
            current.gradient_checkpointing = True
        raise RuntimeError("training exhausted retries")

    async def _run_once(
        self, config_path: Path, log_path: Path,
        progress: ProgressCallback | None, canceled: CancelChecker | None,
    ) -> tuple[int, list[dict], ErrorCategory, str]:
        log_path.parent.mkdir(parents=True, exist_ok=True)
        environment = os.environ.copy()
        if assigned_devices.get():
            environment["CUDA_VISIBLE_DEVICES"] = assigned_devices.get()
        spawning = asyncio.create_task(asyncio.create_subprocess_exec(
            self.executable, "train", str(config_path.resolve()),
            stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.STDOUT,
            start_new_session=True, env=environment,
        ))
        try:
            process = await asyncio.shield(spawning)
        except asyncio.CancelledError:
            # Cancellation can arrive after the OS has spawned the process but
            # before asyncio returns its handle. Retrieve and reap that handle.
            try:
                process = await spawning
            except FileNotFoundError:
                pass
            else:
                await self._terminate(process)
            raise
        except FileNotFoundError as exc:
            raise RuntimeError(f"LLaMA-Factory executable not found: {self.executable}") from exc
        metrics: list[dict] = []
        tail: list[str] = []
        try:
            with log_path.open("a", encoding="utf-8") as log:
                while True:
                    if canceled and await canceled():
                        raise TrainingCanceled("training canceled by user")
                    try:
                        raw = await asyncio.wait_for(process.stdout.readline(), timeout=1)
                    except asyncio.TimeoutError:
                        if process.returncode is not None:
                            break
                        continue
                    if not raw:
                        break
                    line = raw.decode("utf-8", errors="replace")
                    log.write(line)
                    log.flush()
                    tail.append(line)
                    tail = tail[-200:]
                    metric = TrainingLogParser.metric(line)
                    if metric:
                        metrics.append(metric)
                        if progress:
                            await progress(metric)
            code = await process.wait()
        finally:
            # Callback errors, checker errors and worker cancellation must all
            # reap the child before another delivery is allowed to train.
            if process.returncode is None:
                await self._terminate(process)
        text = "".join(tail)
        return code, metrics, TrainingLogParser.classify(text), text

    @staticmethod
    async def _terminate(process: asyncio.subprocess.Process) -> None:
        try:
            os.killpg(process.pid, signal.SIGTERM)
        except ProcessLookupError:
            pass
        try:
            # Drain stdout during cleanup: wait() alone can deadlock when a
            # verbose child fills its pipe after progress reporting fails.
            await asyncio.wait_for(process.communicate(), timeout=15)
        except asyncio.TimeoutError:
            try:
                os.killpg(process.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            await process.communicate()

    @staticmethod
    def _trainer_state_metrics(output: Path) -> list[dict]:
        states = sorted(output.rglob("trainer_state.json")) if output.exists() else []
        if not states:
            return []
        try:
            history = json.loads(states[-1].read_text(encoding="utf-8")).get("log_history", [])
        except (OSError, json.JSONDecodeError):
            return []
        result = []
        for value in history:
            if not isinstance(value, dict):
                continue
            metric = {
                "step": value.get("step"), "trainLoss": value.get("loss", value.get("train_loss")),
                "evalLoss": value.get("eval_loss"), "learningRate": value.get("learning_rate"),
                "epoch": value.get("epoch"),
            }
            result.append({k: v for k, v in metric.items() if v is not None})
        return result
