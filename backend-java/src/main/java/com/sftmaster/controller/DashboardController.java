package com.sftmaster.controller;
import com.sftmaster.common.ApiResponse;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
@RestController @RequestMapping("/api/dashboard")
public class DashboardController {
 private final JdbcTemplate db;
 public DashboardController(JdbcTemplate db){this.db=db;}
 @GetMapping("/stats") public ApiResponse<?> stats(){
  Map<String,Object> s=new LinkedHashMap<>();
  s.put("users",count("users"));
  s.put("datasets",count("datasets"));
  s.put("experiments",count("experiments"));
  s.put("trainingRuns",count("training_runs"));
  s.put("modelArtifacts",count("model_artifacts"));
  s.put("deployments",count("model_deployments"));
  s.put("conversations",count("conversations"));
  s.put("evaluations",count("evaluation_runs"));
  s.put("activeTrainings",count("training_runs","status in ('QUEUED','PREPARING','RUNNING','EVALUATING','REGISTERING')"));
  s.put("activeDeployments",count("model_deployments","status='RUNNING'"));
  return ApiResponse.ok(s);
 }
 private long count(String table){return count(table,"1=1");}
 private long count(String table,String predicate){
   Long owner=com.sftmaster.config.WorkspaceFilter.owner();
   String sql="select count(*) from "+table+" where "+predicate;
   return owner==null?db.queryForObject(sql,Long.class):db.queryForObject(sql+" and "+com.sftmaster.service.PlatformService.ownerColumn(table)+"=?",Long.class,owner);
 }
}
