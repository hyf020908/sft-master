package com.sftmaster.controller;
import com.sftmaster.common.ApiResponse;import com.sftmaster.dto.Requests.*;import com.sftmaster.service.PlatformService;
import jakarta.validation.Valid;import java.nio.file.*;import org.springframework.core.io.*;import org.springframework.http.*;import org.springframework.web.bind.annotation.*;
@RestController @RequestMapping("/api/evaluations")
public class EvaluationController {
 private final PlatformService s;public EvaluationController(PlatformService s){this.s=s;}
 @PostMapping public ApiResponse<?> create(@RequestHeader("X-User-Id") long uid,@Valid @RequestBody EvaluationCreate r){return ApiResponse.ok(s.evaluate(uid,r));}
 @GetMapping public ApiResponse<?> list(){return ApiResponse.ok(s.list("evaluation_runs"));}
 @GetMapping("/{id}") public ApiResponse<?> get(@PathVariable long id){return ApiResponse.ok(s.get("evaluation_runs",id));}
 @GetMapping("/{id}/samples") public ApiResponse<?> samples(@PathVariable long id){return ApiResponse.ok(s.samples(id));}
 @PostMapping("/{id}/samples/{sampleId}/human-review") public ApiResponse<?> review(@PathVariable long id,@PathVariable long sampleId,@Valid @RequestBody HumanReview r){return ApiResponse.ok(s.review(id,sampleId,r));}
 @GetMapping("/{id}/report") public ResponseEntity<Resource> report(@PathVariable long id){
  var run=s.get("evaluation_runs",id);Path path=Path.of(String.valueOf(run.get("report_path")));return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(new FileSystemResource(path));
 }
}
