package com.sftmaster;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sftmaster.service.TaskQueueService;
import com.sftmaster.task.TaskMessageFactory;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Opt in with a local redis-server executable; no Docker or production Redis is used. */
class RedisQueueIntegrationTest {
 @TempDir static Path directory;
 static Process server;
 static LettuceConnectionFactory connections;
 static StringRedisTemplate redis;

 @BeforeAll static void startRedis() throws Exception {
   String executable=System.getenv("SFT_TEST_REDIS_SERVER");
   assumeTrue(executable!=null&&!executable.isBlank(),"set SFT_TEST_REDIS_SERVER to run real Redis protocol tests");
   int port;
   try(var socket=new ServerSocket(0)){port=socket.getLocalPort();}
   server=new ProcessBuilder(executable,"--bind","127.0.0.1","--port",String.valueOf(port),"--save","","--appendonly","no",
     "--dir",directory.toString(),"--logfile",directory.resolve("redis.log").toString()).start();
   connections=new LettuceConnectionFactory("127.0.0.1",port);
   connections.afterPropertiesSet();connections.start();
   redis=new StringRedisTemplate(connections);
   long deadline=System.nanoTime()+Duration.ofSeconds(8).toNanos();
   while(true){
     try(var connection=connections.getConnection()){assertEquals("PONG",connection.ping());break;}
     catch(RuntimeException unavailable){
       if(!server.isAlive()||System.nanoTime()>deadline)throw unavailable;
       Thread.sleep(20);
     }
   }
 }

 @AfterAll static void stopRedis() throws Exception {
   if(connections!=null)connections.destroy();
   if(server!=null){server.destroy();if(!server.waitFor(5,TimeUnit.SECONDS)){server.destroyForcibly();server.waitFor(5,TimeUnit.SECONDS);}}
 }

 @Test void concurrentOutboxPublicationCreatesOneStreamEntry() throws Exception {
   String stream="test:"+UUID.randomUUID();
   var queue=new TaskQueueService(redis,new TaskMessageFactory(),stream,new ObjectMapper());
   var callers=Executors.newFixedThreadPool(16);
   var start=new CountDownLatch(1);
   try {
     var futures=new ArrayList<java.util.concurrent.Future<?>>();
     for(int i=0;i<16;i++)futures.add(callers.submit(()->{
       assertTrue(start.await(5,TimeUnit.SECONDS));queue.publish(7,"TRAIN",9,"{}","one-event");return null;
     }));
     start.countDown();
     for(var future:futures)future.get(8,TimeUnit.SECONDS);
     assertEquals(1L,redis.opsForStream().size(stream));
     var messages=redis.opsForStream().range(stream,org.springframework.data.domain.Range.unbounded());
     assertEquals("9",messages.get(0).getValue().get("referenceId"));
     assertEquals("one-event",messages.get(0).getValue().get("outboxId"));
   } finally {callers.shutdownNow();assertTrue(callers.awaitTermination(5,TimeUnit.SECONDS));}
 }

 @Test void managedStopUsesOwnerInboxWhileExternalStopUsesSharedStream() throws Exception {
   String stream="test:"+UUID.randomUUID();
   var json=new ObjectMapper();
   var queue=new TaskQueueService(redis,new TaskMessageFactory(),stream,json);
   queue.publish(1,"STOP_DEPLOYMENT",1,json.writeValueAsString(Map.of("backendType","VLLM","targetWorkerId","owner-1")),"local-stop");
   queue.publish(1,"STOP_DEPLOYMENT",1,json.writeValueAsString(Map.of("backendType","VLLM","targetWorkerId","owner-1")),"local-stop");
   queue.publish(2,"STOP_DEPLOYMENT",2,json.writeValueAsString(Map.of("backendType","EXTERNAL_OPENAI_COMPATIBLE")),"external-stop");
   assertEquals(1L,redis.opsForStream().size(stream+":worker:owner-1"));
   assertEquals(1L,redis.opsForStream().size(stream));
   assertThrows(IllegalArgumentException.class,()->queue.publish(3,"STOP_DEPLOYMENT",3,"{\"backendType\":\"VLLM\"}","bad-stop"));
 }

 @Test void cancellationFlagIsVisibleBeforeCommandConsumption(){
   String stream="test:"+UUID.randomUUID();
   var queue=new TaskQueueService(redis,new TaskMessageFactory(),stream,new ObjectMapper());
   queue.requestCancel(12345);
   queue.publish(12345,"CANCEL_TRAINING",12345,"{}","cancel");
   assertEquals("true",redis.opsForValue().get("sft:task:cancel:12345"));
   assertEquals(1L,redis.opsForStream().size(stream));
 }
}
