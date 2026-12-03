CREATE TABLE IF NOT EXISTS regression_cases (
 user_id BIGINT NOT NULL,
 sample_key CHAR(64) NOT NULL,
 sample_id BIGINT NOT NULL,
 PRIMARY KEY(user_id,sample_key),
 FOREIGN KEY(user_id) REFERENCES users(id),
 FOREIGN KEY(sample_id) REFERENCES evaluation_samples(id)
);
