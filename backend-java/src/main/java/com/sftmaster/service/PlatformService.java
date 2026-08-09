package com.sftmaster.service;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sftmaster.client.InferenceClient;
import com.sftmaster.dto.Requests.*;
import com.sftmaster.enums.TrainingStatus;
import com.sftmaster.exception.BusinessException;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
@Service
public class PlatformService {
 private final JdbcTemplate db; private final TaskQueueService queue; private final TaskOutboxService outbox; private final TrainingConfigValidator validator; private final DeploymentConfigValidator deploymentValidator;
 private final ObjectMapper json; private final InferenceClient inference; private final Path storage;
 public PlatformService(JdbcTemplate db,TaskQueueService queue,TaskOutboxService outbox,TrainingConfigValidator validator,DeploymentConfigValidator deploymentValidator,ObjectMapper json,
   InferenceClient inference,@Value("${sft.storage-root}") String storage){
   this.db=db;this.queue=queue;this.outbox=outbox;this.validator=validator;this.deploymentValidator=deploymentValidator;this.json=json;this.inference=inference;this.storage=Path.of(storage);
 }
 private long insert(String sql,Object... args){
   var key=new org.springframework.jdbc.support.GeneratedKeyHolder();
   db.update(c->{PreparedStatement p=c.prepareStatement(sql,Statement.RETURN_GENERATED_KEYS);for(int i=0;i<args.length;i++)p.setObject(i+1,args[i]);return p;},key);
   return Objects.requireNonNull(key.getKey()).longValue();
 }
 private String js(Object value){try{return json.writeValueAsString(value);}catch(JsonProcessingException e){throw new BusinessException("JSON_ERROR",e.getMessage());}}
 private Map<String,Object> one(String table,long id){
   var rows=db.queryForList("select * from "+table+" where id=?",id);
   if(rows.isEmpty())throw new BusinessException("NOT_FOUND",table+" record not found");
   return rows.get(0);
 }
 public void requireUser(long userId){one("users",userId);}
 public Map<String,Object> createUser(UserCreate r){
   long id=insert("insert into users(username,display_name,email,status) values(?,?,?,'ACTIVE')",r.username(),r.displayName(),r.email());return one("users",id);
 }
 public List<Map<String,Object>> list(String table){return db.queryForList("select * from "+table+" order by id desc");}
 public Map<String,Object> get(String table,long id){return one(table,id);}
 public Map<String,Object> createDataset(long uid,DatasetCreate r){
   requireUser(uid);long id=insert("insert into datasets(user_id,name,description,current_version,status) values(?,?,?,0,'CREATED')",uid,r.name(),r.description());return one("datasets",id);
 }
 @Transactional public Map<String,Object> uploadVersion(long uid,long datasetId,MultipartFile file,String format){
   requireUser(uid);if(!Set.of("ALPACA_JSONL","SHAREGPT_JSON").contains(format))throw new BusinessException("UNSUPPORTED_DATASET_FORMAT","dataFormat must be ALPACA_JSONL or SHAREGPT_JSON");var ds=one("datasets",datasetId);if(((Number)ds.get("user_id")).longValue()!=uid)throw new BusinessException("FORBIDDEN","dataset belongs to another user");
   ds=db.queryForMap("select * from datasets where id=? for update",datasetId);
   int version=((Number)ds.get("current_version")).intValue()+1;
   try{
    Path dir=storage.resolve("datasets").resolve(String.valueOf(datasetId)).resolve("v"+version);Files.createDirectories(dir);
    String safe=Path.of(Optional.ofNullable(file.getOriginalFilename()).orElse("upload.json")).getFileName().toString();
    Path target=dir.resolve(safe);file.transferTo(target);
    long id=insert("insert into dataset_versions(dataset_id,version_number,original_filename,file_path,data_format,validation_status) values(?,?,?,?,?,'QUEUED')",
      datasetId,version,safe,target.toString(),format);
    db.update("update datasets set current_version=?,status='VALIDATING' where id=?",version,datasetId);
    outbox.enqueue(id,"VALIDATE_DATASET",id,js(Map.of("filePath",target.toString())));return one("dataset_versions",id);
   }catch(Exception e){throw new BusinessException("FILE_SAVE_ERROR",e.getMessage());}
 }
 public List<Map<String,Object>> datasetVersions(long id){return db.queryForList("select * from dataset_versions where dataset_id=? order by version_number",id);}
 public Map<String,Object> createExperiment(long uid,ExperimentCreate r){
   requireUser(uid);validator.validate(r.finetuningType(),r.trainingConfig());var version=one("dataset_versions",r.datasetVersionId());var dataset=one("datasets",((Number)version.get("dataset_id")).longValue());if(((Number)dataset.get("user_id")).longValue()!=uid)throw new BusinessException("FORBIDDEN","dataset version belongs to another user");
   long id=insert("insert into experiments(user_id,name,description,base_model,dataset_version_id,finetuning_type,training_config_json,evaluation_config_json,status) values(?,?,?,?,?,?,?,?, 'CREATED')",
    uid,r.name(),r.description(),r.baseModel(),r.datasetVersionId(),r.finetuningType(),js(r.trainingConfig()),r.evaluationConfigJson());return one("experiments",id);
 }
 @Transactional public Map<String,Object> createTrainingRun(long uid,long experimentId,String idempotencyKey){
   requireUser(uid);var exp=one("experiments",experimentId);if(((Number)exp.get("user_id")).longValue()!=uid)throw new BusinessException("FORBIDDEN","experiment belongs to another user");
   if(idempotencyKey==null||idempotencyKey.isBlank()||idempotencyKey.length()>128)throw new BusinessException("INVALID_IDEMPOTENCY_KEY","Idempotency-Key must contain 1-128 characters");
   var existing=db.queryForList("select * from training_runs where experiment_id=? and idempotency_key=?",experimentId,idempotencyKey);if(!existing.isEmpty())return existing.get(0);
   db.queryForObject("select id from experiments where id=? for update",Long.class,experimentId);existing=db.queryForList("select * from training_runs where experiment_id=? and idempotency_key=?",experimentId,idempotencyKey);if(!existing.isEmpty())return existing.get(0);int number=db.queryForObject("select count(*) from training_runs where experiment_id=?",Integer.class,experimentId)+1;
   long id=insert("insert into training_runs(experiment_id,run_number,idempotency_key,status,progress,attempt_count,version) values(?,?,?,'QUEUED',0,0,0)",experimentId,number,idempotencyKey);
   Map<String,Object> config=new LinkedHashMap<>(jsonMap(exp.get("training_config_json")));
   var version=one("dataset_versions",((Number)exp.get("dataset_version_id")).longValue());
   if(!"VALID".equals(version.get("validation_status")))throw new BusinessException("DATASET_NOT_VALID","dataset version must be valid before training");
   config.put("modelNameOrPath",exp.get("base_model"));config.put("dataset",version.get("normalized_file_path"));
   config.put("finetuningType",exp.get("finetuning_type"));
   config.put("outputDir",storage.resolve("models").resolve("run-"+id).toString());
   String payload=js(Map.of("trainingConfig",config));outbox.enqueue(id,"TRAIN",id,payload);return one("training_runs",id);
 }
 @SuppressWarnings("unchecked") private Map<String,Object> jsonMap(Object value){try{return json.readValue(String.valueOf(value),Map.class);}catch(Exception e){return Map.of();}}
 @Transactional public Map<String,Object> cancel(long id){
   var run=one("training_runs",id);TrainingStatus status=TrainingStatus.valueOf(String.valueOf(run.get("status")));
   if(!status.canTransitionTo(TrainingStatus.CANCEL_REQUESTED))throw new BusinessException("INVALID_STATE","run cannot be canceled from "+status);
   int changed=db.update("update training_runs set status='CANCEL_REQUESTED',version=version+1 where id=? and status=? and version=?",id,status.name(),run.get("version"));if(changed!=1)throw new BusinessException("CONCURRENT_UPDATE","training state changed concurrently");queue.requestCancel(id);outbox.enqueue(id,"CANCEL_TRAINING",id,"{}");return one("training_runs",id);
 }
 public Object progress(long id){Object live=queue.progress(id);return live instanceof Map<?,?> m&&!m.isEmpty()?live:one("training_runs",id);}
 @Transactional public Map<String,Object> deploy(long modelId,DeploymentCreate r){
   one("model_artifacts",modelId);deploymentValidator.validate(r.backendType(),r.config());if(!db.queryForList("select id from model_deployments where deployment_name=? and status in ('QUEUED','STARTING','RUNNING')",r.deploymentName()).isEmpty())
    throw new BusinessException("DUPLICATE_DEPLOYMENT","deployment name is already active");
   long id=insert("insert into model_deployments(model_artifact_id,deployment_name,backend_type,status,config_json) values(?,?,?,'QUEUED',?)",modelId,r.deploymentName(),r.backendType(),js(r.config()));
   Map<String,Object> payload=new LinkedHashMap<>();payload.put("backendType",r.backendType());payload.put("config",r.config());
   outbox.enqueue(id,"DEPLOY",id,js(payload));return one("model_deployments",id);
 }
 @Transactional public Map<String,Object> stop(long id){var deployment=one("model_deployments",id);if(!"RUNNING".equals(deployment.get("status")))throw new BusinessException("INVALID_STATE","only a running deployment can be stopped");db.update("update model_deployments set status='STOPPING' where id=?",id);
   Map<String,Object> payload=new LinkedHashMap<>();payload.put("backendType",deployment.get("backend_type"));payload.put("processId",deployment.get("process_id"));payload.put("endpointUrl",deployment.get("endpoint_url"));payload.putAll(jsonMap(deployment.get("config_json")));outbox.enqueue(id,"STOP_DEPLOYMENT",id,js(payload));return one("model_deployments",id);}
 public Map<String,Object> conversation(long uid,ConversationCreate r){
   requireUser(uid);var deployment=one("model_deployments",r.deploymentId());var model=one("model_artifacts",((Number)deployment.get("model_artifact_id")).longValue());if(((Number)model.get("user_id")).longValue()!=uid)throw new BusinessException("FORBIDDEN","deployment belongs to another user");long id=insert("insert into conversations(user_id,deployment_id,title,system_prompt) values(?,?,?,?)",uid,r.deploymentId(),r.title(),r.systemPrompt());return one("conversations",id);
 }
 @SuppressWarnings("unchecked") @Transactional public Map<String,Object> message(long uid,long conversationId,String content){
   requireUser(uid);var c=one("conversations",conversationId);if(((Number)c.get("user_id")).longValue()!=uid)throw new BusinessException("FORBIDDEN","conversation belongs to another user");var d=one("model_deployments",((Number)c.get("deployment_id")).longValue());
   if(!"RUNNING".equals(d.get("status")))throw new BusinessException("DEPLOYMENT_NOT_RUNNING","deployment is not running");
   long userMessage=insert("insert into messages(conversation_id,role,content) values(?,'USER',?)",conversationId,content);
   List<Map<String,String>> history=new ArrayList<>();String system=(String)c.get("system_prompt");if(system!=null&&!system.isBlank())history.add(Map.of("role","system","content",system));
   db.queryForList("select role,content from messages where conversation_id=? order by id",conversationId).forEach(m->history.add(Map.of("role",String.valueOf(m.get("role")).toLowerCase(),"content",String.valueOf(m.get("content")))));
   Map<String,Object> inferenceConfig=new LinkedHashMap<>(jsonMap(d.get("config_json")));inferenceConfig.put("baseUrl",d.get("endpoint_url"));
   long start=System.nanoTime();Map<String,Object> response=inference.chat(inferenceConfig,history);
   var choice=(Map<String,Object>)((List<?>)response.get("choices")).get(0);var msg=(Map<String,Object>)choice.get("message");String answer=String.valueOf(msg.get("content"));
   Map<String,Object> usage=(Map<String,Object>)response.getOrDefault("usage",Map.of());
   long assistant=insert("insert into messages(conversation_id,role,content,model_name,prompt_tokens,completion_tokens,latency_ms) values(?,'ASSISTANT',?,?,?,?,?)",
    conversationId,answer,response.get("model"),usage.get("prompt_tokens"),usage.get("completion_tokens"),(System.nanoTime()-start)/1_000_000);
   return Map.of("userMessageId",userMessage,"assistantMessageId",assistant,"content",answer);
 }
 public List<Map<String,Object>> messages(long id){one("conversations",id);return db.queryForList("select * from messages where conversation_id=? order by id",id);}
 @Transactional public Map<String,Object> evaluate(long uid,EvaluationCreate r){
   requireUser(uid);var base=one("model_deployments",r.baseDeploymentId());var candidate=one("model_deployments",r.candidateDeploymentId());var baseModel=one("model_artifacts",((Number)base.get("model_artifact_id")).longValue());var candidateModel=one("model_artifacts",((Number)candidate.get("model_artifact_id")).longValue());if(((Number)baseModel.get("user_id")).longValue()!=uid||((Number)candidateModel.get("user_id")).longValue()!=uid)throw new BusinessException("FORBIDDEN","deployment belongs to another user");if(!"RUNNING".equals(base.get("status"))||!"RUNNING".equals(candidate.get("status")))throw new BusinessException("DEPLOYMENT_NOT_RUNNING","both deployments must be running");long id=insert("insert into evaluation_runs(user_id,name,base_deployment_id,candidate_deployment_id,dataset_version_id,status,config_json) values(?,?,?,?,?,'QUEUED',?)",
    uid,r.name(),r.baseDeploymentId(),r.candidateDeploymentId(),r.datasetVersionId(),js(r.config()));
   var version=one("dataset_versions",r.datasetVersionId());Map<String,Object> payload=new LinkedHashMap<>();payload.put("config",r.config());payload.put("datasetPath",version.get("normalized_file_path"));payload.put("baseDeployment",inferenceConfig(base));payload.put("candidateDeployment",inferenceConfig(candidate));outbox.enqueue(id,"EVALUATE",id,js(payload));return one("evaluation_runs",id);
 }
 private Map<String,Object> inferenceConfig(Map<String,Object> deployment){Map<String,Object> value=new LinkedHashMap<>(jsonMap(deployment.get("config_json")));value.put("baseUrl",deployment.get("endpoint_url"));return value;}
 public List<Map<String,Object>> samples(long id){return db.queryForList("select * from evaluation_samples where evaluation_run_id=? order by sample_index",id);}
 public Map<String,Object> review(long evaluationId,long sampleId,HumanReview r){
   var sample=one("evaluation_samples",sampleId);if(((Number)sample.get("evaluation_run_id")).longValue()!=evaluationId)throw new BusinessException("NOT_FOUND","sample not in evaluation");
   db.update("update evaluation_samples set human_preference=?,human_score=?,human_comment=? where id=?",r.preference(),r.score(),r.comment(),sampleId);return one("evaluation_samples",sampleId);
 }
}
