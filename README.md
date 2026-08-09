# SFT Master

SFT Master 是一个多用户大模型数据集、SFT 微调、部署、对话与评测平台。Java 17 是业务控制面和核心业务表的唯一写入者；Python Worker 是 AI 执行面，负责数据规范化、生成 LLaMA-Factory 配置、训练子进程、模型服务进程和真实推理评测。项目不内置虚拟训练或虚拟推理路径，模型、端点、命令、密钥和硬件参数均由使用者配置。

## 架构与工程边界

```mermaid
flowchart LR
  C[API Client] --> J[Spring Boot 控制面]
  J -->|同一事务| M[(MySQL 8)]
  M --> O[Transactional Outbox]
  O -->|XADD| R[(Redis Stream)]
  R -->|Consumer Group| W[Python Worker]
  W --> D[数据规范化]
  W --> T[LLaMA-Factory 子进程]
  W --> V[vLLM / LLaMA-Factory API]
  W --> E[真实推理与 Judge]
  W -->|幂等 eventId 回调| J
  J --> S[(业务表)]
  W --> F[(共享文件存储)]
```

采用 Java 控制面和 Python 执行面的原因是职责与生态隔离。Java 管理用户、实验、任务状态、历史会话和评测结果，适合事务、并发控制和长期业务维护；Transformers、LLaMA-Factory、vLLM 及 CUDA 生态集中在 Python。Java 不承载 GPU 依赖或长任务，Worker 不直接写业务库，两侧可独立扩容并隔离故障。

目录职责：

- `backend-java/`：REST API、Bean Validation、状态机、乐观并发控制、Transactional Outbox、Redis 发布、推理转发与幂等回调。
- `ai-worker/`：Redis Consumer Group、PEL 超时认领、Pydantic 二次校验、数据转换、训练/部署子进程、推理评测、Judge、报告与图表。
- `deploy/mysql/init.sql`：用户、数据集、实验、训练 Run/Attempt、模型、部署、评测、会话和 Outbox 表。
- `storage/`：数据集、日志、checkpoint、模型、报告和图表。Java 写业务元数据，Worker 写 AI 产物。

训练请求的完整链路如下：

1. 客户端携带 `X-User-Id` 和 `Idempotency-Key` 请求 `POST /api/experiments/{id}/training-runs`。
2. Java 校验用户归属、数据集状态、训练参数与 LoRA/QLoRA 组合，在 MySQL 创建 `QUEUED` 的 `training_run`，并在同一事务写 `task_outbox`。`(experiment_id, idempotency_key)` 唯一约束让重复请求返回原 Run。
3. Outbox 发布器以租约批量认领事件，写入 Redis Stream，成功后标记 `SENT`；失败按指数退避重试。即使发布后进程在标记前崩溃而重复投递，业务抢占仍会阻止重复执行。
4. Worker 通过 Consumer Group 获取消息，用 `TaskMessage`、`TrainingConfig` 做第二次校验，并调用 Java 条件更新：仅 `QUEUED/INTERRUPTED` 状态能变为 `PREPARING` 并记录 `worker_id`。未抢到执行权的 Worker 直接跳过。
5. Worker 生成 `dataset_info.json`、`training.yaml` 和可选 DeepSpeed JSON，以参数数组启动 `llamafactory-cli train <absolute-training.yaml>`。训练运行在独立进程组中，stdout/stderr 写日志，退出码和指标被采集。
6. 进度、Attempt、产物和最终状态通过带唯一 `eventId` 的短 HTTP 回调写回 Java；Redis 键保证回调幂等，Python 不直接连接 MySQL。

Redis Stream 用于解耦小时级任务与 HTTP 生命周期，并提供竞争消费、削峰填谷和 PEL 故障恢复。ACK 只在处理完成或已安排重投后发送；Worker 启动时通过 `XAUTOCLAIM` 接管超时 Pending 消息。Consumer Group 本身不等于业务幂等，真正的执行权由数据库条件更新保证。

训练主状态为 `CREATED → QUEUED → VALIDATING → PREPARING → RUNNING → EVALUATING/REGISTERING → SUCCEEDED`。执行阶段可进入 `FAILED`；取消先以带 `version` 和预期旧状态的条件更新进入 `CANCEL_REQUESTED`，Worker 轮询取消键，对训练进程组先发 SIGTERM，超时后发 SIGKILL，再回调 `CANCELED`；可恢复的失联任务使用 `INTERRUPTED → QUEUED/PREPARING`。实际链路会跳过已经在数据集上传阶段完成的校验状态。

## 环境准备

基础依赖：Java 17、Maven 3.9、Python 3.11、MySQL 8、Redis 7。训练节点还必须安装与本机 CUDA/驱动匹配的 PyTorch、LLaMA-Factory；使用 vLLM 部署时安装兼容版本的 vLLM。项目不替使用者固定这些强硬件相关版本。

```bash
cp .env.example .env
# 修改数据库密码、INTERNAL_TOKEN、Worker 名称及外部服务密钥
make install
mysql -u root -p < deploy/mysql/init.sql
redis-server
set -a; source .env; set +a
bash scripts/start-dev.sh
```

`INTERNAL_TOKEN` 在 Java 与 Worker 中必须一致。`LLAMAFACTORY_CLI` 指向真实可执行文件。`SFT_STORAGE_ROOT` 必须是 Java 与 Worker 都能访问的共享路径。生产环境应把 `.env` 替换为 Secret Manager/Vault/KMS，并用 OIDC/OAuth2 替换演示用的 `X-User-Id`。

Compose 可以启动 MySQL、Redis、Java 和 Worker 基础容器：

```bash
docker compose -f deploy/docker-compose.yml up -d --build
docker compose -f deploy/docker-compose.yml down
```

基础 Worker 镜像只安装项目运行依赖。GPU 环境应基于 NVIDIA CUDA 镜像构建自己的 Worker 镜像并安装匹配的 LLaMA-Factory/vLLM，然后在 Compose 中覆盖 `ai-worker.image` 或 `build`。

## 用户可配置的真实后端

创建部署时 `backendType` 支持：

- `EXTERNAL_OPENAI_COMPATIBLE`：必填 `baseUrl`、`modelName`；平台先请求 `/v1/models` 验证端点。
- `VLLM`：必填 `baseUrl`、`servedModelName`、`modelPath`、`port`；可填 `python`、`host`、`tensorParallelSize`、`dtype`、`extraArgs`、`logPath`、启动超时和健康检查间隔。
- `LLAMA_FACTORY`：必填 `baseUrl`、`modelName`、`configPath`；可填 `cli`、`logPath` 和启动/健康检查参数。

密钥优先使用 `apiKeyEnv`，例如部署 JSON 写 `"apiKeyEnv":"OPENAI_API_KEY"`，再把该变量注入 Java 和 Worker 进程。也支持 `apiKey` 和自定义 `headers`，但不建议把明文密钥持久化到 `config_json`。

外部服务示例：

```json
{
  "deploymentName": "qwen-production",
  "backendType": "EXTERNAL_OPENAI_COMPATIBLE",
  "config": {
    "baseUrl": "https://inference.example.com/v1",
    "modelName": "Qwen2.5-7B-Instruct",
    "apiKeyEnv": "OPENAI_API_KEY",
    "temperature": 0
  }
}
```

评测任务会逐样本请求基线和候选部署，记录真实响应及延迟，计算 Exact Match、JSON Validity、Keyword Coverage、Length Ratio、ROUGE-L 和结构化字段指标。若 `config.judge` 提供 OpenAI-Compatible 的 `baseUrl`、`modelName` 与密钥配置，还会随机化 A/B 顺序并调用真实 Judge，保存原始 JSON、评分、理由和映射后的胜者；不配置 Judge 时只执行自动指标。

## API 快速流程

Swagger 位于 `http://localhost:8080/swagger-ui.html`。先创建用户、上传数据集并等待版本变为 `VALID`，再创建实验：

```bash
curl -s -H 'Content-Type: application/json' \
  -d '{"username":"demo","displayName":"Demo","email":"demo@example.com"}' \
  http://localhost:8080/api/users

curl -s -H 'X-User-Id: 1' -H 'Content-Type: application/json' \
  -d '{"name":"alpaca-data","description":"sample"}' \
  http://localhost:8080/api/datasets

curl -s -H 'X-User-Id: 1' -F dataFormat=ALPACA_JSONL \
  -F file=@samples/datasets/alpaca_sample.jsonl \
  http://localhost:8080/api/datasets/1/versions

curl -s -H 'X-User-Id: 1' -H 'Content-Type: application/json' \
  -d @samples/requests/create-experiment.json \
  http://localhost:8080/api/experiments

curl -s -X POST -H 'X-User-Id: 1' -H 'Idempotency-Key: experiment-1-run-1' \
  http://localhost:8080/api/experiments/1/training-runs
```

相同实验使用同一个 `Idempotency-Key` 重试会返回同一条 Run。训练完成后可创建部署、会话和评测；完整接口字段见 Swagger，真实端到端脚本见 `scripts/e2e-smoke.sh`。

## 测试与清理

```bash
make test                 # Java 与 Python 单元测试
make regression-test     # 关键工作流回归测试
make integration-test    # MySQL/Redis 集成测试，需要 Docker
make smoke               # 真实全链路，需要模型、训练和推理端点配置
make clean               # 删除编译、字节码、pytest 与打包缓存
make clean-all           # 额外清空 storage 运行产物，保留 .gitkeep
```

单元与回归测试使用进程级临时目录和本地协议替身隔离外部服务，不下载模型、不访问公网，也不会改变生产执行路径。`scripts/e2e-smoke.sh` 要求设置 `MODEL_ENDPOINT`、`MODEL_NAME`，并确保 `BASE_MODEL` 可被训练节点访问。

## 生产注意事项

- Transactional Outbox 提供 MySQL 到 Redis 的至少一次投递，不承诺恰好一次；数据库执行权抢占、幂等回调和唯一约束共同处理重复。
- 当前调度单位是 Worker 进程。多 GPU/多租户生产环境应增加资源配额、调度队列、节点标签、心跳、孤儿进程回收和可观测性。
- 文件系统适合单机或共享卷；多节点建议替换为对象存储，并对模型 manifest 做校验和与版本管理。
- 对话当前为非流式 OpenAI-Compatible 调用。生产应增加 TLS、超时/熔断、限流、审计、SSE 流式转发和密钥轮换。
- 数据库初始化脚本面向新实例。升级已有数据库时，应先备份并用迁移工具应用等价 DDL。

## License

本项目基于 [MIT License](LICENSE) 开源。
