from __future__ import annotations

import json
import logging
from pathlib import Path
from typing import Any, Awaitable, Callable
import uuid

from ..clients.openai import OpenAICompatibleClient
from ..datasets.processor import validate_and_normalize
from ..deployment.backends import DeploymentManager
from ..evaluation.judge import OpenAIJudge
from ..evaluation.report import build_report
from ..models.task import TaskMessage, TaskType
from ..training.config import TrainingConfig
from ..training.runner import LlamaFactoryTrainer


logger = logging.getLogger(__name__)
CancelCheckerFactory = Callable[[int], Awaitable[bool]]


class TaskHandlers:
    def __init__(
        self,
        callback,
        storage_root: Path,
        trainer: LlamaFactoryTrainer,
        deployments: DeploymentManager,
        inference: OpenAICompatibleClient,
        worker_id: str,
        cancel_checker: CancelCheckerFactory | None = None,
    ):
        self.callback = callback
        self.storage_root = storage_root
        self.trainer = trainer
        self.deployments = deployments
        self.inference = inference
        self.worker_id = worker_id
        self.cancel_checker = cancel_checker

    async def handle(self, task: TaskMessage):
        if task.taskType == TaskType.VALIDATE_DATASET:
            return await self.validate(task)
        if task.taskType == TaskType.TRAIN:
            return await self.train(task)
        if task.taskType == TaskType.DEPLOY:
            return await self.start_deployment(task)
        if task.taskType == TaskType.STOP_DEPLOYMENT:
            return await self.stop_deployment(task)
        if task.taskType == TaskType.EVALUATE:
            return await self.evaluate(task)
        if task.taskType == TaskType.CANCEL_TRAINING:
            return await self.cancel_training(task)
        raise ValueError(f"unsupported task {task.taskType}")

    async def failed(self, task: TaskMessage, error: Exception) -> None:
        payload = {
            "resourceType": self._resource_type(task.taskType),
            "errorCode": type(error).__name__, "errorMessage": str(error),
        }
        await self.callback.post(f"/internal/tasks/{task.taskId}/failed", str(uuid.uuid4()), payload)

    @staticmethod
    def _resource_type(task_type: TaskType) -> str:
        return {
            TaskType.VALIDATE_DATASET: "DATASET_VERSION", TaskType.TRAIN: "TRAINING_RUN",
            TaskType.DEPLOY: "DEPLOYMENT", TaskType.STOP_DEPLOYMENT: "DEPLOYMENT",
            TaskType.EVALUATE: "EVALUATION",
            TaskType.CANCEL_TRAINING: "TRAINING_RUN",
        }[task_type]

    async def validate(self, task: TaskMessage):
        if not await self._claim(task, "DATASET_VERSION"):
            return
        normalized, report_path, report = validate_and_normalize(
            Path(task.payload["filePath"]), self.storage_root / "datasets" / str(task.referenceId)
        )
        await self.callback.post(
            f"/internal/tasks/{task.taskId}/completed", str(uuid.uuid4()),
            {"resourceType": "DATASET_VERSION", "normalizedFilePath": str(normalized),
             "reportPath": str(report_path), "sampleCount": report.sample_count,
             "validationReport": report.to_dict()},
        )

    async def train(self, task: TaskMessage):
        config = TrainingConfig.model_validate(task.payload["trainingConfig"])
        generated = self.storage_root / "logs" / f"run-{task.referenceId}"
        if task.retries == 0:
            claim = await self.callback.post(
                f"/internal/training-runs/{task.referenceId}/claim", str(uuid.uuid4()),
                {"workerId": self.worker_id},
            )
            if not claim.get("data", {}).get("acquired"):
                logger.info("training run %s was already claimed; skipping duplicate delivery", task.referenceId)
                return

        async def progress(metric: dict):
            step = int(metric.get("step", 0))
            await self.callback.post(
                f"/internal/tasks/{task.taskId}/progress", str(uuid.uuid4()),
                {"resourceType": "TRAINING_RUN", "currentStep": step,
                 "progress": metric.get("progress"), "totalSteps": metric.get("totalSteps"),
                 "trainLoss": metric.get("trainLoss"), "evalLoss": metric.get("evalLoss"),
                 "learningRate": metric.get("learningRate"), "currentEpoch": metric.get("epoch")},
            )

        async def canceled() -> bool:
            return bool(self.cancel_checker and await self.cancel_checker(task.referenceId))

        result = await self.trainer.train(config, generated, progress, canceled)
        await self.callback.post(
            f"/internal/training-runs/{task.referenceId}/metrics", str(uuid.uuid4()),
            {"metrics": result.metrics, "attempts": result.attempts,
             "generatedConfigPath": str(result.generated_config_path), "logPath": str(result.log_path)},
        )
        artifact_type = "ADAPTER" if config.finetuning_type in {"LORA", "QLORA"} else "FULL_MODEL"
        await self.callback.post(
            f"/internal/training-runs/{task.referenceId}/register-model", str(uuid.uuid4()),
            {"artifactType": artifact_type, "outputPath": str(result.output_path),
             "generatedConfigPath": str(result.generated_config_path)},
        )
        await self.callback.post(
            f"/internal/tasks/{task.taskId}/completed", str(uuid.uuid4()),
            {"resourceType": "TRAINING_RUN"},
        )

    async def start_deployment(self, task: TaskMessage):
        if not await self._claim(task, "DEPLOYMENT"):
            return
        backend_type = str(task.payload["backendType"])
        config = dict(task.payload["config"])
        result = await self.deployments.start(backend_type, config)
        await self.callback.post(
            f"/internal/deployments/{task.referenceId}/status", str(uuid.uuid4()), result
        )

    async def stop_deployment(self, task: TaskMessage):
        backend_type = str(task.payload["backendType"])
        await self.deployments.stop(backend_type, task.payload)
        await self.callback.post(
            f"/internal/deployments/{task.referenceId}/status", str(uuid.uuid4()),
            {"status": "STOPPED", "endpointUrl": task.payload.get("endpointUrl"),
             "processId": task.payload.get("processId")},
        )

    async def evaluate(self, task: TaskMessage):
        if not await self._claim(task, "EVALUATION"):
            return
        source = Path(task.payload["datasetPath"])
        rows = [json.loads(line) for line in source.read_text(encoding="utf-8").splitlines() if line.strip()]
        config = task.payload.get("config", {})
        base_config = dict(task.payload["baseDeployment"])
        candidate_config = dict(task.payload["candidateDeployment"])
        judge_config = config.get("judge")
        judge = OpenAIJudge(judge_config, self.inference) if judge_config else None
        samples: list[dict[str, Any]] = []
        system_prompt = config.get("systemPrompt")
        for row in rows:
            prompt = row.get("instruction", "")
            if row.get("input"):
                prompt = f"{prompt}\n{row['input']}".strip()
            messages = []
            if system_prompt:
                messages.append({"role": "system", "content": str(system_prompt)})
            messages.append({"role": "user", "content": prompt})
            base_response = await self.inference.chat(base_config, messages)
            candidate_response = await self.inference.chat(candidate_config, messages)
            base_answer = self.inference.content(base_response)
            candidate_answer = self.inference.content(candidate_response)
            sample = {
                "input": prompt, "reference": row.get("output", row.get("reference", "")),
                "baseAnswer": base_answer, "candidateAnswer": candidate_answer,
                "baseLatencyMs": base_response["_latencyMs"],
                "candidateLatencyMs": candidate_response["_latencyMs"],
            }
            if judge:
                sample["judgeResult"] = await judge.compare(prompt, base_answer, candidate_answer)
            samples.append(sample)
        output = self.storage_root / "reports" / str(task.referenceId)
        report = build_report(samples, output, config)
        await self.callback.post(
            f"/internal/evaluations/{task.referenceId}/completed", str(uuid.uuid4()),
            {"summary": report["summary"], "reportPath": str(output / "report.json"),
             "chartPaths": report["charts"], "samples": report["samples"]},
        )

    async def cancel_training(self, task: TaskMessage):
        await self.callback.post(
            f"/internal/training-runs/{task.referenceId}/cancel-confirm", str(uuid.uuid4()), {}
        )

    async def _claim(self, task: TaskMessage, resource_type: str) -> bool:
        if task.retries > 0:
            return True
        response = await self.callback.post(
            f"/internal/tasks/{task.taskId}/claim", str(uuid.uuid4()),
            {"resourceType": resource_type, "workerId": self.worker_id},
        )
        acquired = bool(response.get("data", {}).get("acquired"))
        if not acquired:
            logger.info("%s %s was already claimed; skipping duplicate delivery", resource_type, task.referenceId)
        return acquired
