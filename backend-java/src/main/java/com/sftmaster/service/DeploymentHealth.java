package com.sftmaster.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sftmaster.client.InferenceClient;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class DeploymentHealth {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final InferenceClient inference;
    private final boolean enabled;

    public DeploymentHealth(JdbcTemplate db, ObjectMapper json, InferenceClient inference,
                            @Value("${sft.health-probes:false}") boolean enabled) {
        this.db = db;
        this.json = json;
        this.inference = inference;
        this.enabled = enabled;
    }

    @Scheduled(fixedDelayString="${sft.health-interval-ms:60000}", scheduler="healthScheduler")
    public void probe() {
        if (!enabled) return;
        for (var deployment : db.queryForList("select id,endpoint_url,config_json from model_deployments where status='RUNNING'")) {
            boolean healthy;
            try {
                Map<String,Object> config = json.readValue(deployment.get("config_json").toString(), new TypeReference<>() {});
                config.put("baseUrl", deployment.get("endpoint_url"));
                config.put("maxTokens", 1);
                var result = inference.chat(config, List.of(Map.of("role","user","content","ping")));
                healthy = result != null && result.get("choices") instanceof List<?> choices && !choices.isEmpty();
            } catch (Exception ex) {
                healthy = false;
            }
            db.update("insert into deployment_health(deployment_id,checked_at,last_success_at,consecutive_failures) " +
                "values(?,now(),if(?,now(),null),?) on duplicate key update checked_at=now()," +
                "last_success_at=if(?,now(),last_success_at),consecutive_failures=if(?,0,consecutive_failures+1)",
                deployment.get("id"), healthy, healthy ? 0 : 1, healthy, healthy);
        }
    }
}
