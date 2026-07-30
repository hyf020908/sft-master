package com.sftmaster.client;
import java.util.*;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
@Component
public class InferenceClient {
 private final RestClient client=RestClient.create();
 @SuppressWarnings("unchecked")
 public Map<String,Object> chat(String endpoint,String model,List<Map<String,String>> messages){
   return client.post().uri(endpoint.replaceAll("/$","")+"/chat/completions")
     .body(Map.of("model",model,"messages",messages)).retrieve().body(Map.class);
 }
}
