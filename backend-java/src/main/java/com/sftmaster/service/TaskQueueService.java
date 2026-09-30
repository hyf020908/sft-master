package com.sftmaster.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sftmaster.task.TaskMessageFactory;
import java.util.ArrayList;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

@Service
public class TaskQueueService {
    // Atomic publication avoids duplicate XADD when Redis succeeds but the SQL SENT update fails.
    // The TTL bounds Redis memory; database claims still fence duplicate deliveries after expiry.
    private static final DefaultRedisScript<String> PUBLISH = new DefaultRedisScript<>("""
        local previous = redis.call('GET', KEYS[2])
        if previous then return previous end
        local id = redis.call('XADD', KEYS[1], '*', unpack(ARGV))
        redis.call('SET', KEYS[2], id, 'EX', 604800)
        return id
        """, String.class);
    private final StringRedisTemplate redis;
    private final TaskMessageFactory factory;
    private final String stream;
    private final ObjectMapper json;

    public TaskQueueService(StringRedisTemplate redis, TaskMessageFactory factory, @Value("${sft.task-stream}") String stream, ObjectMapper json) {
        this.redis = redis;
        this.factory = factory;
        this.stream = stream;
        this.json = json;
    }

    public void publish(long taskId, String type, long referenceId, String payload, String outboxId) {
        var fields = new java.util.LinkedHashMap<>(factory.create(taskId, type, referenceId, payload));
        fields.put("outboxId", outboxId);
        var args = new ArrayList<String>();
        fields.forEach((key, value) -> { args.add(key); args.add(value); });
        String destination = stream;
        if ("STOP_DEPLOYMENT".equals(type)) {
            try {
                var body = json.readTree(payload);
                if (!"EXTERNAL_OPENAI_COMPATIBLE".equals(body.path("backendType").asText())) {
                    String worker = body.path("targetWorkerId").asText();
                    if (worker.isBlank()) throw new IllegalArgumentException("local deployment stop requires targetWorkerId");
                    destination = stream + ":worker:" + worker;
                }
            } catch (JsonProcessingException error) {
                throw new IllegalArgumentException("invalid stop deployment payload", error);
            }
        }
        String published = redis.execute(PUBLISH, List.of(destination, stream + ":published:" + outboxId), args.toArray());
        if (published == null || published.isBlank()) throw new IllegalStateException("Redis did not acknowledge task publication");
    }

    public void requestCancel(long runId) {
        redis.opsForValue().set("sft:task:cancel:" + runId, "true");
    }

    public Object progress(long runId) {
        return redis.opsForHash().entries("sft:task:progress:" + runId);
    }
}
