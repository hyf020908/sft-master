package com.sftmaster.config;
import com.sftmaster.exception.BusinessException;
import jakarta.servlet.http.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
@Component
public class InternalTokenInterceptor implements HandlerInterceptor {
 private final String token;
 public InternalTokenInterceptor(@Value("${sft.internal-token}") String token){this.token=token;}
 @Override public boolean preHandle(HttpServletRequest req,HttpServletResponse res,Object handler){
   if(!token.equals(req.getHeader("X-Internal-Token"))) throw new BusinessException("INVALID_INTERNAL_TOKEN","invalid internal token");
   return true;
 }
}
