# SFT Master

SFT Master 是一个多用户大模型数据集、SFT 微调、部署、对话与评测平台。Java 17 是业务控制面和核心业务表的唯一写入者；Python Worker 是 AI 执行面，负责数据规范化、生成 LLaMA-Factory 配置、训练子进程、模型服务进程和真实推理评测。项目不内置虚拟训练或虚拟推理路径，模型、端点、命令、密钥和硬件参数均由使用者配置。

提供 **Web 控制台**（`http://localhost:8080`）和 **REST API**（Swagger：`http://localhost:8080/swagger-ui.html`）两种交互方式。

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

- `backend-java/`：REST API、Bean Validation、状态机、乐观并发控制、Transactional Outbox、Redis 发布、推理转发与幂等回调。`src/main/resources/static/` 下为 Web 前端（SPA）。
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

## Web UI 使用指南

启动后端后，浏览器打开 `http://localhost:8080` 即可访问 Web 控制台。左侧为导航菜单，页面右上角可以切换**当前用户 ID**（对应 API 的 `X-User-Id` 请求头），所有操作都将以该用户身份执行。

### 页面功能一览

| 页面 | 功能说明 |
|---|---|
| 仪表盘 | 平台资源总览卡片（用户数、数据集、实验、训练、模型、部署、对话、评测），快捷导航按钮 |
| 用户管理 | 创建用户、查看用户列表（用户名 / 显示名称 / 邮箱 / 状态 / 创建时间） |
| 数据集 | 创建数据集、查看版本历史、上传数据文件（ALPACA_JSONL / SHAREGPT_JSON） |
| 实验管理 | 创建实验配置（基座模型 / 微调方式 / LoRA 参数 / 分布式策略等超参数）、一键「开始训练」 |
| 训练任务 | 查看所有训练 Run、实时进度条、状态标签、任务详情（loss / epoch / GPU 内存）、取消训练 |
| 模型 & 部署 | 查看模型产物列表、创建部署（外部 OpenAI 兼容 / vLLM / LLaMA-Factory）、停止部署 |
| 对话 | 创建对话会话、多轮聊天界面（Enter 发送，Shift+Enter 换行）、查看历史消息与延迟 |
| 评测 | 创建评测任务（基线部署 vs 候选部署）、配置 Judge 模型、查看评测样本与人工偏好标注 |

### 从零到训练：8 步完整操作流程

以下从空数据库开始，通过 Web UI 完成一次完整的大模型微调。

---

**第 1 步：创建用户**

点击左侧导航「用户管理」→ 右上角「+ 新建」按钮。在弹出的对话框中填写：

- **用户名**：英文字母，如 `demo`
- **显示名称**：任意，如 `演示用户`
- **邮箱**：可选，如 `demo@example.com`

点击「创建」，关闭弹窗。记下表格中新用户的 ID（通常是 `1`），在页面**右上角输入框**填入该 ID。这个 ID 将作为后续所有 API 请求的 `X-User-Id`。

---

**第 2 步：创建并上传数据集**

切换到「数据集」页面 →「+ 新建」，输入数据集名称（如 `alpaca-data`），点击创建。

创建完成后，在表格的操作列点击「**上传**」按钮，弹出上传对话框：

1. **数据格式**：下拉选择 `ALPACA_JSONL`（Alpaca 格式）或 `SHAREGPT_JSON`（ShareGPT 格式）
2. **选择文件**：从本地选取 `.jsonl` 或 `.json` 文件（示例文件见 `samples/datasets/`）
3. 点击「上传」

上传后将自动触发 Worker 校验。回到数据集页面，点击「**版本**」按钮可查看校验进度。状态变为 `VALID`（绿色标签）后即可用于训练。若状态为 `INVALID`，请检查文件格式是否匹配所选格式。

> **格式说明**：Alpaca JSONL 每行为 `{"instruction":"...","input":"...","output":"..."}`；ShareGPT JSON 为 `[{"conversations":[{"from":"human","value":"..."},{"from":"gpt","value":"..."}]}]`。示例文件见 `samples/datasets/` 目录。

---

**第 3 步：创建实验配置**

切换到「实验管理」→「+ 新建」，填写训练配置表单：

| 字段 | 说明 | 示例值 |
|---|---|---|
| 实验名称 | 任意描述性名称 | `qwen-lora-test` |
| 基座模型 | HuggingFace 模型名或本地路径 | `Qwen/Qwen2.5-7B-Instruct` |
| 数据集版本 ID | 第 2 步中校验通过的数据集版本 ID | `1` |
| 微调方式 | 下拉选择 | `LORA` / `QLORA` / `FULL` |
| 学习率 | 浮点数 | `0.0001` |
| 训练轮数 | 浮点数 | `1.0` |
| 批次大小 | 每 GPU 样本数 | `1` |
| 梯度累积 | 累积步数 | `1` |
| 截断长度 | Token 截断长度 | `128` |
| LoRA Rank | LoRA 低秩维度 | `8` |
| LoRA Alpha | LoRA 缩放系数 | `16` |
| 分布式策略 | 下拉选择 | `NONE` / `ZERO2` / `ZERO3` / `ZERO3_OFFLOAD` |
| 最大重试 | 失败自动重试次数 | `1` |

> 选择 `QLORA` 时，确保量化位数已配置；选择 `FULL` 时，需要足够的 GPU 显存。

---

**第 4 步：启动训练 Run**

在实验列表中找到刚创建的实验，点击操作列的「**开始训练**」按钮。

弹窗中的**幂等键**（Idempotency-Key）已自动生成（格式 `exp-{实验ID}-run-{时间戳}`），你也可以手动修改。相同实验 + 相同幂等键的重复请求会返回同一条 Run，不会创建重复任务。

点击「确认启动」后，训练任务创建成功，状态为 `QUEUED`。

---

**第 5 步：监控训练进度**

切换到「训练任务」页面，可以看到所有训练 Run 的列表：

- **状态标签**：`QUEUED`（蓝色）→ `PREPARING`（蓝色）→ `RUNNING`（蓝色）→ `SUCCEEDED`（绿色）或 `FAILED`（红色）
- **进度条**：实时显示训练百分比
- **操作**：
  - 点击「**详情**」查看当前 step、epoch、train_loss、eval_loss、learning_rate、GPU 内存等运行时指标
  - 训练运行中可点击「**取消**」请求中断训练（Worker 收到取消信号后先发 SIGTERM，超时后 SIGKILL）

> 进度数据由 Worker 在训练过程中定期回调更新，刷新间隔取决于 Worker 的进度上报频率。

---

**第 6 步：部署模型**

训练成功后（状态 `SUCCEEDED`），模型产物自动出现在「模型 & 部署」→「模型产物」列表中。

点击模型操作列的「**部署**」按钮，填写：

| 字段 | 说明 | 示例值 |
|---|---|---|
| 部署名称 | 唯一标识 | `qwen-prod` |
| 后端类型 | 部署方式 | `EXTERNAL_OPENAI_COMPATIBLE`（外部 API）/ `VLLM`（vLLM 推理）/ `LLAMA_FACTORY`（LLaMA-Factory API） |
| Base URL | 推理端点地址 | `https://inference.example.com/v1` |
| Model Name | 模型名称 | `Qwen2.5-7B-Instruct` |

创建后 Worker 会启动模型服务或验证外部端点连通性。部署状态变为 `RUNNING`（绿色）后即可对外提供推理服务。

---

**第 7 步：对话测试模型**

切换到「对话」→「+ 新建对话」：

1. **标题**：如 `测试 qwen-lora`
2. **部署实例**：下拉选择第 6 步中 `RUNNING` 状态的部署
3. **系统提示词**（可选）：设定模型的角色和行为，如 `你是一个有帮助的AI助手`

创建后，在操作列点击「**对话**」进入聊天界面：

- 在底部输入框键入消息，按 **Enter** 发送（Shift+Enter 换行）
- 模型回复以气泡形式展示，包含延迟信息
- 用户消息为紫色气泡（右侧），AI 回复为白色气泡（左侧）
- 点击「**历史**」可查看当前对话的完整消息记录

---

**第 8 步：评测对比（基座 vs 微调）**

切换到「评测」→「+ 新建评测」：

| 字段 | 说明 |
|---|---|
| 评测名称 | 如 `lora-vs-base` |
| 基线部署 | 原始基座模型的部署实例 |
| 候选部署 | LoRA 微调后模型的部署实例 |
| 数据集 | 用于评测的数据集版本 |
| Judge Base URL（可选） | 如果配置 Judge 模型，将进行 A/B 盲评打分 |
| Judge Model Name（可选） | Judge 模型名，如 `gpt-4` |

创建后 Worker 会自动：
1. 逐样本向两个部署发送相同输入
2. 记录双方回答和延迟
3. 计算 Exact Match、ROUGE-L、长度比等自动指标
4. 若配置了 Judge，随机化 A/B 顺序让 Judge 评分并给出理由

在评测列表点击「**样本**」可逐条查看输入、双方回答、自动指标和人工偏好标注。

### 用户身份说明

Web UI 使用简化认证——页面右上角的「当前用户 ID」输入框直接作为 `X-User-Id` 请求头发送给后端。在多用户场景中，切换用户 ID 即可管理不同用户的数据集、实验和对话。

> ⚠️ **生产注意**：当前 `X-User-Id` 仅用于演示和开发。生产环境应替换为 OIDC/OAuth2 等正式认证方案，并配合 TLS、审计日志和限流措施。

## API 快速流程

Swagger 位于 `http://localhost:8080/swagger-ui.html`。以下为命令行方式，等价操作均可通过 Web UI 完成。先创建用户、上传数据集并等待版本变为 `VALID`，再创建实验：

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

相同实验使用同一个 `Idempotency-Key` 重试会返回同一条 Run。训练完成后可创建部署、会话和评测；完整接口字段见 Swagger 或 Web UI，真实端到端脚本见 `scripts/e2e-smoke.sh`。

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
