# Database

完整 DDL 位于 `deploy/mysql/init.sql`。表覆盖 users、datasets、dataset_versions、experiments、training_runs、training_attempts、model_artifacts、model_deployments、evaluation_runs、evaluation_samples、conversations、messages、task_outbox 和 callback_events。训练 Run 使用幂等键、worker_id、execution_token 和 version；数据集版本、部署和评测也记录执行身份。Attempt 独立记录每次实际执行。配置和指标使用 TEXT/LONGTEXT JSON，便于演进。

`callback_events.event_id` 使用区分大小写的唯一键，与业务状态及样本/产物写入在同一事务中提交。业务执行令牌隔离迟到回调，状态条件更新防止终态逆转。`model_deployments.active_deployment_name` 为生成列，仅活动状态包含名称，其唯一约束在停止完成前保留部署名。`managed_endpoint` 保存规范后的公开端点 `host:port`，`active_managed_endpoint` 的唯一约束保护托管部署的活动端点归属；外部端点可共享。

已有数据库按顺序执行 `deploy/mysql/migrations/001_concurrency.sql`、`002_managed_endpoint.sql`。执行前备份并停止写入，处理预检发现的重复活动部署、托管端点及无效配置，完成或终止在途任务。各迁移仅执行一次，需同步升级 Java 与 Worker。
