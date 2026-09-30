from datetime import datetime, timezone
from enum import StrEnum
from pydantic import BaseModel, Field, field_validator
import json


class TaskType(StrEnum):
    VALIDATE_DATASET = "VALIDATE_DATASET"
    TRAIN = "TRAIN"
    DEPLOY = "DEPLOY"
    STOP_DEPLOYMENT = "STOP_DEPLOYMENT"
    EVALUATE = "EVALUATE"
    CANCEL_TRAINING = "CANCEL_TRAINING"


class TaskMessage(BaseModel):
    taskId: int
    taskType: TaskType
    referenceId: int
    payload: dict = Field(default_factory=dict)
    createdAt: datetime = Field(default_factory=lambda: datetime.now(timezone.utc))
    retries: int = Field(0, ge=0)
    # Created by the consumer, never trusted from Redis message fields.
    executionToken: str | None = Field(None, exclude=True)
    recovery: bool = Field(False, exclude=True)

    @field_validator("payload", mode="before")
    @classmethod
    def parse_payload(cls, value):
        return json.loads(value) if isinstance(value, str) else (value or {})

    @classmethod
    def from_stream(cls, fields: dict[bytes | str, bytes | str]) -> "TaskMessage":
        decoded = {
            (k.decode() if isinstance(k, bytes) else k):
            (v.decode() if isinstance(v, bytes) else v)
            for k, v in fields.items()
        }
        return cls.model_validate(decoded)
