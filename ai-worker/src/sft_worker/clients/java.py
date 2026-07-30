import httpx


class JavaCallbackClient:
    def __init__(self, base_url: str, token: str, client: httpx.AsyncClient | None = None):
        self.base_url, self.token, self.client = base_url.rstrip("/"), token, client

    async def post(self, path: str, event_id: str, payload: dict):
        body = {"eventId": event_id, **payload}; headers = {"X-Internal-Token": self.token}
        if self.client:
            response = await self.client.post(self.base_url + path, json=body, headers=headers)
        else:
            async with httpx.AsyncClient(timeout=30) as client:
                response = await client.post(self.base_url + path, json=body, headers=headers)
        response.raise_for_status()
        return response.json()
