package com.study.ragagent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Data
@Configuration
@ConfigurationProperties(prefix = "ai")
public class AiConfig {
    private String provider;
    private ChatProvider deepseek = new ChatProvider();
    private ChatProvider qwen = new ChatProvider();
    private EmbeddingConfig embedding = new EmbeddingConfig();
    private RerankConfig rerank = new RerankConfig();

    public ChatProvider chatProvider() {
        return "qwen".equalsIgnoreCase(provider) ? qwen : deepseek;
    }

    @Data
    public static class ChatProvider {
        private String apiKey;
        private String baseUrl;
        private String model;
        private int maxTokens = 800;
        private double temperature = 0.2;
        private String reasoningEffort;
    }

    @Data
    public static class RerankConfig {
        private boolean enabled;
        private String baseUrl;
        private String apiKey;
        private String model;
        private int topN = 5;
        private double minScore;
        private int timeoutMs = 1500;
    }

    @Data
    public static class EmbeddingConfig {
        private String baseUrl;
        private String apiKey;
        private boolean apiKeyRequired = true;
        private String model;
        private int dimension = 1024;
        private int timeoutMs = 4000;
    }
}
