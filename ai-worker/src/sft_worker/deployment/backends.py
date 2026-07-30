from __future__ import annotations
from abc import ABC, abstractmethod
from pathlib import Path
import subprocess


class DeploymentBackend(ABC):
    @abstractmethod
    def start(self, config: dict) -> dict: ...
    @abstractmethod
    def stop(self, handle: dict) -> None: ...


class MockDeploymentBackend(DeploymentBackend):
    def start(self, config: dict) -> dict:
        return {"status": "RUNNING", "endpointUrl": config.get("endpointUrl", "http://localhost:8000/v1"), "processId": None}
    def stop(self, handle: dict) -> None: handle["status"] = "STOPPED"


class ExternalOpenAICompatibleBackend(MockDeploymentBackend):
    def start(self, config: dict) -> dict:
        if not str(config.get("baseUrl", "")).startswith(("http://", "https://")): raise ValueError("invalid baseUrl")
        return {"status": "RUNNING", "endpointUrl": config["baseUrl"], "processId": None}


class ProcessBackend(DeploymentBackend):
    def __init__(self, enabled: bool = False): self.enabled = enabled; self.processes: dict[int, subprocess.Popen] = {}
    @abstractmethod
    def command(self, config: dict) -> list[str]: ...
    def start(self, config: dict) -> dict:
        if not self.enabled: raise RuntimeError("real deployment is disabled")
        log = Path(config["logPath"]); log.parent.mkdir(parents=True, exist_ok=True)
        stream = log.open("a", encoding="utf-8")
        process = subprocess.Popen(self.command(config), stdout=stream, stderr=subprocess.STDOUT)
        self.processes[process.pid] = process
        return {"status": "STARTING", "endpointUrl": config["endpointUrl"], "processId": process.pid}
    def stop(self, handle: dict) -> None:
        process = self.processes.get(handle.get("processId"))
        if process: process.terminate(); process.wait(timeout=15)


class VllmDeploymentBackend(ProcessBackend):
    def command(self, c: dict) -> list[str]:
        return [c.get("python", "python"), "-m", "vllm.entrypoints.openai.api_server",
                "--model", c["modelPath"], "--host", c.get("host", "127.0.0.1"), "--port", str(c["port"])]


class LlamaFactoryDeploymentBackend(ProcessBackend):
    def command(self, c: dict) -> list[str]:
        return [c.get("cli", "llamafactory-cli"), "api", c["configPath"]]
