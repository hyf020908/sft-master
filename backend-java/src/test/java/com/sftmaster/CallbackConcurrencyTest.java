package com.sftmaster;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sftmaster.exception.BusinessException;
import com.sftmaster.service.CallbackService;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.IntFunction;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.anyString;

/** Executes real transactional service proxies; H2 substitutes for MySQL locking and SQL. */
class CallbackConcurrencyTest {
    JdbcTemplate db;
    CallbackService service;
    ThreadLocal<String> lease = ThreadLocal.withInitial(() -> "token-a");

    @BeforeEach void setup() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        db = new JdbcTemplate(source);
        String schema = Files.readString(Path.of("../deploy/mysql/init.sql"))
            .replaceAll("(?m)^CREATE DATABASE[^;]+;\\s*", "").replace("USE sft_master;", "")
            .replace(" COLLATE utf8mb4_bin", "").replace(" STORED", "");
        new ResourceDatabasePopulator(new ByteArrayResource(schema.getBytes(StandardCharsets.UTF_8))).execute(source);
        var redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked") ValueOperations<String,String> values=mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenAnswer(call -> lease.get());
        var factory = new ProxyFactory(new CallbackService(db, redis, new ObjectMapper(), "tasks"));
        factory.setProxyTargetClass(true);
        factory.addAdvice(new TransactionInterceptor(new DataSourceTransactionManager(source), new AnnotationTransactionAttributeSource()));
        service = (CallbackService) factory.getProxy();
        db.update("insert into users(id,username,display_name,status) values(1,'owner','owner','ACTIVE')");
        db.update("insert into datasets(id,user_id,name,current_version,status) values(1,1,'data',2,'VALIDATING')");
        db.update("insert into dataset_versions(id,dataset_id,version_number,original_filename,file_path,data_format,validation_status,worker_id,execution_token) values(1,1,1,'data','/data','ALPACA_JSONL','VALIDATING','worker-a','token-a'),(2,1,2,'data','/data','ALPACA_JSONL','QUEUED',null,null)");
        db.update("insert into experiments(id,user_id,name,base_model,dataset_version_id,finetuning_type,training_config_json,status) values(1,1,'experiment','base',1,'LORA','{}','CREATED')");
        db.update("insert into training_runs(id,experiment_id,run_number,idempotency_key,status) values(9,1,1,'key','QUEUED')");
        db.update("insert into model_artifacts(id,user_id,name,version,artifact_type,status) values(1,1,'model','1','FULL_MODEL','READY')");
        db.update("insert into model_deployments(id,model_artifact_id,deployment_name,backend_type,status,worker_id,execution_token) values(1,1,'deployment','VLLM','STARTING','worker-a','token-a'),(2,1,'external','EXTERNAL_OPENAI_COMPATIBLE','RUNNING','worker-a','token-a')");
        db.update("insert into evaluation_runs(id,user_id,name,base_deployment_id,candidate_deployment_id,dataset_version_id,status,worker_id,execution_token) values(1,1,'evaluation',1,2,1,'RUNNING','worker-a','token-a')");
    }
    @AfterEach void close() { db.execute("SHUTDOWN"); }
    Map<String,Object> event(String id) { return new HashMap<>(Map.of("eventId",id,"workerId","worker-a","executionToken","token-a")); }
    Map<String,Object> claim(String worker,String token) { lease.set(token);return new HashMap<>(Map.of("workerId",worker,"executionToken",token)); }
    String status(String table,long id) { return db.queryForObject("select status from "+table+" where id=?",String.class,id); }
    long count(String table) { return db.queryForObject("select count(*) from "+table,Long.class); }
    <T> List<T> concurrent(int count,IntFunction<T> action) throws Exception {
        var executor=Executors.newFixedThreadPool(count);
        var ready=new CountDownLatch(count);var start=new CountDownLatch(1);
        try {
            List<Future<T>> futures=new ArrayList<>();
            for(int i=0;i<count;i++){int index=i;futures.add(executor.submit(()->{ready.countDown();assertTrue(start.await(5,TimeUnit.SECONDS));return action.apply(index);}));}
            assertTrue(ready.await(5,TimeUnit.SECONDS));start.countDown();
            List<T> results=new ArrayList<>();for(var future:futures)results.add(future.get(20,TimeUnit.SECONDS));return results;
        } finally {start.countDown();executor.shutdownNow();assertTrue(executor.awaitTermination(5,TimeUnit.SECONDS));}
    }

    @Test void competingWorkersAcquireOneRunAndSameTokenRetriesDoNotIncrementAttempts() throws Exception {
        var outcomes=concurrent(16,i->service.claim(9,claim("worker-"+i,"token-"+i)));
        assertEquals(1,outcomes.stream().filter(Boolean::booleanValue).count());
        var row=db.queryForMap("select * from training_runs where id=9");
        assertTrue(service.claim(9,claim(row.get("worker_id").toString(),row.get("execution_token").toString())));
        assertEquals(1,db.queryForObject("select attempt_count from training_runs where id=9",Integer.class));
    }
    @Test void recoveredOwnerFencesProgressAndCompletionFromThePreviousExecution() {
        assertTrue(service.claim(9,claim("worker-a","token-a")));
        var recovery=claim("worker-b","token-b");recovery.put("recovery",true);
        assertTrue(service.claim(9,recovery));
        var old=event("old-progress");old.put("progress",50);old.put("currentStep",50);service.progress(9,old);
        service.completed(9,event("old-completed"));
        assertEquals("PREPARING",status("training_runs",9));
        var current=event("new-completed");current.putAll(recovery);service.completed(9,current);
        assertEquals("SUCCEEDED",status("training_runs",9));
    }
    @Test void delayedRecoveryClaimCannotReplaceTheCurrentRedisLeaseOwner() {
        service.claim(9,claim("worker-a","token-a"));
        var delayed=claim("worker-old","token-old");delayed.put("recovery",true);
        var current=claim("worker-current","token-current");current.put("recovery",true);
        assertTrue(service.claim(9,current));
        assertFalse(service.claim(9,delayed));
        assertEquals("token-current",db.queryForObject("select execution_token from training_runs where id=9",String.class));
    }
    @Test void callbacksThatArriveOutOfOrderDoNotReduceProgressOrOverwriteLatestLoss() {
        service.claim(9,claim("worker-a","token-a"));
        var newer=event("newer");newer.put("currentStep",30);newer.put("progress",30);newer.put("trainLoss",.1);service.progress(9,newer);
        var older=event("older");older.put("currentStep",10);older.put("progress",10);older.put("trainLoss",.9);service.progress(9,older);
        assertEquals(30,db.queryForObject("select current_step from training_runs where id=9",Integer.class));
        assertEquals(.1,db.queryForObject("select train_loss from training_runs where id=9",Double.class));
    }
    @Test void sameEventDeliveredConcurrentlyCommitsExactlyOnce() throws Exception {
        service.claim(9,claim("worker-a","token-a"));
        concurrent(12,i->{service.completed(9,event("same-event"));return true;});
        assertEquals("SUCCEEDED",status("training_runs",9));assertEquals(1,count("callback_events"));
        assertEquals(2,db.queryForObject("select version from training_runs where id=9",Long.class));
    }
    @Test void sampleFailureRollsBackResultAndLedgerAndSameEventCanBeRetried() {
        var body=event("evaluation-complete");body.put("summary",Map.of("score",1));
        body.put("samples",List.of(Map.of("sampleIndex",0),Map.of("sampleIndex",0)));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->service.evaluation(1,body));
        assertEquals("RUNNING",status("evaluation_runs",1));assertEquals(0,count("evaluation_samples"));assertEquals(0,count("callback_events"));
        body.put("samples",List.of(Map.of("sampleIndex",0)));service.evaluation(1,body);
        assertEquals("SUCCEEDED",status("evaluation_runs",1));assertEquals(1,count("evaluation_samples"));assertEquals(1,count("callback_events"));
        service.evaluation(1,body);assertEquals(1,count("evaluation_samples"));
    }
    @Test void registrationAcrossDistinctEventsCreatesOneArtifact() throws Exception {
        service.claim(9,claim("worker-a","token-a"));
        concurrent(8,i->{var body=event("register-"+i);body.put("artifactType","ADAPTER");body.put("outputPath","/model");service.register(9,body);return true;});
        assertEquals(1,db.queryForObject("select count(*) from model_artifacts where training_run_id=9",Integer.class));
        assertEquals("REGISTERING",status("training_runs",9));
        service.completed(9,event("completed"));service.failed(9,event("late-failure"));
        assertEquals("SUCCEEDED",status("training_runs",9));
    }
    @Test void anOlderDatasetVersionCannotMarkTheCurrentVersionReady() {
        var body=event("dataset-complete");body.put("resourceType","DATASET_VERSION");body.put("normalizedFilePath","/normalized");body.put("sampleCount",1);
        service.completed(1,body);
        assertEquals("VALID",db.queryForObject("select validation_status from dataset_versions where id=1",String.class));
        assertEquals("VALIDATING",status("datasets",1));
    }
    @Test void invalidVersionStatusChangesOnlyItsCurrentDatasetVersion() {
        var old=event("old-invalid");old.put("resourceType","DATASET_VERSION");service.failed(1,old);
        assertEquals("VALIDATING",status("datasets",1));
        db.update("update dataset_versions set validation_status='VALIDATING',worker_id='worker-a',execution_token='token-a' where id=2");
        var current=event("current-invalid");current.put("resourceType","DATASET_VERSION");service.failed(2,current);
        assertEquals("INVALID",status("datasets",1));
    }
    @Test void deploymentCompletionCannotUndoAStopAndAnotherHostCannotClaimLocalPid() {
        db.update("update model_deployments set status='STOPPING' where id=1");
        var stale=event("running-late");stale.put("status","RUNNING");service.deployment(1,stale);
        assertEquals("STOPPING",status("model_deployments",1));
        var stop=claim("worker-b","stop-b");stop.put("resourceType","DEPLOYMENT");stop.put("taskType","STOP_DEPLOYMENT");
        assertFalse(service.claimTask(1,stop));
        stop.put("workerId","worker-a");assertTrue(service.claimTask(1,stop));
        var stopped=event("stopped");stopped.put("executionToken","stop-b");stopped.put("status","STOPPED");service.deployment(1,stopped);
        service.deployment(1,stale);assertEquals("STOPPED",status("model_deployments",1));
    }
    @Test void runningCancellationIsNotConfirmedByDuplicatePendingCancelEvents() {
        service.claim(9,claim("worker-a","token-a"));db.update("update training_runs set status='CANCEL_REQUESTED' where id=9");
        assertFalse(service.confirmPendingCancel(9,event("cancel")));assertFalse(service.confirmPendingCancel(9,event("cancel")));
        var recovery=claim("worker-b","token-b");recovery.put("recovery",true);assertTrue(service.claim(9,recovery));
        assertEquals("CANCEL_REQUESTED",status("training_runs",9));
    }
    @Test void pendingCancellationResponseRemainsTrueAfterCallbackResponseLoss() {
        db.update("update training_runs set status='CANCEL_REQUESTED' where id=9");
        assertTrue(service.confirmPendingCancel(9,event("pending-cancel")));
        assertTrue(service.confirmPendingCancel(9,event("pending-cancel")));
        assertEquals("CANCELED",status("training_runs",9));
    }
    @Test void cancellationBetweenFinalMetricsAndCompletionReachesCanceled() {
        service.claim(9,claim("worker-a","token-a"));
        var metrics=event("final-metrics");metrics.put("metrics",Map.of("loss",.1));service.metrics(9,metrics);
        db.update("update training_runs set status='CANCEL_REQUESTED',version=version+1 where id=9");
        var registration=event("register-after-cancel");registration.put("artifactType","ADAPTER");registration.put("outputPath","/model");service.register(9,registration);
        assertFalse(service.confirmPendingCancel(9,event("cancel-while-owned")));
        service.completed(9,event("trainer-exited"));
        assertEquals("CANCELED",status("training_runs",9));
        assertNotNull(db.queryForObject("select finished_at from training_runs where id=9",java.sql.Timestamp.class));
        assertEquals(0,db.queryForObject("select count(*) from model_artifacts where training_run_id=9",Integer.class));
        service.completed(9,event("trainer-exited"));assertTrue(service.confirmPendingCancel(9,event("cancel-after-exit")));
    }
    @Test void managedWorkerShutdownCanReportStoppedProcessAfterTheTaskLeaseWasReleased() {
        db.update("update model_deployments set status='RUNNING' where id=1");lease.set(null);
        var body=event("worker-close");body.put("resourceType","DEPLOYMENT");body.put("errorCode","WorkerStopped");body.put("taskType","DEPLOY");
        service.failed(1,body);assertEquals("FAILED",status("model_deployments",1));
    }
    @Test void failedStopRetainsTheActiveNameAndShutdownCanCompleteItsLatestToken() {
        db.update("update model_deployments set status='STOPPING' where id=1");
        var body=event("stop-error");body.put("resourceType","DEPLOYMENT");body.put("taskType","STOP_DEPLOYMENT");body.put("errorMessage","process handle unavailable");
        service.failed(1,body);assertEquals("STOPPING",status("model_deployments",1));
        assertEquals("deployment",db.queryForObject("select active_deployment_name from model_deployments where id=1",String.class));
        lease.set(null);var stopped=event("close-stopped");stopped.put("errorCode","WorkerStopped");stopped.put("taskType","STOP_DEPLOYMENT");stopped.put("status","STOPPED");
        service.deployment(1,stopped);assertEquals("STOPPED",status("model_deployments",1));
    }
    @Test void genericTaskClaimsAreIdempotentAndRequireRecoveryToReplaceAnActiveToken() {
        var first=claim("worker-a","validate-a");first.put("resourceType","DATASET_VERSION");first.put("referenceId",2L);
        assertTrue(service.claimTask(100,first));assertTrue(service.claimTask(100,first));
        var replacement=claim("worker-b","validate-b");replacement.put("resourceType","DATASET_VERSION");replacement.put("referenceId",2L);
        assertFalse(service.claimTask(100,replacement));replacement.put("recovery",true);assertTrue(service.claimTask(100,replacement));
        assertEquals("validate-b",db.queryForObject("select execution_token from dataset_versions where id=2",String.class));
    }
    @Test void reusedEventIdForAnotherOperationIsRejected() {
        service.claim(9,claim("worker-a","token-a"));service.progress(9,event("reused"));
        assertEquals("EVENT_ID_CONFLICT",assertThrows(BusinessException.class,()->service.completed(9,event("reused"))).getCode());
        assertEquals("RUNNING",status("training_runs",9));
    }
}
