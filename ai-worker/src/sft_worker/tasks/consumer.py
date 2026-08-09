from __future__ import annotations
import asyncio, json, logging
from redis.asyncio import Redis
from ..models.task import TaskMessage

logger = logging.getLogger(__name__)


class StreamConsumer:
    def __init__(self, redis: Redis, stream: str, group: str, consumer: str, handlers, max_retries: int = 3, claim_idle_ms: int = 60_000):
        self.redis, self.stream, self.group, self.consumer = redis, stream, group, consumer
        self.handlers, self.max_retries, self.claim_idle_ms, self.running = handlers, max_retries, claim_idle_ms, False

    async def ensure_group(self):
        try: await self.redis.xgroup_create(self.stream, self.group, id="0", mkstream=True)
        except Exception as exc:
            if "BUSYGROUP" not in str(exc): raise

    async def process(self, message_id, fields):
        task = TaskMessage.from_stream(fields)
        try:
            await self.handlers.handle(task)
            await self.redis.xack(self.stream, self.group, message_id)
        except Exception as exc:
            retries = int(fields.get(b"retries", fields.get("retries", 0)))
            logger.exception("task failed taskId=%s referenceId=%s taskType=%s", task.taskId, task.referenceId, task.taskType)
            await self.redis.xack(self.stream, self.group, message_id)
            non_retryable = type(exc).__name__ in {"TrainingCanceled", "DatasetValidationError", "ValidationError", "ValueError"}
            if retries < self.max_retries and not non_retryable:
                clean = {(k.decode() if isinstance(k, bytes) else k):(v.decode() if isinstance(v, bytes) else v) for k,v in fields.items()}
                clean["retries"] = str(retries + 1); await self.redis.xadd(self.stream, clean)
            else:
                await self.redis.xadd(f"{self.stream}:dead", {"originalId": message_id, "error": str(exc), "payload": json.dumps(task.model_dump(mode="json"))})
                try:
                    await self.handlers.failed(task, exc)
                except Exception:
                    logger.exception("failed to report terminal task failure taskId=%s", task.taskId)

    async def claim_stale(self):
        """Recover messages left pending by a crashed consumer."""
        next_id = "0-0"
        while True:
            result = await self.redis.xautoclaim(
                self.stream, self.group, self.consumer, min_idle_time=self.claim_idle_ms,
                start_id=next_id, count=20,
            )
            next_id, messages = result[0], result[1]
            for message_id, fields in messages:
                await self.process(message_id, fields)
            if not messages or next_id in {b"0-0", "0-0"}:
                break

    async def run(self):
        await self.ensure_group(); await self.claim_stale(); self.running = True
        while self.running:
            batches = await self.redis.xreadgroup(self.group, self.consumer, {self.stream: ">"}, count=10, block=1000)
            for _, messages in batches:
                for message_id, fields in messages: await self.process(message_id, fields)

    def stop(self): self.running = False
