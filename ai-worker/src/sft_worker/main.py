import asyncio, logging
import redis.asyncio as redis
import uvicorn
from .config.settings import settings
from .clients.java import JavaCallbackClient
from .tasks.handlers import TaskHandlers
from .tasks.consumer import StreamConsumer
from .api.app import app


async def worker():
    client = redis.Redis(host=settings.redis_host, port=settings.redis_port, password=settings.redis_password)
    callbacks = JavaCallbackClient(settings.java_backend_url, settings.internal_token)
    handlers = TaskHandlers(callbacks, settings.sft_storage_root, settings.sft_mock_step_delay_ms)
    consumer = StreamConsumer(client, settings.task_stream_name, settings.task_consumer_group,
                              settings.task_consumer_name, handlers, settings.task_max_retries)
    await consumer.run()


async def serve():
    server = uvicorn.Server(uvicorn.Config(app, host="0.0.0.0", port=8000, log_level="info"))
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
