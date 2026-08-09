package com.sftmaster.service;
import com.fasterxml.jackson.databind.ObjectMapper;import com.sftmaster.exception.BusinessException;
import java.time.Duration;import java.util.*;import org.springframework.data.redis.core.StringRedisTemplate;import org.springframework.jdbc.core.JdbcTemplate;import org.springframework.stereotype.Service;
@Service
public class CallbackService {
 private final JdbcTemplate db;private final StringRedisTemplate redis;private final ObjectMapper json;
 public CallbackService(JdbcTemplate db,StringRedisTemplate redis,ObjectMapper json){this.db=db;this.redis=redis;this.json=json;}
 private boolean first(Map<String,Object> body){String id=String.valueOf(body.get("eventId"));if(id==null||"null".equals(id))throw new BusinessException("MISSING_EVENT_ID","eventId is required");return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent("sft:callback:"+id,"1",Duration.ofDays(1)));}
 private String js(Object v){try{return json.writeValueAsString(v);}catch(Exception e){return "{}";}}
 public boolean claim(long run,Map<String,Object> b){
  String worker=String.valueOf(b.get("workerId"));if(worker.isBlank()||"null".equals(worker))throw new BusinessException("MISSING_WORKER_ID","workerId is required");
  return db.update("update training_runs set status='PREPARING',worker_id=?,attempt_count=attempt_count+1,started_at=coalesce(started_at,now()),version=version+1 where id=? and status in ('QUEUED','INTERRUPTED')",worker,run)==1;
 }
 public boolean claimTask(long id,Map<String,Object> b){String type=String.valueOf(b.get("resourceType"));
  return switch(type){
   case "DATASET_VERSION" -> db.update("update dataset_versions set validation_status='VALIDATING' where id=? and validation_status='QUEUED'",id)==1;
   case "DEPLOYMENT" -> db.update("update model_deployments set status='STARTING' where id=? and status='QUEUED'",id)==1;
   case "EVALUATION" -> db.update("update evaluation_runs set status='RUNNING',started_at=coalesce(started_at,now()) where id=? and status='QUEUED'",id)==1;
   default -> throw new BusinessException("INVALID_RESOURCE_TYPE","unsupported resourceType");
  };}
 public boolean confirmPendingCancel(long id,Map<String,Object> b){if(!first(b))return true;return db.update("update training_runs set status='CANCELED',finished_at=now(),version=version+1 where id=? and status='CANCEL_REQUESTED' and worker_id is null",id)==1;}
 public void completed(long task,Map<String,Object> b){if(!first(b))return;
  if("DATASET_VERSION".equals(b.get("resourceType"))){db.update("update dataset_versions set validation_status='VALID',normalized_file_path=?,sample_count=?,validation_report_json=? where id=?",b.get("normalizedFilePath"),b.get("sampleCount"),js(b.get("validationReport")),task);db.update("update datasets d join dataset_versions v on v.dataset_id=d.id set d.status='READY' where v.id=?",task);}
  else db.update("update training_runs set status='SUCCEEDED',progress=100,finished_at=now(),version=version+1 where id=? and status in ('PREPARING','RUNNING','EVALUATING','REGISTERING')",task);
 }
 public void failed(long task,Map<String,Object> b){if(!first(b))return;String type=String.valueOf(b.get("resourceType"));String message=String.valueOf(b.get("errorMessage"));
  if("DATASET_VERSION".equals(type))db.update("update dataset_versions set validation_status='INVALID',validation_report_json=? where id=?",js(b),task);
  else if("DEPLOYMENT".equals(type))db.update("update model_deployments set status='FAILED',error_message=? where id=?",message,task);
  else if("EVALUATION".equals(type))db.update("update evaluation_runs set status='FAILED',error_message=?,finished_at=now() where id=?",message,task);
  else {String status="TrainingCanceled".equals(String.valueOf(b.get("errorCode")))?"CANCELED":"FAILED";db.update("update training_runs set status=?,error_code=?,error_message=?,finished_at=now(),version=version+1 where id=? and status not in ('SUCCEEDED','CANCELED')",status,b.get("errorCode"),message,task);}
 }
 public void progress(long task,Map<String,Object> b){if(!first(b))return;db.update("update training_runs set status='RUNNING',progress=coalesce(?,progress),current_step=coalesce(?,current_step),total_steps=coalesce(?,total_steps),current_epoch=coalesce(?,current_epoch),train_loss=coalesce(?,train_loss),eval_loss=coalesce(?,eval_loss),learning_rate=coalesce(?,learning_rate),version=version+1 where id=? and status in ('PREPARING','RUNNING')",b.get("progress"),b.get("currentStep"),b.get("totalSteps"),b.get("currentEpoch"),b.get("trainLoss"),b.get("evalLoss"),b.get("learningRate"),task);}
 public void metrics(long run,Map<String,Object> b){if(!first(b))return;db.update("update training_runs set metrics_json=?,generated_config_path=?,log_path=? where id=?",js(b.get("metrics")),b.get("generatedConfigPath"),b.get("logPath"),run);
  Object raw=b.get("attempts");if(raw instanceof List<?> attempts)for(Object item:attempts)if(item instanceof Map<?,?> a)db.update("insert into training_attempts(training_run_id,attempt_number,status,config_json,error_code,started_at,finished_at) values(?,?,?, ?,?,from_unixtime(?),from_unixtime(?)) on duplicate key update status=values(status),config_json=values(config_json),error_code=values(error_code),finished_at=values(finished_at)",run,a.get("attempt"),a.get("error")==null?"SUCCEEDED":"FAILED",js(a.get("config")),a.get("error"),a.get("startedAt"),a.get("finishedAt"));
 }
 public void register(long run,Map<String,Object> b){if(!first(b))return;var rows=db.queryForList("select e.user_id,e.base_model,e.finetuning_type from training_runs r join experiments e on e.id=r.experiment_id where r.id=?",run);if(rows.isEmpty())return;var e=rows.get(0);String type=String.valueOf(b.get("artifactType"));Object adapter="ADAPTER".equals(type)?b.get("outputPath"):null;Object merged="FULL_MODEL".equals(type)?b.get("outputPath"):null;db.update("insert into model_artifacts(user_id,training_run_id,name,version,artifact_type,base_model,finetuning_type,adapter_path,merged_model_path,metadata_json,status) values(?,?,?,?,?,?,?,?,?,?,'READY')",e.get("user_id"),run,"run-"+run,"1",type,e.get("base_model"),e.get("finetuning_type"),adapter,merged,js(b));db.update("update training_runs set status='REGISTERING',output_path=?,version=version+1 where id=? and status in ('PREPARING','RUNNING','EVALUATING')",b.get("outputPath"),run);}
 public void deployment(long id,Map<String,Object> b){if(!first(b))return;db.update("update model_deployments set status=?,endpoint_url=?,process_id=?,started_at=case when ?='RUNNING' then now() else started_at end,stopped_at=case when ?='STOPPED' then now() else stopped_at end where id=?",b.get("status"),b.get("endpointUrl"),b.get("processId"),b.get("status"),b.get("status"),id);}
 public void evaluation(long id,Map<String,Object> b){if(!first(b))return;
  db.update("update evaluation_runs set status='SUCCEEDED',summary_json=?,report_path=?,finished_at=now() where id=?",js(b.get("summary")),b.get("reportPath"),id);
  Object raw=b.get("samples");if(raw instanceof List<?> samples)for(Object item:samples)if(item instanceof Map<?,?> sample)
   db.update("insert into evaluation_samples(evaluation_run_id,sample_index,input_text,reference_answer,base_answer,candidate_answer,automatic_metrics_json,judge_result_json,latency_metrics_json) values(?,?,?,?,?,?,?,?,?)",
    id,sample.get("sampleIndex"),sample.get("inputText"),sample.get("referenceAnswer"),sample.get("baseAnswer"),sample.get("candidateAnswer"),js(sample.get("automaticMetrics")),js(sample.get("judgeResult")),js(sample.get("latencyMetrics")));
 }
}
