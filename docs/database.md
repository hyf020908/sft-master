# Database

完整 DDL 位于 `deploy/mysql/init.sql`。表覆盖 users、datasets、dataset_versions、experiments、training_runs、model_artifacts、model_deployments、evaluation_runs、evaluation_samples、conversations、messages。配置和指标使用 TEXT/LONGTEXT JSON，便于 MyBatis 映射。
