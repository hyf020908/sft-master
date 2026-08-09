from __future__ import annotations

import os
import time
from typing import Any

import httpx


def resolve_api_key(config: dict[str, Any]) -> str | None:
    """Resolve a secret at runtime, preferring an environment variable reference."""
    env_name = config.get("apiKeyEnv")
    if env_name:
        value = os.environ.get(str(env_name))
        if not value:
            raise ValueError(f"environment variable {env_name!r} is not set")
        return value
    value = config.get("apiKey")
    return str(value) if value else None


class OpenAICompatibleClient:
    def __init__(self, timeout: float = 60, client: httpx.AsyncClient | None = None):
        self.timeout = timeout
        self.client = client

    @staticmethod
    def _url(base_url: str, resource: str) -> str:
        base = base_url.rstrip("/")
        return base + resource if base.endswith("/v1") else base + "/v1" + resource

    @staticmethod
    def _headers(config: dict[str, Any]) -> dict[str, str]:
        key = resolve_api_key(config)
        headers = {"Content-Type": "application/json"}
        if key:
            headers["Authorization"] = f"Bearer {key}"
        for name, value in config.get("headers", {}).items():
            if name.lower() in {"host", "content-length"}:
                raise ValueError(f"header {name!r} cannot be overridden")
            headers[str(name)] = str(value)
        return headers

    async def _request(self, method: str, url: str, **kwargs) -> httpx.Response:
        if self.client:
            response = await self.client.request(method, url, **kwargs)
        else:
            async with httpx.AsyncClient(timeout=self.timeout) as client:
                response = await client.request(method, url, **kwargs)
        response.raise_for_status()
        return response

    async def models(self, config: dict[str, Any]) -> dict:
        response = await self._request(
            "GET", self._url(str(config["baseUrl"]), "/models"), headers=self._headers(config)
        )
        return response.json()

    async def chat(self, config: dict[str, Any], messages: list[dict[str, str]], **overrides) -> dict:
        model = config.get("modelName") or config.get("servedModelName")
        if not model:
            raise ValueError("modelName or servedModelName is required")
        body: dict[str, Any] = {
            "model": model,
            "messages": messages,
            "temperature": config.get("temperature", 0),
        }
        for key in ("max_tokens", "top_p", "seed", "response_format"):
            camel = {"max_tokens": "maxTokens", "top_p": "topP", "response_format": "responseFormat"}.get(key, key)
            if camel in config:
                body[key] = config[camel]
        body.update(overrides)
        started = time.perf_counter()
        response = await self._request(
            "POST", self._url(str(config["baseUrl"]), "/chat/completions"),
            headers=self._headers(config), json=body,
        )
        value = response.json()
        value["_latencyMs"] = round((time.perf_counter() - started) * 1000, 3)
        return value

    @staticmethod
    def content(response: dict) -> str:
        try:
            value = response["choices"][0]["message"]["content"]
        except (KeyError, IndexError, TypeError) as exc:
            raise ValueError("invalid OpenAI-compatible chat response") from exc
        if not isinstance(value, str):
            raise ValueError("chat response content must be a string")
        return value
