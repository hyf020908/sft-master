from fastapi import FastAPI
from ..config.settings import settings


app = FastAPI(title="SFT Master Worker API", version="0.2.0")


@app.get("/health")
def health():
    return {"status": "ok", "service": "sft-worker", "consumer": settings.task_consumer_name}



@app.get("/resources")
async def resources():
    pool = getattr(app.state, "pool", None)
    return {"worker": settings.task_consumer_name, "devices": pool.devices if pool else [],
            "active": pool.active if pool else {}, "waiting": pool.waiting if pool else {}}
