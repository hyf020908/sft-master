from pathlib import Path
import uuid
from ..models.task import TaskMessage, TaskType
from ..datasets.processor import validate_and_normalize
from ..training.config import TrainingConfig, LlamaFactoryConfigBuilder
from ..training.runner import MockTrainer
from ..evaluation.report import build_report


class TaskHandlers:
    def __init__(self, callback, storage_root: Path, mock_delay_ms: int = 10):
        self.callback, self.storage_root, self.mock_delay_ms = callback, storage_root, mock_delay_ms

    async def handle(self, task: TaskMessage):
        if task.taskType == TaskType.VALIDATE_DATASET: return await self.validate(task)
        if task.taskType == TaskType.TRAIN: return await self.train(task)
        if task.taskType == TaskType.DEPLOY: return await self.deployment(task, "RUNNING")
        if task.taskType == TaskType.STOP_DEPLOYMENT: return await self.deployment(task, "STOPPED")
        if task.taskType == TaskType.EVALUATE: return await self.evaluate(task)
        raise ValueError(f"unsupported task {task.taskType}")

    async def validate(self, task):
        normalized, report_path, report = validate_and_normalize(
            Path(task.payload["filePath"]), self.storage_root / "datasets" / str(task.referenceId))
        await self.callback.post(f"/internal/tasks/{task.taskId}/completed", str(uuid.uuid4()),
                                 {"normalizedFilePath": str(normalized), "reportPath": str(report_path),
                                  "sampleCount": report.sample_count})

    async def train(self, task):
        config = TrainingConfig.model_validate(task.payload["trainingConfig"])
        generated = self.storage_root / "logs" / f"run-{task.referenceId}"
        yaml_path, _ = LlamaFactoryConfigBuilder().build(config, generated)
        result = MockTrainer(delay_ms=self.mock_delay_ms).train(config, fail_first_oom=task.payload.get("failFirstOom", False))
        await self.callback.post(f"/internal/training-runs/{task.referenceId}/metrics", str(uuid.uuid4()),
                                 {"metrics": result.metrics, "attempts": result.attempts})
        await self.callback.post(f"/internal/training-runs/{task.referenceId}/register-model", str(uuid.uuid4()),
                                 {"artifactType": "MOCK_MODEL", "outputPath": str(result.output_path),
                                  "generatedConfigPath": str(yaml_path)})
        await self.callback.post(f"/internal/tasks/{task.taskId}/completed", str(uuid.uuid4()), {})

    async def deployment(self, task, status):
        await self.callback.post(f"/internal/deployments/{task.referenceId}/status", str(uuid.uuid4()),
                                 {"status": status, "endpointUrl": task.payload.get("endpointUrl", "http://localhost:8000/v1")})

    async def evaluate(self, task):
        samples = task.payload.get("samples")
        if not samples:
            source = Path(task.payload["datasetPath"])
            samples = []
            for line in source.read_text(encoding="utf-8").splitlines():
                if not line.strip(): continue
                import json
                row = json.loads(line)
                prompt, reference = row.get("instruction", row.get("input", "")), row.get("output", row.get("reference", ""))
                samples.append({"reference": reference, "baseAnswer": f"Mock base response: {prompt}",
                                "candidateAnswer": reference or f"Mock candidate response: {prompt}",
                                "baseLatencyMs": 12, "candidateLatencyMs": 10})
        report = build_report(samples, self.storage_root / "reports" / str(task.referenceId), task.payload.get("config"))
        await self.callback.post(f"/internal/evaluations/{task.referenceId}/completed", str(uuid.uuid4()),
                                 {"summary": report["summary"], "reportPath": str(self.storage_root / "reports" / str(task.referenceId) / "report.json"),
                                  "chartPaths": report["charts"], "samples": report["samples"]})
