# SFT Master

SFT Master 是一个面向多用户的大模型数据集、SFT 微调、模型部署、对话和评测的一体化平台。Java 17 单体后端拥有业务数据，Python Worker 通过 Redis Stream 执行数据处理、训练、部署和评测，再用带幂等 `eventId` 的内部回调写回 Java。默认 Mock 模式不需要 GPU。

## 核心能力与架构

```mermaid
flowchart LR
  UI[API Client] --> J[Spring Boot / MyBatis]
  J --> M[(MySQL)]
  J -->|sft:task:stream| R[(Redis)]
  R --> P[Python Worker]
  P --> LF[LLaMA-Factory / Mock Trainer]
  P --> O[OpenAI-Compatible API]
  P --> E[Metrics, Judge, Reports, PNG]
  P -->|internal callbacks| J
  J -->|chat completions| O
  P --> S[(Local storage)]
```

- `backend-java/`：用户、数据集、实验、训练任务、模型、部署、会话、评测、人工盲评、内部回调。
- `ai-worker/`：Redis Consumer Group、pending-safe 重试/死信、数据转换、训练配置、Mock/真实命令、部署抽象、自动指标、Mock Judge 和图表报告。
- `deploy/mysql/init.sql`：11 张核心业务表、索引和关联约束。
- `storage/`：数据集、日志、checkpoint、模型、报告和图表。
- `samples/` 与 `scripts/`：样例和可执行演示脚本。

技术栈为 Spring Boot 3、MVC、MyBatis、MySQL 8、Redis 7、FastAPI、Pydantic 2、httpx、NumPy、matplotlib 和 pytest。Swagger 地址为 `http://localhost:8080/swagger-ui.html`。

## 环境与快速开始

需要 Java 17、Maven、Python 3.11、MySQL 8 和 Redis 7。复制 `.env.example` 并修改密码和 `INTERNAL_TOKEN`。

本地开发：

```bash
make install
mysql -u root -p < deploy/mysql/init.sql
redis-server
bash scripts/start-dev.sh
```

Python Worker 和 Mock OpenAI API 可用：

```bash
set -a; source .env; set +a
.venv/bin/python -m sft_worker.main
```

Docker Compose 仅在已安装 Docker 的机器使用；相对路径已按项目根目录配置：

```bash
docker compose -f deploy/docker-compose.yml up -d --build
bash scripts/e2e-smoke.sh
docker compose -f deploy/docker-compose.yml down
```

默认 `SFT_MOCK_MODE=true`，无需 GPU。数据库由 `deploy/mysql/init.sql` 初始化，Compose 首次创建 volume 时会自动执行。

## 测试

```bash
make test
make test-java
make test-python
make integration-test   # 可选，要求 Docker/Testcontainers
make smoke              # 要求完整服务已启动
make clean
```

默认 Maven 测试与 Python 测试均不访问外网、不加载模型且不依赖 Docker。`make integration-test` 是明确分离的可选入口。

## API 演示

```bash
USER=$(curl -s -H 'Content-Type: application/json' \
  -d '{"username":"demo","displayName":"Demo","email":"demo@example.com"}' \
  http://localhost:8080/api/users)

curl -s -H 'X-User-Id: 1' -H 'Content-Type: application/json' \
  -d '{"name":"alpaca-demo","description":"sample"}' \
  http://localhost:8080/api/datasets

curl -s -H 'X-User-Id: 1' -F dataFormat=ALPACA_JSONL \
  -F file=@samples/datasets/alpaca_sample.jsonl \
  http://localhost:8080/api/datasets/1/versions

curl -s -H 'X-User-Id: 1' -H 'Content-Type: application/json' \
  -d @samples/requests/create-experiment.json http://localhost:8080/api/experiments

curl -s -X POST -H 'X-User-Id: 1' http://localhost:8080/api/experiments/1/training-runs
```

之后查询 `/api/training-runs/{id}/progress`，在模型注册后调用 `/api/models/{id}/deploy`。Mock endpoint 是 `http://localhost:8000/v1`。创建 conversation 后向 `/api/conversations/{id}/messages` 发送 `{"content":"hello"}`；评测和人工复核接口见 Swagger 及 `docs/api-examples.md`。

## 真实训练、部署与 Judge

真实训练设置 `SFT_MOCK_MODE=false`、`LLAMAFACTORY_CLI=llamafactory-cli`，自行准备允许访问的模型路径、数据、CUDA、DeepSpeed 和 LLaMA-Factory。Worker 只用参数列表执行 `llamafactory-cli train generated.yaml`，不使用 `shell=True`。`ZERO2`、`ZERO3`、`ZERO3_OFFLOAD` 会生成 DeepSpeed JSON。

真实 vLLM 部署要求兼容 GPU 环境，并显式开启 `REAL_DEPLOYMENT_ENABLED=true`、设置 `VLLM_PYTHON`。外部 OpenAI-Compatible 服务可配置 `baseUrl`、`modelName` 和 `apiKey`；日志不会打印 key。当前演示版未提供密钥保险库，生产中应使用 KMS/Vault。

Judge 支持 OpenAI-Compatible 配置；缺少 Judge 时评测仍完成。Mock 模式采用确定性匿名成对比较，并随机化（由 prompt 哈希稳定决定）A/B 顺序。自动指标包括 Exact Match、JSON Validity、Keyword Coverage、Length Ratio、ROUGE-L 和结构化 JSON 字段指标。

## 安全、限制与生产化建议

`X-User-Id` 与 `X-Internal-Token` 仅供工程演示，生产环境必须换成 OIDC/OAuth2、细粒度授权、Token 轮换、TLS、审计日志和限流。当前文件存储适合单机，生产应替换成对象存储；进程式 vLLM/LLaMA-Factory 管理适合开发，生产应加入调度器、资源配额、健康探测和服务发现。外部 API key 应加密保存。首版只支持非流式对话，但推理客户端边界可扩展 SSE，无需改为 WebFlux。

常见问题：无 GPU 请保持 Mock 模式；Redis pending 消息会由 Consumer Group 保留，失败消息按上限重投并进入 `sft:task:stream:dead`；MySQL 连接失败请检查 `.env` 与初始化 SQL；matplotlib 使用 `Agg`，不要求桌面图形环境。

## License

本项目基于 [MIT License](LICENSE) 开源。
