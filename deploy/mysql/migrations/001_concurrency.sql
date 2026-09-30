-- Apply once to an existing MySQL 8 database, with API writes and Workers stopped.
-- Resolve every row returned by this preflight query before running the ALTERs.
-- A STOPPING deployment still owns its name until its process is confirmed stopped.
SELECT deployment_name,COUNT(*) AS active_count
FROM model_deployments
WHERE status IN ('QUEUED','STARTING','RUNNING','STOPPING')
GROUP BY deployment_name HAVING COUNT(*)>1;

ALTER TABLE training_runs ADD COLUMN execution_token VARCHAR(128) NULL;
ALTER TABLE dataset_versions ADD COLUMN execution_token VARCHAR(128) NULL,ADD COLUMN worker_id VARCHAR(255) NULL;
ALTER TABLE model_deployments ADD COLUMN execution_token VARCHAR(128) NULL,ADD COLUMN worker_id VARCHAR(255) NULL,
 ADD COLUMN active_deployment_name VARCHAR(200) GENERATED ALWAYS AS
 (CASE WHEN status IN ('QUEUED','STARTING','RUNNING','STOPPING') THEN deployment_name ELSE NULL END) STORED,
 ADD UNIQUE KEY uk_active_deployment_name(active_deployment_name);
ALTER TABLE evaluation_runs ADD COLUMN execution_token VARCHAR(128) NULL,ADD COLUMN worker_id VARCHAR(255) NULL;

CREATE TABLE callback_events (
 event_id VARCHAR(128) COLLATE utf8mb4_bin PRIMARY KEY,resource_type VARCHAR(32) NOT NULL,resource_id BIGINT NOT NULL,event_type VARCHAR(32) NOT NULL,
 created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,INDEX idx_callback_resource(resource_type,resource_id));
