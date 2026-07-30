from contextlib import asynccontextmanager
from fastapi import FastAPI
from pydantic import BaseModel
import time, uuid


class ChatMessage(BaseModel):
    role: str
    content: str


class ChatRequest(BaseModel):
    model: str = "sft-master-mock"
    messages: list[ChatMessage]


@asynccontextmanager
async def lifespan(app: FastAPI):
    yield


app = FastAPI(title="SFT Master Mock Model API", version="0.1.0", lifespan=lifespan)


@app.get("/health")
def health(): return {"status": "ok", "mock": True}


@app.get("/v1/models")
def models(): return {"object": "list", "data": [{"id": "sft-master-mock", "object": "model", "owned_by": "sft-master"}]}


@app.post("/v1/chat/completions")
def chat(request: ChatRequest):
    user = next((m.content for m in reversed(request.messages) if m.role == "user"), "")
    content = f"Mock response from model {request.model}: {user}"
    prompt_tokens = sum(len(m.content.split()) for m in request.messages)
    return {"id": f"chatcmpl-{uuid.uuid4().hex[:12]}", "object": "chat.completion", "created": int(time.time()),
            "model": request.model, "choices": [{"index": 0, "message": {"role": "assistant", "content": content}, "finish_reason": "stop"}],
            "usage": {"prompt_tokens": prompt_tokens, "completion_tokens": len(content.split()),
                      "total_tokens": prompt_tokens + len(content.split())}}
