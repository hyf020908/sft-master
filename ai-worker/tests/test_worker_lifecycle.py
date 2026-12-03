import asyncio
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest

from sft_worker import main


@pytest.mark.asyncio
async def test_worker_reads_owner_inbox_and_closes_all_resources(monkeypatch):
    redis_client = SimpleNamespace(aclose=AsyncMock(), get=AsyncMock())
    deployments = SimpleNamespace(close=AsyncMock())
    handlers = SimpleNamespace(close=AsyncMock(), pool=None)
    monkeypatch.setattr(main.redis, "Redis", lambda **kwargs: redis_client)
    monkeypatch.setattr(main, "DeploymentManager", lambda inference: deployments)
    monkeypatch.setattr(main, "TaskHandlers", lambda *args: handlers)
    created = []
    both_started = asyncio.Event()

    class Consumer:
        def __init__(self, redis, stream, group, consumer, handlers, *args, **kwargs):
            self.stream, self.consumer, self.kwargs = stream, consumer, kwargs
            self.stopped = False
            created.append(self)

        async def run(self):
            if len(created) == 2:
                both_started.set()
            try:
                await asyncio.Future()
            finally:
                self.stopped = True

    monkeypatch.setattr(main, "StreamConsumer", Consumer)
    task = asyncio.create_task(main.worker())
    await asyncio.wait_for(both_started.wait(), timeout=5)
    task.cancel()
    with pytest.raises(asyncio.CancelledError):
        await task
    primary, directed = created
    assert primary.consumer == directed.consumer
    assert primary.consumer.startswith(main.settings.task_consumer_name + "-")
    assert directed.stream == f"{primary.stream}:worker:{primary.consumer}"
    assert directed.kwargs["lease_namespace"] == primary.stream
    assert all(consumer.stopped for consumer in created)
    handlers.close.assert_awaited_once()
    deployments.close.assert_awaited_once()
    redis_client.aclose.assert_awaited_once()


@pytest.mark.asyncio
async def test_worker_failure_stops_http_server_and_is_reported(monkeypatch):
    stopped = asyncio.Event()

    class Server:
        def __init__(self, config):
            self._should_exit = False

        @property
        def should_exit(self):
            return self._should_exit

        @should_exit.setter
        def should_exit(self, value):
            self._should_exit = value
            if value:
                stopped.set()

        async def serve(self):
            await stopped.wait()

    monkeypatch.setattr(main.uvicorn, "Server", Server)
    monkeypatch.setattr(main, "worker", AsyncMock(side_effect=RuntimeError("consumer startup failed")))
    with pytest.raises(RuntimeError, match="consumer startup failed"):
        await asyncio.wait_for(main.serve(), timeout=5)
    assert stopped.is_set()
