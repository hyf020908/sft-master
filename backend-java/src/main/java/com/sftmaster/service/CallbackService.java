package com.sftmaster.service;
import com.fasterxml.jackson.databind.ObjectMapper;import com.sftmaster.exception.BusinessException;
import java.time.Duration;import java.util.*;import org.springframework.data.redis.core.StringRedisTemplate;import org.springframework.jdbc.core.JdbcTemplate;import org.springframework.stereotype.Service;
@Service
public class CallbackService {
 private final JdbcTemplate db;private final StringRedisTemplate redis;private final ObjectMapper json;
 public CallbackService(JdbcTemplate db,StringRedisTemplate redis,ObjectMapper json){this.db=db;this.redis=redis;this.json=json;}
 private boolean first(Map<String,Object> body){String id=String.valueOf(body.get("eventId"));if(id==null||"null".equals(id))throw new BusinessException("MISSING_EVENT_ID","eventId is required");return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent("sft:callback:"+id,"1",Duration.ofDays(1)));}
 private String js(Object v){try{return json.writeValueAsString(v);}catch(Exception e){return "{}";}}
 public void completed(long task,Map<String,Object> b){if(!first(b))return;
  if(b.containsKey("normalizedFilePath")) db.update("update dataset_versions set validation_status='VALID',normalized_file_path=?,sample_count=?,validation_report_json=? where id=?",b.get("normalizedFilePath"),b.get("sampleCount"),js(b),task);
  else db.update("update training_runs set status='SUCCEEDED',progress=100,finished_at=now() where id=?",task);
 }
 public void failed(long task,Map<String,Object> b){if(!first(b))return;db.update("update training_runs set status='FAILED',error_message=?,finished_at=now() where id=?",b.get("errorMessage"),task);}
 public void progress(long task,Map<String,Object> b){if(!first(b))return;db.update("update training_runs set progress=?,current_step=?,total_steps=? where id=?",b.getOrDefault("progress",0),b.get("currentStep"),b.get("totalSteps"),task);}
 public void metrics(long run,Map<String,Object> b){if(!first(b))return;db.update("update training_runs set metrics_json=? where id=?",js(b),run);}
 public void register(long run,Map<String,Object> b){if(!first(b))return;var rows=db.queryForList("select e.user_id,e.base_model,e.finetuning_type from training_runs r join experiments e on e.id=r.experiment_id where r.id=?",run);if(rows.isEmpty())return;var e=rows.get(0);db.update("insert into model_artifacts(user_id,training_run_id,name,version,artifact_type,base_model,finetuning_type,adapter_path,metadata_json,status) values(?,?,?,? ,?,?,?,?,?,'READY')",e.get("user_id"),run,"run-"+run,"1",b.getOrDefault("artifactType","MOCK_MODEL"),e.get("base_model"),e.get("finetuning_type"),b.get("outputPath"),js(b));}
 public void deployment(long id,Map<String,Object> b){if(!first(b))return;db.update("update model_deployments set status=?,endpoint_url=?,started_at=case when ?='RUNNING' then now() else started_at end,stopped_at=case when ?='STOPPED' then now() else stopped_at end where id=?",b.get("status"),b.get("endpointUrl"),b.get("status"),b.get("status"),id);}
 public void evaluation(long id,Map<String,Object> b){if(!first(b))return;
  db.update("update evaluation_runs set status='SUCCEEDED',summary_json=?,report_path=?,finished_at=now() where id=?",js(b.get("summary")),b.get("reportPath"),id);
  Object raw=b.get("samples");if(raw instanceof List<?> samples)for(Object item:samples)if(item instanceof Map<?,?> sample)
   db.update("insert into evaluation_samples(evaluation_run_id,sample_index,input_text,reference_answer,base_answer,candidate_answer,automatic_metrics_json,latency_metrics_json) values(?,?,?,?,?,?,?,?)",
    id,sample.get("sampleIndex"),sample.get("inputText"),sample.get("referenceAnswer"),sample.get("baseAnswer"),sample.get("candidateAnswer"),js(sample.get("automaticMetrics")),js(sample.get("latencyMetrics")));
 }
}
