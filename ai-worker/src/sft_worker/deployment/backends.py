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

    @abstractmethod
    def command(self, config: dict[str, Any]) -> list[str]: ...

    async def start(self, config: dict[str, Any]) -> dict:
        log_path = Path(str(config["logPath"]))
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
        try:
            await self._wait_until_ready(process, config)
        except Exception:
            await self._terminate(process.pid)
            raise
        return {
            "status": "RUNNING", "endpointUrl": str(config["baseUrl"]).rstrip("/"),
            "processId": process.pid, "logPath": str(log_path),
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
                await self.client.models(config)
                return
            except Exception as exc:
                last_error = exc
            await asyncio.sleep(interval)
        raise TimeoutError(f"deployment health check timed out: {last_error}")

    async def stop(self, handle: dict[str, Any]) -> None:
        pid = int(handle.get("processId") or 0)
        if pid <= 0:
            raise ValueError("processId is required to stop a managed deployment")
        await self._terminate(pid)

    async def _terminate(self, pid: int) -> None:
        process = self.processes.get(pid)
        try:
            if process:
                os.killpg(process.pid, signal.SIGTERM)
                try:
                    await asyncio.to_thread(process.wait, 15)
                except subprocess.TimeoutExpired:
                    os.killpg(process.pid, signal.SIGKILL)
                    await asyncio.to_thread(process.wait, 5)
            else:
                os.kill(pid, signal.SIGTERM)
        except ProcessLookupError:
            pass
        finally:
            self.processes.pop(pid, None)
            stream = self.log_streams.pop(pid, None)
            if stream:
                stream.close()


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
