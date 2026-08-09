import asyncio, logging
import redis.asyncio as redis
import uvicorn
from .config.settings import settings
from .clients.java import JavaCallbackClient
from .tasks.handlers import TaskHandlers
from .tasks.consumer import StreamConsumer
from .api.app import app
from .clients.openai import OpenAICompatibleClient
from .deployment.backends import DeploymentManager
from .training.runner import LlamaFactoryTrainer


async def worker():
    client = redis.Redis(host=settings.redis_host, port=settings.redis_port, password=settings.redis_password)
    callbacks = JavaCallbackClient(settings.java_backend_url, settings.internal_token)
    inference = OpenAICompatibleClient(settings.openai_compatible_timeout_seconds)

    async def canceled(run_id: int) -> bool:
        return bool(await client.get(f"sft:task:cancel:{run_id}"))

    handlers = TaskHandlers(
        callbacks, settings.sft_storage_root,
        LlamaFactoryTrainer(settings.llamafactory_cli), DeploymentManager(inference), inference,
        settings.task_consumer_name, canceled,
    )
    consumer = StreamConsumer(client, settings.task_stream_name, settings.task_consumer_group,
                              settings.task_consumer_name, handlers, settings.task_max_retries,
                              settings.task_claim_idle_ms)
    await consumer.run()


async def serve():
    server = uvicorn.Server(uvicorn.Config(app, host=settings.worker_host, port=settings.worker_port, log_level="info"))
    worker_task = asyncio.create_task(worker())
    try:
        await server.serve()
    finally:
        worker_task.cancel()
        await asyncio.gather(worker_task, return_exceptions=True)


def main():
    logging.basicConfig(level=logging.INFO)
    asyncio.run(serve())


if __name__ == "__main__": main()
