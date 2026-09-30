from __future__ import annotations

import asyncio
import json
import logging
import uuid

from redis.asyncio import Redis
from redis.exceptions import RedisError, ResponseError

from ..models.task import TaskMessage, TaskType


logger = logging.getLogger(__name__)

# PEL ownership and the logical-resource lease must be checked atomically. A
# separate XPENDING followed by XCLAIM can steal a recovered delivery back.
ACQUIRE_SCRIPT = """
local pending = redis.call('XPENDING', KEYS[1], ARGV[1], ARGV[2], ARGV[2], 1)
if #pending == 0 or pending[1][2] ~= ARGV[3] then return 0 end
if redis.call('SET', KEYS[2], ARGV[4], 'NX', 'PX', ARGV[5]) then return 1 end
return 0
"""

HEARTBEAT_SCRIPT = """
if redis.call('GET', KEYS[2]) ~= ARGV[4] then return 0 end
local pending = redis.call('XPENDING', KEYS[1], ARGV[1], ARGV[2], ARGV[2], 1)
if #pending == 0 or pending[1][2] ~= ARGV[3] then return 0 end
redis.call('XCLAIM', KEYS[1], ARGV[1], ARGV[3], 0, ARGV[2], 'JUSTID')
redis.call('PEXPIRE', KEYS[2], ARGV[5])
return 1
"""

FINISH_SCRIPT = """
local pending = redis.call('XPENDING', KEYS[1], ARGV[1], ARGV[2], ARGV[2], 1)
if #pending == 0 or pending[1][2] ~= ARGV[3] then return 0 end
if ARGV[4] ~= '' and redis.call('GET', KEYS[2]) ~= ARGV[4] then return 0 end
if ARGV[5] ~= '' then
  redis.call('XADD', KEYS[3], '*', unpack(ARGV, 6))
end
redis.call('XACK', KEYS[1], ARGV[1], ARGV[2])
if ARGV[4] ~= '' then redis.call('DEL', KEYS[2]) end
return 1
"""

RELEASE_SCRIPT = """
if redis.call('GET', KEYS[1]) == ARGV[1] then
  return redis.call('DEL', KEYS[1])
end
return 0
"""


class OwnershipLost(RuntimeError):
    """The delivery or its logical resource was taken over by another worker."""


class StreamConsumer:
    def __init__(self, redis: Redis, stream: str, group: str, consumer: str, handlers,
                 max_retries: int = 3, claim_idle_ms: int = 60_000,
                 lease_namespace: str | None = None):
        if max_retries < 0 or claim_idle_ms <= 0:
            raise ValueError("max_retries must be nonnegative and claim_idle_ms positive")
        self.redis, self.stream, self.group, self.consumer = redis, stream, group, consumer
        self.handlers, self.max_retries, self.claim_idle_ms = handlers, max_retries, claim_idle_ms
        self.running = False
        self.heartbeat_seconds = claim_idle_ms / 3000
        self.lease_namespace = lease_namespace or stream

    async def ensure_group(self):
        try:
            await self.redis.xgroup_create(self.stream, self.group, id="0", mkstream=True)
        except RedisError as exc:
            if "BUSYGROUP" not in str(exc):
                raise

    def _lease_key(self, task: TaskMessage) -> str:
        resource = {
            TaskType.DEPLOY: "DEPLOYMENT", TaskType.STOP_DEPLOYMENT: "DEPLOYMENT",
            TaskType.TRAIN: "TRAINING_RUN", TaskType.VALIDATE_DATASET: "DATASET_VERSION",
            TaskType.EVALUATE: "EVALUATION", TaskType.CANCEL_TRAINING: "CANCEL_TRAINING",
        }[task.taskType]
        return f"{self.lease_namespace}:lease:{resource}:{task.referenceId}"

    async def _finish(self, message_id, lease_key: str = "", token: str = "",
                      destination: str = "", fields: dict | None = None):
        values = [item for pair in (fields or {}).items() for item in pair]
        owned = await self.redis.eval(
            FINISH_SCRIPT, 3, self.stream, lease_key or self.stream, destination or self.stream,
            self.group, message_id, self.consumer, token, destination, *values,
        )
        if owned != 1:
            raise OwnershipLost(f"cannot finalize delivery {message_id!r}: ownership lost")

    async def _heartbeat(self, message_id, lease_key: str, token: str):
        while True:
            await asyncio.sleep(self.heartbeat_seconds)
            owned = await asyncio.wait_for(
                self.redis.eval(HEARTBEAT_SCRIPT, 2, self.stream, lease_key, self.group, message_id,
                                self.consumer, token, self.claim_idle_ms),
                timeout=self.heartbeat_seconds,
            )
            if not owned:
                raise OwnershipLost(f"delivery ownership lost for {message_id!r}")

    async def _execute(self, message_id, fields, task: TaskMessage, lease_key: str, token: str):
        try:
            await self.handlers.handle(task)
        except Exception as exc:
            logger.exception("task failed taskId=%s referenceId=%s taskType=%s",
                             task.taskId, task.referenceId, task.taskType)
            non_retryable = type(exc).__name__ in {
                "TrainingCanceled", "DatasetValidationError", "ValidationError", "ValueError",
            }
            if task.retries < self.max_retries and not non_retryable:
                clean = {(k.decode() if isinstance(k, bytes) else k):
                         (v.decode() if isinstance(v, bytes) else v) for k, v in fields.items()}
                clean["retries"] = str(task.retries + 1)
                retry_target = getattr(self.handlers, "retry_stream", None)
                destination = retry_target(task, self.lease_namespace) if retry_target else None
                await self._finish(message_id, lease_key, token, destination or self.stream, clean)
            else:
                # Retain the pending delivery if reporting terminal failure fails.
                await self.handlers.failed(task, exc)
                await self._finish(message_id, lease_key, token, f"{self.stream}:dead", {
                    "originalId": message_id, "error": str(exc),
                    "payload": json.dumps(task.model_dump(mode="json")),
                })
        else:
            # An ACK transport failure must not trigger another handler attempt.
            await self._finish(message_id, lease_key, token)

    async def process(self, message_id, fields, recovered: bool = False):
        try:
            task = TaskMessage.from_stream(fields)
        except (ValueError, UnicodeError, TypeError) as exc:
            logger.warning("invalid stream message %r: %s", message_id, exc)
            payload = {(k.decode(errors="replace") if isinstance(k, bytes) else str(k)):
                       (v.decode(errors="replace") if isinstance(v, bytes) else str(v))
                       for k, v in fields.items()}
            await self._finish(message_id, destination=f"{self.stream}:dead", fields={
                "originalId": message_id, "error": str(exc), "payload": json.dumps(payload),
            })
            return
        token = str(uuid.uuid4())
        lease_key = self._lease_key(task)
        acquired = await self.redis.eval(
            ACQUIRE_SCRIPT, 2, self.stream, lease_key, self.group, message_id,
            self.consumer, token, self.claim_idle_ms,
        )
        if not acquired:
            # Duplicate entries stay pending until the active execution finishes.
            return
        task.executionToken = token
        task.recovery = recovered or task.retries > 0
        execution = asyncio.create_task(self._execute(message_id, fields, task, lease_key, token))
        heartbeat = asyncio.create_task(self._heartbeat(message_id, lease_key, token))
        heartbeat_failed = False
        try:
            done, _ = await asyncio.wait({execution, heartbeat}, return_when=asyncio.FIRST_COMPLETED)
            if execution in done:
                await execution
            else:
                heartbeat_failed = True
                await heartbeat
        except BaseException as exc:
            if heartbeat_failed or isinstance(exc, (asyncio.CancelledError, OwnershipLost, RedisError, TimeoutError)):
                execution.cancel()
                await asyncio.gather(execution, return_exceptions=True)
                abandon = getattr(self.handlers, "abandon", None)
                if abandon:
                    await abandon(task)
            raise
        finally:
            execution.cancel()
            heartbeat.cancel()
            await asyncio.gather(execution, heartbeat, return_exceptions=True)
            try:
                await asyncio.wait_for(self.redis.eval(RELEASE_SCRIPT, 1, lease_key, token),
                                       timeout=self.heartbeat_seconds)
            except (RedisError, TimeoutError):
                logger.warning("unable to release lease %s; it will expire", lease_key, exc_info=True)

    async def claim_stale(self):
        """Recover crashed consumers without prefetching unprotected deliveries."""
        next_id = "0-0"
        while True:
            result = await self.redis.xautoclaim(
                self.stream, self.group, self.consumer, min_idle_time=self.claim_idle_ms,
                start_id=next_id, count=1,
            )
            next_id, messages = result[0], result[1]
            for message_id, fields in messages:
                await self.process(message_id, fields, recovered=True)
            # Empty batches with a nonzero cursor still have unscanned entries.
            if next_id in {b"0-0", "0-0"}:
                break

    async def run(self):
        self.running = True
        grouped = False
        try:
            while self.running:
                try:
                    if not grouped:
                        await self.ensure_group()
                        grouped = True
                    await self.claim_stale()
                    if not self.running:
                        break
                    batches = await self.redis.xreadgroup(
                        self.group, self.consumer, {self.stream: ">"}, count=1, block=1000,
                    )
                    for _, messages in batches:
                        for message_id, fields in messages:
                            await self.process(message_id, fields)
                except Exception as exc:
                    if isinstance(exc, ResponseError) and "NOGROUP" in str(exc):
                        # Redis restart or administrative group recreation must
                        # not leave the consumer permanently retrying a group
                        # which no longer exists. Business claims fence replay.
                        grouped = False
                    logger.warning("consumer transport or ownership failed; pending delivery retained",
                                   exc_info=True)
                    await asyncio.sleep(min(1, self.heartbeat_seconds))
        finally:
            self.running = False

    def stop(self):
        self.running = False
