package com.sftmaster.controller;
import com.sftmaster.common.ApiResponse;import com.sftmaster.dto.Requests.ExperimentCreate;import com.sftmaster.service.PlatformService;
import jakarta.validation.Valid;import org.springframework.web.bind.annotation.*;
@RestController @RequestMapping("/api/experiments")
public class ExperimentController {
 private final PlatformService s;public ExperimentController(PlatformService s){this.s=s;}
 @PostMapping public ApiResponse<?> create(@RequestHeader("X-User-Id") long uid,@Valid @RequestBody ExperimentCreate r){return ApiResponse.ok(s.createExperiment(uid,r));}
 @GetMapping public ApiResponse<?> list(@RequestHeader("X-User-Id") long uid){s.requireUser(uid);return ApiResponse.ok(s.list("experiments"));}
 @GetMapping("/{id}") public ApiResponse<?> get(@PathVariable long id){return ApiResponse.ok(s.get("experiments",id));}
 @PutMapping("/{id}") public ApiResponse<?> update(@PathVariable long id,@RequestHeader("X-User-Id") long uid,@Valid @RequestBody ExperimentCreate r){throw new com.sftmaster.exception.BusinessException("IMMUTABLE_EXPERIMENT","create a new experiment to change training configuration");}
 @PostMapping("/{id}/training-runs") public ApiResponse<?> train(@PathVariable long id,@RequestHeader("X-User-Id") long uid,@RequestHeader("Idempotency-Key") String key){return ApiResponse.ok(s.createTrainingRun(uid,id,key));}
}
