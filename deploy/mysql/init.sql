CREATE DATABASE IF NOT EXISTS sft_master CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
USE sft_master;
CREATE TABLE users (
 id BIGINT PRIMARY KEY AUTO_INCREMENT, username VARCHAR(100) NOT NULL UNIQUE, display_name VARCHAR(100) NOT NULL,
 email VARCHAR(255), status VARCHAR(32) NOT NULL, created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
 updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP, INDEX idx_users_status(status));
CREATE TABLE datasets (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,user_id BIGINT NOT NULL,name VARCHAR(200) NOT NULL,description TEXT,current_version INT NOT NULL DEFAULT 0,status VARCHAR(32) NOT NULL,
 created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
 INDEX idx_datasets_user(user_id),CONSTRAINT fk_datasets_user FOREIGN KEY(user_id) REFERENCES users(id));
CREATE TABLE dataset_versions (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,dataset_id BIGINT NOT NULL,version_number INT NOT NULL,original_filename VARCHAR(255) NOT NULL,file_path TEXT NOT NULL,
 normalized_file_path TEXT,data_format VARCHAR(32) NOT NULL,sample_count INT,validation_status VARCHAR(32) NOT NULL,validation_report_json TEXT,
 execution_token VARCHAR(128),worker_id VARCHAR(255),
 created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
 UNIQUE KEY uk_dataset_version(dataset_id,version_number),CONSTRAINT fk_versions_dataset FOREIGN KEY(dataset_id) REFERENCES datasets(id));
CREATE TABLE experiments (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,user_id BIGINT NOT NULL,name VARCHAR(200) NOT NULL,description TEXT,base_model VARCHAR(500) NOT NULL,dataset_version_id BIGINT NOT NULL,
 finetuning_type VARCHAR(16) NOT NULL,training_config_json TEXT NOT NULL,evaluation_config_json TEXT,status VARCHAR(32) NOT NULL,
 created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
 INDEX idx_experiments_user(user_id),FOREIGN KEY(user_id) REFERENCES users(id),FOREIGN KEY(dataset_version_id) REFERENCES dataset_versions(id));
CREATE TABLE training_runs (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,experiment_id BIGINT NOT NULL,run_number INT NOT NULL,idempotency_key VARCHAR(128) NOT NULL,status VARCHAR(32) NOT NULL,progress DECIMAL(5,2) DEFAULT 0,
 current_step INT,total_steps INT,current_epoch DECIMAL(8,3),train_loss DOUBLE,eval_loss DOUBLE,learning_rate DOUBLE,tokens_per_second DOUBLE,samples_per_second DOUBLE,
 peak_gpu_memory_mb BIGINT,attempt_count INT DEFAULT 0,worker_id VARCHAR(255),execution_token VARCHAR(128),version BIGINT NOT NULL DEFAULT 0,started_at TIMESTAMP NULL,finished_at TIMESTAMP NULL,generated_config_path TEXT,log_path TEXT,output_path TEXT,
 metrics_json LONGTEXT,error_code VARCHAR(64),error_message TEXT,created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
 UNIQUE KEY uk_experiment_run(experiment_id,run_number),UNIQUE KEY uk_training_idempotency(experiment_id,idempotency_key),INDEX idx_training_status(status),FOREIGN KEY(experiment_id) REFERENCES experiments(id));
CREATE TABLE training_attempts (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,training_run_id BIGINT NOT NULL,attempt_number INT NOT NULL,status VARCHAR(32) NOT NULL,config_json LONGTEXT,error_code VARCHAR(64),started_at TIMESTAMP NULL,finished_at TIMESTAMP NULL,
 created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,UNIQUE KEY uk_training_attempt(training_run_id,attempt_number),FOREIGN KEY(training_run_id) REFERENCES training_runs(id));
CREATE TABLE model_artifacts (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,user_id BIGINT NOT NULL,training_run_id BIGINT,name VARCHAR(255) NOT NULL,version VARCHAR(64) NOT NULL,artifact_type VARCHAR(32) NOT NULL,
 base_model VARCHAR(500),finetuning_type VARCHAR(16),adapter_path TEXT,merged_model_path TEXT,checkpoint_path TEXT,metadata_json LONGTEXT,status VARCHAR(32) NOT NULL,
 created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
 UNIQUE KEY uk_model_name_version(user_id,name,version),INDEX idx_models_user(user_id),FOREIGN KEY(user_id) REFERENCES users(id),FOREIGN KEY(training_run_id) REFERENCES training_runs(id));
CREATE TABLE model_deployments (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,model_artifact_id BIGINT NOT NULL,deployment_name VARCHAR(200) NOT NULL,backend_type VARCHAR(64) NOT NULL,endpoint_url TEXT,status VARCHAR(32) NOT NULL,
 process_id BIGINT,config_json TEXT,managed_endpoint VARCHAR(512),execution_token VARCHAR(128),worker_id VARCHAR(255),started_at TIMESTAMP NULL,stopped_at TIMESTAMP NULL,error_message TEXT,created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
 active_deployment_name VARCHAR(200) GENERATED ALWAYS AS (CASE WHEN status IN ('QUEUED','STARTING','RUNNING','STOPPING') THEN deployment_name ELSE NULL END) STORED,
 active_managed_endpoint VARCHAR(512) GENERATED ALWAYS AS (CASE WHEN backend_type <> 'EXTERNAL_OPENAI_COMPATIBLE' AND status IN ('QUEUED','STARTING','RUNNING','STOPPING') THEN managed_endpoint ELSE NULL END) STORED,
 UNIQUE KEY uk_active_deployment_name(active_deployment_name),
 UNIQUE KEY uk_active_managed_endpoint(active_managed_endpoint),
 updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,INDEX idx_deployment_status(status),FOREIGN KEY(model_artifact_id) REFERENCES model_artifacts(id));
CREATE TABLE evaluation_runs (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,user_id BIGINT NOT NULL,name VARCHAR(200) NOT NULL,base_deployment_id BIGINT NOT NULL,candidate_deployment_id BIGINT NOT NULL,
 dataset_version_id BIGINT NOT NULL,status VARCHAR(32) NOT NULL,config_json TEXT,summary_json LONGTEXT,report_path TEXT,created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
 updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,started_at TIMESTAMP NULL,finished_at TIMESTAMP NULL,error_message TEXT,execution_token VARCHAR(128),worker_id VARCHAR(255),
 INDEX idx_eval_user(user_id),FOREIGN KEY(user_id) REFERENCES users(id),FOREIGN KEY(base_deployment_id) REFERENCES model_deployments(id),
 FOREIGN KEY(candidate_deployment_id) REFERENCES model_deployments(id),FOREIGN KEY(dataset_version_id) REFERENCES dataset_versions(id));
CREATE TABLE evaluation_samples (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,evaluation_run_id BIGINT NOT NULL,sample_index INT NOT NULL,input_text LONGTEXT,reference_answer LONGTEXT,base_answer LONGTEXT,candidate_answer LONGTEXT,
 automatic_metrics_json LONGTEXT,judge_result_json LONGTEXT,human_preference VARCHAR(32) DEFAULT 'UNREVIEWED',human_score INT,human_comment TEXT,latency_metrics_json LONGTEXT,
 created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
 UNIQUE KEY uk_eval_sample(evaluation_run_id,sample_index),FOREIGN KEY(evaluation_run_id) REFERENCES evaluation_runs(id));
CREATE TABLE conversations (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,user_id BIGINT NOT NULL,deployment_id BIGINT NOT NULL,title VARCHAR(255) NOT NULL,system_prompt TEXT,
 created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
 INDEX idx_conversation_user(user_id),FOREIGN KEY(user_id) REFERENCES users(id),FOREIGN KEY(deployment_id) REFERENCES model_deployments(id));
CREATE TABLE messages (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,conversation_id BIGINT NOT NULL,role VARCHAR(16) NOT NULL,content LONGTEXT NOT NULL,model_name VARCHAR(255),
 prompt_tokens INT,completion_tokens INT,latency_ms BIGINT,created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
 INDEX idx_messages_conversation(conversation_id,id),FOREIGN KEY(conversation_id) REFERENCES conversations(id));
CREATE TABLE task_outbox (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,task_id BIGINT NOT NULL,task_type VARCHAR(64) NOT NULL,reference_id BIGINT NOT NULL,payload LONGTEXT NOT NULL,status VARCHAR(32) NOT NULL,
 attempts INT NOT NULL DEFAULT 0,next_attempt_at TIMESTAMP NOT NULL,locked_by VARCHAR(64),locked_at TIMESTAMP NULL,sent_at TIMESTAMP NULL,last_error TEXT,created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
 INDEX idx_outbox_publish(status,next_attempt_at),INDEX idx_outbox_lease(status,locked_at));
CREATE TABLE callback_events (
 event_id VARCHAR(128) COLLATE utf8mb4_bin PRIMARY KEY,resource_type VARCHAR(32) NOT NULL,resource_id BIGINT NOT NULL,event_type VARCHAR(32) NOT NULL,
 created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,INDEX idx_callback_resource(resource_type,resource_id));
CREATE TABLE IF NOT EXISTS deployment_health (
 deployment_id BIGINT PRIMARY KEY,
 checked_at TIMESTAMP NOT NULL,
 last_success_at TIMESTAMP NULL,
 consecutive_failures INT NOT NULL,
 FOREIGN KEY(deployment_id) REFERENCES model_deployments(id)
);
CREATE TABLE IF NOT EXISTS regression_cases (
 user_id BIGINT NOT NULL,
 sample_key CHAR(64) NOT NULL,
 sample_id BIGINT NOT NULL,
 PRIMARY KEY(user_id,sample_key),
 FOREIGN KEY(user_id) REFERENCES users(id),
 FOREIGN KEY(sample_id) REFERENCES evaluation_samples(id)
);
