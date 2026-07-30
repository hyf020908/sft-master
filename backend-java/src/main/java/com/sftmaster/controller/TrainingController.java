package com.sftmaster.controller;
import com.sftmaster.common.ApiResponse;import com.sftmaster.service.PlatformService;import org.springframework.web.bind.annotation.*;
@RestController @RequestMapping("/api/training-runs")
public class TrainingController {
 private final PlatformService s;public TrainingController(PlatformService s){this.s=s;}
 @GetMapping public ApiResponse<?> list(){return ApiResponse.ok(s.list("training_runs"));}
 @GetMapping("/{id}") public ApiResponse<?> get(@PathVariable long id){return ApiResponse.ok(s.get("training_runs",id));}
 @GetMapping("/{id}/progress") public ApiResponse<?> progress(@PathVariable long id){return ApiResponse.ok(s.progress(id));}
 @PostMapping("/{id}/cancel") public ApiResponse<?> cancel(@PathVariable long id){return ApiResponse.ok(s.cancel(id));}
 @GetMapping("/{id}/metrics") public ApiResponse<?> metrics(@PathVariable long id){return ApiResponse.ok(s.get("training_runs",id));}
}
