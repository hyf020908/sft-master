package com.sftmaster.controller;
import com.sftmaster.common.ApiResponse;import com.sftmaster.dto.Requests.DatasetCreate;import com.sftmaster.service.PlatformService;
import jakarta.validation.Valid;import org.springframework.web.bind.annotation.*;import org.springframework.web.multipart.MultipartFile;
@RestController @RequestMapping("/api")
public class DatasetController {
 private final PlatformService s;public DatasetController(PlatformService s){this.s=s;}
 @PostMapping("/datasets") public ApiResponse<?> create(@RequestHeader("X-User-Id") long uid,@Valid @RequestBody DatasetCreate r){return ApiResponse.ok(s.createDataset(uid,r));}
 @GetMapping("/datasets") public ApiResponse<?> list(@RequestHeader("X-User-Id") long uid){s.requireUser(uid);return ApiResponse.ok(s.list("datasets"));}
 @GetMapping("/datasets/{id}") public ApiResponse<?> get(@PathVariable long id){return ApiResponse.ok(s.get("datasets",id));}
 @PostMapping("/datasets/{id}/versions") public ApiResponse<?> upload(@RequestHeader("X-User-Id") long uid,@PathVariable long id,@RequestPart MultipartFile file,@RequestParam String dataFormat){return ApiResponse.ok(s.uploadVersion(uid,id,file,dataFormat));}
 @GetMapping("/datasets/{id}/versions") public ApiResponse<?> versions(@PathVariable long id){return ApiResponse.ok(s.datasetVersions(id));}
 @GetMapping("/dataset-versions/{id}") public ApiResponse<?> version(@PathVariable long id){return ApiResponse.ok(s.get("dataset_versions",id));}
 @PostMapping("/dataset-versions/{id}/validate") public ApiResponse<?> validate(@PathVariable long id){return ApiResponse.ok(s.get("dataset_versions",id));}
}
