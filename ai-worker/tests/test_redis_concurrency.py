"""Exercise the actual Lua/PEL protocol against an isolated Redis server.

Set SFT_TEST_REDIS_SERVER to a redis-server binary to enable these regressions.
The server only listens on a temporary Unix socket and persistence is disabled.
"""

import asyncio
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time
from types import SimpleNamespace
from unittest.mock import AsyncMock

import pytest
import httpx
import redis as redis_sync
from redis.asyncio import Redis
from redis.exceptions import ConnectionError, ResponseError

from sft_worker.tasks.consumer import OwnershipLost, StreamConsumer
from sft_worker.tasks.handlers import TaskHandlers


@pytest.fixture
def redis_socket():
    executable = os.environ.get("SFT_TEST_REDIS_SERVER") or shutil.which("redis-server")
    if not executable:
        pytest.skip("set SFT_TEST_REDIS_SERVER to run real Redis regressions")
    # /tmp is available on macOS/Linux and keeps the Unix socket below its
    # platform path-length limit (macOS's default temp directory can be long).
    with tempfile.TemporaryDirectory(prefix="sft-redis-", dir="/tmp") as directory:
        socket = str(Path(directory) / "redis.sock")
        process = subprocess.Popen(
            [executable, "--port", "0", "--unixsocket", socket,
             "--save", "", "--appendonly", "no", "--dir", directory],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        )
        try:
            ready = False
            for _ in range(200):
                try:
                    with redis_sync.Redis(unix_socket_path=socket) as client:
                        ready = bool(client.ping())
                    break
                except (ConnectionError, OSError):
                    if process.poll() is not None:
                        break
                    time.sleep(.01)
            assert ready, "isolated Redis server failed to start"
            yield socket
        finally:
            process.terminate()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)


def fields(task_id=7, reference_id=7, retries=0):
    return {"taskId": str(task_id), "referenceId": str(reference_id), "taskType": "EVALUATE",
            "payload": json.dumps({"datasetPath": "unused"}), "retries": str(retries)}


async def deliver(client, consumer, payload):
    message_id = await client.xadd(consumer.stream, payload)
    batches = await client.xreadgroup(consumer.group, consumer.consumer,
                                     {consumer.stream: ">"}, count=1)
    assert batches[0][1][0][0] == message_id
    return batches[0][1][0]


@pytest.mark.asyncio
async def test_retry_atomically_enqueues_then_acks_and_keeps_identity(redis_socket):
    async with Redis(unix_socket_path=redis_socket) as client:
        seen = []

        async def handle(task):
            seen.append(task)
            if len(seen) == 1:
                raise RuntimeError("temporary")

        handlers = SimpleNamespace(handle=handle, failed=AsyncMock())
        consumer = StreamConsumer(client, "tasks", "workers", "worker-1", handlers)
        await consumer.ensure_group()
        message_id, payload = await deliver(client, consumer, fields())
        await consumer.process(message_id, payload)
        assert (await client.xpending("tasks", "workers"))["pending"] == 0
        retry = (await client.xreadgroup("workers", "worker-1", {"tasks": ">"}, count=1))[0][1][0]
        assert retry[1][b"retries"] == b"1" and retry[1][b"taskId"] == b"7"
        await consumer.process(*retry)
        assert seen[1].recovery and seen[0].executionToken != seen[1].executionToken
        assert (await client.xpending("tasks", "workers"))["pending"] == 0
        assert not await client.keys("tasks:lease:*")
        handlers.failed.assert_not_awaited()


@pytest.mark.asyncio
async def test_dead_letter_write_failure_does_not_ack_original(redis_socket):
    async with Redis(unix_socket_path=redis_socket) as client:
        handlers = SimpleNamespace(handle=AsyncMock(side_effect=ValueError("invalid")), failed=AsyncMock())
        consumer = StreamConsumer(client, "tasks", "workers", "worker-1", handlers)
        await consumer.ensure_group()
        message_id, payload = await deliver(client, consumer, fields())
        await client.set("tasks:dead", "wrong-type")
        with pytest.raises(ResponseError, match="WRONGTYPE"):
            await consumer.process(message_id, payload)
        assert (await client.xpending("tasks", "workers"))["pending"] == 1
        assert not await client.keys("tasks:lease:*")
        await client.delete("tasks:dead")
        await consumer.process(message_id, payload, recovered=True)
        assert (await client.xpending("tasks", "workers"))["pending"] == 0
        assert await client.xlen("tasks:dead") == 1


@pytest.mark.asyncio
async def test_malformed_message_is_dead_lettered_and_next_message_continues(redis_socket):
    async with Redis(unix_socket_path=redis_socket) as client:
        handlers = SimpleNamespace(handle=AsyncMock(), failed=AsyncMock())
        consumer = StreamConsumer(client, "tasks", "workers", "worker-1", handlers)
        await consumer.ensure_group()
        message_id, payload = await deliver(client, consumer, {"taskId": "bad", "payload": "{"})
        await consumer.process(message_id, payload)
        assert await client.xlen("tasks:dead") == 1
        await consumer.process(*(await deliver(client, consumer, fields())))
        assert handlers.handle.await_count == 1
        assert (await client.xpending("tasks", "workers"))["pending"] == 0


@pytest.mark.asyncio
async def test_terminal_callback_failure_retains_pending_delivery(redis_socket):
    async with Redis(unix_socket_path=redis_socket) as client:
        handlers = SimpleNamespace(handle=AsyncMock(side_effect=ValueError("invalid")),
                                   failed=AsyncMock(side_effect=RuntimeError("callback offline")))
        consumer = StreamConsumer(client, "tasks", "workers", "worker-1", handlers)
        await consumer.ensure_group()
        with pytest.raises(RuntimeError, match="callback offline"):
            await consumer.process(*(await deliver(client, consumer, fields())))
        assert (await client.xpending("tasks", "workers"))["pending"] == 1
        assert await client.xlen("tasks:dead") == 0


@pytest.mark.asyncio
async def test_active_task_heartbeat_prevents_stale_takeover(redis_socket):
    async with Redis(unix_socket_path=redis_socket) as client:
        started, release = asyncio.Event(), asyncio.Event()

        async def handle(task):
            started.set()
            await release.wait()

        consumer = StreamConsumer(client, "tasks", "workers", "worker-1",
                                  SimpleNamespace(handle=handle, failed=AsyncMock()), claim_idle_ms=180)
        await consumer.ensure_group()
        operation = asyncio.create_task(consumer.process(*(await deliver(client, consumer, fields()))))
        try:
            await started.wait()
            for _ in range(5):
                await asyncio.sleep(.09)
                result = await client.xautoclaim("tasks", "workers", "worker-2", 180, count=1)
                assert result[1] == []
                assert await client.pttl("tasks:lease:EVALUATION:7") > 0
            release.set()
            await operation
        finally:
            operation.cancel()
            await asyncio.gather(operation, return_exceptions=True)


@pytest.mark.asyncio
@pytest.mark.parametrize("takeover", ["pel", "resource"])
async def test_lost_ownership_cancels_execution_and_never_acks_new_owner(redis_socket, takeover):
    async with Redis(unix_socket_path=redis_socket) as client:
        started, canceled = asyncio.Event(), asyncio.Event()

        async def handle(task):
            started.set()
            try:
                await asyncio.Event().wait()
            finally:
                canceled.set()

        consumer = StreamConsumer(client, "tasks", "workers", "worker-1",
                                  SimpleNamespace(handle=handle, failed=AsyncMock()), claim_idle_ms=180)
        await consumer.ensure_group()
        message_id, payload = await deliver(client, consumer, fields())
        operation = asyncio.create_task(consumer.process(message_id, payload))
        try:
            await started.wait()
            if takeover == "pel":
                await client.xclaim("tasks", "workers", "worker-2", 0, [message_id])
            else:
                await client.set("tasks:lease:EVALUATION:7", "replacement", px=5000)
            with pytest.raises(OwnershipLost):
                await asyncio.wait_for(operation, timeout=2)
            assert canceled.is_set()
            assert (await client.xpending("tasks", "workers"))["pending"] == 1
            assert await client.xlen("tasks:dead") == 0
            if takeover == "resource":
                assert await client.get("tasks:lease:EVALUATION:7") == b"replacement"
        finally:
            operation.cancel()
            await asyncio.gather(operation, return_exceptions=True)


@pytest.mark.asyncio
async def test_duplicate_entries_and_targeted_stream_share_resource_lease(redis_socket):
    async with Redis(unix_socket_path=redis_socket) as client:
        started, release = asyncio.Event(), asyncio.Event()

        async def handle(task):
            started.set()
            await release.wait()

        handler = SimpleNamespace(handle=AsyncMock(side_effect=handle), failed=AsyncMock())
        primary = StreamConsumer(client, "tasks", "workers", "owner", handler, claim_idle_ms=300)
        targeted = StreamConsumer(client, "tasks:worker:owner", "workers", "owner", handler,
                                  claim_idle_ms=300, lease_namespace="tasks")
        await primary.ensure_group()
        await targeted.ensure_group()
        operation = asyncio.create_task(primary.process(*(await deliver(client, primary, fields()))))
        try:
            await started.wait()
            await targeted.process(*(await deliver(client, targeted, fields(task_id=8))))
            assert handler.handle.await_count == 1
            assert (await client.xpending(targeted.stream, targeted.group))["pending"] == 1
            release.set()
            await operation
            await targeted.process(*((await client.xrange(targeted.stream))[0]), recovered=True)
            assert handler.handle.await_count == 2
            assert (await client.xpending(targeted.stream, targeted.group))["pending"] == 0
        finally:
            operation.cancel()
            await asyncio.gather(operation, return_exceptions=True)


@pytest.mark.asyncio
async def test_running_consumer_recovers_message_which_becomes_stale_after_start(redis_socket):
    async with Redis(unix_socket_path=redis_socket) as client:
        handled = asyncio.Event()
        seen = []

        async def handle(task):
            seen.append(task)
            handled.set()

        consumer = StreamConsumer(client, "tasks", "workers", "healthy",
                                  SimpleNamespace(handle=handle, failed=AsyncMock()), claim_idle_ms=100)
        await consumer.ensure_group()
        await client.xadd("tasks", fields())
        await client.xreadgroup("workers", "crashed", {"tasks": ">"}, count=1)
        operation = asyncio.create_task(consumer.run())
        try:
            await asyncio.wait_for(handled.wait(), timeout=3)
            assert seen[0].recovery
        finally:
            consumer.stop()
            operation.cancel()
            await asyncio.gather(operation, return_exceptions=True)


@pytest.mark.asyncio
async def test_claim_scan_continues_after_empty_nonzero_cursor():
    redis = SimpleNamespace(xautoclaim=AsyncMock(side_effect=[
        [b"10-0", []], [b"0-0", [(b"20-0", fields())]],
    ]))
    consumer = StreamConsumer(redis, "tasks", "workers", "worker-1", None)
    consumer.process = AsyncMock()
    await consumer.claim_stale()
    assert redis.xautoclaim.await_count == 2
    consumer.process.assert_awaited_once_with(b"20-0", fields(), recovered=True)


@pytest.mark.asyncio
async def test_finish_rejecting_old_owner_abandons_ready_deployment(redis_socket, tmp_path):
    async with Redis(unix_socket_path=redis_socket) as client:
        callbacks = []

        async def post(path, event, body):
            callbacks.append(body)
            if path.endswith("/claim"):
                return {"data": {"acquired": True}}
            if path.endswith("/status"):
                await client.set("tasks:lease:DEPLOYMENT:7", "replacement", px=5000)
            return {}

        deployments = AsyncMock()
        deployments.start.return_value = {"status": "RUNNING", "processId": 12, "deploymentId": 7}
        handlers = TaskHandlers(SimpleNamespace(post=post), tmp_path, AsyncMock(), deployments,
                                AsyncMock(), "worker-1")
        consumer = StreamConsumer(client, "tasks", "workers", "worker-1", handlers)
        await consumer.ensure_group()
        payload = {**fields(), "taskType": "DEPLOY", "payload": json.dumps({"backendType": "VLLM", "config": {}})}
        with pytest.raises(OwnershipLost):
            await consumer.process(*(await deliver(client, consumer, payload)))
        deployments.stop.assert_awaited_once()
        assert not handlers._deployment_handles
        assert callbacks[-1]["errorCode"] == "WorkerStopped"
        assert await client.get("tasks:lease:DEPLOYMENT:7") == b"replacement"
        assert (await client.xpending("tasks", "workers"))["pending"] == 1


@pytest.mark.asyncio
async def test_ready_deployment_callback_retry_is_routed_to_owner_inbox(redis_socket, tmp_path):
    async with Redis(unix_socket_path=redis_socket) as client:
        status_calls = 0

        async def post(path, event, body):
            nonlocal status_calls
            if path.endswith("/claim"):
                return {"data": {"acquired": True}}
            status_calls += 1
            if status_calls == 1:
                raise httpx.ReadTimeout("callback response lost")
            return {}

        deployments = AsyncMock()
        deployments.start.return_value = {"status": "RUNNING", "processId": 12, "deploymentId": 7}
        handlers = TaskHandlers(SimpleNamespace(post=post), tmp_path, AsyncMock(), deployments,
                                AsyncMock(), "worker-1")
        primary = StreamConsumer(client, "tasks", "workers", "worker-1", handlers)
        directed = StreamConsumer(client, "tasks:worker:worker-1", "workers", "worker-1", handlers,
                                  lease_namespace="tasks")
        await primary.ensure_group()
        await directed.ensure_group()
        payload = {**fields(), "taskType": "DEPLOY", "payload": json.dumps({"backendType": "VLLM", "config": {}})}
        await primary.process(*(await deliver(client, primary, payload)))
        assert await client.xlen(directed.stream) == 1
        assert (await client.xpending(primary.stream, primary.group))["pending"] == 0
        retry = (await client.xreadgroup(directed.group, directed.consumer, {directed.stream: ">"}, count=1))[0][1][0]
        await directed.process(*retry)
        assert deployments.start.await_count == 1
        assert (await client.xpending(directed.stream, directed.group))["pending"] == 0


@pytest.mark.asyncio
async def test_running_consumer_recreates_deleted_group_and_processes_new_messages(redis_socket):
    async with Redis(unix_socket_path=redis_socket) as client:
        first, second = asyncio.Event(), asyncio.Event()

        async def handle(task):
            if task.taskId == 1:
                first.set()
            if task.taskId == 2:
                second.set()

        consumer = StreamConsumer(client, "tasks", "workers", "worker-1",
                                  SimpleNamespace(handle=handle, failed=AsyncMock()), claim_idle_ms=100)
        await consumer.ensure_group()
        await client.xadd("tasks", fields(task_id=1, reference_id=1))
        operation = asyncio.create_task(consumer.run())
        try:
            await asyncio.wait_for(first.wait(), timeout=3)
            for _ in range(200):
                if (await client.xpending("tasks", "workers"))["pending"] == 0:
                    break
                await asyncio.sleep(.01)
            assert await client.xgroup_destroy("tasks", "workers")
            await client.xadd("tasks", fields(task_id=2, reference_id=2))
            await asyncio.wait_for(second.wait(), timeout=3)
        finally:
            consumer.stop()
            operation.cancel()
            await asyncio.gather(operation, return_exceptions=True)
