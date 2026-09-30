import asyncio
import json
import os
import sys
import threading
from types import SimpleNamespace
from unittest.mock import AsyncMock

import httpx
import pytest

from sft_worker.clients.java import JavaCallbackClient
from sft_worker.deployment.backends import ProcessBackend
from sft_worker.models.task import TaskMessage, TaskType
from sft_worker.tasks.handlers import TaskHandlers
from sft_worker.training.runner import LlamaFactoryTrainer


def handlers(tmp_path, callback, **kwargs):
    return TaskHandlers(callback, tmp_path, kwargs.get("trainer", AsyncMock()),
                        kwargs.get("deployments", AsyncMock()), AsyncMock(), "worker-unique")


@pytest.mark.asyncio
async def test_retry_and_recovery_still_claim_with_fencing(tmp_path):
    callback = SimpleNamespace(post=AsyncMock(return_value={"data": {"acquired": False}}))
    trainer = AsyncMock()
    worker = handlers(tmp_path, callback, trainer=trainer)
    task = TaskMessage(taskId=9, referenceId=21, taskType=TaskType.TRAIN,
                       retries=2, recovery=True, executionToken="replacement", payload={})
    await worker.handle(task)
    trainer.train.assert_not_called()
    path, event, body = callback.post.call_args.args
    assert path == "/internal/training-runs/21/claim"
    assert body["recovery"] is True and body["executionToken"] == "replacement"
    assert body["workerId"] == "worker-unique" and body["referenceId"] == 21
    await worker.handle(task)
    assert callback.post.call_args.args[1] == event


@pytest.mark.asyncio
async def test_callback_transport_retry_reuses_event_id():
    calls = []

    async def transport(request):
        calls.append(json.loads(request.content))
        if len(calls) == 1:
            raise httpx.ReadTimeout("response lost", request=request)
        return httpx.Response(200, json={"data": {"acquired": True}})

    async with httpx.AsyncClient(transport=httpx.MockTransport(transport)) as client:
        result = await JavaCallbackClient("http://java", "token", client).post(
            "/claim", "stable-event", {"executionToken": "execution"},
        )
    assert result["data"]["acquired"] and calls[0] == calls[1]


@pytest.mark.asyncio
async def test_deployment_retry_reuses_ready_process_and_stop_claims(tmp_path):
    status_calls = 0

    async def post(path, event, body):
        nonlocal status_calls
        if path.endswith("/claim"):
            return {"data": {"acquired": True}}
        status_calls += 1
        if status_calls == 1:
            raise httpx.ReadTimeout("lost response")
        return {}

    deployments = AsyncMock()
    deployments.start.return_value = {"status": "RUNNING", "processId": 12, "endpointUrl": "http://m"}
    callback = SimpleNamespace(post=AsyncMock(side_effect=post))
    worker = handlers(tmp_path, callback, deployments=deployments)
    task = TaskMessage(taskId=1, referenceId=1, taskType=TaskType.DEPLOY,
                       executionToken="start", payload={"backendType": "VLLM", "config": {}})
    with pytest.raises(httpx.ReadTimeout):
        await worker.handle(task)
    assert worker.retry_stream(task, "tasks") == "tasks:worker:worker-unique"
    task.executionToken, task.recovery, task.retries = "retry", True, 1
    await worker.handle(task)
    assert deployments.start.await_count == 1
    stop = TaskMessage(taskId=1, referenceId=1, taskType=TaskType.STOP_DEPLOYMENT,
                       executionToken="stop", payload={"backendType": "VLLM", "processId": 12})
    await worker.handle(stop)
    deployments.stop.assert_awaited_once()
    assert callback.post.call_args.args[2]["executionToken"] == "stop"
    assert any(call.args[0].endswith("/claim") and call.args[2]["taskType"] == "STOP_DEPLOYMENT"
               for call in callback.post.call_args_list)


@pytest.mark.asyncio
@pytest.mark.parametrize("cause", ["progress", "checker", "cancellation"])
async def test_training_child_is_reaped_on_callback_failure_or_cancellation(tmp_path, cause):
    pid_file = tmp_path / "pid"
    script = tmp_path / "trainer"
    script.write_text(
        f"#!{sys.executable}\nimport os,time,pathlib\n"
        f"pathlib.Path({str(pid_file)!r}).write_text(str(os.getpid()))\n"
        "print('{\"loss\": 0.2, \"step\": 1}', flush=True)\n"
        "while True: time.sleep(0.05)\n", encoding="utf-8",
    )
    script.chmod(0o755)

    async def progress(metric):
        if cause == "progress":
            raise RuntimeError("progress transport failed")

    async def checker():
        if cause == "checker" and pid_file.exists():
            raise RuntimeError("cancel transport failed")
        return False

    operation = asyncio.create_task(LlamaFactoryTrainer(str(script))._run_once(
        tmp_path / "training.yaml", tmp_path / "log", progress, checker,
    ))
    try:
        for _ in range(200):
            if pid_file.exists():
                break
            await asyncio.sleep(.01)
        assert pid_file.exists()
        if cause == "cancellation":
            operation.cancel()
            with pytest.raises(asyncio.CancelledError):
                await asyncio.wait_for(operation, timeout=5)
        else:
            with pytest.raises(RuntimeError, match="transport failed"):
                await asyncio.wait_for(operation, timeout=5)
        pid = int(pid_file.read_text())
        with pytest.raises(ProcessLookupError):
            os.kill(pid, 0)
    finally:
        operation.cancel()
        await asyncio.gather(operation, return_exceptions=True)


@pytest.mark.asyncio
async def test_cancel_during_subprocess_creation_retrieves_and_reaps_child(tmp_path, monkeypatch):
    original_spawn = asyncio.create_subprocess_exec
    spawned, return_handle = asyncio.Event(), asyncio.Event()
    processes = []

    async def delayed_spawn(*args, **kwargs):
        process = await original_spawn(sys.executable, "-c", "import time; time.sleep(120)", **kwargs)
        processes.append(process)
        spawned.set()
        await return_handle.wait()
        return process

    monkeypatch.setattr(asyncio, "create_subprocess_exec", delayed_spawn)
    operation = asyncio.create_task(LlamaFactoryTrainer()._run_once(
        tmp_path / "training.yaml", tmp_path / "trainer.log", None, None,
    ))
    try:
        await asyncio.wait_for(spawned.wait(), timeout=5)
        operation.cancel()
        await asyncio.sleep(0)
        assert not operation.done()
        return_handle.set()
        with pytest.raises(asyncio.CancelledError):
            await asyncio.wait_for(operation, timeout=5)
        assert processes[0].returncode is not None
    finally:
        return_handle.set()
        operation.cancel()
        await asyncio.gather(operation, return_exceptions=True)
        for process in processes:
            if process.returncode is None:
                process.kill()
                await process.communicate()


class SleepingBackend(ProcessBackend):
    def command(self, config):
        return [sys.executable, "-u", "-c", "import time; time.sleep(120)"]


@pytest.mark.asyncio
async def test_deployment_startup_cancellation_closes_process_and_log(tmp_path):
    async def unavailable(config):
        await asyncio.sleep(120)

    backend = SleepingBackend(SimpleNamespace(models=unavailable))
    operation = asyncio.create_task(backend.start({"logPath": str(tmp_path / "deployment.log"),
                                                  "baseUrl": "http://m"}))
    for _ in range(200):
        if backend.processes:
            break
        await asyncio.sleep(.01)
    process = next(iter(backend.processes.values()))
    stream = backend.log_streams[process.pid]
    operation.cancel()
    with pytest.raises(asyncio.CancelledError):
        await asyncio.wait_for(operation, timeout=5)
    assert process.poll() is not None and stream.closed
    assert not backend.processes and not backend.log_streams


@pytest.mark.asyncio
async def test_concurrent_stop_is_idempotent_and_unknown_pid_is_never_signaled(tmp_path, monkeypatch):
    backend = SleepingBackend(SimpleNamespace(models=AsyncMock(return_value={})))
    result = await backend.start({"logPath": str(tmp_path / "deployment.log"), "baseUrl": "http://m"})
    process = backend.processes[result["processId"]]
    await asyncio.gather(*(backend.stop(result) for _ in range(25)))
    assert process.poll() is not None and not backend.processes and not backend.log_streams
    calls = []
    monkeypatch.setattr(os, "kill", lambda *args: calls.append(args))
    monkeypatch.setattr(os, "killpg", lambda *args: calls.append(args))
    with pytest.raises(RuntimeError, match="not owned"):
        await backend.stop({"processId": 123456789})
    assert not calls


@pytest.mark.asyncio
async def test_old_stop_never_signals_pid_reused_by_another_deployment(tmp_path, monkeypatch):
    backend = SleepingBackend()
    new_process = SimpleNamespace(pid=123, poll=lambda: None)
    backend.processes[123] = new_process
    backend._process_owners[123] = 2
    backend._stopped.add((123, 1))
    signaled = []
    monkeypatch.setattr(os, "killpg", lambda *args: signaled.append(args))
    await backend.stop({"processId": 123, "deploymentId": 1})
    assert not signaled and backend.processes[123] is new_process
    with pytest.raises(RuntimeError, match="different deployment"):
        await backend.stop({"processId": 123, "deploymentId": 3})
    assert not signaled and backend.processes[123] is new_process


@pytest.mark.asyncio
async def test_spawn_registration_waits_for_stop_cleanup_lock(tmp_path):
    backend = SleepingBackend(SimpleNamespace(models=AsyncMock(return_value={})))
    await backend._termination_lock.acquire()
    operation = asyncio.create_task(backend.start({"logPath": str(tmp_path / "d.log"),
                                                  "baseUrl": "http://m", "deploymentId": 4}))
    try:
        await asyncio.sleep(.03)
        assert not backend.processes and not backend.log_streams
    finally:
        backend._termination_lock.release()
    handle = await operation
    assert handle["deploymentId"] == 4
    await backend.stop(handle)


@pytest.mark.asyncio
async def test_canceling_termination_waits_for_reaping_and_keeps_handle_until_then(monkeypatch):
    waiting, may_finish = threading.Event(), threading.Event()
    process = SimpleNamespace(pid=123, returncode=None)
    process.poll = lambda: process.returncode

    def wait(timeout=None):
        waiting.set()
        assert may_finish.wait(timeout=5)
        process.returncode = 0
        return 0

    process.wait = wait
    backend = SleepingBackend()
    backend.processes[123] = process
    backend._process_owners[123] = 4
    stream = SimpleNamespace(close=lambda: setattr(stream, "closed", True), closed=False)
    backend.log_streams[123] = stream
    monkeypatch.setattr(os, "killpg", lambda *args: None)
    operation = asyncio.create_task(backend.stop({"processId": 123, "deploymentId": 4}))
    try:
        assert await asyncio.to_thread(waiting.wait, 5)
        operation.cancel()
        await asyncio.sleep(.01)
        operation.cancel()
        await asyncio.sleep(.01)
        assert not operation.done() and backend.processes[123] is process
        assert not stream.closed and not backend._stopped
        may_finish.set()
        with pytest.raises(asyncio.CancelledError):
            await operation
        assert not backend.processes and stream.closed and (123, 4) in backend._stopped
    finally:
        may_finish.set()
        await asyncio.gather(operation, return_exceptions=True)


@pytest.mark.asyncio
async def test_termination_failure_keeps_live_registry_and_open_log(monkeypatch):
    backend = SleepingBackend()
    process = SimpleNamespace(pid=123, poll=lambda: None)
    stream = SimpleNamespace(close=lambda: setattr(stream, "closed", True), closed=False)
    backend.processes[123], backend.log_streams[123], backend._process_owners[123] = process, stream, 4

    def fail_signal(*args):
        raise PermissionError("cannot signal child")

    monkeypatch.setattr(os, "killpg", fail_signal)
    with pytest.raises(PermissionError):
        await backend.stop({"processId": 123, "deploymentId": 4})
    assert backend.processes[123] is process and not stream.closed and not backend._stopped


@pytest.mark.asyncio
async def test_cancel_after_deployment_is_ready_reaps_its_actual_process(tmp_path):
    backend = SleepingBackend(SimpleNamespace(models=AsyncMock(return_value={})))
    awaiting_status = asyncio.Event()
    callbacks = []

    async def post(path, event, body):
        callbacks.append(body)
        if path.endswith("/claim"):
            return {"data": {"acquired": True}}
        if path.endswith("/status"):
            awaiting_status.set()
            await asyncio.Future()
        return {}

    worker = handlers(tmp_path, SimpleNamespace(post=post),
                      deployments=SimpleNamespace(start=lambda kind, cfg: backend.start(cfg),
                                                  stop=lambda kind, handle: backend.stop(handle)))
    task = TaskMessage(taskId=5, referenceId=5, taskType=TaskType.DEPLOY, executionToken="ready-token",
                       payload={"backendType": "VLLM", "config": {
                           "logPath": str(tmp_path / "server.log"), "baseUrl": "http://m",
                       }})
    operation = asyncio.create_task(worker.handle(task))
    try:
        await asyncio.wait_for(awaiting_status.wait(), timeout=5)
        process = next(iter(backend.processes.values()))
        stream = backend.log_streams[process.pid]
        operation.cancel()
        with pytest.raises(asyncio.CancelledError):
            await asyncio.wait_for(operation, timeout=5)
        assert process.poll() is not None and stream.closed and not worker._deployment_handles
        assert callbacks[-1]["errorCode"] == "WorkerStopped"
    finally:
        operation.cancel()
        await asyncio.gather(operation, return_exceptions=True)
        await backend.close()


@pytest.mark.asyncio
async def test_shutdown_closes_all_managed_processes(tmp_path):
    backend = SleepingBackend(SimpleNamespace(models=AsyncMock(return_value={})))
    for index in range(3):
        await backend.start({"logPath": str(tmp_path / f"{index}.log"), "baseUrl": "http://m"})
    processes, streams = list(backend.processes.values()), list(backend.log_streams.values())
    await backend.close()
    assert all(process.poll() is not None for process in processes)
    assert all(stream.closed for stream in streams)


@pytest.mark.asyncio
@pytest.mark.parametrize("callback_failed", [False, True])
async def test_handler_shutdown_reports_original_fencing_token_and_stops_backend(tmp_path, callback_failed):
    callback = SimpleNamespace(post=AsyncMock(return_value={"data": {"acquired": True}}))
    deployments = AsyncMock()
    deployments.start.return_value = {"status": "RUNNING", "processId": 12}
    worker = handlers(tmp_path, callback, deployments=deployments)
    task = TaskMessage(taskId=5, referenceId=5, taskType=TaskType.DEPLOY,
                       executionToken="startup-token", payload={"backendType": "VLLM", "config": {}})
    await worker.handle(task)
    if callback_failed:
        callback.post.side_effect = RuntimeError("backend offline")
    await worker.close()
    body = callback.post.call_args.args[2]
    assert body["errorCode"] == "WorkerStopped"
    assert body["executionToken"] == "startup-token" and body["workerId"] == "worker-unique"
    deployments.stop.assert_awaited_once_with("VLLM", {"status": "RUNNING", "processId": 12})
    assert not worker._deployment_handles


@pytest.mark.asyncio
@pytest.mark.parametrize("stop_failed", [False, True])
async def test_shutdown_does_not_release_database_reservation_before_process_stops(tmp_path, stop_failed):
    events = []

    async def post(path, event, body):
        if path.endswith("/claim"):
            return {"data": {"acquired": True}}
        if path.endswith("/failed"):
            events.append("failed")
        return {}

    async def stop(backend, handle):
        events.append("stop")
        if stop_failed:
            raise RuntimeError("unable to stop process")

    callback = SimpleNamespace(post=AsyncMock(side_effect=post))
    deployments = AsyncMock()
    deployments.start.return_value = {"status": "RUNNING", "processId": 12}
    deployments.stop.side_effect = stop
    worker = handlers(tmp_path, callback, deployments=deployments)
    await worker.handle(TaskMessage(taskId=5, referenceId=5, taskType=TaskType.DEPLOY,
                                   executionToken="startup", payload={"backendType": "VLLM", "config": {}}))
    await worker.close()
    assert events == (["stop"] if stop_failed else ["stop", "failed"])
    assert bool(worker._deployment_handles) is stop_failed


@pytest.mark.asyncio
async def test_shutdown_finishes_stop_with_latest_token_after_lost_callback(tmp_path):
    status_count = 0

    async def post(path, event, body):
        nonlocal status_count
        if path.endswith("/claim"):
            return {"data": {"acquired": True}}
        status_count += 1
        if status_count == 2:
            raise httpx.ReadTimeout("stop response lost")
        return {}

    callback = SimpleNamespace(post=AsyncMock(side_effect=post))
    deployments = AsyncMock()
    deployments.start.return_value = {"status": "RUNNING", "processId": 12}
    worker = handlers(tmp_path, callback, deployments=deployments)
    await worker.handle(TaskMessage(taskId=5, referenceId=5, taskType=TaskType.DEPLOY,
                                   executionToken="startup", payload={"backendType": "VLLM", "config": {}}))
    stop = TaskMessage(taskId=5, referenceId=5, taskType=TaskType.STOP_DEPLOYMENT,
                       executionToken="stop", payload={"backendType": "VLLM", "processId": 12})
    with pytest.raises(httpx.ReadTimeout):
        await worker.handle(stop)
    await worker.close()
    body = callback.post.call_args.args[2]
    assert body["status"] == "STOPPED" and body["errorCode"] == "WorkerStopped"
    assert body["executionToken"] == "stop" and body["taskType"] == "STOP_DEPLOYMENT"
    assert deployments.stop.await_count == 2 and not worker._deployment_handles
