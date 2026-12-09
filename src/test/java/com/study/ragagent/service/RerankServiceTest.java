package com.study.ragagent.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.study.ragagent.config.AiConfig;
import com.study.ragagent.domain.entity.KnowledgeChunk;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class RerankServiceTest {
    private final AiConfig ai = new AiConfig();
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicReference<JsonNode> received = new AtomicReference<>();
    private HttpServer server;
    private String base;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        ai.getRerank().setEnabled(true);
        ai.getRerank().setApiKey("test-only");
        ai.getRerank().setModel("test-rerank");
        ai.getRerank().setMinScore(0.5);
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void sortsByScoreAndFiltersBelowThreshold() {
        String path = "/v1/rerank";
        respond(path, 200, """
                {"results":[{"index":0,"relevance_score":0.6},{"index":1,"relevance_score":0.2},
                            {"index":2,"relevance_score":0.9}]}
                """);
        assertThat(rank(path)).extracting(KnowledgeChunk::getId).containsExactly(3L, 1L);
        assertThat(received.get().path("documents").size()).isEqualTo(3);
    }

    @Test
    void readsDashScopeRequestAndResponseShape() {
        String path = "/api/v1/services/rerank/text-rerank/text-rerank";
        respond(path, 200, """
                {"output":{"results":[{"index":1,"relevance_score":0.9}]}}
                """);
        assertThat(rank(path)).extracting(KnowledgeChunk::getId).containsExactly(2L);
        assertThat(received.get().path("input").path("query").asText()).isEqualTo("学生请假");
        assertThat(received.get().path("parameters").path("top_n").asInt()).isEqualTo(3);
    }

    @Test
    void retainsRecallOrderWhenUpstreamFails() {
        String path = "/rerank";
        respond(path, 503, "{}");
        ai.getRerank().setTopN(2);
        assertThat(rank(path)).extracting(KnowledgeChunk::getId).containsExactly(1L, 2L);
    }

    private List<KnowledgeChunk> rank(String path) {
        ai.getRerank().setBaseUrl(base + path);
        var chunks = List.of(chunk(1), chunk(2), chunk(3));
        return new RerankService(ai, json).rank("学生请假", chunks);
    }

    private void respond(String path, int status, String response) {
        server.createContext(path, exchange -> {
            try (exchange) {
                received.set(json.readTree(exchange.getRequestBody()));
                byte[] payload = response.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, payload.length);
                exchange.getResponseBody().write(payload);
            }
        });
    }

    private static KnowledgeChunk chunk(long id) {
        var chunk = new KnowledgeChunk();
        chunk.setId(id);
        chunk.setContent("片段" + id);
        return chunk;
    }
}
