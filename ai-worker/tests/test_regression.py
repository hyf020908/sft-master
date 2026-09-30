import json
from pathlib import Path

import httpx
import pytest

from sft_worker.clients.openai import OpenAICompatibleClient
from sft_worker.evaluation.report import build_report
from sft_worker.models.task import TaskMessage
from sft_worker.tasks.consumer import FINISH_SCRIPT, StreamConsumer


class Handlers:
    def __init__(self): self.calls = 0; self.failures = []
    async def handle(self, task):
        self.calls += 1
        if self.calls == 1: raise RuntimeError("temporary")
    async def failed(self, task, error): self.failures.append(str(error))


class RedisProtocol:
    def __init__(self): self.acked = []; self.added = []
    async def xack(self, stream, group, message): self.acked.append(message)
    async def xadd(self, stream, fields): self.added.append((stream, fields))
    async def eval(self, script, count, *values):
        if script == FINISH_SCRIPT:
            stream, _, destination = values[:count]
            _, message, _, _, target, *fields = values[count:]
            if target:
                await self.xadd(destination, dict(zip(fields[::2], fields[1::2])))
            await self.xack(stream, "workers", message)
        return 1


@pytest.mark.asyncio
async def test_stream_retry_preserves_task_and_then_acks():
    redis, handlers = RedisProtocol(), Handlers()
    consumer = StreamConsumer(redis, "tasks", "workers", "worker-1", handlers, max_retries=2)
    fields = {b"taskId": b"7", b"taskType": b"EVALUATE", b"referenceId": b"7",
              b"payload": b'{"datasetPath":"x"}', b"createdAt": b"2026-01-01T00:00:00"}
    await consumer.process(b"1-0", fields)
    assert redis.acked == [b"1-0"] and redis.added[0][1]["retries"] == "1"
    retry = {k.encode(): str(v).encode() for k, v in redis.added[0][1].items()}
    await consumer.process(b"2-0", retry)
    assert handlers.calls == 2 and redis.acked[-1] == b"2-0" and not handlers.failures


@pytest.mark.asyncio
async def test_two_real_protocol_responses_flow_into_report(tmp_path):
    async def handler(request: httpx.Request):
        body = json.loads(request.content)
        answer = "candidate" if body["model"] == "candidate" else "base"
        return httpx.Response(200, json={"model": body["model"], "choices": [{"message": {"content": answer}}]})
    async with httpx.AsyncClient(transport=httpx.MockTransport(handler)) as raw:
        client = OpenAICompatibleClient(client=raw)
        messages = [{"role": "user", "content": "prompt"}]
        base = await client.chat({"baseUrl": "http://base/v1", "modelName": "base"}, messages)
        candidate = await client.chat({"baseUrl": "http://candidate/v1", "modelName": "candidate"}, messages)
    report = build_report([{"input": "prompt", "reference": "candidate",
                            "baseAnswer": client.content(base), "candidateAnswer": client.content(candidate),
                            "baseLatencyMs": base["_latencyMs"], "candidateLatencyMs": candidate["_latencyMs"]}], tmp_path)
    assert report["summary"]["automaticMetrics"]["candidate"]["exactMatch"] == 1
