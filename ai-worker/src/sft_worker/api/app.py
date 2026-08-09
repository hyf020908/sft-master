from fastapi import FastAPI
from ..config.settings import settings


app = FastAPI(title="SFT Master Worker API", version="0.2.0")


@app.get("/health")
def health():
    return {"status": "ok", "service": "sft-worker", "consumer": settings.task_consumer_name}
