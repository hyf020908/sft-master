# Database

完整 DDL 位于 `deploy/mysql/init.sql`。表覆盖 users、datasets、dataset_versions、experiments、training_runs、training_attempts、model_artifacts、model_deployments、evaluation_runs、evaluation_samples、conversations、messages 和 task_outbox。训练 Run 使用幂等键、worker_id 和 version；Attempt 独立记录每次实际执行。配置和指标使用 TEXT/LONGTEXT JSON，便于演进。
