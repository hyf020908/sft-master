package com.sftmaster.service;
import com.sftmaster.task.TaskMessageFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
@Service
public class TaskQueueService {
 private final StringRedisTemplate redis; private final TaskMessageFactory factory; private final String stream;
 public TaskQueueService(StringRedisTemplate redis,TaskMessageFactory factory,@Value("${sft.task-stream}") String stream){
   this.redis=redis;this.factory=factory;this.stream=stream;
 }
 public void publish(long taskId,String type,long referenceId,String payload,String outboxId){
   var fields=new java.util.LinkedHashMap<>(factory.create(taskId,type,referenceId,payload));fields.put("outboxId",outboxId);
   redis.opsForStream().add(StreamRecords.newRecord().ofMap(fields).withStreamKey(stream));
 }
 public void requestCancel(long runId){redis.opsForValue().set("sft:task:cancel:"+runId,"true");}
 public Object progress(long runId){return redis.opsForHash().entries("sft:task:progress:"+runId);}
}
