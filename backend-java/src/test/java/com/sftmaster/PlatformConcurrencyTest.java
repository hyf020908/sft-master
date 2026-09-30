package com.sftmaster;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sftmaster.client.InferenceClient;
import com.sftmaster.dto.Requests.*;
import com.sftmaster.exception.BusinessException;
import com.sftmaster.service.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Real relational transactions and competing threads; Redis and inference are external substitutes. */
class PlatformConcurrencyTest {
 @TempDir Path storage;
 JdbcTemplate db;
 TransactionTemplate tx;
 TaskQueueService queue;
 TaskOutboxService outbox;
 InferenceClient inference;
 PlatformService service;

 @BeforeEach void setup() throws Exception {
  var datasource=new JdbcDataSource();
  datasource.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
  initialize(datasource,false);
 }
 void initialize(DataSource datasource,boolean mysql) throws Exception {
  db=new JdbcTemplate(datasource);
  String schema=Files.readString(Path.of("../deploy/mysql/init.sql"))
    .replaceAll("(?m)^CREATE DATABASE[^;]+;\\s*","").replace("USE sft_master;","");
  if(!mysql)schema=schema.replace(" COLLATE utf8mb4_bin","").replace(" STORED","");
  new ResourceDatabasePopulator(new ByteArrayResource(schema.getBytes(StandardCharsets.UTF_8))).execute(datasource);
  tx=new TransactionTemplate(new DataSourceTransactionManager(datasource));
  // H2 RR aborts a waiter whose snapshot predates a row update; MySQL's locking reads see that update.
  tx.setIsolationLevel(mysql?TransactionDefinition.ISOLATION_REPEATABLE_READ:TransactionDefinition.ISOLATION_READ_COMMITTED);
  queue=mock(TaskQueueService.class);inference=mock(InferenceClient.class);outbox=new TaskOutboxService(db);
  service=createService(outbox);
  db.update("insert into users(id,username,display_name,status) values(1,'owner','owner','ACTIVE'),(2,'other','other','ACTIVE')");
  db.update("insert into datasets(id,user_id,name,current_version,status) values(1,1,'dataset',1,'READY'),(2,2,'other',1,'READY')");
  db.update("insert into dataset_versions(id,dataset_id,version_number,original_filename,file_path,normalized_file_path,data_format,validation_status) values(1,1,1,'data.json','/data.json','/normalized.json','ALPACA_JSONL','VALID'),(2,2,1,'data.json','/data.json','/other.json','ALPACA_JSONL','VALID')");
  db.update("insert into experiments(id,user_id,name,base_model,dataset_version_id,finetuning_type,training_config_json,status) values(1,1,'experiment','base',1,'LORA','{}','CREATED')");
  db.update("insert into model_artifacts(id,user_id,name,version,artifact_type,status) values(1,1,'model','1','FULL_MODEL','READY'),(2,1,'model','2','FULL_MODEL','READY')");
  db.update("insert into model_deployments(id,model_artifact_id,deployment_name,backend_type,endpoint_url,status,config_json) values(1,1,'base','EXTERNAL_OPENAI_COMPATIBLE','http://localhost:8000/v1','RUNNING','{}'),(2,2,'candidate','EXTERNAL_OPENAI_COMPATIBLE','http://localhost:8001/v1','RUNNING','{}')");
  db.update("insert into conversations(id,user_id,deployment_id,title,system_prompt) values(1,1,1,'first','system'),(2,1,1,'second',null)");
 }
 @AfterEach void closeDatabase(){db.execute("SHUTDOWN");}
 PlatformService createService(TaskOutboxService events){return new PlatformService(db,queue,events,new TrainingConfigValidator(),new DeploymentConfigValidator(),new ObjectMapper(),inference,storage.toString());}
 <T> T transaction(Supplier<T> action){return tx.execute(status->action.get());}
 long number(Map<String,Object> row,String key){return ((Number)row.get(key)).longValue();}
 long count(String table){return db.queryForObject("select count(*) from "+table,Long.class);}
 long outboxCount(String type){return db.queryForObject("select count(*) from task_outbox where task_type=?",Long.class,type);}
 <T> List<T> concurrent(int count,IntFunction<T> action) throws Exception {
  ExecutorService executor=Executors.newFixedThreadPool(count);
  CountDownLatch ready=new CountDownLatch(count),start=new CountDownLatch(1);
  try {
   List<Future<T>> futures=new ArrayList<>();
   for(int i=0;i<count;i++){int index=i;futures.add(executor.submit(()->{ready.countDown();assertTrue(start.await(5,TimeUnit.SECONDS));return action.apply(index);}));}
   assertTrue(ready.await(5,TimeUnit.SECONDS));start.countDown();
   List<T> results=new ArrayList<>();for(var future:futures)results.add(future.get(20,TimeUnit.SECONDS));return results;
  } finally {start.countDown();executor.shutdownNow();assertTrue(executor.awaitTermination(5,TimeUnit.SECONDS));}
 }
 Map<String,Object> answer(List<Map<String,String>> history){String content=history.get(history.size()-1).get("content");return Map.of("choices",List.of(Map.of("message",Map.of("content","reply:"+content))),"model","model","usage",Map.of("prompt_tokens",1,"completion_tokens",2));}

 @Test void competingIdempotencyRequestsReturnOneRunAndOneEvent() throws Exception {
  var runs=concurrent(16,i->transaction(()->service.createTrainingRun(1,1,"same-key")));
  assertEquals(1,runs.stream().map(r->number(r,"id")).distinct().count());
  assertEquals(1,count("training_runs"));assertEquals(1,outboxCount("TRAIN"));
 }
 @Test void distinctRequestsAllocateUniqueSequentialRunNumbers() throws Exception {
  var runs=concurrent(12,i->transaction(()->service.createTrainingRun(1,1,"key-"+i)));
  assertEquals(12,runs.stream().map(r->number(r,"run_number")).distinct().count());
  assertEquals(12,db.queryForObject("select max(run_number) from training_runs",Integer.class));assertEquals(12,outboxCount("TRAIN"));
 }
 @Test void runNumbersRemainValidWhenEarlierRunsAreMissing(){
  db.update("insert into training_runs(experiment_id,run_number,idempotency_key,status) values(1,2,'old-2','FAILED'),(1,5,'old-5','FAILED')");
  assertEquals(6,number(transaction(()->service.createTrainingRun(1,1,"next")),"run_number"));
 }
 @Test void repeatedCancellationEnqueuesExactlyOneCommandWithoutPrecommitRedisWrites() throws Exception {
  long run=number(transaction(()->service.createTrainingRun(1,1,"run")),"id");
  var results=concurrent(12,i->transaction(()->service.cancel(run)));
  assertTrue(results.stream().allMatch(r->"CANCEL_REQUESTED".equals(r.get("status"))));
  assertEquals(1,outboxCount("CANCEL_TRAINING"));verifyNoInteractions(queue);
 }
 @Test void staleRedisProgressCannotHideCommittedTerminalState(){
  long run=number(transaction(()->service.createTrainingRun(1,1,"run")),"id");
  db.update("update training_runs set status='SUCCEEDED',progress=100 where id=?",run);
  when(queue.progress(run)).thenReturn(Map.of("status","RUNNING","progress","12"));
  @SuppressWarnings("unchecked") var progress=(Map<String,Object>)service.progress(run);
  assertEquals("SUCCEEDED",progress.get("status"));assertEquals(100,((Number)progress.get("progress")).intValue());verifyNoInteractions(queue);
 }
 @Test void committedProgressRemainsAvailableWhenRedisIsDown(){
  long run=number(transaction(()->service.createTrainingRun(1,1,"run")),"id");
  when(queue.progress(run)).thenThrow(new IllegalStateException("redis unavailable"));
  @SuppressWarnings("unchecked") var progress=(Map<String,Object>)assertDoesNotThrow(()->service.progress(run));
  assertEquals("QUEUED",progress.get("status"));verifyNoInteractions(queue);
 }
 @Test void rollbackDoesNotLeakCancellation(){
  long run=number(transaction(()->service.createTrainingRun(1,1,"run")),"id");
  TaskOutboxService failedEvents=mock(TaskOutboxService.class);when(failedEvents.enqueue(anyLong(),anyString(),anyLong(),anyString())).thenThrow(new IllegalStateException("outbox failed"));
  var failing=createService(failedEvents);
  assertThrows(IllegalStateException.class,()->transaction(()->failing.cancel(run)));
  assertEquals("QUEUED",service.get("training_runs",run).get("status"));verifyNoInteractions(queue);
 }
 @Test void deploymentNameConstraintArbitratesAcrossModelsAndRetainsStoppingNames() throws Exception {
  DeploymentCreate request=new DeploymentCreate("shared","EXTERNAL_OPENAI_COMPATIBLE",Map.of("baseUrl","http://localhost:9000/v1","modelName","model"));
  var results=concurrent(12,i->{try{return transaction(()->service.deploy(i%2+1,request));}catch(BusinessException e){assertEquals("DUPLICATE_DEPLOYMENT",e.getCode());return null;}});
  assertEquals(1,results.stream().filter(Objects::nonNull).count());assertEquals(1,outboxCount("DEPLOY"));
  long deployment=number(results.stream().filter(Objects::nonNull).findFirst().orElseThrow(),"id");
  db.update("update model_deployments set status='STOPPING' where id=?",deployment);
  assertEquals("DUPLICATE_DEPLOYMENT",assertThrows(BusinessException.class,()->transaction(()->service.deploy(1,request))).getCode());
  db.update("update model_deployments set status='STOPPED' where id=?",deployment);
  assertDoesNotThrow(()->transaction(()->service.deploy(2,request)));
 }
 DeploymentCreate managedDeployment(String name,String baseUrl,int port){return new DeploymentCreate(name,"VLLM",Map.of("baseUrl",baseUrl,"servedModelName","model","modelPath","/model","port",port));}
 @Test void managedEndpointConstraintArbitratesDifferentNamesAndUrlAliases() throws Exception {
  var results=concurrent(12,i->{try{return transaction(()->service.deploy(i%2+1,managedDeployment("service-"+i,i%2==0?"http://models.example:9000/v1/":"https://MODELS.EXAMPLE.:9000/",9000)));}catch(BusinessException e){assertEquals("DUPLICATE_DEPLOYMENT",e.getCode());return null;}});
  assertEquals(1,results.stream().filter(Objects::nonNull).count());assertEquals(1,outboxCount("DEPLOY"));
  var deployment=results.stream().filter(Objects::nonNull).findFirst().orElseThrow();assertEquals("models.example:9000",deployment.get("managed_endpoint"));
  var config=new ObjectMapper().readValue(String.valueOf(deployment.get("config_json")),Map.class);assertFalse(String.valueOf(config.get("baseUrl")).endsWith("/"));
  long id=number(deployment,"id");db.update("update model_deployments set status='STOPPING' where id=?",id);
  assertThrows(BusinessException.class,()->transaction(()->service.deploy(1,managedDeployment("another","http://models.example:9000/anything",9000))));
  db.update("update model_deployments set status='STOPPED' where id=?",id);
  var replacement=transaction(()->service.deploy(1,managedDeployment("replacement","http://models.example:9000/anything",9000)));
  db.update("update model_deployments set status='FAILED' where id=?",number(replacement,"id"));
  assertDoesNotThrow(()->transaction(()->service.deploy(1,managedDeployment("retry","http://models.example:9000/v1",9000))));
 }
 @Test void differentManagedEndpointsCanBeCreatedConcurrently() throws Exception {
  var results=concurrent(12,i->transaction(()->service.deploy(i%2+1,managedDeployment("service-"+i,"http://models.example:"+(9000+i)+"/v1",9000+i))));
  assertEquals(12,results.stream().map(r->r.get("managed_endpoint")).distinct().count());assertEquals(12,outboxCount("DEPLOY"));
 }
 @Test void externalDeploymentsMayShareAnEndpointConcurrently() throws Exception {
  var results=concurrent(12,i->transaction(()->service.deploy(i%2+1,new DeploymentCreate("external-"+i,"EXTERNAL_OPENAI_COMPATIBLE",Map.of("baseUrl","http://models.example:9000/v1/","modelName","model")))));
  assertTrue(results.stream().allMatch(r->r.get("managed_endpoint")==null));assertEquals(12,outboxCount("DEPLOY"));
 }
 @Test void managedDefaultPortAndExplicitPortShareOwnership(){
  transaction(()->service.deploy(1,managedDeployment("default","http://models.example/v1/",80)));
  assertThrows(BusinessException.class,()->transaction(()->service.deploy(1,managedDeployment("explicit","http://models.example:80/",80))));
 }
 @Test void repeatedStopRequestsEnqueueExactlyOneCommand() throws Exception {
  var results=concurrent(12,i->transaction(()->service.stop(1)));
  assertTrue(results.stream().allMatch(r->"STOPPING".equals(r.get("status"))));assertEquals(1,outboxCount("STOP_DEPLOYMENT"));
 }
 @Test void reversedEvaluationDeploymentOrderDoesNotDeadlock() throws Exception {
  var results=concurrent(10,i->transaction(()->service.evaluate(1,new EvaluationCreate("eval",(long)(i%2+1),(long)(2-i%2),1L,Map.of()))));
  assertEquals(10,results.size());assertEquals(10,outboxCount("EVALUATE"));
 }
 @Test void sameConversationTurnsHaveCompleteOrderedHistory() throws Exception {
  AtomicInteger active=new AtomicInteger(),maximum=new AtomicInteger();Queue<Integer> lengths=new ConcurrentLinkedQueue<>();
  when(inference.chat(anyMap(),anyList())).thenAnswer(call->{List<Map<String,String>> history=call.getArgument(1);int current=active.incrementAndGet();maximum.accumulateAndGet(current,Math::max);try{lengths.add(history.size());return answer(history);}finally{active.decrementAndGet();}});
  concurrent(8,i->transaction(()->service.message(1,1,"turn-"+i)));
  assertEquals(1,maximum.get());assertEquals(List.of(2,4,6,8,10,12,14,16),new ArrayList<>(lengths));
  var messages=service.messages(1);assertEquals(16,messages.size());
  for(int i=0;i<messages.size();i+=2){assertEquals("USER",messages.get(i).get("role"));assertEquals("ASSISTANT",messages.get(i+1).get("role"));assertEquals("reply:"+messages.get(i).get("content"),messages.get(i+1).get("content"));}
 }
 @Test void independentConversationsCanInferConcurrently() throws Exception {
  CountDownLatch both=new CountDownLatch(2);
  when(inference.chat(anyMap(),anyList())).thenAnswer(call->{both.countDown();assertTrue(both.await(5,TimeUnit.SECONDS),"unrelated conversations must not share a lock");return answer(call.getArgument(1));});
  concurrent(2,i->transaction(()->service.message(1,i+1,"turn")));assertEquals(4,count("messages"));
 }
 @Test void inferenceFailureRollsBackTheWholeTurn(){
  when(inference.chat(anyMap(),anyList())).thenThrow(new BusinessException("INFERENCE_REQUEST_FAILED","timeout"));
  assertThrows(BusinessException.class,()->transaction(()->service.message(1,1,"failed")));assertEquals(0,count("messages"));
  doAnswer(call->answer(call.getArgument(1))).when(inference).chat(anyMap(),anyList());
  assertEquals("reply:retry",transaction(()->service.message(1,1,"retry")).get("content"));assertEquals(2,count("messages"));
 }
 @Test void concurrentUploadsAllocateDistinctVersionsAndFiles() throws Exception {
  var versions=concurrent(8,i->transaction(()->service.uploadVersion(1,1,new MockMultipartFile("file","same.json","application/json",("body-"+i).getBytes(StandardCharsets.UTF_8)),"ALPACA_JSONL")));
  assertEquals(8,versions.stream().map(r->number(r,"version_number")).distinct().count());assertEquals(8,outboxCount("VALIDATE_DATASET"));
  Set<String> bodies=new HashSet<>();for(var version:versions){Path file=Path.of(String.valueOf(version.get("file_path")));assertTrue(file.toString().endsWith(".jsonl"));bodies.add(Files.readString(file));}
  assertEquals(8,bodies.size());assertEquals(9,number(service.get("datasets",1),"current_version"));
 }
 @Test void uploadRollbackRemovesSavedFileAndMetadata() throws Exception {
  TaskOutboxService failedEvents=mock(TaskOutboxService.class);when(failedEvents.enqueue(anyLong(),anyString(),anyLong(),anyString())).thenThrow(new IllegalStateException("outbox failed"));
  var failing=createService(failedEvents);
  assertThrows(IllegalStateException.class,()->transaction(()->failing.uploadVersion(1,1,new MockMultipartFile("file","same.json","application/json","body".getBytes(StandardCharsets.UTF_8)),"ALPACA_JSONL")));
  assertEquals(2,count("dataset_versions"));assertEquals(1,number(service.get("datasets",1),"current_version"));
  try(var paths=Files.walk(storage)){assertEquals(0,paths.filter(Files::isRegularFile).count());}
 }
 @Test void sharegptUploadRetainsJsonSuffix(){
  var version=transaction(()->service.uploadVersion(1,1,new MockMultipartFile("file","misleading.jsonl","application/json","[]".getBytes(StandardCharsets.UTF_8)),"SHAREGPT_JSON"));
  assertTrue(String.valueOf(version.get("file_path")).endsWith(".json"));
 }
 @Test void stopCommandUsesDatabaseOwnerAndProcessRegardlessOfConfig() throws Exception {
  db.update("update model_deployments set backend_type='VLLM',worker_id='actual-owner',execution_token='actual-token',process_id=123,config_json=? where id=1","{\"targetWorkerId\":\"other-worker\",\"expectedExecutionToken\":\"other-token\",\"processId\":456,\"backendType\":\"LLAMA_FACTORY\"}");
  transaction(()->service.stop(1));
  var payload=new ObjectMapper().readValue(db.queryForObject("select payload from task_outbox where task_type='STOP_DEPLOYMENT'",String.class),Map.class);
  assertEquals("actual-owner",payload.get("targetWorkerId"));assertEquals("actual-token",payload.get("expectedExecutionToken"));assertEquals(123,payload.get("processId"));assertEquals("VLLM",payload.get("backendType"));
 }
 @Test void managedDeploymentWithoutOwnerIsNotBroadcast(){
  db.update("update model_deployments set backend_type='VLLM',process_id=123 where id=1");
  assertEquals("DEPLOYMENT_OWNER_UNKNOWN",assertThrows(BusinessException.class,()->transaction(()->service.stop(1))).getCode());
  assertEquals("RUNNING",service.get("model_deployments",1).get("status"));assertEquals(0,outboxCount("STOP_DEPLOYMENT"));
 }
 @Test void evaluationRejectsForeignAndUnvalidatedDatasetsAtomically(){
  assertEquals("FORBIDDEN",assertThrows(BusinessException.class,()->transaction(()->service.evaluate(1,new EvaluationCreate("eval",1L,2L,2L,Map.of())))).getCode());
  db.update("update dataset_versions set validation_status='VALIDATING' where id=1");
  assertEquals("DATASET_NOT_VALID",assertThrows(BusinessException.class,()->transaction(()->service.evaluate(1,new EvaluationCreate("eval",1L,2L,1L,Map.of())))).getCode());
  assertEquals(0,count("evaluation_runs"));assertEquals(0,outboxCount("EVALUATE"));
 }
}
