package com.sftmaster;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sftmaster.service.CallbackService;
import com.sftmaster.task.TaskMessageFactory;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WorkflowRegressionTest {
 @Test void onlyConditionalDatabaseUpdateAcquiresTrainingExecution(){
   JdbcTemplate db=mock(JdbcTemplate.class);when(db.update(anyString(),any(),anyLong())).thenReturn(1);
   var callbacks=new CallbackService(db,mock(StringRedisTemplate.class),new ObjectMapper());
   assertTrue(callbacks.claim(9,Map.of("workerId","worker-a")));
   verify(db).update(contains("status in ('QUEUED','INTERRUPTED')"),eq("worker-a"),eq(9L));
 }

 @Test void aLostExecutionRaceReturnsFalse(){
   JdbcTemplate db=mock(JdbcTemplate.class);when(db.update(anyString(),any(),anyLong())).thenReturn(0);
   var callbacks=new CallbackService(db,mock(StringRedisTemplate.class),new ObjectMapper());
   assertFalse(callbacks.claim(9,Map.of("workerId","worker-b")));
 }

 @Test void streamEnvelopeCarriesStableBusinessIdentifiers(){
   var message=new TaskMessageFactory().create(42,"TRAIN",42,"{\"trainingConfig\":{}}");
   assertEquals("42",message.get("taskId"));assertEquals("TRAIN",message.get("taskType"));
   assertEquals("42",message.get("referenceId"));assertNotNull(message.get("createdAt"));
 }
}
