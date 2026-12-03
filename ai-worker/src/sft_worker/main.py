import asyncio
import logging
import uuid
import httpx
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
    client = redis.Redis(host=settings.redis_host, port=settings.redis_port, password=settings.redis_password,
                         socket_connect_timeout=10, socket_timeout=10)
    consumer_name = f"{settings.task_consumer_name}-{uuid.uuid4().hex}"
    callbacks = JavaCallbackClient(settings.java_backend_url, settings.internal_token)
    inference = OpenAICompatibleClient(settings.openai_compatible_timeout_seconds)
    deployments = DeploymentManager(inference)

    async def canceled(run_id: int) -> bool:
        return bool(await client.get(f"sft:task:cancel:{run_id}"))

    handlers = TaskHandlers(
        callbacks, settings.sft_storage_root,
        LlamaFactoryTrainer(settings.llamafactory_cli), deployments, inference,
        consumer_name, canceled,
    )
    app.state.pool = handlers.pool
    consumer = StreamConsumer(client, settings.task_stream_name, settings.task_consumer_group,
                              consumer_name, handlers, settings.task_max_retries,
                              settings.task_claim_idle_ms)
    directed = StreamConsumer(client, f"{settings.task_stream_name}:worker:{consumer_name}",
                              settings.task_consumer_group, consumer_name, handlers,
                              settings.task_max_retries, settings.task_claim_idle_ms,
                              lease_namespace=settings.task_stream_name)
    try:
        async with httpx.AsyncClient(timeout=30) as callback_http, httpx.AsyncClient(
            timeout=settings.openai_compatible_timeout_seconds,
        ) as inference_http:
            callbacks.client, inference.client = callback_http, inference_http
            consumers = [asyncio.create_task(consumer.run()), asyncio.create_task(directed.run())]
            try:
                await asyncio.gather(*consumers)
            finally:
                for task in consumers:
                    task.cancel()
                await asyncio.gather(*consumers, return_exceptions=True)
                try:
                    await handlers.close()
                finally:
                    await deployments.close()
    finally:
        await client.aclose()


async def serve():
    server = uvicorn.Server(uvicorn.Config(app, host=settings.worker_host, port=settings.worker_port,
                                         log_level="info", timeout_graceful_shutdown=15))
    worker_task = asyncio.create_task(worker())
    server_task = asyncio.create_task(server.serve())
    try:
        done, _ = await asyncio.wait({worker_task, server_task}, return_when=asyncio.FIRST_COMPLETED)
        if worker_task in done:
            # A dead consumer must not leave an apparently healthy HTTP process.
            server.should_exit = True
            await server_task
            await worker_task
        else:
            await server_task
    finally:
        worker_task.cancel()
        server_task.cancel()
        await asyncio.gather(worker_task, server_task, return_exceptions=True)


def main():
    logging.basicConfig(level=logging.INFO)
    asyncio.run(serve())


if __name__ == "__main__":
    main()
