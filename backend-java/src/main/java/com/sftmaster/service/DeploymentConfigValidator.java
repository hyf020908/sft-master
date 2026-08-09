package com.sftmaster.service;

import com.sftmaster.exception.BusinessException;
import java.net.URI;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
public class DeploymentConfigValidator {
 public void validate(String type,Map<String,Object> c){
   required(c,"baseUrl");required(c,type.equals("VLLM")?"servedModelName":"modelName");
   try{var uri=URI.create(String.valueOf(c.get("baseUrl")));if(!("http".equals(uri.getScheme())||"https".equals(uri.getScheme()))||uri.getHost()==null)throw new IllegalArgumentException();}
   catch(Exception e){throw new BusinessException("INVALID_DEPLOYMENT_CONFIG","baseUrl must be a valid http(s) URL");}
   if("VLLM".equals(type)){required(c,"modelPath");required(c,"port");}
   if("LLAMA_FACTORY".equals(type))required(c,"configPath");
   Object env=c.get("apiKeyEnv");if(env!=null&&!String.valueOf(env).matches("[A-Za-z_][A-Za-z0-9_]*"))
     throw new BusinessException("INVALID_DEPLOYMENT_CONFIG","apiKeyEnv must be an environment variable name");
 }
 private void required(Map<String,Object> c,String key){if(c.get(key)==null||String.valueOf(c.get(key)).isBlank())throw new BusinessException("INVALID_DEPLOYMENT_CONFIG",key+" is required for this backend");}
}
