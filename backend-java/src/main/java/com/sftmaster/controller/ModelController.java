package com.sftmaster.controller;
import com.sftmaster.common.ApiResponse;import com.sftmaster.dto.Requests.DeploymentCreate;import com.sftmaster.service.PlatformService;
import jakarta.validation.Valid;import org.springframework.web.bind.annotation.*;
@RestController @RequestMapping("/api")
public class ModelController {
 private final PlatformService s;public ModelController(PlatformService s){this.s=s;}
 @GetMapping("/models") public ApiResponse<?> models(){return ApiResponse.ok(s.list("model_artifacts"));}
 @GetMapping("/models/{id}") public ApiResponse<?> model(@PathVariable long id){return ApiResponse.ok(s.get("model_artifacts",id));}
 @PostMapping("/models/{id}/deploy") public ApiResponse<?> deploy(@PathVariable long id,@Valid @RequestBody DeploymentCreate r){return ApiResponse.ok(s.deploy(id,r));}
 @GetMapping("/deployments") public ApiResponse<?> deployments(){return ApiResponse.ok(s.list("model_deployments"));}
 @GetMapping("/deployments/{id}") public ApiResponse<?> deployment(@PathVariable long id){return ApiResponse.ok(s.get("model_deployments",id));}
 @PostMapping("/deployments/{id}/restart") public ApiResponse<?> restart(@PathVariable long id){return ApiResponse.ok(s.restart(id));}
 @PostMapping("/deployments/{id}/stop") public ApiResponse<?> stop(@PathVariable long id){return ApiResponse.ok(s.stop(id));}
}
