package com.sftmaster.config;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.*;
@Configuration
public class WebConfig implements WebMvcConfigurer {
 private final InternalTokenInterceptor interceptor;
 public WebConfig(InternalTokenInterceptor interceptor){this.interceptor=interceptor;}
 @Override public void addInterceptors(InterceptorRegistry registry){registry.addInterceptor(interceptor).addPathPatterns("/internal/**");}
 @Override public void addCorsMappings(CorsRegistry registry){
  registry.addMapping("/api/**").allowedOriginPatterns("*").allowedMethods("GET","POST","PUT","DELETE","OPTIONS").allowedHeaders("*").allowCredentials(true);
 }
 @Override public void addResourceHandlers(ResourceHandlerRegistry registry){
  registry.addResourceHandler("/**").addResourceLocations("classpath:/static/");
 }
}
