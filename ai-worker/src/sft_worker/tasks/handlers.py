from __future__ import annotations

import asyncio
import json
import hashlib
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
from ..training.resources import DevicePool, assigned_devices
from ..training.runner import LlamaFactoryTrainer, TrainingCanceled


logger = logging.getLogger(__name__)
CancelCheckerFactory = Callable[[int], Awaitable[bool]]


class WorkerStopped(RuntimeError):
    pass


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
        self.pool = DevicePool()
        self.reservations = {}
        self.callback = callback
        self.storage_root = storage_root
        self.trainer = trainer
        self.deployments = deployments
        self.inference = inference
        self.worker_id = worker_id
        self.cancel_checker = cancel_checker
        self._deployment_handles: dict[int, tuple[str, dict]] = {}
        self._deployment_tasks: dict[int, TaskMessage] = {}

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
        previous = self._deployment_handles.get(task.referenceId)
        if (task.taskType == TaskType.DEPLOY and previous and previous[0] != "EXTERNAL_OPENAI_COMPATIBLE"
                and not isinstance(error, WorkerStopped)):
            owned_task = self._deployment_tasks[task.referenceId]
            if owned_task.executionToken == task.executionToken:
                # Do not release the active endpoint reservation while a ready
                # server from an exhausted delivery is still running.
                await self.deployments.stop(*previous)
                self._release_devices(task.referenceId)
                self._deployment_handles.pop(task.referenceId, None)
                self._deployment_tasks.pop(task.referenceId, None)
        payload = {
            "resourceType": self._resource_type(task.taskType),
            "errorCode": type(error).__name__, "errorMessage": str(error),
        }
        await self._post(task, f"/internal/tasks/{task.taskId}/failed", payload)

    def retry_stream(self, task: TaskMessage, namespace: str) -> str | None:
        previous = self._deployment_handles.get(task.referenceId)
        if task.taskType == TaskType.DEPLOY and previous and previous[0] != "EXTERNAL_OPENAI_COMPATIBLE":
            owned_task = self._deployment_tasks[task.referenceId]
            if owned_task.executionToken == task.executionToken:
                # A ready server's handle exists only on its owning host. Keep
                # its callback retry there so another worker cannot spawn it.
                return f"{namespace}:worker:{self.worker_id}"
        return None

    async def abandon(self, task: TaskMessage) -> None:
        if task.taskType != TaskType.DEPLOY:
            return
        owned_task = self._deployment_tasks.get(task.referenceId)
        previous = self._deployment_handles.get(task.referenceId)
        if (not previous or not owned_task or owned_task.executionToken != task.executionToken
                or previous[0] == "EXTERNAL_OPENAI_COMPATIBLE"):
            return
        await self.deployments.stop(*previous)
        self._release_devices(task.referenceId)
        self._deployment_handles.pop(task.referenceId, None)
        self._deployment_tasks.pop(task.referenceId, None)
        try:
            await self.failed(task, WorkerStopped("deployment execution ownership lost"))
        except Exception:
            logger.exception("unable to report abandoned deployment %s", task.referenceId)

    async def _post(self, task: TaskMessage, path: str, payload: dict):
        body = {
            **payload, "workerId": self.worker_id, "executionToken": task.executionToken,
            "resourceType": self._resource_type(task.taskType), "referenceId": task.referenceId,
            "taskType": task.taskType.value,
        }
        # A retry after a lost HTTP response reuses the same event within this
        # execution, while a recovered execution has a different fencing token.
        event = str(uuid.uuid5(uuid.NAMESPACE_URL, json.dumps(
            [path, body], sort_keys=True, default=str,
        )))
        return await self.callback.post(path, event, body)

    @staticmethod
    def _execution_directory(task: TaskMessage) -> str:
        return task.executionToken or "unclaimed"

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
        normalized, report_path, report = await asyncio.to_thread(
            validate_and_normalize, Path(task.payload["filePath"]),
            self.storage_root / "datasets" / str(task.referenceId) / self._execution_directory(task),
            split=task.payload.get("split", False), preference=task.payload.get("preference", False),
        )
        await self._post(
            task, f"/internal/tasks/{task.taskId}/completed",
            {"resourceType": "DATASET_VERSION", "normalizedFilePath": str(normalized),
             "reportPath": str(report_path), "sampleCount": report.sample_count,
             "validationReport": report.to_dict()},
        )

    async def train(self, task: TaskMessage):
        if not await self._claim(task, "TRAINING_RUN"):
            return
        config = TrainingConfig.model_validate(task.payload["trainingConfig"])
        generated = self.storage_root / "logs" / f"run-{task.referenceId}" / self._execution_directory(task)
        # A process from an expired execution cannot overwrite the replacement's
        # checkpoints or generated configuration on shared storage.
        config.output_dir = str(Path(config.output_dir) / self._execution_directory(task))

        async def progress(metric: dict):
            step = int(metric.get("step", 0))
            await self._post(
                task, f"/internal/tasks/{task.taskId}/progress",
                {"resourceType": "TRAINING_RUN", "currentStep": step,
                 "progress": metric.get("progress"), "totalSteps": metric.get("totalSteps"),
                 "trainLoss": metric.get("trainLoss"), "evalLoss": metric.get("evalLoss"),
                 "learningRate": metric.get("learningRate"), "currentEpoch": metric.get("epoch")},
            )

        async def canceled() -> bool:
            return bool(self.cancel_checker and await self.cancel_checker(task.referenceId))

        async def check_wait():
            if await canceled():
                raise TrainingCanceled("training canceled while waiting for GPU")

        lease, devices = await self.pool.acquire(f"train:{task.referenceId}", config.device_count, check_wait)
        with lease:
            token = assigned_devices.set(devices)
            try:
                result = await self.trainer.train(config, generated, progress, canceled)
            finally:
                assigned_devices.reset(token)
        await self._post(
            task, f"/internal/training-runs/{task.referenceId}/metrics",
            {"metrics": result.metrics, "attempts": result.attempts,
             "generatedConfigPath": str(result.generated_config_path), "logPath": str(result.log_path)},
        )
        artifact_type = "ADAPTER" if config.finetuning_type in {"LORA", "QLORA"} else "FULL_MODEL"
        await self._post(
            task, f"/internal/training-runs/{task.referenceId}/register-model",
            {"artifactType": artifact_type, "outputPath": str(result.output_path),
             "generatedConfigPath": str(result.generated_config_path)},
        )
        await self._post(
            task, f"/internal/tasks/{task.taskId}/completed",
            {"resourceType": "TRAINING_RUN"},
        )

    async def start_deployment(self, task: TaskMessage):
        if not await self._claim(task, "DEPLOYMENT"):
            return
        backend_type = str(task.payload["backendType"])
        config = dict(task.payload["config"])
        config["deploymentId"] = task.referenceId
        previous = self._deployment_handles.get(task.referenceId)
        if previous:
            result = previous[1]
        else:
            if backend_type == "EXTERNAL_OPENAI_COMPATIBLE":
                result = await self.deployments.start(backend_type, config)
            else:
                lease, devices = await self.pool.acquire(
                    f"deploy:{task.referenceId}", int(config.get("tensorParallelSize", 1)))
                try:
                    if devices:
                        config["environment"] = {**config.get("environment", {}), "CUDA_VISIBLE_DEVICES": devices}
                    result = await self.deployments.start(backend_type, config)
                except BaseException:
                    lease.close()
                    raise
                self.reservations[task.referenceId] = lease
            self._deployment_handles[task.referenceId] = (backend_type, result)
        self._deployment_tasks[task.referenceId] = task.model_copy(deep=True)
        # Preserve the ready handle if the response is lost: the backend may
        # already have committed RUNNING. A local retry reuses this server.
        try:
            await self._post(task, f"/internal/deployments/{task.referenceId}/status", result)
        except asyncio.CancelledError:
            await self.abandon(task)
            raise

    async def stop_deployment(self, task: TaskMessage):
        if not await self._claim(task, "DEPLOYMENT"):
            return
        backend_type = str(task.payload["backendType"])
        if task.referenceId in self._deployment_handles:
            self._deployment_tasks[task.referenceId] = task.model_copy(deep=True)
        await self.deployments.stop(backend_type, {**task.payload, "deploymentId": task.referenceId})
        await self._post(
            task, f"/internal/deployments/{task.referenceId}/status",
            {"status": "STOPPED", "endpointUrl": task.payload.get("endpointUrl"),
             "processId": task.payload.get("processId")},
        )
        self._release_devices(task.referenceId)
        self._deployment_handles.pop(task.referenceId, None)
        self._deployment_tasks.pop(task.referenceId, None)

    def _release_devices(self, reference_id):
        reservation = self.reservations.pop(reference_id, None)
        if reservation:
            reservation.close()

    async def close(self) -> None:
        for reference_id, (backend_type, handle) in list(self._deployment_handles.items()):
            if backend_type == "EXTERNAL_OPENAI_COMPATIBLE":
                continue
            task = self._deployment_tasks[reference_id]
            if task.taskType == TaskType.STOP_DEPLOYMENT:
                try:
                    await self.deployments.stop(backend_type, handle)
                    await self._post(task, f"/internal/deployments/{reference_id}/status", {
                        "status": "STOPPED", "processId": handle.get("processId"),
                        "endpointUrl": handle.get("endpointUrl"), "errorCode": "WorkerStopped",
                    })
                except Exception:
                    logger.exception("unable to finish interrupted deployment stop %s", reference_id)
                else:
                    self._release_devices(reference_id)
                    self._deployment_handles.pop(reference_id, None)
                    self._deployment_tasks.pop(reference_id, None)
                continue
            try:
                await self.deployments.stop(backend_type, handle)
            except Exception:
                # Keep the active DB reservation while the process can still
                # serve its endpoint; DeploymentManager.close will try again.
                logger.exception("unable to stop deployment %s during shutdown", reference_id)
                continue
            try:
                await self.failed(task, WorkerStopped("deployment worker shut down"))
            except Exception:
                logger.exception("unable to report worker shutdown for deployment %s", reference_id)
            finally:
                self._release_devices(reference_id)
                self._deployment_handles.pop(reference_id, None)
                self._deployment_tasks.pop(reference_id, None)

    async def evaluate(self, task: TaskMessage):
        if not await self._claim(task, "EVALUATION"):
            return
        source = Path(task.payload["datasetPath"])
        rows = await asyncio.to_thread(self._read_evaluation_rows, source)
        config = task.payload.get("config", {})
        base_config = dict(task.payload["baseDeployment"])
        candidate_config = dict(task.payload["candidateDeployment"])
        judge_config = config.get("judge")
        judge = OpenAIJudge(judge_config, self.inference) if judge_config else None
        samples: list[dict[str, Any]] = []
        for row in rows:
            prompt = row.get("instruction", "")
            if row.get("input"):
                prompt = f"{prompt}\n{row['input']}".strip()
            messages = []
            system_prompt = config.get("systemPrompt") or row.get("system")
            if system_prompt:
                messages.append({"role": "system", "content": str(system_prompt)})
            for question, answer in row.get("history", []):
                messages.extend([{"role": "user", "content": question}, {"role": "assistant", "content": answer}])
            messages.append({"role": "user", "content": prompt})
            base_response = await self.inference.chat(base_config, messages)
            candidate_response = await self.inference.chat(candidate_config, messages)
            base_answer = self.inference.content(base_response)
            candidate_answer = self.inference.content(candidate_response)
            sample = {
                "sampleId": hashlib.sha256(json.dumps(messages, ensure_ascii=False, sort_keys=True).encode()).hexdigest(),
                "messages": messages, "tag": row.get("tag", "default"),
                "input": prompt, "reference": row.get("output", row.get("reference", "")),
                "baseAnswer": base_answer, "candidateAnswer": candidate_answer,
                "baseLatencyMs": base_response["_latencyMs"],
                "candidateLatencyMs": candidate_response["_latencyMs"],
            }
            if judge:
                sample["judgeResult"] = await judge.compare(json.dumps(messages, ensure_ascii=False), base_answer, candidate_answer)
            samples.append(sample)
        output = self.storage_root / "reports" / str(task.referenceId) / self._execution_directory(task)
        report = await asyncio.to_thread(build_report, samples, output, config)
        await self._post(
            task, f"/internal/evaluations/{task.referenceId}/completed",
            {"summary": report["summary"], "reportPath": str(output / "report.json"),
             "chartPaths": report["charts"], "samples": report["samples"]},
        )

    async def cancel_training(self, task: TaskMessage):
        await self._post(
            task, f"/internal/training-runs/{task.referenceId}/cancel-confirm", {}
        )

    @staticmethod
    def _read_evaluation_rows(source: Path) -> list[dict]:
        return [json.loads(line) for line in source.read_text(encoding="utf-8").splitlines() if line.strip()]

    async def _claim(self, task: TaskMessage, resource_type: str) -> bool:
        path = (f"/internal/training-runs/{task.referenceId}/claim" if resource_type == "TRAINING_RUN"
                else f"/internal/tasks/{task.taskId}/claim")
        response = await self._post(
            task, path, {"resourceType": resource_type, "recovery": task.recovery},
        )
        acquired = bool(response.get("data", {}).get("acquired"))
        if not acquired:
            logger.info("%s %s was already claimed; skipping duplicate delivery", resource_type, task.referenceId)
        return acquired
