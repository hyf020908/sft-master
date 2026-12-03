# SFT Master

SFT Master 用于比较同一基座模型在不同微调条件下的表现。一个实验固定数据版本和训练配置，每次执行生成一个独立的 **Run**。训练完成后，可以将模型部署为 OpenAI 兼容端点，再用同一组问题逐题比较基线和候选模型。

**第一次使用**可以从[环境准备](#环境准备)开始，打开本机 Web 控制台 `http://localhost:8080`，按下文的八步操作流程完成一次实验。API 用户可以从[请求示例](docs/api-examples.md)或 `http://localhost:8080/swagger-ui.html` 开始。升级旧实例请先阅读[数据库升级](#已有数据库升级)。

## 选择数据与评测流程

| 你的目标 | 在控制台中的操作 | 结果如何解释 |
|---|---|---|
| 训练多轮对话 | 上传 ShareGPT JSON，打开版本预览，对照原文、系统指令、历史问答与最后一轮目标 | Worker 将历史写入训练器的 `history` 列。评测保留同一上下文，比较最后一轮回答。预览显示规范化文本，实际 token 序列还取决于模板和截断长度。 |
| 留出验证集和测试集 | 上传时选择「固定切分」，训练和评测均选择这个版本 | 以首轮用户文本分组，对组键用固定种子 42 计算 SHA-256 并排序。验证与测试各取组数的十分之一（向下取整，各至少一组），其余用于训练。至少需要三组。比例按组计算，样本比例可能不同。 |
| 比较两次训练 | 在训练任务中点击「对比」，输入另一 Run ID；在实验页再次点击「开始训练」可复用配置 | 对照数据版本、超参数、实际尝试配置、数据摘要及关联评测。实验可指定基座提交哈希；未指定 revision 或训练器版本未知时，复现条件仍不完整。 |
| 分析模型退步 | 在评测样本中比较同数据版本的两次评测，标注人工偏好，将需要持续跟踪的样本留作回归 | 报告按 `tag` 汇总双方 Exact Match 的改善、持平与退步。跨次比较按完整输入消息摘要对齐；变更系统提示可能减少匹配数。 |
| 用偏好数据训练 | 下载已标注的偏好对，以 `PREFERENCE_JSONL` 上传并创建实验 | 数据类型选择 LLaMA-Factory 的 DPO 阶段。只有明确偏好、且两答案不同的样本才能导出。已留作回归的输入与固定切分的测试分区从偏好导出中排除。 |

普通 `ALPACA_JSONL` 与 `SHAREGPT_JSON` 使用整个上传版本。使用这些格式时，可上传独立测试集并在评测时选择它。固定切分只识别相同首轮文本；若多个改写来自同一文档、用户或病例，应先按来源分组。冻结数据版本后再比较模型，并报告样本量与任务分布。字符级 ROUGE-L 衡量最长公共子序列重叠，Exact Match 衡量去除首尾空白后的严格相等。开放问答还需要人工判断或记录评分准则的 Judge；单次分数差不能单独支持统计显著性结论。

## 多用户与运行配置

| 功能 | 启用方式 | 查看结果 |
|---|---|---|
| 个人工作空间 | 先配置用户，再为 Java 设置 `SFT_WORKSPACE_CREDENTIALS`，值为用户 ID 到独立密码的 JSON 对象，通过 HTTPS 使用 HTTP Basic 登录。空对象启用演示模式。 | 身份由服务器验证。资源列表、详情和操作按所有者过滤。具有托管部署权限的操作者仍需受信任，因为 Worker 会启动配置指定的进程。 |
| GPU 占用与等待 | 在 Worker 设置 `SFT_GPU_DEVICES=0,1`，同一宿主机上的参与进程使用相同的 `SFT_GPU_LOCK_DIR` 和物理卡编号。训练请求可填 `deviceCount`，vLLM 使用 `tensorParallelSize`。 | Worker 的 `GET /resources` 返回本进程配置的设备、已分配任务与等待任务。托管部署持卡到停止，外部端点不占用本机卡。不同宿主机独立分配。 |
| 部署健康 | 为 Java 设置 `SFT_HEALTH_PROBES=true`，按需设置 `SFT_HEALTH_INTERVAL_MS`（默认 60000）。探测从 Java 发出，会消耗实际推理资源。 | 部署页「健康」显示最近检查、最近成功时间与连续失败次数。端点恢复响应后失败计数清零。已确认停止的部署可按原配置恢复为新部署；失联宿主机上的遗留进程仍需运维确认。 |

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

- `backend-java/`：REST API、Bean Validation、状态机、数据库行锁与条件更新、Transactional Outbox、Redis 发布、推理转发与事务幂等回调。`src/main/resources/static/` 下为 Web 前端（SPA）。
- `ai-worker/`：Redis Consumer Group、任务租约与心跳、PEL 超时认领、Pydantic 二次校验、数据转换、训练/部署子进程、推理评测、Judge、报告与图表。
- `deploy/mysql/init.sql`：用户、数据集、实验、训练 Run/Attempt、模型、部署、评测、会话和 Outbox 表。
- `storage/`：数据集、日志、checkpoint、模型、报告和图表。Java 写业务元数据，Worker 写 AI 产物。

训练请求的完整链路如下：

1. 客户端携带 `X-User-Id` 和 `Idempotency-Key` 请求 `POST /api/experiments/{id}/training-runs`。
2. Java 校验用户归属、数据集状态、训练参数与 LoRA/QLoRA 组合，在 MySQL 创建 `QUEUED` 的 `training_run`，并在同一事务写 `task_outbox`。实验行锁、锁定读取和 `(experiment_id, idempotency_key)` 唯一约束共同保证并发重复请求返回原 Run，Run 编号按现有最大编号递增。
3. Outbox 发布器为每次认领生成独立租约令牌，成功与失败都校验当前令牌；Redis 使用 Lua 按 `outboxId` 原子发布去重，成功后标记 `SENT`，失败按指数退避重试。
4. Worker 通过 Consumer Group 获取消息，先取得业务资源的 Redis 租约，再向 Java 抢占执行权并记录 `worker_id`、`execution_token`。Java 在业务行锁内验证当前 Redis 租约，Worker 对配置做第二次校验。普通任务从 `QUEUED/INTERRUPTED` 进入执行状态；重投和 PEL 恢复也必须重新抢占，替换失效的执行令牌。
5. Worker 生成 `dataset_info.json`、`training.yaml` 和可选 DeepSpeed JSON，以参数数组启动 `llamafactory-cli train <absolute-training.yaml>`。训练运行在独立进程组中，stdout/stderr 写日志，退出码和指标被采集。
6. 进度、Attempt、产物和最终状态通过带 `eventId`、执行令牌和 Worker 身份的短 HTTP 回调写回 Java。`callback_events` 与业务更新在同一数据库事务中提交；数据库写入失败会一起回滚，HTTP 重试复用事件 ID，旧执行的回调被拒绝。Python 不直接连接 MySQL。

Redis Stream 用于解耦小时级任务与 HTTP 生命周期，并提供竞争消费、削峰填谷和 PEL 故障恢复。Worker 每次只预取一条消息，持续扫描 `XAUTOCLAIM`；执行期间以心跳同时刷新 PEL 和资源租约。成功后确认所有权再 ACK，重投或死信写入与 ACK 使用同一 Lua 脚本，避免先 ACK 后入队造成消息丢失。非法消息隔离到死信流，传输失败保留 Pending；终态失败回调未成功时也保留消息以便恢复。

训练主状态为 `CREATED → QUEUED → VALIDATING → PREPARING → RUNNING → EVALUATING/REGISTERING → SUCCEEDED`。执行阶段可进入 `FAILED`；取消先以带 `version` 和预期旧状态的条件更新进入 `CANCEL_REQUESTED`，Worker 轮询取消键，对训练进程组先发 SIGTERM，超时后发 SIGKILL，再回调 `CANCELED`；可恢复的失联任务使用 `INTERRUPTED → QUEUED/PREPARING`。实际链路会跳过已经在数据集上传阶段完成的校验状态。

## 并发控制与故障恢复

| 场景 | 处理机制 |
|---|---|
| 并发创建训练、上传版本 | 数据库行锁保护编号分配，锁定读取避免 MySQL 旧快照；上传使用独立文件并在事务回滚后删除自身文件 |
| 重复投递、超时回收、迟到回调 | 资源租约、PEL 所有权检查和数据库执行令牌共同保护任务；每次执行使用独立的配置、checkpoint 和报告目录 |
| 发布后数据库更新失败、发布租约过期 | 按 Outbox ID 原子去重；成功和失败路径均以认领令牌进行条件更新，过期发布者无法覆盖新的认领 |
| 并发取消或停止、状态回调乱序 | 重复请求返回现有状态，仅写一条命令；取消标志在已提交的 Outbox 发布阶段写入；回调校验执行身份和预期状态，防止终态被覆盖或进度倒退 |
| 多 Worker 部署与停止 | 每个 Worker 使用独立运行身份；托管部署的停止消息发送到所属 Worker 的定向 Stream；进程身份同时校验部署 ID 与 PID，重复停止保持幂等 |
| 同一会话同时发送消息 | 会话行锁串行化完整对话轮次，读取前一轮已提交历史；不同会话可并行推理，推理失败回滚本轮消息 |
| 子进程异常、任务取消、Worker 关闭 | 训练清理进程组并回收子进程；部署启动超时和取消清理已创建进程与日志句柄；消费协程意外退出会停止 HTTP 服务，避免返回失真的健康状态 |
| 并发生成评测图表 | 每张图使用独立 Figure，渲染锁保护 Matplotlib 共享状态；数据处理和报告生成移出事件循环，避免阻塞任务心跳 |

评测创建会校验部署和数据集归属、数据集有效状态；批量回调及样本写入采用同一事务，失败不会留下已完成状态与部分样本。部署名称在 `QUEUED/STARTING/RUNNING/STOPPING` 状态下通过数据库唯一约束保留，确认停止后才允许复用。托管部署还按公开端点的 `host:port` 保留唯一归属，避免不同部署同时启动时健康检查误读另一个服务；路径、尾斜杠和默认端口差异不会绕过约束。DNS 别名和不同反向代理地址不自动合并，外部托管端点允许共享。

推理连接和读取超时分别由 `INFERENCE_CONNECT_TIMEOUT_MS`（默认 5000）与 `INFERENCE_READ_TIMEOUT_MS`（默认 60000）配置，防止外部端点长期占用会话锁和数据库连接。`TASK_CLAIM_IDLE_MS`（默认 60000）同时控制 Pending 回收阈值和资源租约，心跳间隔为其三分之一。

## 环境准备

基础依赖：Java 17、Maven 3.9、Python 3.11、MySQL 8、Redis 7。训练节点还必须安装与本机 CUDA/驱动匹配的 PyTorch、LLaMA-Factory；使用 vLLM 部署时安装兼容版本的 vLLM。项目不替使用者固定这些强硬件相关版本。

```bash
cp .env.example .env
# 修改数据库密码、INTERNAL_TOKEN、Worker 名称及外部服务密钥
make install PYTHON=python3.11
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

Compose 的 Redis 使用独立持久卷和 AOF，默认 `REDIS_APPEND_FSYNC=always`，防止容器重建丢失已发布任务、Pending 和执行租约。可根据磁盘吞吐改为 `everysec`，但异常断电时会有最近约一秒写入丢失的窗口。外部 Redis 也需配置持久化、备份和保留策略；Outbox 已标记 `SENT` 的事件不会自动从数据库重建丢失的 Stream。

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

评测任务会逐样本请求基线和候选部署，记录真实响应及延迟，计算 Exact Match、JSON Validity、Keyword Coverage、Length Ratio、ROUGE-L 和结构化字段指标。若 `config.judge` 提供 OpenAI-Compatible 的 `baseUrl`、`modelName` 与密钥配置，还会按输入摘要确定 A/B 展示顺序并调用真实 Judge，保存原始 JSON、评分、理由和映射后的胜者；不配置 Judge 时只执行自动指标。

## Web UI 使用指南

启动后端后，浏览器打开 `http://localhost:8080` 即可访问 Web 控制台。左侧为导航菜单，页面右上角可以切换**当前用户 ID**（对应 API 的 `X-User-Id` 请求头），所有操作都将以该用户身份执行。

### 页面功能一览

| 页面 | 功能说明 |
|---|---|
| 仪表盘 | 平台资源总览卡片（用户数、数据集、实验、训练、模型、部署、对话、评测），快捷导航按钮 |
| 用户管理 | 创建用户、查看用户列表（用户名 / 显示名称 / 邮箱 / 状态 / 创建时间） |
| 数据集 | 上传并预览单轮、多轮或偏好数据，可按版本固定切分 |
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

1. **数据格式**：此示例选择 `ALPACA_JSONL`。多轮对话、固定切分和 DPO 训练的数据格式见[数据与评测流程](#选择数据与评测流程)。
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

默认演示模式使用简化认证——页面右上角的「当前用户 ID」输入框直接作为 `X-User-Id` 请求头发送给后端。在多用户场景中，切换用户 ID 即可管理不同用户的数据集、实验和对话。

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
make lint                 # 需要 Ruff 和 Node.js，检查 Python、JS 和 Shell 语法
make test                 # Java/Python 单元、数据库并发及故障回归测试
make regression-test     # 单元测试与关键工作流回归测试
make integration-test    # MySQL 并发回归；本机模式见下文
make smoke               # 真实全链路，需要模型、训练和推理端点配置
make clean               # 删除编译、字节码、pytest 与打包缓存
make clean-all           # 额外清空 storage 运行产物，保留 .gitkeep
```

单元与回归测试使用进程级临时目录和本地协议替身隔离外部服务，不下载模型、不访问公网，也不会改变生产执行路径。`scripts/e2e-smoke.sh` 要求设置 `MODEL_ENDPOINT`、`MODEL_NAME`，并确保 `BASE_MODEL` 可被训练节点访问。

新增并发与故障测试覆盖训练幂等和编号分配、同名部署冲突、重复取消/停止、会话历史顺序、上传回滚、评测事务、回调重放与执行令牌隔离、Outbox 租约过期、消费重投与所有权丢失、子进程取消清理和多线程图表一致性。Java 默认使用 H2 的真实事务与多线程验证；MySQL 集成测试使用原始 DDL 和默认隔离级别，验证 MySQL 的锁定读取行为。

无容器验证时，先创建独占的临时 MySQL 实例与空库，设置 `SFT_TEST_MYSQL_URL=jdbc:mysql://127.0.0.1:<端口>/sft_test_<名称>` 和对应的 `SFT_TEST_MYSQL_USER`、`SFT_TEST_MYSQL_PASSWORD`，再执行 `make integration-test`。测试会反复删除该专用库中的表。

真实 Redis 协议测试可指定本地 Redis 7 可执行文件，测试会启动并关闭独立临时实例，不连接业务 Redis：

```bash
SFT_TEST_REDIS_SERVER="$(command -v redis-server)" make test
```

Java 的真实 Redis 测试需显式设置 `SFT_TEST_REDIS_SERVER`；Python 还会尝试查找 PATH 中的 `redis-server`，找不到时跳过。Docker 不可用时跳过 MySQL 容器测试。跳过这些测试不代表已验证对应服务的实际行为。`make clean` 清理编译和测试缓存；`make clean-all` 还会删除存储中的运行产物，执行前应确认这些产物不再需要。

## 已有数据库升级

新实例使用 `deploy/mysql/init.sql`。已有实例需备份数据库，停止 API 写入和 Worker，检查迁移脚本中的同名活动部署预检结果并处理冲突，然后在目标数据库中执行：

```bash
mysql -u <user> -p <database> < deploy/mysql/migrations/001_concurrency.sql
mysql -u <user> -p <database> < deploy/mysql/migrations/002_managed_endpoint.sql
mysql -u <user> -p <database> < deploy/mysql/migrations/003_deployment_health.sql
mysql -u <user> -p <database> < deploy/mysql/migrations/004_regression_cases.sql
```

按 `001 → 002 → 003 → 004` 顺序升级：第一步新增任务执行令牌、数据集/部署/评测的 Worker 身份、回调事件表和活动部署名唯一约束；第二步回填托管端点并增加活动端点唯一约束。执行前还需处理第二步预检返回的重复端点和无效配置。脚本各执行一次；数据库、Java 和 Worker 必须同步升级，不能混用旧回调协议。升级前应完成或终止在途任务，并回收托管部署进程，避免旧 Worker 身份和 Pending 消息遗留。

## 生产注意事项

- Transactional Outbox 提供 MySQL 到 Redis 的至少一次投递，不承诺恰好一次；发布去重键保留 7 天，超过期限的重复投递仍由任务执行权、事务幂等回调和唯一约束处理。
- 当前调度单位是 Worker 进程。多 GPU/多租户生产环境应增加资源配额、调度队列、节点标签、心跳、孤儿进程回收和可观测性。
- 托管部署的进程句柄属于启动它的 Worker。宿主机失联、Worker 被强制杀死或重启后的部署接管仍需进程监督器或容器编排；平台不会按未知 PID 终止其他机器或本机无关进程。
- Worker 关闭时先终止托管进程再通知控制面。通知持续失败或宿主硬退出后，部署状态仍需健康检查或运维核对；定向停止队列不能自动接管已消失的 Worker。
- 文件系统适合单机或共享卷；多节点建议替换为对象存储，并对模型 manifest 做校验和与版本管理。
- 对话当前为非流式 OpenAI-Compatible 调用。生产应增加 TLS、超时/熔断、限流、审计、SSE 流式转发和密钥轮换。
- 数据库初始化脚本面向新实例。升级已有数据库时，应先备份并用迁移工具应用等价 DDL。

## License

本项目基于 [MIT License](LICENSE) 开源。
