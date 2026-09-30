package com.sftmaster;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sftmaster.client.InferenceClient;
import com.sftmaster.exception.BusinessException;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;
import static org.junit.jupiter.api.Assertions.*;

class InferenceClientTest {
 @Test void stalledInferenceReleasesConversationRequest() throws Exception {
   HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
   var serverThreads=Executors.newCachedThreadPool();
   var release=new CountDownLatch(1);
   server.setExecutor(serverThreads);
   server.createContext("/v1/chat/completions",exchange->{
     try {release.await(5,TimeUnit.SECONDS);} catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
     finally {exchange.close();}
   });
   server.start();
   try {
     var client=new InferenceClient(RestClient.builder(),1000,100);
     var config=Map.<String,Object>of("baseUrl","http://127.0.0.1:"+server.getAddress().getPort(),"modelName","test");
     assertTimeoutPreemptively(Duration.ofSeconds(3),()->{
       var failure=assertThrows(BusinessException.class,()->client.chat(config,List.of(Map.of("role","user","content","hello"))));
       assertEquals("INFERENCE_REQUEST_FAILED",failure.getCode());
     });
   } finally {release.countDown();server.stop(0);serverThreads.shutdownNow();}
 }

 @Test void simultaneousRequestsKeepTheirOwnBodiesAndHeaders() throws Exception {
   HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
   var serverThreads=Executors.newCachedThreadPool();
   var callers=Executors.newFixedThreadPool(12);
   var json=new ObjectMapper();
   server.setExecutor(serverThreads);
   server.createContext("/v1/chat/completions",exchange->{
     try {
       var body=json.readTree(exchange.getRequestBody());
       var content=body.get("messages").get(0).get("content").asText();
       var auth=exchange.getRequestHeaders().getFirst("Authorization");
       byte[] reply=json.writeValueAsString(Map.of("content",content,"auth",auth)).getBytes(StandardCharsets.UTF_8);
       exchange.getResponseHeaders().set("Content-Type","application/json");
       exchange.sendResponseHeaders(200,reply.length);
       exchange.getResponseBody().write(reply);
     } finally {exchange.close();}
   });
   server.start();
   try {
     var client=new InferenceClient(RestClient.builder(),1000,3000);
     var start=new CountDownLatch(1);
     var work=new java.util.ArrayList<java.util.concurrent.Future<Map<String,Object>>>();
     for(int i=0;i<12;i++){
       final int number=i;
       work.add(callers.submit(()->{
         assertTrue(start.await(3,TimeUnit.SECONDS));
         return client.chat(Map.of("baseUrl","http://127.0.0.1:"+server.getAddress().getPort(),"modelName","test","apiKey","key-"+number),
           List.of(Map.of("role","user","content","message-"+number)));
       }));
     }
     start.countDown();
     for(int i=0;i<work.size();i++){
       var response=work.get(i).get(5,TimeUnit.SECONDS);
       assertEquals("message-"+i,response.get("content"));
       assertEquals("Bearer key-"+i,response.get("auth"));
     }
   } finally {callers.shutdownNow();server.stop(0);serverThreads.shutdownNow();}
 }
}
