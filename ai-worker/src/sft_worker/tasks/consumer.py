from __future__ import annotations
import asyncio, json, logging
from redis.asyncio import Redis
from ..models.task import TaskMessage

logger = logging.getLogger(__name__)


class StreamConsumer:
    def __init__(self, redis: Redis, stream: str, group: str, consumer: str, handlers, max_retries: int = 3):
        self.redis, self.stream, self.group, self.consumer = redis, stream, group, consumer
        self.handlers, self.max_retries, self.running = handlers, max_retries, False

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
            if retries < self.max_retries:
                clean = {(k.decode() if isinstance(k, bytes) else k):(v.decode() if isinstance(v, bytes) else v) for k,v in fields.items()}
                clean["retries"] = str(retries + 1); await self.redis.xadd(self.stream, clean)
            else:
                await self.redis.xadd(f"{self.stream}:dead", {"originalId": message_id, "error": str(exc), "payload": json.dumps(task.model_dump(mode="json"))})

    async def run(self):
        await self.ensure_group(); self.running = True
        while self.running:
            batches = await self.redis.xreadgroup(self.group, self.consumer, {self.stream: ">"}, count=10, block=1000)
            for _, messages in batches:
                for message_id, fields in messages: await self.process(message_id, fields)

    def stop(self): self.running = False
