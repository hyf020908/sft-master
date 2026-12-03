import json

import httpx
import pytest
import yaml

from sft_worker.api.app import app
from sft_worker.datasets.processor import validate_and_normalize, DatasetValidationError
from sft_worker.training.config import LlamaFactoryConfigBuilder, TrainingConfig
from sft_worker.training.resources import DevicePool


def test_split_and_training_input(tmp_path):
    samples = [
        {
            "tag": "refund",
            "messages": [
                {"role": "system", "content": "policy"},
                {"role": "user", "content": str(i)},
                {"role": "assistant", "content": "first"},
                {"role": "user", "content": "follow up"},
                {"role": "assistant", "content": "second"},
                {"role": "user", "content": "refund?"},
                {"role": "assistant", "content": "yes"},
            ],
        }
        for i in range(12)
    ]
    source = tmp_path / "input.json"
    source.write_text(json.dumps(samples + samples))
    train, _, _ = validate_and_normalize(source, tmp_path / "data", split=True)
    partitions = []
    for name in ["train", "validation", "test"]:
        rows = [
            json.loads(line)
            for line in train.with_name(name + ".jsonl").read_text().splitlines()
        ]
        partitions.append({row["history"][0][0] for row in rows})
        assert all(
            row["system"] == "policy" and len(row["history"]) == 2 for row in rows
        )
    assert sum(map(len, partitions)) == len(set.union(*partitions)) == 12
    cfg = TrainingConfig(
        model_name_or_path="model", dataset=str(train), output_dir="output"
    )
    config_file, _ = LlamaFactoryConfigBuilder().build(cfg, tmp_path / "config")
    assert yaml.safe_load(config_file.read_text())["eval_dataset"] == "validation"


def test_preference_export_roundtrip(tmp_path):
    source = tmp_path / "prefs.jsonl"
    source.write_text(
        json.dumps(
            {
                "messages": [{"role": "user", "content": "why"}],
                "chosen": "reason",
                "rejected": "guess",
            }
        )
    )
    train, _, _ = validate_and_normalize(source, tmp_path / "out", preference=True)
    cfg = TrainingConfig(
        stage="dpo", model_name_or_path="model", dataset=str(train), output_dir="output"
    )
    config_file, _ = LlamaFactoryConfigBuilder().build(cfg, tmp_path / "cfg")
    assert yaml.safe_load(config_file.read_text())["stage"] == "dpo"
    assert json.loads(config_file.with_name("dataset_info.json").read_text())[
        "sft_master_dataset"
    ]["ranking"]
    with pytest.raises(DatasetValidationError):
        validate_and_normalize(source, tmp_path / "bad")


@pytest.mark.asyncio
async def test_gpu_reservation_and_resources_api(monkeypatch, tmp_path):
    monkeypatch.setenv("SFT_GPU_DEVICES", "0,1")
    monkeypatch.setenv("SFT_GPU_LOCK_DIR", str(tmp_path))
    pool = DevicePool()
    monkeypatch.setattr(app.state, "pool", pool, raising=False)
    lease, device = await pool.acquire("train:1")
    with lease:
        other, second = await DevicePool().acquire("deploy:2")
        with other:
            assert device != second
            async with httpx.AsyncClient(
                transport=httpx.ASGITransport(app=app), base_url="http://test"
            ) as client:
                assert (await client.get("/resources")).json()["active"]["train:1"] == [
                    device
                ]
    assert pool.active == {}
