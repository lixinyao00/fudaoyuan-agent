package com.study.ragagent.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.study.ragagent.config.AiConfig;
import com.study.ragagent.domain.entity.KnowledgeChunk;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
public class RerankService {
    private final AiConfig.RerankConfig config;
    private final ObjectMapper json;
    private final OkHttpClient http;

    RerankService(AiConfig ai, ObjectMapper json) {
        this.config = ai.getRerank();
        this.json = json;
        this.http = new OkHttpClient.Builder()
                .callTimeout(Duration.ofMillis(Math.max(1, config.getTimeoutMs())))
                .retryOnConnectionFailure(false).build();
    }

    @PostConstruct
    void logConfiguration() {
        if (!configured()) log.info("Rerank 未启用或缺少 API Key，检索沿用粗召回顺序");
    }

    List<KnowledgeChunk> rank(String question, List<KnowledgeChunk> candidates) {
        int topN = Math.max(1, config.getTopN());
        List<KnowledgeChunk> fallback = candidates.stream().limit(topN).toList();
        if (!configured() || candidates.size() < 2) {
            log.debug("跳过 Rerank，候选数 {}", candidates.size());
            return fallback;
        }
        try {
            var documents = candidates.stream().map(KnowledgeChunk::getContent).toList();
            var url = config.getBaseUrl();
            Map<String, ?> body = url.contains("/services/rerank/")
                    ? Map.of("model", config.getModel(), "input", Map.of("query", question, "documents", documents),
                            "parameters", Map.of("top_n", Math.min(topN, documents.size())))
                    : Map.of("model", config.getModel(), "query", question, "documents", documents,
                            "top_n", Math.min(topN, documents.size()));
            Request request = new Request.Builder().url(url).header("Authorization", "Bearer " + config.getApiKey())
                    .post(RequestBody.create(json.writeValueAsString(body), MediaType.get("application/json"))).build();
            try (var response = http.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    log.warn("Rerank 返回 HTTP {}，沿用粗召回顺序", response.code());
                    return fallback;
                }
                JsonNode root = json.readTree(response.body().byteStream());
                JsonNode results = root.has("results") ? root.path("results") : root.path("output").path("results");
                return ordered(results, candidates, topN);
            }
        } catch (Exception e) {
            log.warn("Rerank 不可用，沿用粗召回顺序（{}）", e.getClass().getSimpleName());
            return fallback;
        }
    }

    private List<KnowledgeChunk> ordered(JsonNode results, List<KnowledgeChunk> candidates, int topN) {
        if (!results.isArray()) throw new IllegalArgumentException("缺少 results");
        List<Score> scores = new ArrayList<>();
        for (JsonNode row : results) {
            var index = row.path("index");
            var score = row.path("relevance_score");
            if (!index.isIntegralNumber() || !index.canConvertToInt() || index.intValue() < 0
                    || index.intValue() >= candidates.size() || !score.isNumber()) {
                throw new IllegalArgumentException("Rerank 结果格式无效");
            }
            if (score.doubleValue() >= config.getMinScore()) scores.add(new Score(index.intValue(), score.doubleValue()));
        }
        return scores.stream().sorted(Comparator.comparingDouble(Score::value).reversed())
                .map(score -> candidates.get(score.index())).distinct().limit(topN).toList();
    }

    private boolean configured() {
        return config.isEnabled() && StringUtils.hasText(config.getApiKey()) && StringUtils.hasText(config.getBaseUrl());
    }

    private record Score(int index, double value) {}
}
