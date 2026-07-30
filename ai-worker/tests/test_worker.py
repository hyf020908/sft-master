from pathlib import Path
import json, yaml
import httpx, pytest
from sft_worker.datasets.processor import validate_and_normalize, DatasetValidationError
from sft_worker.training.config import TrainingConfig, LlamaFactoryConfigBuilder
from sft_worker.training.runner import TrainingLogParser, ErrorCategory, MockTrainer
from sft_worker.evaluation.metrics import exact_match, json_validity, structured_json_metrics, rouge_l
from sft_worker.evaluation.judge import MockJudge
from sft_worker.evaluation.report import build_report
from sft_worker.models.task import TaskMessage, TaskType
from sft_worker.clients.java import JavaCallbackClient
from sft_worker.api.app import app


def test_alpaca_and_invalid(tmp_path):
    source = tmp_path/"a.jsonl"; source.write_text('{"instruction":"Hi","output":"Hello"}\n')
    normalized, _, report = validate_and_normalize(source, tmp_path/"out")
    assert report.sample_count == 1 and json.loads(normalized.read_text())["output"] == "Hello"
    bad = tmp_path/"bad.json"; bad.write_text("{")
    with pytest.raises(DatasetValidationError): validate_and_normalize(bad, tmp_path/"badout")


def test_sharegpt(tmp_path):
    source=tmp_path/"s.json"; source.write_text(json.dumps([{"conversations":[{"from":"human","value":"Q"},{"from":"gpt","value":"A"}]}]))
    out,_,_=validate_and_normalize(source,tmp_path/"o")
    assert json.loads(out.read_text()) == {"input":"","instruction":"Q","output":"A"}


@pytest.mark.parametrize("kind,bit", [("LORA",None),("QLORA",4),("FULL",None)])
def test_configs(tmp_path, kind, bit):
    cfg=TrainingConfig(model_name_or_path="model",dataset="data",output_dir=str(tmp_path/"m"),finetuning_type=kind,quantization_bit=bit)
    path,_=LlamaFactoryConfigBuilder().build(cfg,tmp_path/"cfg")
    value=yaml.safe_load(path.read_text()); assert value["stage"]=="sft"
    assert ("lora_rank" in value) == (kind != "FULL")


def test_deepspeed(tmp_path):
    cfg=TrainingConfig(model_name_or_path="m",dataset="d",output_dir="o",distributed_strategy="ZERO3_OFFLOAD")
    _,path=LlamaFactoryConfigBuilder().build(cfg,tmp_path)
    assert json.loads(path.read_text())["zero_optimization"]["stage"] == 3


def test_log_and_mock_retry(tmp_path):
    assert TrainingLogParser.classify("CUDA out of memory") == ErrorCategory.CUDA_OOM
    cfg=TrainingConfig(model_name_or_path="m",dataset="d",output_dir=str(tmp_path/"m"),max_retries=1,per_device_train_batch_size=2)
    result=MockTrainer(steps=3,delay_ms=0).train(cfg,fail_first_oom=True)
    assert len(result.attempts)==2 and result.attempts[0]["error"]=="CUDA_OOM"
    assert (result.output_path/"model_metadata.json").exists()


def test_metrics_judge():
    assert exact_match("a","a")==1 and json_validity('{"a":1}')==1 and rouge_l("abc","abc")==1
    assert structured_json_metrics('{"a":1}','{"a":1}',["a"])["fieldValueAccuracy"]==1
    assert MockJudge().compare("p","short","long answer")["winner"] in {"BASE","CANDIDATE"}


def test_report_charts(tmp_path):
    report=build_report([{"reference":"ok","baseAnswer":"no","candidateAnswer":"ok","baseLatencyMs":20,"candidateLatencyMs":10}],tmp_path)
    assert Path(report["charts"][0]).exists() and (tmp_path/"report.json").exists()


def test_task_message():
    task=TaskMessage.from_stream({b"taskId":b"1",b"taskType":b"TRAIN",b"referenceId":b"2",b"payload":b'{"x":1}',b"createdAt":b"2026-01-01T00:00:00"})
    assert task.taskType == TaskType.TRAIN and task.payload["x"]==1


@pytest.mark.asyncio
async def test_callback_client():
    async def handler(request):
        assert request.headers["X-Internal-Token"]=="token"
        return httpx.Response(200,json={"success":True})
    client=httpx.AsyncClient(transport=httpx.MockTransport(handler))
    result=await JavaCallbackClient("http://java","token",client).post("/cb","event",{"x":1})
    assert result["success"]; await client.aclose()


@pytest.mark.asyncio
async def test_mock_api():
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app),base_url="http://test") as client:
        r=await client.post("/v1/chat/completions",json={"model":"demo","messages":[{"role":"user","content":"hello"}]})
        assert r.status_code==200 and "hello" in r.json()["choices"][0]["message"]["content"]
