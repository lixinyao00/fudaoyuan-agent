package com.study.ragagent.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.study.ragagent.config.AiConfig;
import com.study.ragagent.config.ChatClientConfig;
import com.study.ragagent.config.KnowledgeBaseProperties;
import com.study.ragagent.config.SystemConfigInitializer;
import com.study.ragagent.domain.entity.CrisisAlert;
import com.study.ragagent.domain.entity.KnowledgeChunk;
import com.study.ragagent.mapper.CrisisAlertMapper;
import com.study.ragagent.mapper.KnowledgeChunkMapper;
import javax.sql.DataSource;
import okhttp3.EventListener;
import okhttp3.OkHttpClient;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.fail;

@EnabledIfSystemProperty(named = "rag.eval.live", matches = "true")
class RagLiveEvaluationTest {
    private static final Path DATASET = Path.of("eval/rag_eval_dataset.json");
    private static final Path HANDBOOK = Path.of("src/main/resources/kb/student-handbook.md");

    @Test
    void evaluate() {
        // Service and library diagnostics can contain provider-controlled text. Only emit
        // the fixed stage labels and validated, explicitly selected result fields below.
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("ROOT");
        var previousLevel = logger.getLevel();
        logger.setLevel(ch.qos.logback.classic.Level.OFF);
        try (var context = new AnnotationConfigApplicationContext()) {
            require("true".equals(System.getenv("RAG_REDIS_ENABLED")), "Local Redis was not enabled");
            context.getEnvironment().getPropertySources().addLast(new YamlPropertySourceLoader()
                    .load("rag-defaults", new ClassPathResource("application.yml")).get(0));
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("evaluation", Map.of(
                    "ai.rerank.enabled", "true",
                    "ai.rerank.api-key", "${DASHSCOPE_API_KEY}",
                    "ai.rerank.model", "gte-rerank-v2",
                    "rag.redis.enabled", "true",
                    "milvus.enabled", "false",
                    "rag.cache.enabled", "true")));
            context.addBeanFactoryPostProcessor(factory -> factory.setConversionService(
                    org.springframework.boot.convert.ApplicationConversionService.getSharedInstance()));
            context.register(IsolatedConfig.class);
            context.refresh();
            run(context);
        } catch (CheckFailed e) {
            fail(e.getMessage());
        } catch (Exception e) {
            var chain = new ArrayList<String>();
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                String step = cause.getClass().getSimpleName();
                if (cause instanceof org.springframework.beans.factory.BeanCreationException bean
                        && bean.getBeanName() != null && bean.getBeanName().matches("[a-zA-Z0-9.$]+")) {
                    step += "[" + bean.getBeanName() + "]";
                }
                chain.add(step);
            }
            fail("Evaluation stopped (" + String.join(" / ", chain) + ")");
        } finally {
            logger.setLevel(previousLevel);
        }
    }

    private void run(AnnotationConfigApplicationContext context) throws Exception {
        var json = context.getBean(ObjectMapper.class);
        JsonNode dataset = json.readTree(DATASET.toFile());
        var rag = context.getBean(RagService.class);
        var ai = context.getBean(AiConfig.class);
        var cache = context.getBean(AnswerCache.class);
        var memory = context.getBean(ConversationMemory.class);
        var redis = context.getBean(StringRedisTemplate.class);
        var vectors = context.getBean(ExactCosineStore.class);
        var embedding = context.getBean(EmbeddingService.class);
        var chunks = context.getBean(KnowledgeChunkMapper.class);
        var alerts = context.getBean(CrisisAlertMapper.class);
        var rerank = new RerankProbe(context.getBean(RerankService.class));
        require("deepseek".equals(ai.getProvider()) && "cn:deepseek-v4.1-flash".equals(ai.chatProvider().getModel()),
                "Unexpected chat model");
        require("text-embedding-v3".equals(ai.getEmbedding().getModel()) && ai.getEmbedding().getDimension() == 1024
                && embedding.isConfigured(), "Unexpected embedding model, dimension, or missing key");
        require("gte-rerank-v2".equals(ai.getRerank().getModel()), "Unexpected rerank model");
        String redisVersion = redis.execute((org.springframework.data.redis.core.RedisCallback<String>)
                connection -> connection.serverCommands().info("server").getProperty("redis_version"));
        require("7.2.17".equals(redisVersion), "Unexpected Redis version");

        context.getBean(SystemConfigInitializer.class).run(null);
        byte[] handbook = Files.readAllBytes(HANDBOOK);
        var document = context.getBean(DocumentService.class).ingest("学生手册.md", handbook);
        List<KnowledgeChunk> corpus = chunks.selectList(new LambdaQueryWrapper<KnowledgeChunk>()
                .eq(KnowledgeChunk::getDocumentId, document.getId()).orderByAsc(KnowledgeChunk::getChunkIndex));
        require(!corpus.isEmpty(), "No handbook chunks");
        System.out.println("Live evaluation: indexing " + corpus.size() + " handbook chunks");
        for (KnowledgeChunk chunk : corpus) {
            vectors.insert(chunk.getId(), embed(embedding, chunk.getContent(), "handbook chunk " + chunk.getChunkIndex()));
        }
        vectors.ready = true;

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("chatModel", ai.chatProvider().getModel());
        meta.put("embeddingModel", ai.getEmbedding().getModel());
        meta.put("embeddingDimension", ai.getEmbedding().getDimension());
        meta.put("rerankModel", ai.getRerank().getModel());
        meta.put("rerankTimeoutMs", ai.getRerank().getTimeoutMs());
        meta.put("rerankMinScore", ai.getRerank().getMinScore());
        meta.put("rewriteTimeoutMs", 3000);
        meta.put("redisVersion", redisVersion);
        meta.put("database", "H2 in-memory, MySQL mode");
        meta.put("vectorStore", "exact in-process cosine, top-8");
        meta.put("handbookSha256", sha256(handbook));
        meta.put("datasetSha256", sha256(Files.readAllBytes(DATASET)));
        meta.put("chunks", corpus.size());

        var scorer = new AnchorScorer(corpus);
        var single = new ArrayList<Map<String, Object>>();
        var questions = new LinkedHashMap<String, String>();
        for (JsonNode row : dataset.path("singleTurn")) {
            String id = id(row, "A");
            String question = row.path("question").asText();
            questions.put(id, question);
            System.out.println("Live evaluation: retrieval " + id);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("id", id);
            result.put("wording", row.path("wording").asText());
            result.put("topic", row.path("topic").asText());
            result.put("question", question);
            result.put("targets", row.path("targets"));
            var relevant = scorer.relevant(row);
            result.put("relevantChunkIndices", relevant);

            ai.getRerank().setEnabled(false);
            vectors.ready = false;
            result.put("keyword", measure(() -> rag.retrieveChunks(question, null), relevant));
            vectors.ready = true;
            result.put("vector", measure(() -> {
                float[] query = embed(embedding, question, id);
                return vectors.search(query, 8).stream()
                        .map(chunkId -> chunks.findCompletedChunk(chunkId, null)).filter(Objects::nonNull)
                        .limit(5).toList();
            }, relevant));
            result.put("hybrid", hybrid(rag, vectors, rerank, question, relevant));
            ai.getRerank().setEnabled(true);
            result.put("rerank", hybrid(rag, vectors, rerank, question, relevant));
            single.add(result);
        }

        var multi = new ArrayList<Map<String, Object>>();
        var rewrite = new RewriteProbe();
        try {
            for (JsonNode row : dataset.path("multiTurn")) {
                String id = id(row, "B");
                System.out.println("Live evaluation: rewrite " + id);
                String question = row.path("question").asText();
                String first = row.path("firstQuestion").asText();
                String session = "eval-" + id;
                String sessionKey = "rag:memory:{101:" + session + "}";
                String cacheKey = cache.key(first);
                require(cacheKey != null, "Missing Redis cache generation for " + id);
                redis.delete(cacheKey);
                int before = vectors.searches;
                rag.chat(first, 101L, session);
                require(vectors.searches == before + 1 && redis.opsForList().size(sessionKey) == 1,
                        "First turn did not run hybrid retrieval and persist history for " + id);
                var history = memory.history(sessionKey);
                require(history.size() == 1 && history.get(0).question().equals(first)
                        && !history.get(0).answer().isBlank(), "Invalid first-turn history for " + id);
                var relevant = scorer.relevant(row);
                var without = hybrid(rag, vectors, rerank, question, relevant);
                rewrite.reset();
                long start = System.nanoTime();
                String rewritten = ReflectionTestUtils.invokeMethod(rag, "rewrite", question, history);
                double rewriteMs = elapsedMs(start);
                require(rewritten != null && rewrite.status != null, "No rewrite attempt observed for " + id);
                multi.add(Map.ofEntries(
                        Map.entry("id", id), Map.entry("firstQuestion", first), Map.entry("question", question),
                        Map.entry("targets", row.path("targets")), Map.entry("relevantChunkIndices", relevant),
                        Map.entry("rewriteMs", rewriteMs), Map.entry("rewritten", rewritten),
                        Map.entry("rewriteStatus", rewrite.status), Map.entry("rewriteChanged", !question.equals(rewritten)),
                        Map.entry("withoutRewrite", without),
                        Map.entry("withRewrite", hybrid(rag, vectors, rerank, rewritten, relevant))));
            }
        } finally {
            rewrite.close();
        }

        var cacheResults = new ArrayList<Map<String, Object>>();
        for (JsonNode cacheId : dataset.path("cacheIds")) {
            String id = cacheId.asText();
            String question = questions.get(id);
            require(question != null, "Unknown cache case");
            System.out.println("Live evaluation: cache " + id);
            String key = cache.key(question);
            require(key != null, "Missing Redis cache generation for " + id);
            redis.delete(key);
            require(cache.get(key) == null && Boolean.FALSE.equals(redis.hasKey(key)), "Not a cold cache for " + id);
            int before = vectors.searches;
            int rankBefore = rerank.calls.get();
            long start = System.nanoTime();
            var cold = rag.chat(question, 101L, "cold-" + id);
            double coldMs = elapsedMs(start);
            require(vectors.searches == before + 1, "Cold request did not run hybrid retrieval for " + id);
            var cached = cache.get(key);
            require(cached != null && Boolean.TRUE.equals(redis.hasKey(key)), "No Redis entry after cold request for " + id);
            int rankAfter = rerank.calls.get();
            start = System.nanoTime();
            var warm = rag.chat(question, 101L, "warm-" + id);
            double warmMs = elapsedMs(start);
            require(vectors.searches == before + 1 && rerank.calls.get() == rankAfter
                    && Objects.equals(cold.get("answer"), warm.get("answer"))
                    && Objects.equals(cold.get("references"), warm.get("references"))
                    && Objects.equals(cached.answer(), warm.get("answer"))
                    && Objects.equals(cached.references(), warm.get("references")),
                    "Warm request did not reuse the Redis answer for " + id);
            cacheResults.add(Map.of("id", id, "coldMs", coldMs, "warmMs", warmMs,
                    "verifiedRedisHit", true, "referenceCount", cached.references().size(),
                    "coldRerank", rerank.outcome(rankBefore)));
        }

        // begin() contains the authenticated alert interception and persistence used by chat().
        // Disable remote retrieval for this step so the crisis fixture stays on the machine.
        var crisis = new ArrayList<Map<String, Object>>();
        vectors.ready = false;
        ai.getRerank().setEnabled(false);
        for (JsonNode row : dataset.path("crisis")) {
            String id = id(row, "C");
            String question = row.path("question").asText();
            List<String> matches = ReflectionTestUtils.invokeMethod(rag, "detectCrisisKeywords", question);
            Object request = ReflectionTestUtils.invokeMethod(rag, "begin", question, 101L, null);
            Long logId = ReflectionTestUtils.invokeMethod(request, "logId");
            var saved = alerts.selectList(new LambdaQueryWrapper<CrisisAlert>().eq(CrisisAlert::getChatLogId, logId));
            require(saved.size() == (matches.isEmpty() ? 0 : 1), "Alert row mismatch for " + id);
            String level = "";
            if (!saved.isEmpty()) {
                var alert = saved.get(0);
                require(String.join(",", matches).equals(alert.getMatchedKeywords()) && alert.getUserId() == 101L
                        && question.equals(alert.getQuestion()) && Boolean.FALSE.equals(alert.getHandled()),
                        "Incorrect alert data for " + id);
                level = alert.getLevel();
            }
            crisis.add(Map.of("id", id, "question", question, "caseType", row.path("caseType").asText(),
                    "expectedAlert", row.path("expectedAlert").asBoolean(), "matchedKeywords", matches,
                    "actualAlert", !saved.isEmpty(), "level", level));
        }
        var output = Map.of("environment", meta, "singleTurn", single, "multiTurn", multi,
                "cache", cacheResults, "crisis", crisis);
        String outputJson = json.writerWithDefaultPrettyPrinter().writeValueAsString(output);
        for (String name : List.of("DEEPSEEK_API_KEY", "DASHSCOPE_API_KEY", "DEEPSEEK_BASE_URL")) {
            String value = System.getenv(name);
            require(value == null || value.isEmpty() || !outputJson.contains(value), "Output contains restricted content");
        }
        Files.writeString(Path.of("target/rag-live-evaluation.json"), outputJson);
    }

    private static Map<String, Object> hybrid(RagService rag, ExactCosineStore store, RerankProbe rerank,
                                               String question, List<Integer> relevant) {
        int searches = store.searches;
        int rankCalls = rerank.calls.get();
        var outcome = measure(() -> rag.retrieveChunks(question, null), relevant);
        require(store.searches == searches + 1, "Hybrid retrieval did not reach exact cosine search");
        outcome.put("rerank", rerank.outcome(rankCalls));
        return outcome;
    }

    private static Map<String, Object> measure(java.util.function.Supplier<List<KnowledgeChunk>> retrieval,
                                                List<Integer> relevant) {
        long start = System.nanoTime();
        var result = retrieval.get();
        double ms = elapsedMs(start);
        List<Integer> indices = result.stream().map(KnowledgeChunk::getChunkIndex).toList();
        var hit = new HashSet<>(relevant);
        int rank = 0;
        for (int i = 0; i < indices.size(); i++) {
            if (hit.contains(indices.get(i))) {
                rank = i + 1;
                break;
            }
        }
        var measured = new LinkedHashMap<String, Object>();
        measured.put("latencyMs", ms);
        measured.put("chunkIndices", indices);
        measured.put("firstRelevantRank", rank);
        return measured;
    }

    private static float[] embed(EmbeddingService service, String text, String label) {
        try {
            float[] vector = service.embed(text);
            require(vector.length == 1024, "Wrong vector dimension for " + label);
            return vector;
        } catch (Exception e) {
            // Do not surface provider response bodies or exception messages.
            throw new CheckFailed("Embedding failed for " + label + " (" + e.getClass().getSimpleName() + ")");
        }
    }

    private static double elapsedMs(long start) {
        return (System.nanoTime() - start) / 1_000_000.0;
    }

    private static String id(JsonNode fixture, String prefix) {
        String id = fixture.path("id").asText();
        require(id.matches(prefix + "[0-9]{2}"), "Unexpected case ID");
        return id;
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new CheckFailed(message);
    }

    private static class CheckFailed extends RuntimeException {
        CheckFailed(String message) {
            super(message);
        }
    }

    private record AnchorScorer(List<KnowledgeChunk> corpus, List<String> text) {
        AnchorScorer(List<KnowledgeChunk> corpus) {
            this(corpus, corpus.stream().map(chunk -> normalize(chunk.getContent())).toList());
        }

        List<Integer> relevant(JsonNode row) {
            var anchors = new ArrayList<String>();
            row.path("targets").forEach(target -> anchors.add(normalize(target.path("anchor").asText())));
            require(!anchors.isEmpty() && anchors.stream().noneMatch(String::isBlank), "Missing fixture anchor");
            var hits = new ArrayList<Integer>();
            for (int i = 0; i < text.size(); i++) {
                if (anchors.stream().anyMatch(text.get(i)::contains)) hits.add(corpus.get(i).getChunkIndex());
            }
            return hits;
        }

        private static String normalize(String text) {
            return Normalizer.normalize(text, Normalizer.Form.NFKC).replaceAll("[\\s\\p{Z}\\p{P}]", "");
        }
    }

    private static class ExactCosineStore extends VectorStoreService {
        private final Map<Long, double[]> unitVectors = new LinkedHashMap<>();
        private boolean ready;
        private int searches;

        @Override
        public boolean isReady() {
            return ready;
        }

        @Override
        public void insert(long chunkId, float[] vector) {
            unitVectors.put(chunkId, unit(vector));
        }

        @Override
        public List<Long> search(float[] vector, int topK) {
            require(topK == 8, "Unexpected cosine search limit");
            double[] query = unit(vector);
            searches++;
            return unitVectors.entrySet().stream()
                    .map(row -> new ScoredChunk(row.getKey(), dot(row.getValue(), query)))
                    .sorted(Comparator.comparingDouble(ScoredChunk::cosine).reversed()
                            .thenComparingLong(ScoredChunk::id))
                    .limit(topK).map(ScoredChunk::id).toList();
        }

        private static double[] unit(float[] vector) {
            require(vector.length == 1024, "Invalid cosine vector dimension");
            double[] unit = new double[vector.length];
            double sum = 0;
            for (int i = 0; i < vector.length; i++) {
                unit[i] = vector[i];
                sum += unit[i] * unit[i];
            }
            require(Double.isFinite(sum) && sum > 0, "Invalid cosine vector norm");
            double length = Math.sqrt(sum);
            for (int i = 0; i < unit.length; i++) unit[i] /= length;
            return unit;
        }

        private static double dot(double[] left, double[] right) {
            double sum = 0;
            for (int i = 0; i < left.length; i++) sum += left[i] * right[i];
            return sum;
        }

        private record ScoredChunk(long id, double cosine) {}
    }

    private static class RerankProbe {
        private final AtomicInteger calls = new AtomicInteger();
        private int status;

        RerankProbe(RerankService service) {
            OkHttpClient client = (OkHttpClient) ReflectionTestUtils.getField(service, "http");
            var instrumented = Objects.requireNonNull(client).newBuilder().eventListener(new EventListener() {
                @Override
                public void callStart(okhttp3.Call call) {
                    calls.incrementAndGet();
                    status = 0;
                }

                @Override
                public void responseHeadersEnd(okhttp3.Call call, okhttp3.Response response) {
                    status = response.code();
                }

                @Override
                public void callFailed(okhttp3.Call call, java.io.IOException e) {
                    status = 0;
                }
            }).build();
            ReflectionTestUtils.setField(service, "http", instrumented);
        }

        Map<String, Object> outcome(int priorCalls) {
            require(calls.get() - priorCalls <= 1, "Unexpected rerank call count");
            return Map.of("attempted", calls.get() > priorCalls,
                    "httpStatus", calls.get() > priorCalls ? status : 0);
        }
    }

    private static class RewriteProbe extends ch.qos.logback.core.AppenderBase<ch.qos.logback.classic.spi.ILoggingEvent> {
        private final ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(RagService.class);
        private final ch.qos.logback.classic.Level previousLevel = logger.getLevel();
        private final boolean previousAdditivity = logger.isAdditive();
        private String status;

        RewriteProbe() {
            logger.setAdditive(false);
            logger.setLevel(ch.qos.logback.classic.Level.DEBUG);
            start();
            logger.addAppender(this);
        }

        @Override
        protected void append(ch.qos.logback.classic.spi.ILoggingEvent event) {
            if (event.getMessage().equals("已使用会话历史改写追问")) status = "accepted";
            if (event.getMessage().startsWith("追问改写失败，使用原问题检索")) status = "exception_fallback";
        }

        void reset() {
            // The remaining production return path is empty/overlong output or a skipped
            // rewrite. All 12 fixture questions have history and satisfy the rewrite gate.
            status = "invalid_output_fallback";
        }

        void close() {
            logger.detachAppender(this);
            logger.setLevel(previousLevel);
            logger.setAdditive(previousAdditivity);
            stop();
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(KnowledgeBaseProperties.class)
    @MapperScan(basePackageClasses = KnowledgeChunkMapper.class)
    @Import({AiConfig.class, ChatClientConfig.class, EmbeddingService.class, DocumentService.class,
            RagService.class, CampusAgentTools.class, RerankService.class, ConversationMemory.class, AnswerCache.class,
            RagRedis.class, MilvusService.class, SystemConfigService.class, SystemConfigInitializer.class,
            ChatLogService.class, CrisisAlertService.class})
    static class IsolatedConfig {
        @Bean
        DataSource dataSource() {
            var source = new DriverManagerDataSource("jdbc:h2:mem:rag_evaluation;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
            new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(source);
            return source;
        }

        @Bean
        SqlSessionFactory sqlSessionFactory(DataSource dataSource) throws Exception {
            var factory = new MybatisSqlSessionFactoryBean();
            factory.setDataSource(dataSource);
            var config = new com.baomidou.mybatisplus.core.MybatisConfiguration();
            config.setMapUnderscoreToCamelCase(true);
            factory.setConfiguration(config);
            return factory.getObject();
        }

        @Bean
        ExactCosineStore vectorStoreService() {
            return new ExactCosineStore();
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }

        @Bean
        LettuceConnectionFactory redisConnectionFactory() {
            int port = Integer.parseInt(Objects.requireNonNull(System.getenv("RAG_EVAL_REDIS_PORT")));
            return new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", port));
        }

        @Bean
        StringRedisTemplate stringRedisTemplate(LettuceConnectionFactory factory) {
            return new StringRedisTemplate(factory);
        }

    }
}
