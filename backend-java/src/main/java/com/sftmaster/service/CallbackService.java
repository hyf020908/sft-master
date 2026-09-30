package com.sftmaster.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sftmaster.exception.BusinessException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CallbackService {
    private static final Set<String> TRAINING_ACTIVE = Set.of("PREPARING", "RUNNING", "EVALUATING", "REGISTERING");
    private static final Set<String> TRAINING_RECOVERABLE = Set.of("PREPARING", "RUNNING", "EVALUATING", "REGISTERING", "CANCEL_REQUESTED");
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final StringRedisTemplate redis;
    private final String stream;

    public CallbackService(JdbcTemplate db, StringRedisTemplate redis, ObjectMapper json, @Value("${sft.task-stream}") String stream) {
        this.db = db;
        this.json = json;
        this.redis = redis;
        this.stream = stream;
    }

    private String required(Map<String, Object> body, String field, int maxLength) {
        Object value = body.get(field);
        if (!(value instanceof String text) || text.isBlank() || text.length() > maxLength) {
            throw new BusinessException("INVALID_" + field.toUpperCase(), field + " is required and must contain 1-" + maxLength + " characters");
        }
        return text;
    }

    private String js(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new BusinessException("JSON_ERROR", error.getMessage());
        }
    }

    private long reference(long pathId, Map<String, Object> body) {
        if (body.get("referenceId") == null) return pathId;
        try {
            long id = Long.parseLong(body.get("referenceId").toString());
            if (id > 0) return id;
        } catch (NumberFormatException ignored) { }
        throw new BusinessException("INVALID_REFERENCE_ID", "referenceId must be a positive integer");
    }

    private String type(Map<String, Object> body) {
        return body.get("resourceType") == null ? "TRAINING_RUN" : String.valueOf(body.get("resourceType"));
    }

    private String table(String type) {
        return switch (type) {
            case "TRAINING_RUN" -> "training_runs";
            case "DATASET_VERSION" -> "dataset_versions";
            case "DEPLOYMENT" -> "model_deployments";
            case "EVALUATION" -> "evaluation_runs";
            default -> throw new BusinessException("INVALID_RESOURCE_TYPE", "unsupported resourceType");
        };
    }

    private Map<String, Object> locked(String type, long id) {
        var rows = db.queryForList("select * from " + table(type) + " where id=? for update", id);
        if (rows.isEmpty()) throw new BusinessException("NOT_FOUND", type + " record not found");
        return rows.get(0);
    }

    // The ledger and the business mutation commit together. A failed callback remains retryable.
    private boolean first(long id, String type, String operation, Map<String, Object> body) {
        table(type);
        String event = required(body, "eventId", 128);
        if (db.update("insert ignore into callback_events(event_id,resource_type,resource_id,event_type) values(?,?,?,?)", event, type, id, operation) == 1) return true;
        var previous = db.queryForMap("select resource_type,resource_id,event_type from callback_events where event_id=?", event);
        if (!type.equals(previous.get("resource_type")) || ((Number) previous.get("resource_id")).longValue() != id || !operation.equals(previous.get("event_type"))) {
            throw new BusinessException("EVENT_ID_CONFLICT", "eventId was already used for another callback");
        }
        return false;
    }

    private boolean liveLease(String resource, long id, String token) {
        return token.equals(redis.opsForValue().get(stream + ":lease:" + resource + ":" + id));
    }

    private boolean owns(String resource, long id, Map<String, Object> row, Map<String, Object> body) {
        String token = required(body, "executionToken", 128);
        String worker = required(body, "workerId", 255);
        return token.equals(row.get("execution_token")) && worker.equals(row.get("worker_id")) && liveLease(resource, id, token);
    }

    private boolean managedWorkerStopped(String resource, Map<String, Object> row, Map<String, Object> body) {
        return "DEPLOYMENT".equals(resource) && "WorkerStopped".equals(body.get("errorCode"))
            && !"EXTERNAL_OPENAI_COMPATIBLE".equals(row.get("backend_type"))
            && Set.of("STARTING", "RUNNING").contains(row.get("status"))
            && required(body, "executionToken", 128).equals(row.get("execution_token"))
            && required(body, "workerId", 255).equals(row.get("worker_id"));
    }

    private boolean managedStopCompleted(Map<String, Object> row, Map<String, Object> body) {
        return "WorkerStopped".equals(body.get("errorCode")) && "STOP_DEPLOYMENT".equals(body.get("taskType"))
            && "STOPPED".equals(body.get("status")) && "STOPPING".equals(row.get("status"))
            && !"EXTERNAL_OPENAI_COMPATIBLE".equals(row.get("backend_type"))
            && required(body, "executionToken", 128).equals(row.get("execution_token"))
            && required(body, "workerId", 255).equals(row.get("worker_id"));
    }

    @Transactional
    public boolean claim(long pathId, Map<String, Object> body) {
        long id = reference(pathId, body);
        String worker = required(body, "workerId", 255);
        String token = required(body, "executionToken", 128);
        var run = locked("TRAINING_RUN", id);
        if (!liveLease("TRAINING_RUN", id, token)) return false;
        String status = String.valueOf(run.get("status"));
        if (TRAINING_RECOVERABLE.contains(status) && token.equals(run.get("execution_token")) && worker.equals(run.get("worker_id"))) return true;
        if (!Set.of("QUEUED", "INTERRUPTED").contains(status) && !(Boolean.TRUE.equals(body.get("recovery")) && TRAINING_RECOVERABLE.contains(status))) return false;
        db.update("update training_runs set status=?,worker_id=?,execution_token=?,attempt_count=attempt_count+1,started_at=coalesce(started_at,now()),version=version+1 where id=?",
            TRAINING_RECOVERABLE.contains(status) ? status : "PREPARING", worker, token, id);
        return true;
    }

    @Transactional
    public boolean claimTask(long pathId, Map<String, Object> body) {
        long id = reference(pathId, body);
        String resource = type(body);
        if ("TRAINING_RUN".equals(resource)) throw new BusinessException("INVALID_RESOURCE_TYPE", "use the training claim endpoint");
        String worker = required(body, "workerId", 255);
        String token = required(body, "executionToken", 128);
        var row = locked(resource, id);
        if (!liveLease(resource, id, token)) return false;
        boolean stop = "STOP_DEPLOYMENT".equals(body.get("taskType")) && "DEPLOYMENT".equals(resource);
        if (stop && !"EXTERNAL_OPENAI_COMPATIBLE".equals(row.get("backend_type")) && !worker.equals(row.get("worker_id"))) return false;
        String column = "DATASET_VERSION".equals(resource) ? "validation_status" : "status";
        String active = switch (resource) {
            case "DATASET_VERSION" -> "VALIDATING";
            case "DEPLOYMENT" -> stop ? "STOPPING" : "STARTING";
            case "EVALUATION" -> "RUNNING";
            default -> throw new BusinessException("INVALID_RESOURCE_TYPE", "unsupported resourceType");
        };
        String status = String.valueOf(row.get(column));
        if (active.equals(status) && token.equals(row.get("execution_token")) && worker.equals(row.get("worker_id"))) return true;
        if (!(stop && active.equals(status)) && !"QUEUED".equals(status) && !(Boolean.TRUE.equals(body.get("recovery")) && active.equals(status))) return false;
        if (stop && !"STOPPING".equals(status)) return false;
        String started = "EVALUATION".equals(resource) ? ",started_at=coalesce(started_at,now())" : "";
        db.update("update " + table(resource) + " set " + column + "=?,worker_id=?,execution_token=?" + started + " where id=?", active, worker, token, id);
        return true;
    }

    @Transactional
    public boolean confirmPendingCancel(long pathId, Map<String, Object> body) {
        long id = reference(pathId, body);
        boolean fresh = first(id, "TRAINING_RUN", "CANCEL", body);
        var row = locked("TRAINING_RUN", id);
        if (!fresh || "CANCELED".equals(row.get("status"))) return "CANCELED".equals(row.get("status"));
        return db.update("update training_runs set status='CANCELED',finished_at=now(),version=version+1 where id=? and status='CANCEL_REQUESTED' and worker_id is null", id) == 1;
    }

    @Transactional
    public void completed(long pathId, Map<String, Object> body) {
        long id = reference(pathId, body);
        String resource = type(body);
        if (!Set.of("TRAINING_RUN", "DATASET_VERSION").contains(resource)) throw new BusinessException("INVALID_RESOURCE_TYPE", "unsupported completion resourceType");
        if (!first(id, resource, "COMPLETED", body)) return;
        var row = locked(resource, id);
        if (!owns(resource, id, row, body)) return;
        if ("DATASET_VERSION".equals(resource)) {
            if (db.update("update dataset_versions set validation_status='VALID',normalized_file_path=?,sample_count=?,validation_report_json=? where id=? and validation_status='VALIDATING'", body.get("normalizedFilePath"), body.get("sampleCount"), js(body.get("validationReport")), id) == 1) {
                db.update("update datasets set status='READY' where id=? and current_version=?", row.get("dataset_id"), row.get("version_number"));
            }
        } else {
            // Completion is sent after the trainer exits. A cancellation which raced with the
            // final metrics/registration callbacks must reach a terminal state as well.
            db.update("update training_runs set progress=case when status='CANCEL_REQUESTED' then progress else 100 end,status=case when status='CANCEL_REQUESTED' then 'CANCELED' else 'SUCCEEDED' end,finished_at=now(),version=version+1 where id=? and status in ('PREPARING','RUNNING','EVALUATING','REGISTERING','CANCEL_REQUESTED')", id);
        }
    }

    @Transactional
    public void failed(long pathId, Map<String, Object> body) {
        long id = reference(pathId, body);
        String resource = type(body);
        if (!first(id, resource, "FAILED", body)) return;
        var row = locked(resource, id);
        // The cancellation command is not an execution owner of the training run.
        if ("CANCEL_TRAINING".equals(body.get("taskType"))) return;
        if (!managedWorkerStopped(resource, row, body) && !owns(resource, id, row, body)) return;
        String message = String.valueOf(body.get("errorMessage"));
        switch (resource) {
            case "DATASET_VERSION" -> {
                if (db.update("update dataset_versions set validation_status='INVALID',validation_report_json=? where id=? and validation_status='VALIDATING'", js(body), id) == 1) {
                    db.update("update datasets set status='INVALID' where id=? and current_version=?", row.get("dataset_id"), row.get("version_number"));
                }
            }
            case "DEPLOYMENT" -> {
                if ("STOP_DEPLOYMENT".equals(body.get("taskType"))) {
                    db.update("update model_deployments set error_message=? where id=? and status='STOPPING'", message, id);
                } else {
                    db.update("update model_deployments set status='FAILED',error_message=? where id=? and status in ('STARTING','RUNNING')", message, id);
                }
            }
            case "EVALUATION" -> db.update("update evaluation_runs set status='FAILED',error_message=?,finished_at=now() where id=? and status='RUNNING'", message, id);
            case "TRAINING_RUN" -> {
                String status = "TrainingCanceled".equals(body.get("errorCode")) ? "CANCELED" : "FAILED";
                db.update("update training_runs set status=?,error_code=?,error_message=?,finished_at=now(),version=version+1 where id=? and status in ('PREPARING','RUNNING','EVALUATING','REGISTERING','CANCEL_REQUESTED')", status, body.get("errorCode"), message, id);
            }
            default -> throw new BusinessException("INVALID_RESOURCE_TYPE", "unsupported resourceType");
        }
    }

    @Transactional
    public void progress(long pathId, Map<String, Object> body) {
        long id = reference(pathId, body);
        if (!first(id, "TRAINING_RUN", "PROGRESS", body) || !owns("TRAINING_RUN", id, locked("TRAINING_RUN", id), body)) return;
        db.update("update training_runs set status='RUNNING',progress=greatest(coalesce(progress,0),coalesce(?,progress,0)),current_step=coalesce(?,current_step),total_steps=coalesce(?,total_steps),current_epoch=greatest(coalesce(current_epoch,0),coalesce(?,current_epoch,0)),train_loss=coalesce(?,train_loss),eval_loss=coalesce(?,eval_loss),learning_rate=coalesce(?,learning_rate),version=version+1 where id=? and status in ('PREPARING','RUNNING') and (? is null or current_step is null or ?>=current_step)",
            body.get("progress"), body.get("currentStep"), body.get("totalSteps"), body.get("currentEpoch"), body.get("trainLoss"), body.get("evalLoss"), body.get("learningRate"), id, body.get("currentStep"), body.get("currentStep"));
    }

    @Transactional
    public void metrics(long pathId, Map<String, Object> body) {
        long id = reference(pathId, body);
        if (!first(id, "TRAINING_RUN", "METRICS", body)) return;
        var row = locked("TRAINING_RUN", id);
        if (!owns("TRAINING_RUN", id, row, body) || !TRAINING_ACTIVE.contains(row.get("status"))) return;
        db.update("update training_runs set metrics_json=?,generated_config_path=?,log_path=? where id=?", js(body.get("metrics")), body.get("generatedConfigPath"), body.get("logPath"), id);
        if (body.get("attempts") instanceof List<?> attempts) {
            for (Object item : attempts) if (item instanceof Map<?, ?> attempt) {
                db.update("insert into training_attempts(training_run_id,attempt_number,status,config_json,error_code,started_at,finished_at) values(?,?,?,?,?,from_unixtime(?),from_unixtime(?)) on duplicate key update status=values(status),config_json=values(config_json),error_code=values(error_code),finished_at=values(finished_at)",
                    id, attempt.get("attempt"), attempt.get("error") == null ? "SUCCEEDED" : "FAILED", js(attempt.get("config")), attempt.get("error"), attempt.get("startedAt"), attempt.get("finishedAt"));
            }
        }
    }

    @Transactional
    public void register(long pathId, Map<String, Object> body) {
        long id = reference(pathId, body);
        if (!first(id, "TRAINING_RUN", "REGISTER", body)) return;
        var row = locked("TRAINING_RUN", id);
        if (!owns("TRAINING_RUN", id, row, body) || !TRAINING_ACTIVE.contains(row.get("status"))) return;
        var experiment = db.queryForMap("select user_id,base_model,finetuning_type from experiments where id=?", row.get("experiment_id"));
        String artifact = String.valueOf(body.get("artifactType"));
        if (!Set.of("ADAPTER", "FULL_MODEL").contains(artifact)) throw new BusinessException("INVALID_ARTIFACT_TYPE", "unsupported artifactType");
        Object adapter = "ADAPTER".equals(artifact) ? body.get("outputPath") : null;
        Object merged = "FULL_MODEL".equals(artifact) ? body.get("outputPath") : null;
        db.update("insert into model_artifacts(user_id,training_run_id,name,version,artifact_type,base_model,finetuning_type,adapter_path,merged_model_path,metadata_json,status) values(?,?,?,?,?,?,?,?,?,?,'READY') on duplicate key update adapter_path=values(adapter_path),merged_model_path=values(merged_model_path),metadata_json=values(metadata_json)",
            experiment.get("user_id"), id, "run-" + id, "1", artifact, experiment.get("base_model"), experiment.get("finetuning_type"), adapter, merged, js(body));
        db.update("update training_runs set status='REGISTERING',output_path=?,version=version+1 where id=?", body.get("outputPath"), id);
    }

    @Transactional
    public void deployment(long pathId, Map<String, Object> body) {
        long id = reference(pathId, body);
        if (!first(id, "DEPLOYMENT", "STATUS", body)) return;
        var row = locked("DEPLOYMENT", id);
        if (!managedStopCompleted(row, body) && !owns("DEPLOYMENT", id, row, body)) return;
        String status = String.valueOf(body.get("status"));
        if ("RUNNING".equals(status)) {
            db.update("update model_deployments set status='RUNNING',endpoint_url=?,process_id=?,started_at=coalesce(started_at,now()) where id=? and status='STARTING'", body.get("endpointUrl"), body.get("processId"), id);
        } else if ("STOPPED".equals(status)) {
            db.update("update model_deployments set status='STOPPED',stopped_at=now() where id=? and status='STOPPING'", id);
        } else {
            throw new BusinessException("INVALID_DEPLOYMENT_STATUS", "status must be RUNNING or STOPPED");
        }
    }

    @Transactional
    public void evaluation(long pathId, Map<String, Object> body) {
        long id = reference(pathId, body);
        if (!first(id, "EVALUATION", "COMPLETED", body)) return;
        var row = locked("EVALUATION", id);
        if (!owns("EVALUATION", id, row, body) || !"RUNNING".equals(row.get("status"))) return;
        db.update("update evaluation_runs set status='SUCCEEDED',summary_json=?,report_path=?,finished_at=now() where id=? and status='RUNNING'", js(body.get("summary")), body.get("reportPath"), id);
        if (body.get("samples") instanceof List<?> samples) {
            for (Object item : samples) if (item instanceof Map<?, ?> sample) {
                db.update("insert into evaluation_samples(evaluation_run_id,sample_index,input_text,reference_answer,base_answer,candidate_answer,automatic_metrics_json,judge_result_json,latency_metrics_json) values(?,?,?,?,?,?,?,?,?)",
                    id, sample.get("sampleIndex"), sample.get("inputText"), sample.get("referenceAnswer"), sample.get("baseAnswer"), sample.get("candidateAnswer"), js(sample.get("automaticMetrics")), js(sample.get("judgeResult")), js(sample.get("latencyMetrics")));
            }
        }
    }
}
