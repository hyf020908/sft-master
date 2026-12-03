from pathlib import Path
import json

import httpx
import pytest
import yaml

from sft_worker.api.app import app
from sft_worker.clients.java import JavaCallbackClient
from sft_worker.clients.openai import OpenAICompatibleClient
from sft_worker.datasets.processor import DatasetValidationError, validate_and_normalize
from sft_worker.deployment.backends import DeploymentManager, VllmDeploymentBackend
from sft_worker.evaluation.judge import OpenAIJudge
from sft_worker.evaluation.metrics import exact_match, json_validity, rouge_l, structured_json_metrics
from sft_worker.evaluation.report import build_report
from sft_worker.models.task import TaskMessage, TaskType
from sft_worker.training.config import LlamaFactoryConfigBuilder, TrainingConfig
from sft_worker.training.runner import ErrorCategory, LlamaFactoryTrainer, TrainingLogParser


def dataset(path: Path) -> Path:
    path.write_text('{"instruction":"Hi","input":"","output":"Hello"}\n', encoding="utf-8")
    return path


def config(tmp_path: Path, **overrides) -> TrainingConfig:
    values = {"model_name_or_path": "model", "dataset": str(dataset(tmp_path / "data.jsonl")),
              "output_dir": str(tmp_path / "model")}
    values.update(overrides)
    return TrainingConfig(**values)


def test_alpaca_sharegpt_and_invalid(tmp_path):
    normalized, _, report = validate_and_normalize(dataset(tmp_path / "a.jsonl"), tmp_path / "out")
    assert report.sample_count == 1 and json.loads(normalized.read_text())["output"] == "Hello"
    source = tmp_path / "s.json"
    source.write_text(json.dumps([{"conversations": [{"from": "human", "value": "Q"}, {"from": "gpt", "value": "A"}]}]))
    out, _, _ = validate_and_normalize(source, tmp_path / "share")
    assert json.loads(out.read_text()) == {"input": "", "instruction": "Q", "output": "A"}
    bad = tmp_path / "bad.json"
    bad.write_text("{")
    with pytest.raises(DatasetValidationError):
        validate_and_normalize(bad, tmp_path / "badout")


@pytest.mark.parametrize("kind,bit", [("LORA", None), ("QLORA", 4), ("FULL", None)])
def test_llamafactory_configs_are_executable_inputs(tmp_path, kind, bit):
    cfg = config(tmp_path, finetuning_type=kind, quantization_bit=bit)
    path, _ = LlamaFactoryConfigBuilder().build(cfg, tmp_path / "cfg")
    value = yaml.safe_load(path.read_text())
    info = json.loads((tmp_path / "cfg" / "dataset_info.json").read_text())
    assert value["stage"] == "sft" and Path(info["sft_master_dataset"]["file_name"]).is_file()
    assert ("lora_rank" in value) == (kind != "FULL")


def test_deepspeed_and_missing_dataset(tmp_path):
    cfg = config(tmp_path, distributed_strategy="ZERO3_OFFLOAD")
    _, path = LlamaFactoryConfigBuilder().build(cfg, tmp_path / "cfg")
    assert json.loads(path.read_text())["zero_optimization"]["offload_param"]["device"] == "cpu"
    cfg.dataset = str(tmp_path / "missing.jsonl")
    with pytest.raises(ValueError, match="does not exist"):
        LlamaFactoryConfigBuilder().build(cfg, tmp_path / "invalid")


@pytest.mark.asyncio
async def test_real_command_runner_retries_cuda_oom(tmp_path):
    state = tmp_path / "state"
    executable = tmp_path / "trainer"
    executable.write_text(
        "#!/usr/bin/env python3\nimport pathlib,sys\n"
        f"p=pathlib.Path({str(state)!r})\n"
        "if not p.exists(): p.write_text('1'); print('CUDA out of memory'); sys.exit(1)\n"
        "print('{\"loss\": 0.5, \"step\": 1, \"learning_rate\": 0.0001}')\n",
        encoding="utf-8",
    )
    executable.chmod(0o755)
    result = await LlamaFactoryTrainer(str(executable)).train(
        config(tmp_path, max_retries=1, per_device_train_batch_size=2), tmp_path / "generated"
    )
    assert [x["error"] for x in result.attempts] == ["CUDA_OOM", None]
    assert result.metrics[-1]["trainLoss"] == .5
    assert TrainingLogParser.classify("NCCL watchdog") == ErrorCategory.NCCL_ERROR


def test_metrics_and_report(tmp_path):
    assert exact_match("a", "a") == 1 and json_validity('{"a":1}') == 1
    assert rouge_l("abc", "abc") == 1
    assert structured_json_metrics('{"a":1}', '{"a":1}', ["a"])["fieldValueAccuracy"] == 1
    report = build_report(
        [{"reference": "ok", "baseAnswer": "no", "candidateAnswer": "ok", "baseLatencyMs": 20,
          "candidateLatencyMs": 10, "judgeResult": {"winner": "CANDIDATE"}}],
        tmp_path / "report", {"keywords": ["ok"]},
    )
    assert Path(report["charts"][0]).exists()
    assert report["samples"][0]["judgeResult"]["winner"] == "CANDIDATE"


@pytest.mark.asyncio
async def test_openai_protocol_external_backend_and_judge(monkeypatch):
    monkeypatch.setenv("TEST_MODEL_KEY", "secret")

    async def handler(request: httpx.Request):
        assert request.headers["Authorization"] == "Bearer secret"
        if request.url.path.endswith("/models"):
            return httpx.Response(200, json={"data": [{"id": "served"}]})
        body = json.loads(request.content)
        content = '{"winner":"A","reason":"better","scores":{}}' if body["model"] == "judge" else "answer"
        return httpx.Response(200, json={"model": body["model"], "choices": [{"message": {"content": content}}]})

    transport = httpx.MockTransport(handler)
    async with httpx.AsyncClient(transport=transport) as raw:
        client = OpenAICompatibleClient(client=raw)
        cfg = {"baseUrl": "http://model/v1", "modelName": "served", "apiKeyEnv": "TEST_MODEL_KEY"}
        response = await client.chat(cfg, [{"role": "user", "content": "hello"}])
        assert client.content(response) == "answer" and response["_latencyMs"] >= 0
        result = await DeploymentManager(client).start("EXTERNAL_OPENAI_COMPATIBLE", cfg)
        assert result["status"] == "RUNNING"
        judge = OpenAIJudge({**cfg, "modelName": "judge"}, client)
        comparison = await judge.compare("question", "base", "candidate")
        assert comparison["winner"] in {"BASE", "CANDIDATE"} and comparison["reason"] == "better"


def test_vllm_command_contains_user_configuration():
    command = VllmDeploymentBackend().command({"python": "/opt/python", "modelPath": "/models/m", "host": "0.0.0.0",
                                                "port": 9000, "servedModelName": "m", "tensorParallelSize": 2,
                                                "extraArgs": ["--max-model-len", "4096"]})
    assert command[:3] == ["/opt/python", "-m", "vllm.entrypoints.openai.api_server"]
    assert command[-2:] == ["--max-model-len", "4096"]


def test_task_message_including_retry():
    task = TaskMessage.from_stream({b"taskId": b"1", b"taskType": b"TRAIN", b"referenceId": b"2",
                                    b"payload": b'{"x":1}', b"createdAt": b"2026-01-01T00:00:00", b"retries": b"1"})
    assert task.taskType == TaskType.TRAIN and task.payload["x"] == 1 and task.retries == 1


@pytest.mark.asyncio
async def test_callback_client_and_worker_health():
    async def handler(request):
        assert request.headers["X-Internal-Token"] == "token"
        assert json.loads(request.content)["eventId"] == "event"
        return httpx.Response(200, json={"success": True})
    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as raw:
        result = await JavaCallbackClient("http://java", "token", raw).post("/cb", "event", {"x": 1})
        assert result["success"]
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as client:
        response = await client.get("/health")
        assert response.status_code == 200 and response.json()["service"] == "sft-worker"
        assert (await client.post("/v1/chat/completions", json={})).status_code == 404
