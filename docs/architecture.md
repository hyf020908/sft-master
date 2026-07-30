# Architecture

Java 是核心业务表唯一写入者。API 事务先写 MySQL，再向统一 Redis Stream 发布 `{taskId, taskType, referenceId, payload, createdAt}`。Python Consumer Group 执行任务并 ACK；失败会重投，达到上限写入 dead stream。Worker 的所有结果通过内部 Token 和幂等 eventId 回调。文件路径写数据库，文件内容留在 storage。
