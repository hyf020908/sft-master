package com.sftmaster.controller;
import com.sftmaster.common.ApiResponse;import com.sftmaster.dto.Requests.UserCreate;import com.sftmaster.service.PlatformService;
import jakarta.validation.Valid;import java.util.*;import org.springframework.web.bind.annotation.*;
@RestController @RequestMapping("/api/users")
public class UserController {
 private final PlatformService service;public UserController(PlatformService s){service=s;}
 @PostMapping public ApiResponse<?> create(@Valid @RequestBody UserCreate r){return ApiResponse.ok(service.createUser(r));}
 @GetMapping public ApiResponse<?> list(){return ApiResponse.ok(service.list("users"));}
 @GetMapping("/{id}") public ApiResponse<?> get(@PathVariable long id){return ApiResponse.ok(service.get("users",id));}
}
