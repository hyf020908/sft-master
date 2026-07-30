package com.sftmaster.controller;
import com.sftmaster.common.ApiResponse;import com.sftmaster.dto.Requests.*;import com.sftmaster.service.PlatformService;
import jakarta.validation.Valid;import org.springframework.web.bind.annotation.*;
@RestController @RequestMapping("/api/conversations")
public class ConversationController {
 private final PlatformService s;public ConversationController(PlatformService s){this.s=s;}
 @PostMapping public ApiResponse<?> create(@RequestHeader("X-User-Id") long uid,@Valid @RequestBody ConversationCreate r){return ApiResponse.ok(s.conversation(uid,r));}
 @GetMapping public ApiResponse<?> list(@RequestHeader("X-User-Id") long uid){s.requireUser(uid);return ApiResponse.ok(s.list("conversations"));}
 @GetMapping("/{id}") public ApiResponse<?> get(@PathVariable long id){return ApiResponse.ok(s.get("conversations",id));}
 @GetMapping("/{id}/messages") public ApiResponse<?> messages(@PathVariable long id){return ApiResponse.ok(s.messages(id));}
 @PostMapping("/{id}/messages") public ApiResponse<?> message(@RequestHeader("X-User-Id") long uid,@PathVariable long id,@Valid @RequestBody MessageCreate r){return ApiResponse.ok(s.message(uid,id,r.content()));}
}
