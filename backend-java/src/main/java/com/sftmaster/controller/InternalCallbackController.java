package com.sftmaster.controller;
import com.sftmaster.common.ApiResponse;import com.sftmaster.service.CallbackService;import java.util.*;import org.springframework.web.bind.annotation.*;
@RestController @RequestMapping("/internal")
public class InternalCallbackController {
 private final CallbackService s;public InternalCallbackController(CallbackService s){this.s=s;}
 @PostMapping("/training-runs/{id}/claim") public ApiResponse<?> claim(@PathVariable long id,@RequestBody Map<String,Object>b){return ApiResponse.ok(Map.of("acquired",s.claim(id,b)));}
 @PostMapping("/training-runs/{id}/cancel-confirm") public ApiResponse<?> cancelConfirm(@PathVariable long id,@RequestBody Map<String,Object>b){return ApiResponse.ok(Map.of("canceled",s.confirmPendingCancel(id,b)));}
 @PostMapping("/tasks/{id}/claim") public ApiResponse<?> claimTask(@PathVariable long id,@RequestBody Map<String,Object>b){return ApiResponse.ok(Map.of("acquired",s.claimTask(id,b)));}
 @PostMapping("/tasks/{id}/progress") public ApiResponse<?> progress(@PathVariable long id,@RequestBody Map<String,Object>b){s.progress(id,b);return ApiResponse.ok(Map.of());}
 @PostMapping("/tasks/{id}/completed") public ApiResponse<?> completed(@PathVariable long id,@RequestBody Map<String,Object>b){s.completed(id,b);return ApiResponse.ok(Map.of());}
 @PostMapping("/tasks/{id}/failed") public ApiResponse<?> failed(@PathVariable long id,@RequestBody Map<String,Object>b){s.failed(id,b);return ApiResponse.ok(Map.of());}
 @PostMapping("/training-runs/{id}/metrics") public ApiResponse<?> metrics(@PathVariable long id,@RequestBody Map<String,Object>b){s.metrics(id,b);return ApiResponse.ok(Map.of());}
 @PostMapping("/training-runs/{id}/register-model") public ApiResponse<?> register(@PathVariable long id,@RequestBody Map<String,Object>b){s.register(id,b);return ApiResponse.ok(Map.of());}
 @PostMapping("/deployments/{id}/status") public ApiResponse<?> deployment(@PathVariable long id,@RequestBody Map<String,Object>b){s.deployment(id,b);return ApiResponse.ok(Map.of());}
 @PostMapping("/evaluations/{id}/completed") public ApiResponse<?> evaluation(@PathVariable long id,@RequestBody Map<String,Object>b){s.evaluation(id,b);return ApiResponse.ok(Map.of());}
}
