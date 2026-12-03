from __future__ import annotations
from pathlib import Path
from typing import Literal
from pydantic import BaseModel, Field, ConfigDict, model_validator
import json
import yaml


class TrainingConfig(BaseModel):
    model_config = ConfigDict(alias_generator=lambda name: name.split("_")[0] + "".join(x.title() for x in name.split("_")[1:]),
                              populate_by_name=True)
    model_name_or_path: str
    dataset: str
    output_dir: str
    finetuning_type: Literal["LORA", "QLORA", "FULL"] = "LORA"
    model_revision: str | None = None
    device_count: int = Field(1, ge=1)
    stage: Literal["sft", "dpo"] = "sft"
    template: str = "default"
    cutoff_len: int = Field(1024, gt=0, le=32768)
    learning_rate: float = Field(2e-4, gt=0, le=1)
    num_train_epochs: float = Field(1, gt=0, le=100)
    per_device_train_batch_size: int = Field(1, gt=0, le=1024)
    gradient_accumulation_steps: int = Field(1, gt=0, le=4096)
    logging_steps: int = Field(1, gt=0)
    save_steps: int = Field(50, gt=0)
    eval_steps: int = Field(50, gt=0)
    bf16: bool = False
    gradient_checkpointing: bool = True
    lora_rank: int | None = Field(8, gt=0, le=1024)
    lora_alpha: int | None = Field(16, gt=0, le=4096)
    lora_dropout: float | None = Field(0.05, ge=0, lt=1)
    lora_target: str | None = "all"
    quantization_bit: int | None = None
    distributed_strategy: Literal["NONE", "ZERO2", "ZERO3", "ZERO3_OFFLOAD"] = "NONE"
    max_retries: int = Field(0, ge=0, le=10)

    @model_validator(mode="after")
    def combinations(self):
        if self.finetuning_type == "QLORA" and self.quantization_bit not in {4, 8}:
            raise ValueError("QLORA requires quantization_bit 4 or 8")
        return self


class LlamaFactoryConfigBuilder:
    def build(self, config: TrainingConfig, directory: Path) -> tuple[Path, Path | None]:
        directory.mkdir(parents=True, exist_ok=True)
        dataset_path = Path(config.dataset).resolve()
        if not dataset_path.is_file():
            raise ValueError(f"normalized dataset does not exist: {dataset_path}")
        dataset_name = "sft_master_dataset"
        columns = {"prompt": "instruction", "query": "input", "response": "output", "history": "history", "system": "system"}
        if config.stage == "dpo":
            columns = {"prompt": "instruction", "chosen": "chosen", "rejected": "rejected", "history": "history", "system": "system"}
        with dataset_path.open(encoding="utf-8") as source:
            first = json.loads(next((line for line in source if line.strip()), "{}"))
        columns = {name: field for name, field in columns.items() if field in first}
        entry = {"file_name": str(dataset_path), "columns": columns, "ranking": config.stage == "dpo"}
        datasets = {dataset_name: entry}
        data = {
            "model_name_or_path": config.model_name_or_path, "stage": config.stage, "do_train": True,
            "finetuning_type": "lora" if config.finetuning_type in {"LORA", "QLORA"} else "full",
            "dataset": dataset_name, "dataset_dir": str(directory.resolve()),
            "template": config.template, "cutoff_len": config.cutoff_len,
            "learning_rate": config.learning_rate, "num_train_epochs": config.num_train_epochs,
            "per_device_train_batch_size": config.per_device_train_batch_size,
            "gradient_accumulation_steps": config.gradient_accumulation_steps,
            "logging_steps": config.logging_steps, "save_steps": config.save_steps,
            "eval_steps": config.eval_steps, "output_dir": config.output_dir,
            "overwrite_output_dir": True, "bf16": config.bf16,
            "gradient_checkpointing": config.gradient_checkpointing,
        }
        if config.model_revision:
            data["model_revision"] = config.model_revision
        if dataset_path.name == "train.jsonl" and dataset_path.with_name("validation.jsonl").is_file():
            datasets["validation"] = {**entry, "file_name": str(dataset_path.with_name("validation.jsonl"))}
            data.update(eval_dataset="validation", eval_strategy="steps")
        (directory / "dataset_info.json").write_text(json.dumps(datasets, indent=2), encoding="utf-8")
        if config.finetuning_type in {"LORA", "QLORA"}:
            data.update(lora_rank=config.lora_rank, lora_alpha=config.lora_alpha,
                        lora_dropout=config.lora_dropout, lora_target=config.lora_target)
        if config.finetuning_type == "QLORA":
            data["quantization_bit"] = config.quantization_bit
        ds_path = None
        if config.distributed_strategy != "NONE":
            stage = 2 if config.distributed_strategy == "ZERO2" else 3
            ds = {"zero_optimization": {"stage": stage}}
            if config.distributed_strategy == "ZERO3_OFFLOAD":
                ds["zero_optimization"].update(offload_optimizer={"device": "cpu"}, offload_param={"device": "cpu"})
            ds_path = directory / "deepspeed.json"
            ds_path.write_text(json.dumps(ds, indent=2), encoding="utf-8")
            data["deepspeed"] = str(ds_path)
        yaml_path = directory / "training.yaml"
        yaml_path.write_text(yaml.safe_dump(data, sort_keys=False), encoding="utf-8")
        return yaml_path, ds_path
