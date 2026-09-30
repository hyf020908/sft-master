package com.sftmaster.service;

import java.sql.*;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TaskOutboxService {
 private final JdbcTemplate db;
 public TaskOutboxService(JdbcTemplate db){this.db=db;}
 @Transactional(propagation=Propagation.MANDATORY)
 public long enqueue(long taskId,String taskType,long referenceId,String payload){
   var key=new GeneratedKeyHolder();
   db.update(connection->{var statement=connection.prepareStatement("insert into task_outbox(task_id,task_type,reference_id,payload,status,next_attempt_at) values(?,?,?,?,'PENDING',now())",new String[]{"id"});statement.setLong(1,taskId);statement.setString(2,taskType);statement.setLong(3,referenceId);statement.setString(4,payload);return statement;},key);
   return Objects.requireNonNull(key.getKey()).longValue();
 }
}
