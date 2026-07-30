package com.sftmaster.exception;
import com.sftmaster.common.ApiResponse;
import java.util.*;
import org.springframework.http.*;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
@RestControllerAdvice
public class GlobalExceptionHandler {
  @ExceptionHandler(BusinessException.class)
  ResponseEntity<ApiResponse<Void>> business(BusinessException e){
    return ResponseEntity.badRequest().body(ApiResponse.error(e.getCode(),e.getMessage(),Map.of()));
  }
  @ExceptionHandler(MethodArgumentNotValidException.class)
  ResponseEntity<ApiResponse<Void>> validation(MethodArgumentNotValidException e){
    Map<String,Object> fields=new LinkedHashMap<>();
    e.getBindingResult().getFieldErrors().forEach(x->fields.put(x.getField(),x.getDefaultMessage()));
    return ResponseEntity.badRequest().body(ApiResponse.error("VALIDATION_ERROR","request validation failed",fields));
  }
  @ExceptionHandler(Exception.class)
  ResponseEntity<ApiResponse<Void>> general(Exception e){
    return ResponseEntity.status(500).body(ApiResponse.error("INTERNAL_ERROR","internal server error",Map.of()));
  }
}
