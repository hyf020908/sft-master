package com.sftmaster.common;
import java.time.Instant;
import java.util.Map;
public record ApiResponse<T>(boolean success, T data, String message, String errorCode, Map<String,Object> details, Instant timestamp) {
  public static <T> ApiResponse<T> ok(T data) { return new ApiResponse<>(true,data,"ok",null,Map.of(),Instant.now()); }
  public static ApiResponse<Void> error(String code,String message,Map<String,Object> details) {
    return new ApiResponse<>(false,null,message,code,details,Instant.now());
  }
}
