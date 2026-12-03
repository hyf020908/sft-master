package com.sftmaster.service;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sftmaster.client.InferenceClient;
import com.sftmaster.dto.Requests.*;
import com.sftmaster.enums.TrainingStatus;
import com.sftmaster.exception.BusinessException;
import java.nio.file.*;
import java.net.URI;
import java.sql.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;
@Service
public class PlatformService {
 private final JdbcTemplate db; private final TaskQueueService queue; private final TaskOutboxService outbox; private final TrainingConfigValidator validator; private final DeploymentConfigValidator deploymentValidator;
 private final ObjectMapper json; private final InferenceClient inference; private final Path storage;
 public PlatformService(JdbcTemplate db,TaskQueueService queue,TaskOutboxService outbox,TrainingConfigValidator validator,DeploymentConfigValidator deploymentValidator,ObjectMapper json,
   InferenceClient inference,@Value("${sft.storage-root}") String storage){
   this.db=db;this.queue=queue;this.outbox=outbox;this.validator=validator;this.deploymentValidator=deploymentValidator;this.json=json;this.inference=inference;this.storage=Path.of(storage).toAbsolutePath().normalize();
 }
 private long insert(String sql,Object... args){
   var key=new org.springframework.jdbc.support.GeneratedKeyHolder();
   db.update(c->{PreparedStatement p=c.prepareStatement(sql,new String[]{"id"});for(int i=0;i<args.length;i++)p.setObject(i+1,args[i]);return p;},key);
   return Objects.requireNonNull(key.getKey()).longValue();
 }
 private String js(Object value){try{return json.writeValueAsString(value);}catch(JsonProcessingException e){throw new BusinessException("JSON_ERROR",e.getMessage());}}
 public static String ownerColumn(String table){
   return switch(table){
     case "users" -> "id";
     case "dataset_versions" -> "(select d.user_id from datasets d where d.id=dataset_versions.dataset_id)";
     case "model_deployments" -> "(select m.user_id from model_artifacts m where m.id=model_deployments.model_artifact_id)";
     case "training_runs" -> "(select e.user_id from experiments e where e.id=training_runs.experiment_id)";
     case "evaluation_samples" -> "(select e.user_id from evaluation_runs e where e.id=evaluation_samples.evaluation_run_id)";
     default -> "user_id";
   };
 }
 private Map<String,Object> one(String table,long id){
   Long owner=com.sftmaster.config.WorkspaceFilter.owner();
   var rows=owner==null?db.queryForList("select * from "+table+" where id=?",id):db.queryForList("select * from "+table+" where id=? and "+ownerColumn(table)+"=?",id,owner);
   if(rows.isEmpty())throw new BusinessException("NOT_FOUND",table+" record not found");
   return rows.get(0);
 }
 private Map<String,Object> locked(String table,long id){
   if(com.sftmaster.config.WorkspaceFilter.owner()!=null)one(table,id);
   var rows=db.queryForList("select * from "+table+" where id=? for update",id);
   if(rows.isEmpty())throw new BusinessException("NOT_FOUND",table+" record not found");
   return rows.get(0);
 }
 public void requireUser(long userId){one("users",userId);}
 public Map<String,Object> createUser(UserCreate r){
   if(com.sftmaster.config.WorkspaceFilter.owner()!=null)throw new BusinessException("FORBIDDEN","workspace accounts must be provisioned by an administrator");
   long id=insert("insert into users(username,display_name,email,status) values(?,?,?,'ACTIVE')",r.username(),r.displayName(),r.email());return one("users",id);
 }
 public List<Map<String,Object>> list(String table){Long owner=com.sftmaster.config.WorkspaceFilter.owner();if(owner!=null)return db.queryForList("select * from "+table+" where "+ownerColumn(table)+"=? order by id desc",owner);return db.queryForList("select * from "+table+" order by id desc");}
 public Map<String,Object> get(String table,long id){return one(table,id);}
 public Map<String,Object> createDataset(long uid,DatasetCreate r){
   requireUser(uid);long id=insert("insert into datasets(user_id,name,description,current_version,status) values(?,?,?,0,'CREATED')",uid,r.name(),r.description());return one("datasets",id);
 }
 @Transactional public Map<String,Object> uploadVersion(long uid,long datasetId,MultipartFile file,String format){
   requireUser(uid);if(!Set.of("ALPACA_JSONL","SHAREGPT_JSON","ALPACA_SPLIT","SHAREGPT_SPLIT","PREFERENCE_JSONL").contains(format))throw new BusinessException("UNSUPPORTED_DATASET_FORMAT","unknown upload format");var ds=locked("datasets",datasetId);if(((Number)ds.get("user_id")).longValue()!=uid)throw new BusinessException("FORBIDDEN","dataset belongs to another user");
   int version=((Number)ds.get("current_version")).intValue()+1;
   try{
    Path dir=storage.resolve("datasets").resolve(String.valueOf(datasetId)).resolve("v"+version);Files.createDirectories(dir);
    String safe=Path.of(Optional.ofNullable(file.getOriginalFilename()).orElse("upload.json")).getFileName().toString();
    Path target=Files.createTempFile(dir,"upload-",format.startsWith("SHAREGPT")?".json":".jsonl");
    if(TransactionSynchronizationManager.isSynchronizationActive())TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization(){
     @Override public void afterCompletion(int status){if(status!=STATUS_COMMITTED)removeUpload(target);}
    });
    try(var input=file.getInputStream()){Files.copy(input,target,StandardCopyOption.REPLACE_EXISTING);}
    long id=insert("insert into dataset_versions(dataset_id,version_number,original_filename,file_path,data_format,validation_status) values(?,?,?,?,?,'QUEUED')",
      datasetId,version,safe,target.toString(),format);
    db.update("update datasets set current_version=?,status='VALIDATING' where id=?",version,datasetId);
    outbox.enqueue(id,"VALIDATE_DATASET",id,js(Map.of("filePath",target.toString(),"split",format.endsWith("_SPLIT"),"preference",format.equals("PREFERENCE_JSONL"))));return one("dataset_versions",id);
   }catch(java.io.IOException e){throw new BusinessException("FILE_SAVE_ERROR",e.getMessage());}
 }
 // Rollback callbacks run after row locks are released. Never remove a shared version directory:
 // a retry may already be writing a different file in that directory.
 private void removeUpload(Path target){try{Files.deleteIfExists(target);}catch(java.io.IOException ignored){}}
 public List<Map<String,Object>> datasetVersions(long id){one("datasets",id);return db.queryForList("select * from dataset_versions where dataset_id=? order by version_number",id);}
 public Map<String,Object> createExperiment(long uid,ExperimentCreate r){
   requireUser(uid);validator.validate(r.finetuningType(),r.trainingConfig());var version=one("dataset_versions",r.datasetVersionId());var dataset=one("datasets",((Number)version.get("dataset_id")).longValue());if(((Number)dataset.get("user_id")).longValue()!=uid)throw new BusinessException("FORBIDDEN","dataset version belongs to another user");
   long id=insert("insert into experiments(user_id,name,description,base_model,dataset_version_id,finetuning_type,training_config_json,evaluation_config_json,status) values(?,?,?,?,?,?,?,?, 'CREATED')",
    uid,r.name(),r.description(),r.baseModel(),r.datasetVersionId(),r.finetuningType(),js(r.trainingConfig()),r.evaluationConfigJson());return one("experiments",id);
 }
 @Transactional public Map<String,Object> createTrainingRun(long uid,long experimentId,String idempotencyKey){
   requireUser(uid);var exp=locked("experiments",experimentId);if(((Number)exp.get("user_id")).longValue()!=uid)throw new BusinessException("FORBIDDEN","experiment belongs to another user");
   if(idempotencyKey==null||idempotencyKey.isBlank()||idempotencyKey.length()>128)throw new BusinessException("INVALID_IDEMPOTENCY_KEY","Idempotency-Key must contain 1-128 characters");
   // Locking reads see the latest commit even if requireUser established an older MySQL RR snapshot.
   var existing=db.queryForList("select * from training_runs where experiment_id=? and idempotency_key=? for update",experimentId,idempotencyKey);if(!existing.isEmpty())return existing.get(0);
   var latest=db.queryForList("select run_number from training_runs where experiment_id=? order by run_number desc limit 1 for update",experimentId);
   int number=latest.isEmpty()?1:Math.addExact(((Number)latest.get(0).get("run_number")).intValue(),1);
   long id=insert("insert into training_runs(experiment_id,run_number,idempotency_key,status,progress,attempt_count,version) values(?,?,?,'QUEUED',0,0,0)",experimentId,number,idempotencyKey);
   Map<String,Object> config=new LinkedHashMap<>(jsonMap(exp.get("training_config_json")));
   var version=locked("dataset_versions",((Number)exp.get("dataset_version_id")).longValue());
   if(!"VALID".equals(version.get("validation_status")))throw new BusinessException("DATASET_NOT_VALID","dataset version must be valid before training");
   config.put("modelNameOrPath",exp.get("base_model"));config.put("dataset",version.get("normalized_file_path"));
   if(config.get("deviceCount")==null)config.put("deviceCount",1);
   config.put("stage","PREFERENCE_JSONL".equals(version.get("data_format"))?"dpo":"sft");
   config.put("finetuningType",exp.get("finetuning_type"));
   config.put("outputDir",storage.resolve("models").resolve("run-"+id).toString());
   String payload=js(Map.of("trainingConfig",config));outbox.enqueue(id,"TRAIN",id,payload);return one("training_runs",id);
 }
 @SuppressWarnings("unchecked") private Map<String,Object> jsonMap(Object value){try{return json.readValue(String.valueOf(value),Map.class);}catch(Exception e){return Map.of();}}
 @Transactional public Map<String,Object> cancel(long id){
   var run=locked("training_runs",id);TrainingStatus status=TrainingStatus.valueOf(String.valueOf(run.get("status")));
   if(status==TrainingStatus.CANCEL_REQUESTED||status==TrainingStatus.CANCELED)return run;
   if(!status.canTransitionTo(TrainingStatus.CANCEL_REQUESTED))throw new BusinessException("INVALID_STATE","run cannot be canceled from "+status);
   int changed=db.update("update training_runs set status='CANCEL_REQUESTED',version=version+1 where id=? and status=? and version=?",id,status.name(),run.get("version"));if(changed!=1)throw new BusinessException("CONCURRENT_UPDATE","training state changed concurrently");outbox.enqueue(id,"CANCEL_TRAINING",id,"{}");return one("training_runs",id);
 }
 public Object progress(long id){return one("training_runs",id);}
 @Transactional public Map<String,Object> deploy(long modelId,DeploymentCreate r){
   one("model_artifacts",modelId);deploymentValidator.validate(r.backendType(),r.config());
   var config=new LinkedHashMap<String,Object>(r.config());
   String baseUrl=normalizedBaseUrl(String.valueOf(config.get("baseUrl")));config.put("baseUrl",baseUrl);
   String managedEndpoint="EXTERNAL_OPENAI_COMPATIBLE".equals(r.backendType())?null:managedEndpoint(baseUrl);
   long id;
   try{id=insert("insert into model_deployments(model_artifact_id,deployment_name,backend_type,managed_endpoint,status,config_json) values(?,?,?,?,'QUEUED',?)",modelId,r.deploymentName(),r.backendType(),managedEndpoint,js(config));}
   catch(DuplicateKeyException e){var conflict=new BusinessException("DUPLICATE_DEPLOYMENT","deployment name or managed endpoint is already active");conflict.initCause(e);throw conflict;}
   Map<String,Object> payload=new LinkedHashMap<>();payload.put("backendType",r.backendType());payload.put("config",config);
   outbox.enqueue(id,"DEPLOY",id,js(payload));return one("model_deployments",id);
 }
 private String normalizedBaseUrl(String baseUrl){
   var uri=URI.create(baseUrl.strip());
   String path=Optional.ofNullable(uri.getRawPath()).orElse("").replaceAll("/+$","");
   return uri.getScheme()+"://"+uri.getRawAuthority()+path+
    (uri.getRawQuery()==null?"":"?"+uri.getRawQuery())+(uri.getRawFragment()==null?"":"#"+uri.getRawFragment());
 }
 private String managedEndpoint(String baseUrl){
   var uri=URI.create(baseUrl);String host=uri.getHost().toLowerCase(Locale.ROOT).replaceAll("\\.+$","");
   int port=uri.getPort();if(port<0)port="https".equalsIgnoreCase(uri.getScheme())?443:80;
   // Paths and scheme aliases cannot make two processes own the same TCP endpoint.
   return host+":"+port;
 }
 @Transactional public Map<String,Object> restart(long id){
   var previous=locked("model_deployments",id);
   if(!"STOPPED".equals(previous.get("status")))throw new BusinessException("INVALID_STATE","stop the deployment before restarting");
   return deploy(((Number)previous.get("model_artifact_id")).longValue(), new DeploymentCreate(
     previous.get("deployment_name").toString(), previous.get("backend_type").toString(),jsonMap(previous.get("config_json"))));
 }
 @Transactional public Map<String,Object> stop(long id){
   var deployment=locked("model_deployments",id);
   if(Set.of("STOPPING","STOPPED").contains(deployment.get("status")))return deployment;
   if(!"RUNNING".equals(deployment.get("status")))throw new BusinessException("INVALID_STATE","only a running deployment can be stopped");
   if(!"EXTERNAL_OPENAI_COMPATIBLE".equals(deployment.get("backend_type"))&&deployment.get("worker_id")==null)throw new BusinessException("DEPLOYMENT_OWNER_UNKNOWN","managed deployment has no recorded worker owner");
   if(db.update("update model_deployments set status='STOPPING' where id=? and status='RUNNING'",id)!=1)throw new BusinessException("CONCURRENT_UPDATE","deployment state changed concurrently");
   Map<String,Object> payload=new LinkedHashMap<>(jsonMap(deployment.get("config_json")));payload.put("backendType",deployment.get("backend_type"));payload.put("processId",deployment.get("process_id"));payload.put("endpointUrl",deployment.get("endpoint_url"));payload.put("targetWorkerId",deployment.get("worker_id"));payload.put("expectedExecutionToken",deployment.get("execution_token"));outbox.enqueue(id,"STOP_DEPLOYMENT",id,js(payload));return one("model_deployments",id);}
 public Map<String,Object> conversation(long uid,ConversationCreate r){
   requireUser(uid);var deployment=one("model_deployments",r.deploymentId());var model=one("model_artifacts",((Number)deployment.get("model_artifact_id")).longValue());if(((Number)model.get("user_id")).longValue()!=uid)throw new BusinessException("FORBIDDEN","deployment belongs to another user");long id=insert("insert into conversations(user_id,deployment_id,title,system_prompt) values(?,?,?,?)",uid,r.deploymentId(),r.title(),r.systemPrompt());return one("conversations",id);
 }
 @SuppressWarnings("unchecked") @Transactional(isolation=Isolation.READ_COMMITTED,timeout=120) public Map<String,Object> message(long uid,long conversationId,String content){
   // A database row lock serializes turns across JVMs as well as threads.
   var c=locked("conversations",conversationId);requireUser(uid);if(((Number)c.get("user_id")).longValue()!=uid)throw new BusinessException("FORBIDDEN","conversation belongs to another user");var d=one("model_deployments",((Number)c.get("deployment_id")).longValue());
   if(!"RUNNING".equals(d.get("status")))throw new BusinessException("DEPLOYMENT_NOT_RUNNING","deployment is not running");
   long userMessage=insert("insert into messages(conversation_id,role,content) values(?,'USER',?)",conversationId,content);
   List<Map<String,String>> history=new ArrayList<>();String system=(String)c.get("system_prompt");if(system!=null&&!system.isBlank())history.add(Map.of("role","system","content",system));
   db.queryForList("select role,content from messages where conversation_id=? order by id",conversationId).forEach(m->history.add(Map.of("role",String.valueOf(m.get("role")).toLowerCase(Locale.ROOT),"content",String.valueOf(m.get("content")))));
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
   requireUser(uid);var deployments=new HashMap<Long,Map<String,Object>>();
   // Consistent lock ordering prevents reversed base/candidate requests from deadlocking.
   for(long deploymentId:new TreeSet<>(List.of(r.baseDeploymentId(),r.candidateDeploymentId())))deployments.put(deploymentId,locked("model_deployments",deploymentId));
   var base=deployments.get(r.baseDeploymentId());var candidate=deployments.get(r.candidateDeploymentId());var baseModel=one("model_artifacts",((Number)base.get("model_artifact_id")).longValue());var candidateModel=one("model_artifacts",((Number)candidate.get("model_artifact_id")).longValue());if(((Number)baseModel.get("user_id")).longValue()!=uid||((Number)candidateModel.get("user_id")).longValue()!=uid)throw new BusinessException("FORBIDDEN","deployment belongs to another user");if(!"RUNNING".equals(base.get("status"))||!"RUNNING".equals(candidate.get("status")))throw new BusinessException("DEPLOYMENT_NOT_RUNNING","both deployments must be running");
   var version=locked("dataset_versions",r.datasetVersionId());var dataset=one("datasets",((Number)version.get("dataset_id")).longValue());if(((Number)dataset.get("user_id")).longValue()!=uid)throw new BusinessException("FORBIDDEN","dataset version belongs to another user");
   if(!"VALID".equals(version.get("validation_status"))||version.get("normalized_file_path")==null||String.valueOf(version.get("normalized_file_path")).isBlank())throw new BusinessException("DATASET_NOT_VALID","dataset version must be valid before evaluation");
   long id=insert("insert into evaluation_runs(user_id,name,base_deployment_id,candidate_deployment_id,dataset_version_id,status,config_json) values(?,?,?,?,?,'QUEUED',?)",
    uid,r.name(),r.baseDeploymentId(),r.candidateDeploymentId(),r.datasetVersionId(),js(r.config()));
   Map<String,Object> payload=new LinkedHashMap<>();payload.put("config",r.config());Path evaluationPath=Path.of(String.valueOf(version.get("normalized_file_path")));
   if("PREFERENCE_JSONL".equals(version.get("data_format")))throw new BusinessException("INVALID_DATASET","evaluation needs reference answers");
   if(String.valueOf(version.get("data_format")).endsWith("_SPLIT"))evaluationPath=evaluationPath.resolveSibling("test.jsonl");
   payload.put("datasetPath",evaluationPath.toString());payload.put("baseDeployment",inferenceConfig(base));payload.put("candidateDeployment",inferenceConfig(candidate));outbox.enqueue(id,"EVALUATE",id,js(payload));return one("evaluation_runs",id);
 }
 private Map<String,Object> inferenceConfig(Map<String,Object> deployment){Map<String,Object> value=new LinkedHashMap<>(jsonMap(deployment.get("config_json")));value.put("baseUrl",deployment.get("endpoint_url"));return value;}
 public List<Map<String,Object>> samples(long id){one("evaluation_runs",id);return db.queryForList("select * from evaluation_samples where evaluation_run_id=? order by sample_index",id);}
 public Map<String,Object> review(long evaluationId,long sampleId,HumanReview r){
   var sample=one("evaluation_samples",sampleId);if(((Number)sample.get("evaluation_run_id")).longValue()!=evaluationId)throw new BusinessException("NOT_FOUND","sample not in evaluation");
   db.update("update evaluation_samples set human_preference=?,human_score=?,human_comment=? where id=?",r.preference(),r.score(),r.comment(),sampleId);return one("evaluation_samples",sampleId);
 }
}
