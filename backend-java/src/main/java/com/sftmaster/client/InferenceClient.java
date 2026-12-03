package com.sftmaster.client;

import com.sftmaster.exception.BusinessException;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class InferenceClient {
 private final RestClient client;
 public InferenceClient(RestClient.Builder builder,
   @Value("${sft.inference.connect-timeout-ms:5000}") int connectTimeout,
   @Value("${sft.inference.read-timeout-ms:60000}") int readTimeout){
   if(connectTimeout<=0||readTimeout<=0)throw new IllegalArgumentException("inference timeouts must be positive");
   var requests=new SimpleClientHttpRequestFactory();
   requests.setConnectTimeout(connectTimeout);requests.setReadTimeout(readTimeout);
   this.client=builder.clone().requestFactory(requests).build();
 }

 @SuppressWarnings("unchecked")
 public Map<String,Object> chat(Map<String,Object> config,List<Map<String,String>> messages){
   String base=required(config,"baseUrl").replaceAll("/$","");
   String endpoint=base.endsWith("/v1")?base+"/chat/completions":base+"/v1/chat/completions";
   String model=String.valueOf(config.getOrDefault("modelName",config.get("servedModelName")));
   if(model==null||model.equals("null")||model.isBlank())throw new BusinessException("INVALID_DEPLOYMENT_CONFIG","modelName is required");
   String key=secret(config);
   try{
     var request=client.post().uri(endpoint).contentType(org.springframework.http.MediaType.APPLICATION_JSON);
     if(key!=null)request=request.header("Authorization","Bearer "+key);
     Object headers=config.get("headers");
     if(headers instanceof Map<?,?> values)for(var entry:values.entrySet()){
       String name=String.valueOf(entry.getKey());
       if(name.equalsIgnoreCase("Host")||name.equalsIgnoreCase("Content-Length"))continue;
       request=request.header(name,String.valueOf(entry.getValue()));
     }
     Map<String,Object> body=new LinkedHashMap<>();body.put("model",model);body.put("messages",messages);
     body.put("temperature",config.getOrDefault("temperature",0));
     if(config.containsKey("maxTokens"))body.put("max_tokens",config.get("maxTokens"));
     return request.body(body).retrieve().body(Map.class);
   }catch(Exception e){throw new BusinessException("INFERENCE_REQUEST_FAILED",e.getMessage());}
 }
 private String required(Map<String,Object> config,String key){Object value=config.get(key);if(value==null||String.valueOf(value).isBlank())throw new BusinessException("INVALID_DEPLOYMENT_CONFIG",key+" is required");return String.valueOf(value);}
 private String secret(Map<String,Object> config){
   Object env=config.get("apiKeyEnv");if(env!=null&&!String.valueOf(env).isBlank()){
     String value=System.getenv(String.valueOf(env));if(value==null||value.isBlank())throw new BusinessException("MISSING_SECRET","environment variable "+env+" is not set");return value;
   }
   Object direct=config.get("apiKey");return direct==null||String.valueOf(direct).isBlank()?null:String.valueOf(direct);
 }
}
