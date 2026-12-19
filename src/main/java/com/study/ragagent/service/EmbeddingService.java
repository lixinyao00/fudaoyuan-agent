package com.study.ragagent.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.study.ragagent.config.AiConfig;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import okhttp3.*;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;

/**
 * 向量化服务
 * 调用 OpenAI 兼容的 Embedding API，失败后由调用方降级为关键词检索。
 */
@Slf4j
@Service
public class EmbeddingService {

    private final AiConfig.EmbeddingConfig config;
    private final OkHttpClient client;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public EmbeddingService(AiConfig aiConfig) {
        config = aiConfig.getEmbedding();
        client = new OkHttpClient.Builder()
                .callTimeout(Duration.ofMillis(Math.max(1, config.getTimeoutMs())))
                .retryOnConnectionFailure(false)
                .build();
    }

    @PostConstruct
    void logConfiguration() {
        if (!isConfigured()) log.info("Embedding 未配置完整，使用关键词检索");
    }

    public boolean isConfigured() {
        return StringUtils.hasText(config.getBaseUrl()) && StringUtils.hasText(config.getModel())
                && (!config.isApiKeyRequired() || StringUtils.hasText(config.getApiKey()));
    }

    public float[] embed(String text) throws Exception {
        return embedBatch(List.of(text)).get(0);
    }

    public List<float[]> embedBatch(List<String> texts) throws Exception {
        if (!isConfigured()) {
            throw new IllegalStateException("Embedding 未配置完整，向量检索不可用");
        }

        String url = config.getBaseUrl().replaceFirst("/+$", "") + "/embeddings";
        String requestBody = objectMapper.writeValueAsString(new EmbeddingRequest(config.getModel(), texts));

        var request = new Request.Builder()
                .url(url)
                .post(RequestBody.create(requestBody, MediaType.get("application/json")));
        if (StringUtils.hasText(config.getApiKey())) {
            request.header("Authorization", "Bearer " + config.getApiKey());
        }

        try (Response response = client.newCall(request.build()).execute()) {
            String body = response.body() != null ? response.body().string() : "";
            if (!response.isSuccessful()) {
                throw new RuntimeException("Embedding API 调用失败: " + response.code());
            }
            return readVectors(objectMapper.readTree(body).path("data"), texts.size());
        }
    }

    private List<float[]> readVectors(JsonNode data, int count) {
        if (!data.isArray() || data.size() != count) {
            throw new IllegalStateException("Embedding API 返回的向量数量不正确");
        }
        float[][] vectors = new float[count][];
        for (int i = 0; i < count; i++) {
            JsonNode row = data.get(i);
            int index = row.path("index").asInt(i);
            JsonNode embedding = row.path("embedding");
            if (index < 0 || index >= count || vectors[index] != null
                    || !embedding.isArray() || embedding.size() != config.getDimension()) {
                throw new IllegalStateException("Embedding API 返回的向量索引或维度不正确");
            }
            float[] vector = new float[config.getDimension()];
            for (int j = 0; j < vector.length; j++) {
                vector[j] = (float) embedding.get(j).asDouble(Double.NaN);
                if (!Float.isFinite(vector[j])) {
                    throw new IllegalStateException("Embedding API 返回了无效的向量数值");
                }
            }
            vectors[index] = vector;
        }
        return Arrays.asList(vectors);
    }

    private record EmbeddingRequest(String model, List<String> input) {}
}
