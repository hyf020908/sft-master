# Architecture

Java 是核心业务表唯一写入者。API 在同一 MySQL 事务中写业务记录和 `task_outbox`；带租约的发布器把事件写入 Redis Stream，成功后标记发送，失败指数退避。消息字段为 `{taskId, taskType, referenceId, payload, createdAt, outboxId}`。

Python Consumer Group 执行任务，启动前通过 Java 对 MySQL 做预期状态条件更新来取得执行权。成功后 ACK；可恢复失败重投，达到上限写 dead stream；启动时用 `XAUTOCLAIM` 接管 PEL 中的超时消息。Worker 的结果只通过内部 Token 和幂等 `eventId` 回调，绝不直写业务表。AI 文件留在共享 storage，路径与状态由 Java 持久化。
