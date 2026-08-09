package com.sftmaster.task;
import java.time.Instant;
import java.util.*;
import org.springframework.stereotype.Component;
@Component
public class TaskMessageFactory {
  public Map<String,String> create(long taskId,String type,long referenceId,String payload){
   return Map.of("taskId",String.valueOf(taskId),"taskType",type,"referenceId",String.valueOf(referenceId),
                 "payload",payload==null?"{}":payload,"createdAt",Instant.now().toString());
 }
}
