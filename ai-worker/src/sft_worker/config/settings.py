from pathlib import Path
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(env_prefix="", extra="ignore")
    redis_host: str = "localhost"
    redis_port: int = 6379
    redis_password: str | None = None
    java_backend_url: str = "http://localhost:8080"
    internal_token: str = "dev-internal-token"
    sft_storage_root: Path = Path("../storage")
    sft_mock_mode: bool = True
    sft_mock_step_delay_ms: int = 10
    task_stream_name: str = "sft:task:stream"
    task_consumer_group: str = "sft-worker-group"
    task_consumer_name: str = "worker-1"
    task_max_retries: int = 3
    llamafactory_cli: str = "llamafactory-cli"
    real_deployment_enabled: bool = False
    openai_compatible_timeout_seconds: float = 60


settings = Settings()
