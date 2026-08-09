package com.sftmaster.service;

import java.time.*;
import java.sql.Timestamp;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class TaskOutboxPublisher {
 private final JdbcTemplate db;private final TaskQueueService queue;private final String publisherId=UUID.randomUUID().toString();private final int batchSize;private final TransactionTemplate tx;
 public TaskOutboxPublisher(JdbcTemplate db,TaskQueueService queue,PlatformTransactionManager transactions,@Value("${sft.outbox.batch-size:50}") int batchSize){this.db=db;this.queue=queue;this.batchSize=batchSize;this.tx=new TransactionTemplate(transactions);}

 @Scheduled(fixedDelayString="${sft.outbox.poll-interval-ms:500}")
 public void publishBatch(){for(Map<String,Object> event:claimBatch())publish(event);}

 public List<Map<String,Object>> claimBatch(){
   return tx.execute(status->{var rows=db.queryForList("select * from task_outbox where (status='PENDING' and next_attempt_at<=now()) or (status='PROCESSING' and locked_at<date_sub(now(),interval 5 minute)) order by id limit ? for update skip locked",batchSize);for(var row:rows)db.update("update task_outbox set status='PROCESSING',locked_by=?,locked_at=now() where id=?",publisherId,row.get("id"));return rows;});
 }
 private void publish(Map<String,Object> event){long id=((Number)event.get("id")).longValue();try{
   queue.publish(((Number)event.get("task_id")).longValue(),String.valueOf(event.get("task_type")),((Number)event.get("reference_id")).longValue(),String.valueOf(event.get("payload")),String.valueOf(id));
   db.update("update task_outbox set status='SENT',sent_at=now(),locked_by=null,locked_at=null where id=? and locked_by=?",id,publisherId);
  }catch(Exception error){int attempts=((Number)event.get("attempts")).intValue()+1;long delay=Math.min(300,1L<<Math.min(attempts,8));db.update("update task_outbox set status='PENDING',attempts=?,next_attempt_at=?,last_error=?,locked_by=null,locked_at=null where id=?",attempts,Timestamp.from(Instant.now().plusSeconds(delay)),error.getMessage(),id);}
 }
}
