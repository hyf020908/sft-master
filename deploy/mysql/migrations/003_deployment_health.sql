CREATE TABLE IF NOT EXISTS deployment_health (
 deployment_id BIGINT PRIMARY KEY,
 checked_at TIMESTAMP NOT NULL,
 last_success_at TIMESTAMP NULL,
 consecutive_failures INT NOT NULL,
 FOREIGN KEY(deployment_id) REFERENCES model_deployments(id)
);
