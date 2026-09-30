# Architecture

Java 是核心业务表唯一写入者。API 在同一 MySQL 事务中写业务记录和 `task_outbox`；发布器每次认领使用独立令牌，成功和失败均校验当前令牌。Redis 以 Lua 按 Outbox ID 原子发布去重，成功后标记发送，失败指数退避。消息字段为 `{taskId, taskType, referenceId, payload, createdAt, outboxId}`。

Python Consumer Group 执行任务，持有资源租约后通过 Java 在业务行锁内验证当前租约并取得执行权。长任务以心跳刷新租约和 PEL，持续用 `XAUTOCLAIM` 接管超时消息。成功后确认所有权再 ACK；重投/死信入队与 ACK 原子执行；传输和失败回调异常保留 Pending。每个 Worker 同时消费公共 Stream 和自己的部署停止定向 Stream，使用相同的资源租约命名空间。

Worker 的结果只通过内部 Token、`eventId`、`workerId` 与 `executionToken` 回调，绝不直写业务表。事件去重记录与业务更新在同一 MySQL 事务中提交，执行令牌与预期状态防止迟到回调污染新执行。共享 storage 中的配置、checkpoint 和报告按执行令牌隔离，路径与状态由 Java 保存。

同一会话的完整推理轮次由数据库行锁串行化，不同会话并行运行；推理请求有连接与读取超时。托管部署仅由所属 Worker 停止，子进程异常和关闭路径回收进程及句柄；宿主失联或进程被强制杀死后的接管需要部署环境提供监督与恢复。
