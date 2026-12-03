package com.sftmaster.config;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.*;
@Configuration
public class WebConfig implements WebMvcConfigurer {
 private final InternalTokenInterceptor interceptor;
 public WebConfig(InternalTokenInterceptor interceptor){this.interceptor=interceptor;}
 @org.springframework.context.annotation.Bean
 public org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler healthScheduler(){return new org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler();}
 @org.springframework.context.annotation.Bean("taskScheduler")
 public org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler taskScheduler(){return new org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler();}
 @org.springframework.context.annotation.Bean
 public org.springframework.boot.web.servlet.FilterRegistrationBean<WorkspaceFilter> workspaceRegistration(WorkspaceFilter filter){
   var registration=new org.springframework.boot.web.servlet.FilterRegistrationBean<>(filter);
   registration.addUrlPatterns("/api/*");
   return registration;
 }
 @Override public void addInterceptors(InterceptorRegistry registry){registry.addInterceptor(interceptor).addPathPatterns("/internal/**");}
 @Override public void addCorsMappings(CorsRegistry registry){
  registry.addMapping("/api/**").allowedOriginPatterns("*").allowedMethods("GET","POST","PUT","DELETE","OPTIONS").allowedHeaders("*").allowCredentials(true);
 }
 @Override public void addResourceHandlers(ResourceHandlerRegistry registry){
  registry.addResourceHandler("/**").addResourceLocations("classpath:/static/");
 }
}
