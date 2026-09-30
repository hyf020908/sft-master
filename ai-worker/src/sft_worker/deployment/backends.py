from __future__ import annotations

from abc import ABC, abstractmethod
import asyncio
import os
from pathlib import Path
import signal
import subprocess
import time
from typing import Any

from ..clients.openai import OpenAICompatibleClient


class DeploymentBackend(ABC):
    @abstractmethod
    async def start(self, config: dict[str, Any]) -> dict: ...

    @abstractmethod
    async def stop(self, handle: dict[str, Any]) -> None: ...


class ExternalOpenAICompatibleBackend(DeploymentBackend):
    def __init__(self, client: OpenAICompatibleClient | None = None):
        self.client = client or OpenAICompatibleClient()

    async def start(self, config: dict[str, Any]) -> dict:
        base_url = str(config.get("baseUrl", ""))
        if not base_url.startswith(("http://", "https://")):
            raise ValueError("baseUrl must be an http(s) URL")
        if not config.get("modelName"):
            raise ValueError("modelName is required")
        await self.client.models(config)
        return {"status": "RUNNING", "endpointUrl": base_url.rstrip("/"), "processId": None}

    async def stop(self, handle: dict[str, Any]) -> None:
        # An externally managed endpoint is detached, never terminated by SFT Master.
        return None


class ProcessBackend(DeploymentBackend):
    def __init__(self, client: OpenAICompatibleClient | None = None):
        self.client = client or OpenAICompatibleClient()
        self.processes: dict[int, subprocess.Popen] = {}
        self.log_streams: dict[int, Any] = {}
        self._process_owners: dict[int, int | None] = {}
        self._termination_lock = asyncio.Lock()
        self._stopped: set[tuple[int, int | None]] = set()

    @abstractmethod
    def command(self, config: dict[str, Any]) -> list[str]: ...

    async def start(self, config: dict[str, Any]) -> dict:
        log_path = Path(str(config["logPath"]))
        owner = config.get("deploymentId")
        async with self._termination_lock:
            # wait() can reap a PID in its thread before _terminate resumes.
            # Registering under the same lock prevents its finally block from
            # removing a new process which happens to receive the reused PID.
            log_path.parent.mkdir(parents=True, exist_ok=True)
            stream = log_path.open("a", encoding="utf-8")
            try:
                process = subprocess.Popen(
                    self.command(config), stdout=stream, stderr=subprocess.STDOUT,
                    start_new_session=True, env=self.environment(config),
                )
            except Exception:
                stream.close()
                raise
            self.processes[process.pid] = process
            self.log_streams[process.pid] = stream
            self._process_owners[process.pid] = owner
            self._stopped.discard((process.pid, owner))
        try:
            await self._wait_until_ready(process, config)
        except BaseException:
            await self._terminate(process.pid)
            raise
        return {
            "status": "RUNNING", "endpointUrl": str(config["baseUrl"]).rstrip("/"),
            "processId": process.pid, "logPath": str(log_path),
            "deploymentId": owner,
        }

    def environment(self, config: dict[str, Any]) -> dict[str, str]:
        env = os.environ.copy()
        for name, value in config.get("environment", {}).items():
            env[str(name)] = str(value)
        return env

    async def _wait_until_ready(self, process: subprocess.Popen, config: dict[str, Any]) -> None:
        deadline = time.monotonic() + float(config.get("startupTimeoutSeconds", 300))
        interval = float(config.get("healthCheckIntervalSeconds", 2))
        last_error: Exception | None = None
        while time.monotonic() < deadline:
            code = process.poll()
            if code is not None:
                raise RuntimeError(f"deployment process exited with code {code}")
            try:
                await asyncio.wait_for(self.client.models(config),
                                       timeout=max(0.001, deadline - time.monotonic()))
                if process.poll() is not None:
                    raise RuntimeError("deployment process exited during its health check")
                return
            except Exception as exc:
                last_error = exc
            await asyncio.sleep(min(max(0, interval), max(0, deadline - time.monotonic())))
        raise TimeoutError(f"deployment health check timed out: {last_error}")

    async def stop(self, handle: dict[str, Any]) -> None:
        pid = int(handle.get("processId") or 0)
        if pid <= 0:
            raise ValueError("processId is required to stop a managed deployment")
        await self._terminate(pid, handle.get("deploymentId"))

    async def _terminate(self, pid: int, expected_owner: int | None = None) -> None:
        cleanup = asyncio.create_task(self._terminate_owned(pid, expected_owner))
        cancellation = None
        while not cleanup.done():
            try:
                await asyncio.shield(cleanup)
            except asyncio.CancelledError as exc:
                # Even repeated cancellation must not return a live child as
                # an idempotently stopped handle. Finish reaping it first.
                cancellation = exc
        cleanup.result()
        if cancellation is not None:
            raise cancellation

    async def _terminate_owned(self, pid: int, expected_owner: int | None = None) -> None:
        # Concurrent stop deliveries must not race a wait/close with a second
        # signal, especially once the operating system can reuse the PID.
        async with self._termination_lock:
            process = self.processes.get(pid)
            owner = self._process_owners.get(pid)
            if expected_owner is not None and owner != expected_owner:
                if (pid, expected_owner) in self._stopped:
                    return
                raise RuntimeError(f"deployment process {pid} belongs to a different deployment")
            if process is None:
                if (pid, expected_owner) in self._stopped:
                    return
                raise RuntimeError(f"deployment process {pid} is not owned by this worker")
            try:
                if process.poll() is None:
                    os.killpg(process.pid, signal.SIGTERM)
                    try:
                        await asyncio.to_thread(process.wait, 15)
                    except subprocess.TimeoutExpired:
                        os.killpg(process.pid, signal.SIGKILL)
                        await asyncio.to_thread(process.wait, 5)
            except ProcessLookupError:
                # The process can finish between poll() and killpg(). Reap it.
                await asyncio.to_thread(process.wait)
            finally:
                if process.poll() is not None:
                    self.processes.pop(pid, None)
                    self._process_owners.pop(pid, None)
                    self._stopped.add((pid, owner))
                    stream = self.log_streams.pop(pid, None)
                    if stream:
                        stream.close()

    async def close(self) -> None:
        for pid in list(self.processes):
            await self._terminate(pid)


class VllmDeploymentBackend(ProcessBackend):
    def command(self, c: dict[str, Any]) -> list[str]:
        command = [
            str(c.get("python", "python")), "-m", "vllm.entrypoints.openai.api_server",
            "--model", str(c["modelPath"]), "--host", str(c.get("host", "127.0.0.1")),
            "--port", str(c["port"]), "--served-model-name", str(c["servedModelName"]),
        ]
        if c.get("tensorParallelSize"):
            command += ["--tensor-parallel-size", str(c["tensorParallelSize"])]
        if c.get("dtype"):
            command += ["--dtype", str(c["dtype"])]
        extra = c.get("extraArgs", [])
        if not isinstance(extra, list) or not all(isinstance(x, str) for x in extra):
            raise ValueError("extraArgs must be a list of strings")
        return command + extra


class LlamaFactoryDeploymentBackend(ProcessBackend):
    def command(self, c: dict[str, Any]) -> list[str]:
        return [str(c.get("cli", "llamafactory-cli")), "api", str(c["configPath"])]


class DeploymentManager:
    def __init__(self, client: OpenAICompatibleClient | None = None):
        client = client or OpenAICompatibleClient()
        self.backends: dict[str, DeploymentBackend] = {
            "EXTERNAL_OPENAI_COMPATIBLE": ExternalOpenAICompatibleBackend(client),
            "VLLM": VllmDeploymentBackend(client),
            "LLAMA_FACTORY": LlamaFactoryDeploymentBackend(client),
        }

    def backend(self, backend_type: str) -> DeploymentBackend:
        try:
            return self.backends[backend_type]
        except KeyError as exc:
            raise ValueError(f"unsupported deployment backend {backend_type!r}") from exc

    async def start(self, backend_type: str, config: dict[str, Any]) -> dict:
        return await self.backend(backend_type).start(config)

    async def stop(self, backend_type: str, handle: dict[str, Any]) -> None:
        await self.backend(backend_type).stop(handle)

    async def close(self) -> None:
        for backend in self.backends.values():
            if isinstance(backend, ProcessBackend):
                await backend.close()
