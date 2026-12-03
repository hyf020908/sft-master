package com.sftmaster.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sftmaster.common.ApiResponse;
import com.sftmaster.exception.BusinessException;
import com.sftmaster.service.PlatformService;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
public class ResearchController {
    private final PlatformService platform;
    private final JdbcTemplate db;
    private final ObjectMapper json;

    public ResearchController(PlatformService platform, JdbcTemplate db, ObjectMapper json) {
        this.platform = platform;
        this.db = db;
        this.json = json;
    }

    @GetMapping("/deployments/{id}/health")
    public ApiResponse<?> health(@PathVariable long id) {
        platform.get("model_deployments", id);
        return ApiResponse.ok(db.queryForList("select * from deployment_health where deployment_id=?", id));
    }

    @GetMapping("/training-runs/{id}/compare/{other}")
    public ApiResponse<?> compare(@PathVariable long id, @PathVariable long other) {
        return ApiResponse.ok(List.of(snapshot(id), snapshot(other)));
    }

    private Map<String,Object> snapshot(long id) {
        var run = platform.get("training_runs", id);
        var experiment = platform.get("experiments", ((Number)run.get("experiment_id")).longValue());
        var evaluations = db.queryForList("select distinct e.id,e.summary_json from evaluation_runs e " +
            "join model_deployments d on d.id=e.base_deployment_id or d.id=e.candidate_deployment_id " +
            "join model_artifacts m on m.id=d.model_artifact_id where m.training_run_id=? order by e.id", id);
        return Map.of("run",run,"experiment",experiment,"evaluations",evaluations,"attempts",
            db.queryForList("select attempt_number,config_json,status from training_attempts where training_run_id=? order by attempt_number", id));
    }

    @GetMapping("/dataset-versions/{id}/preview")
    public ApiResponse<?> preview(@PathVariable long id) throws IOException {
        var version = platform.get("dataset_versions", id);
        if (!"VALID".equals(version.get("validation_status"))) throw new BusinessException("DATASET_NOT_VALID","version is not ready");
        Path dataset = Path.of(version.get("normalized_file_path").toString());
        Path file = dataset.resolveSibling("preview.json");
        if (Files.exists(file)) return ApiResponse.ok(json.readTree(file.toFile()));
        try (var lines = Files.lines(dataset)) {
            return ApiResponse.ok(lines.limit(3).toList());
        }
    }

    @GetMapping("/evaluations/{id}/compare/{other}")
    public ApiResponse<?> compareEvaluations(@PathVariable long id, @PathVariable long other) throws IOException {
        var first = platform.get("evaluation_runs",id);
        var second = platform.get("evaluation_runs",other);
        if (!Objects.equals(first.get("dataset_version_id"), second.get("dataset_version_id")))
            throw new BusinessException("DIFFERENT_DATASET","select evaluations on the same frozen version");
        var previous = new HashMap<String,Deque<Double>>();
        for (var row : platform.samples(id)) {
            var metrics = metadata(row);
            if (metrics.get("sampleId") != null) previous.computeIfAbsent(metrics.get("sampleId").toString(),k -> new ArrayDeque<>()).add(exactMatch(metrics));
        }
        var changes = new ArrayList<Map<String,Object>>();
        for (var row : platform.samples(other)) {
            var metrics = metadata(row);
            if (metrics.get("sampleId")==null) continue;
            var key = metrics.get("sampleId").toString();
            if (previous.containsKey(key) && !previous.get(key).isEmpty()) changes.add(Map.of("sampleId",key,"tag",metrics.getOrDefault("tag","default"),
                "input",row.get("input_text"),"previous",previous.get(key).remove(),"current",exactMatch(metrics),"sample",row.get("id")));
        }
        return ApiResponse.ok(changes);
    }

    private double exactMatch(Map<String,Object> metrics) {
        return ((Number)((Map<?,?>)metrics.get("candidate")).get("exactMatch")).doubleValue();
    }

    @PostMapping("/evaluations/{id}/samples/{sampleId}/regression")
    public ApiResponse<?> reserve(@PathVariable long id, @PathVariable long sampleId) throws IOException {
        var evaluation = platform.get("evaluation_runs", id);
        var sample = platform.get("evaluation_samples", sampleId);
        if (((Number)sample.get("evaluation_run_id")).longValue()!=id)
            throw new BusinessException("NOT_FOUND","sample not in evaluation");
        var metrics = metadata(sample);
        if (metrics.get("sampleId")==null) throw new BusinessException("MISSING_HISTORY","rerun evaluation to capture full context");
        db.update("insert into regression_cases(user_id,sample_key,sample_id) values(?,?,?) on duplicate key update sample_id=values(sample_id)",
            evaluation.get("user_id"),metrics.get("sampleId"),sampleId);
        return ApiResponse.ok(Map.of("sampleId",sampleId));
    }

    private Map<String,Object> metadata(Map<String,Object> sample) throws IOException {
        return json.readValue(sample.get("automatic_metrics_json").toString(), new TypeReference<>() {});
    }

    @GetMapping(value="/evaluations/{id}/export/{kind}", produces="application/x-ndjson")
    public String export(@PathVariable long id, @PathVariable String kind) throws IOException {
        var evaluation = platform.get("evaluation_runs", id);
        boolean regression = kind.equals("regression");
        if (!regression && !kind.equals("preference")) throw new BusinessException("INVALID_FORMAT","unknown export");
        var version = platform.get("dataset_versions", ((Number)evaluation.get("dataset_version_id")).longValue());
        if (!regression && version.get("data_format").toString().endsWith("_SPLIT"))
            throw new BusinessException("HELD_OUT_DATA","test partition is reserved for evaluation");
        var reserved = new HashSet<>(db.queryForList("select sample_key from regression_cases where user_id=?", String.class, evaluation.get("user_id")));
        var result = new StringBuilder();
        for (var sample : platform.samples(id)) {
            var metrics = metadata(sample);
            Object key = metrics.get("sampleId");
            if (key == null || reserved.contains(key) != regression) continue;
            if (!(metrics.get("messages") instanceof List<?> messages) || messages.isEmpty()) continue;
            var turns = new ArrayList<>(messages);
            var row = new LinkedHashMap<String,Object>();
            row.put("sourceEvaluation", id);
            row.put("sourceSample",sample.get("id"));
            row.put("tag",metrics.get("tag"));
            row.put("messages",turns);
            if (regression) {
                row.put("output", sample.get("reference_answer"));
            } else {
                Object preference=sample.get("human_preference");
                if (!Set.of("BASE","CANDIDATE").contains(preference)) continue;
                var base=sample.get("base_answer");
                var candidate=sample.get("candidate_answer");
                if (Objects.equals(base,candidate)) continue;
                row.put("chosen", preference.equals("BASE") ? base : candidate);
                row.put("rejected", preference.equals("BASE") ? candidate : base);
            }
            result.append(json.writeValueAsString(row)).append('\n');
        }
        return result.toString();
    }
}
