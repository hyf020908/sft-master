package com.sftmaster;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sftmaster.service.CallbackService;
import com.sftmaster.task.TaskMessageFactory;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WorkflowRegressionTest {
 @Test void trainingClaimRequiresTheCurrentRedisLeaseAndALockedQueuedRun(){
   JdbcTemplate db=mock(JdbcTemplate.class);
   when(db.queryForList(anyString(),eq(9L))).thenReturn(List.of(Map.of("status","QUEUED")));
   var redis=mock(StringRedisTemplate.class);
   @SuppressWarnings("unchecked") ValueOperations<String,String> values=mock(ValueOperations.class);
   when(redis.opsForValue()).thenReturn(values);when(values.get("tasks:lease:TRAINING_RUN:9")).thenReturn("token-a");
   var callbacks=new CallbackService(db,redis,new ObjectMapper(),"tasks");
   assertTrue(callbacks.claim(9,Map.of("workerId","worker-a","executionToken","token-a")));
   verify(db).queryForList(contains("for update"),eq(9L));
   verify(db).update(contains("execution_token=?"),eq("PREPARING"),eq("worker-a"),eq("token-a"),eq(9L));
 }

 @Test void aLostExecutionRaceReturnsFalse(){
   JdbcTemplate db=mock(JdbcTemplate.class);
   when(db.queryForList(anyString(),eq(9L))).thenReturn(List.of(Map.of("status","RUNNING","worker_id","worker-a","execution_token","token-a")));
   var redis=mock(StringRedisTemplate.class);
   @SuppressWarnings("unchecked") ValueOperations<String,String> values=mock(ValueOperations.class);
   when(redis.opsForValue()).thenReturn(values);when(values.get(anyString())).thenReturn("token-b");
   var callbacks=new CallbackService(db,redis,new ObjectMapper(),"tasks");
   assertFalse(callbacks.claim(9,Map.of("workerId","worker-b","executionToken","token-b")));
   verify(db,never()).update(anyString(),any(Object[].class));
 }

 @Test void streamEnvelopeCarriesStableBusinessIdentifiers(){
   var message=new TaskMessageFactory().create(42,"TRAIN",42,"{\"trainingConfig\":{}}");
   assertEquals("42",message.get("taskId"));assertEquals("TRAIN",message.get("taskType"));
   assertEquals("42",message.get("referenceId"));assertNotNull(message.get("createdAt"));
 }
}
