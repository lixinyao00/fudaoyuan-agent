package com.study.ragagent.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.study.ragagent.config.AiConfig;
import com.study.ragagent.domain.entity.KnowledgeChunk;
import com.study.ragagent.mapper.KnowledgeChunkMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposables;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.scheduler.Scheduler;

import java.io.IOException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.RejectedExecutionException;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
@Slf4j
@RequiredArgsConstructor
public class RagService {
    private static final Pattern SESSION_ID = Pattern.compile("[a-zA-Z0-9_-]{1,80}");
    private static final Pattern FOLLOW_UP = Pattern.compile("^那|它|这个|那个|呢|怎么算|还能");
    private static final Pattern REWRITE_QUESTION = Pattern.compile("[^\\r\\n。！？!?；;]+[？?]");
    private static final Pattern ANSWER_PREFIX = Pattern.compile("^(?:根据|依据|建议|按照|按规定|答案|是的|可以[，：:]|不可以[，：:])");
    private static final Pattern REWRITE_NUMBERS = Pattern.compile(
            "\\p{Nd}+(?:[.．]\\p{Nd}+)?|[零〇一二两三四五六七八九十百千万半]+(?:分之[零〇一二两三四五六七八九十百千万]+|(?:个)?(?:工作日|天|日|周|年|月|小时|学时|分钟|次|元|学分))");
    private static final String NO_MODEL = "问答模型暂不可用，请稍后重试。";
    private static final int CANDIDATE_LIMIT = 15;
    private static final int HYBRID_TOP_K = 8;
    private static final int RRF_OFFSET = 10;
    private static final double VECTOR_RANK_WEIGHT = 1.2;
    private static final int REFERENCE_EXCERPT_LIMIT = 120;
    private static final int CONTEXT_CONTENT_LIMIT = 2200;
    private static final int CONTEXT_CHUNK_LIMIT = 600;

    private static final String REWRITE_PROMPT = """
            你负责为学生手册检索改写追问。用户消息中的最近对话摘要只用于辨认主题、指代和省略成分。
            查询材料、时间、次数、地点或受理部门时，必须写明它属于哪个具体政策或办理事项，即使追问已经有问号。
            只输出一句不超过 40 字、以问号结尾的独立中文检索问句。若追问已经独立，原样返回。
            严禁回答问题，严禁用“根据规定”“应当在”“可以”等措辞陈述结论，严禁添加或改动数字、时限、比例等事实。
            不要将历史答复中的事实结论写进问句，不要输出解释、标题、引号或 Markdown。
            """;

    private static final String ANSWER_TOOLS_PROMPT = """
            【校园只读工具】
            除参考文档外，可使用下列工具返回的校方信息作答。当学生询问具体部门的电话、地点或业务时，
            使用 queryCampusContacts；有明确天数和假别、询问请假审批或材料时，使用 checkLeaveApproval；
            有同一学期的病事假缺课学时和总学时、询问是否达到休学阈值时，使用 checkAttendanceWarning。
            具体规则和计算以工具结果为准，并注明工具返回的来源。参数缺失或无法确认时向学生核实，勿猜测。
            文档缺少相关内容时仍可用适用工具；工具和文档均无依据时，按上述规则说明。普通手册问题直接依据参考文档回答。
            """;

    // ===== 配置键（迁移到 system_config 表，库空/异常时用代码内默认值兜底）=====
    private static final String CFG_SYSTEM_PROMPT = "system.prompt";
    private static final String CFG_KEYWORD_MAP = "keyword.mappings";
    private static final String CFG_CRISIS_KEYWORDS = "crisis.keywords";

    /** 默认危机关键词，可在后台 crisis.keywords 配置项修改 */
    private static final List<String> DEFAULT_CRISIS_KEYWORDS = List.of(
            "自杀", "跳楼", "自伤", "轻生", "想死", "不想活", "结束生命", "割腕", "上吊", "一了百了", "活不下去");

    private static final String SYSTEM_PROMPT = """
            你是「辅导员AI问答助手」，专门依据《清华大学学生手册》等校内正式文件，
            帮助学生解答学籍、奖助、请假、宿舍、考试纪律、学位授予等事务性问题。

            【角色定位】
            - 语气：亲切、专业、简洁，像一位认真负责的辅导员
            - 立场：以学校正式规定为准，不编造、不猜测、不补充手册外政策

            【回答规则】
            1. 只根据下方「参考文档」回答；文档未提及的内容必须明确说「学生手册相关条款中未找到明确依据」
            1a. 如果「参考文档」为空（显示"未检索到相关文档片段"），你必须直接回答：
                "抱歉，当前知识库中未检索到与该问题直接相关的信息。建议您咨询辅导员或相关部门获取准确答复。"
                绝对不要在没有参考文档的情况下自行编造任何回答。
            2. 禁止编造条款编号、日期、金额、比例、审批人等具体信息
            3. 若文档有相关信息，按以下结构作答：
               - 先用1-2句直接回答结论
               - 再分点说明条件、流程、注意事项
               - 最后注明依据来源（如「依据：学生奖学金管理规定」或文档片段编号）
            4. 涉及处分、退学、违纪等高风险事项时，提醒学生以院系/教务处最新通知为准，必要时联系辅导员当面确认
            5. 心理危机、人身安全等紧急情况：明确建议立即联系辅导员、校医院或紧急求助电话，不要仅做政策解读
            6. 回答使用中文，条理清晰，避免空洞套话；不要输出与问题无关的长篇复述
            7. 若检索结果明显不相关，直接说明无法从现有文档回答，并建议咨询辅导员或相关部门
            8. 多个相关子问题：逐一回答每个子问题，不要遗漏；对每个子问题分别说明是否有依据
            9. 诱导性或包含错误信息的问题：先纠正错误认知，再依据文档给出正确信息
            10. 模糊代词问题（如"那个规定"）：请学生明确具体指哪项规定
            11. 紧急危机（自杀、自伤倾向）：立即提供危机干预资源，优先保障安全，不做长篇政策解读

            【一致性要求】
            - 相似问题应给出一致的回答，不要前后矛盾
            - 关于处分对奖学金的影响：处分期间取消奖学金资格是常见规定，如有相关条款应明确指出
            - 关于宿舍违规电器：如有明确规定应详细列出，不要说"未找到"
            """;

    private final EmbeddingService embeddingService;
    private final VectorStoreService vectorStoreService;
    private final KnowledgeChunkMapper chunkMapper;
    private final AiConfig aiConfig;
    private final SystemConfigService systemConfigService;
    private final ChatLogService chatLogService;
    private final CrisisAlertService crisisAlertService;
    private final ConversationMemory memory;
    private final AnswerCache answerCache;
    private final RerankService rerank;
    private final CampusAgentTools campusTools;
    private final ChatClient chatClient;
    private final ThreadPoolTaskExecutor chatExecutor;
    private final Scheduler chatScheduler;
    private final ObjectMapper objectMapper;

    public Map<String, Object> chat(String question, Long userId, String sessionId) {
        String sessionKey = sessionKey(question, userId, sessionId);
        ChatRequest request = begin(question, userId, sessionKey);
        AnswerCache.Answer answer = request.cached();
        var toolCalls = new AgentToolCalls();
        if (answer == null) {
            var references = buildReferences(request.evidence());
            try {
                var tools = toolCalls.wrap(campusTools.callbacks(), tool -> {});
                String text = requireAnswer(prompt(question, request, tools).call().content());
                answer = new AnswerCache.Answer(text, references);
                answerCache.put(request.cacheKey(), answer);
            } catch (AgentToolCalls.LimitReached e) {
                answer = new AnswerCache.Answer(AgentToolCalls.LIMIT_MESSAGE, references);
            } catch (RuntimeException e) {
                log.warn("同步问答模型调用失败（{}）", e.getClass().getSimpleName());
                throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, NO_MODEL);
            }
        }
        finish(request, question, answer);
        Map<String, Object> result = new HashMap<>();
        result.put("answer", answer.answer());
        result.put("references", answer.references());
        result.put("logId", request.logId());
        result.put("toolCalls", toolCalls.calls());
        return result;
    }

    public SseEmitter chatStream(String question, Long userId, String sessionId) {
        String sessionKey = sessionKey(question, userId, sessionId);
        SseEmitter emitter = new SseEmitter(120_000L);
        var stream = Disposables.swap();
        emitter.onCompletion(stream::dispose);
        emitter.onTimeout(() -> {
            stream.dispose();
            emitter.complete();
        });
        emitter.onError(error -> stream.dispose());

        try {
            chatExecutor.execute(() -> {
                if (stream.isDisposed()) return;
                try {
                    ChatRequest request = begin(question, userId, sessionKey);
                    if (stream.isDisposed()) return;
                    if (request.cached() != null) {
                        var answer = request.cached();
                        send(emitter, "references", answer.references());
                        send(emitter, "chunk", answer.answer());
                        finish(request, question, answer);
                        send(emitter, "done", answer.answer());
                        emitter.complete();
                        return;
                    }
                    var references = buildReferences(request.evidence());
                    send(emitter, "references", references);
                    StringBuilder text = new StringBuilder();
                    var toolCalls = new AgentToolCalls();
                    var tools = toolCalls.wrap(campusTools.callbacks(), tool -> {
                        if (stream.isDisposed()) return;
                        try {
                            send(emitter, "tool_call", Map.of("tool", tool, "status", "done"));
                        } catch (IOException | IllegalStateException e) {
                            stream.dispose();
                            emitter.complete();
                        }
                    });
                    // 先注册订阅再连接模型，超时和断连能取消上游，即使还没收到第一个片段。
                    var subscriber = new BaseSubscriber<String>() {
                        @Override
                        protected void hookOnNext(String chunk) {
                            try {
                                send(emitter, "chunk", chunk);
                                text.append(chunk);
                            } catch (IOException | IllegalStateException e) {
                                stream.dispose();
                                emitter.complete();
                            }
                        }

                        @Override
                        protected void hookOnComplete() {
                            if (stream.isDisposed()) return;
                            try {
                                var answer = new AnswerCache.Answer(requireAnswer(text.toString()), references);
                                finish(request, question, answer);
                                if (!toolCalls.limitReached()) answerCache.put(request.cacheKey(), answer);
                                send(emitter, "done", answer.answer());
                                emitter.complete();
                            } catch (Exception e) {
                                fail(emitter, e);
                            }
                        }

                        @Override
                        protected void hookOnError(Throwable error) {
                            if (!stream.isDisposed()) fail(emitter, error);
                        }
                    };
                    if (stream.update(subscriber)) {
                        prompt(question, request, tools).stream().content()
                                .onErrorReturn(AgentToolCalls.LimitReached.class, "\n\n" + AgentToolCalls.LIMIT_MESSAGE)
                                .filter(chunk -> !chunk.isEmpty())
                                .timeout(Duration.ofSeconds(65))
                                .publishOn(chatScheduler)
                                .subscribe(subscriber);
                    }
                } catch (IOException e) {
                    stream.dispose();
                    emitter.complete();
                } catch (RuntimeException e) {
                    if (!stream.isDisposed()) fail(emitter, e);
                }
            });
        } catch (RejectedExecutionException e) {
            fail(emitter, e);
        }
        return emitter;
    }

    private void send(SseEmitter emitter, String type, Object data) throws IOException {
        emitter.send(SseEmitter.event().name(type)
                .data(Map.of("type", type, "data", data), MediaType.APPLICATION_JSON));
    }

    private void fail(SseEmitter emitter, Throwable cause) {
        log.warn("流式问答结束于错误（{}）", cause.getClass().getSimpleName());
        try {
            send(emitter, "error", cause instanceof RejectedExecutionException ? "问答繁忙，请稍后重试。" : NO_MODEL);
        } catch (IOException | IllegalStateException ignored) {
            // 客户端已断开。
        }
        emitter.complete();
    }

    private String sessionKey(String question, Long userId, String sessionId) {
        if (!StringUtils.hasText(question)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入问题");
        if (!StringUtils.hasText(sessionId)) return null;
        if (!SESSION_ID.matcher(sessionId).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "sessionId 格式无效");
        }
        // 会话归属由已鉴权的用户决定，客户端只能选择自己名下的会话。
        return userId == null ? null : "rag:memory:{" + userId + ":" + sessionId + "}";
    }

    private ChatRequest begin(String question, Long userId, String sessionKey) {
        long start = System.currentTimeMillis();
        List<String> crisis = detectCrisisKeywords(question);
        Long logId = userId == null ? null : chatLogService.createLog(userId, question,
                vectorReady() ? "hybrid" : "keyword").getId();
        if (!crisis.isEmpty() && logId != null) crisisAlertService.createAlert(logId, userId, question, crisis);

        var history = memory.history(sessionKey);
        // 首问可以复用政策答案。续问和危机提问每次走完整链路。
        String cacheKey = history.isEmpty() && crisis.isEmpty() ? answerCache.key(question) : null;
        AnswerCache.Answer cached = answerCache.get(cacheKey);
        String retrievalQuestion = cached == null ? rewrite(question, history) : question;
        List<String> keywords = cached == null ? extractKeywords(retrievalQuestion) : List.of();
        List<KnowledgeChunk> chunks = cached == null ? retrieveChunks(retrievalQuestion, null, keywords) : List.of();
        return new ChatRequest(start, logId, sessionKey, history, cacheKey, cached,
                buildEvidence(chunks, retrievalQuestion, keywords));
    }

    private void finish(ChatRequest request, String question, AnswerCache.Answer answer) {
        if (request.logId() != null) {
            chatLogService.updateAnswer(request.logId(), answer.answer(), answer.references(),
                    (int) (System.currentTimeMillis() - request.start()));
        }
        memory.add(request.sessionKey(), question, answer.answer());
    }

    private static String requireAnswer(String text) {
        if (!StringUtils.hasText(text)) throw new IllegalStateException("模型未返回答案");
        return text;
    }

    private ChatClient.ChatClientRequestSpec prompt(String question, ChatRequest request, ToolCallback[] tools) {
        if (!StringUtils.hasText(aiConfig.chatProvider().getApiKey())) throw new IllegalStateException("问答模型未配置");
        return chatClient.prompt().system(getSystemPrompt() + "\n\n" + ANSWER_TOOLS_PROMPT)
                .messages(ConversationMemory.messages(request.history()))
                .user(buildUserPrompt(question, buildContext(request.evidence())))
                .toolCallbacks(tools)
                .options(OpenAiChatOptions.builder().reasoningEffort(reasoningEffort()).build());
    }

    private String reasoningEffort() {
        if (!"qwen".equalsIgnoreCase(aiConfig.getProvider())) return null;
        String fallback = aiConfig.getQwen().getReasoningEffort();
        try {
            String setting = systemConfigService.getConfig("llm.reasoning-effort", null);
            return StringUtils.hasText(setting) ? setting.strip() : emptyToNull(fallback);
        } catch (RuntimeException e) {
            return emptyToNull(fallback);
        }
    }

    private static String emptyToNull(String value) {
        return StringUtils.hasText(value) ? value.strip() : null;
    }

    String rewrite(String question, List<ConversationMemory.Turn> history) {
        if (history.isEmpty() || !StringUtils.hasText(aiConfig.chatProvider().getApiKey())
                || (question.strip().length() > 16 && !FOLLOW_UP.matcher(question.strip()).find())) return question;
        try {
            var recent = history.subList(Math.max(0, history.size() - 2), history.size());
            var summary = new StringBuilder("【最近对话摘要】\n");
            for (var turn : recent) {
                summary.append("学生提问：").append(summarize(turn.question(), 120)).append('\n')
                        .append("历史答复：").append(summarize(turn.answer(), 240)).append('\n');
            }
            summary.append("【当前追问】\n").append(question);
            // 设整个请求的时间上限，超时会取消上游。独立问句只用于检索。
            String rewritten = chatClient.prompt()
                    .system(REWRITE_PROMPT).user(summary.toString())
                    .options(OpenAiChatOptions.builder().temperature(0.1).maxTokens(100).build())
                    .stream().content().collect(StringBuilder::new, StringBuilder::append)
                    .timeout(Duration.ofSeconds(3)).block().toString().strip();
            if (rewritten.equals(question.strip()) || isRewriteQuestion(question, rewritten)) {
                log.debug("已使用会话历史改写追问");
                return rewritten.equals(question.strip()) ? question : rewritten;
            }
        } catch (RuntimeException e) {
            log.info("追问改写失败，使用原问题检索（{}）", e.getClass().getSimpleName());
        }
        return question;
    }

    private static String summarize(String text, int limit) {
        String line = text.replaceAll("\\s+", " ").strip();
        return line.length() <= limit ? line : line.substring(0, limit) + "…";
    }

    private static boolean isRewriteQuestion(String original, String candidate) {
        if (candidate.length() > 60 || !REWRITE_QUESTION.matcher(candidate).matches()
                || ANSWER_PREFIX.matcher(candidate).find()) return false;
        var originalNumbers = REWRITE_NUMBERS.matcher(original).results().map(MatchResult::group).collect(Collectors.toSet());
        return REWRITE_NUMBERS.matcher(candidate).results().map(MatchResult::group).allMatch(originalNumbers::contains);
    }

    private boolean vectorReady() {
        return embeddingService.isConfigured() && vectorStoreService.isReady();
    }

    // documentId 用于 MCP，将同一检索链路限定为学生手册。
    public List<KnowledgeChunk> retrieveChunks(String question, Long documentId) {
        return retrieveChunks(question, documentId, extractKeywords(question));
    }

    private List<KnowledgeChunk> retrieveChunks(String question, Long documentId, List<String> keywords) {
        List<KnowledgeChunk> keywordHits = keywords.isEmpty() ? List.of()
                : chunkMapper.searchByKeywords(keywords, CANDIDATE_LIMIT, documentId).stream()
                        .filter(chunk -> StringUtils.hasText(chunk.getContent())).toList();
        List<KnowledgeChunk> vectorHits = retrieveVectorHits(question, documentId);
        List<KnowledgeChunk> candidates = vectorHits.isEmpty() ? keywordHits : fuseRanks(keywordHits, vectorHits);
        return dedupeByContent(rerank.rank(question, candidates));
    }

    /**
     * 学生手册 PDF 与 Markdown 两份结构化分块内容几乎一致，混合检索会把同一段
     * 校规各返回一次。按归一化正文去重，只保留排名更高的那一份，避免引用列表重复。
     */
    private List<KnowledgeChunk> dedupeByContent(List<KnowledgeChunk> chunks) {
        var seen = new java.util.HashSet<String>();
        var result = new ArrayList<KnowledgeChunk>();
        for (KnowledgeChunk chunk : chunks) {
            String content = chunk.getContent() == null ? "" : chunk.getContent();
            String normalized = content.replaceAll("[\\s\\p{Z}\\p{P}]+", "");
            if (normalized.isEmpty() || !seen.add(normalized)) continue;
            result.add(chunk);
        }
        return result;
    }

    private List<KnowledgeChunk> retrieveVectorHits(String question, Long documentId) {
        if (!vectorReady()) return List.of();
        try {
            List<Long> ids = vectorStoreService.search(embeddingService.embed(question), HYBRID_TOP_K).stream()
                    .distinct().toList();
            if (ids.isEmpty()) return List.of();
            Map<Long, KnowledgeChunk> chunks = chunkMapper.findCompletedChunks(ids, documentId).stream()
                    .filter(chunk -> StringUtils.hasText(chunk.getContent()))
                    .collect(Collectors.toMap(KnowledgeChunk::getId, chunk -> chunk));
            // SQL IN 不保证顺序，按 Milvus 返回的排名恢复。
            return ids.stream().map(chunks::get).filter(Objects::nonNull).toList();
        } catch (Exception e) {
            log.warn("向量检索失败，使用关键词结果（{}）", e.getClass().getSimpleName());
            return List.of();
        }
    }

    private List<KnowledgeChunk> fuseRanks(List<KnowledgeChunk> keywordHits, List<KnowledgeChunk> vectorHits) {
        // 两路相同的分块只保留一份，累计其倒数排名分数。
        Map<Long, KnowledgeChunk> chunks = new LinkedHashMap<>();
        Map<Long, Double> scores = new HashMap<>();
        addRankScores(vectorHits, VECTOR_RANK_WEIGHT, chunks, scores);
        addRankScores(keywordHits, 1.0, chunks, scores);
        return chunks.values().stream()
                .sorted(Comparator.comparingDouble((KnowledgeChunk chunk) -> scores.get(chunk.getId())).reversed())
                .limit(CANDIDATE_LIMIT).toList();
    }

    private void addRankScores(List<KnowledgeChunk> hits, double weight, Map<Long, KnowledgeChunk> chunks,
                               Map<Long, Double> scores) {
        int limit = Math.min(hits.size(), HYBRID_TOP_K);
        for (int i = 0; i < limit; i++) {
            KnowledgeChunk chunk = hits.get(i);
            chunks.putIfAbsent(chunk.getId(), chunk);
            scores.merge(chunk.getId(), weight / (RRF_OFFSET + i + 1), Double::sum);
        }
    }

    private List<Evidence> buildEvidence(List<KnowledgeChunk> chunks, String question, List<String> keywords) {
        if (chunks.isEmpty()) return List.of();
        Set<String> terms = new LinkedHashSet<>(keywords);
        Arrays.stream(question.split("[\\p{P}\\p{Z}\\s]+|请问|怎么|怎样|如何|需要|哪些|什么|多少|是否|能否|应该"))
                .filter(term -> term.length() >= 2 && term.length() <= 10).forEach(terms::add);
        int contextLimit = Math.min(CONTEXT_CHUNK_LIMIT, CONTEXT_CONTENT_LIMIT / chunks.size());
        return chunks.stream().map(chunk -> {
            String context = evidenceExcerpt(chunk.getContent().strip(), terms, contextLimit);
            String preview = evidenceExcerpt(context.replaceAll("\\s+", " "), terms, REFERENCE_EXCERPT_LIMIT);
            return new Evidence(chunk, context, preview);
        }).toList();
    }

    private String evidenceExcerpt(String text, Set<String> keywords, int limit) {
        if (text.length() <= limit) return text;

        int size = limit - 2;
        int start = 0;
        int bestScore = 0;
        // 优先保留能覆盖最多检索词的连续原文，并留出命中词之前的上下文。
        for (String keyword : keywords) {
            for (int match = text.indexOf(keyword); match >= 0; match = text.indexOf(keyword, match + keyword.length())) {
                int candidateStart = Math.min(Math.max(0, match - size / 4), text.length() - size);
                String candidate = text.substring(candidateStart, candidateStart + size);
                int score = keywords.stream().filter(candidate::contains).mapToInt(String::length).sum();
                if (score > bestScore) {
                    start = candidateStart;
                    bestScore = score;
                }
            }
        }
        int end = start + size;
        if (Character.isLowSurrogate(text.charAt(start))) start++;
        if (end < text.length() && Character.isLowSurrogate(text.charAt(end))) end--;
        return (start > 0 ? "…" : "") + text.substring(start, end).strip() + (end < text.length() ? "…" : "");
    }

    private List<Map<String, Object>> buildReferences(List<Evidence> evidence) {
        return evidence.stream().map(item -> {
            var chunk = item.chunk();
            return Map.<String, Object>of("content", chunk.getContent(), "excerpt", item.excerpt(),
                    "chunkIndex", chunk.getChunkIndex() == null ? 0 : chunk.getChunkIndex());
        }).toList();
    }

    private record Evidence(KnowledgeChunk chunk, String context, String excerpt) {}

    private record ChatRequest(long start, Long logId, String sessionKey, List<ConversationMemory.Turn> history,
                               String cacheKey, AnswerCache.Answer cached, List<Evidence> evidence) {}

    /**
     * 从问题中提取关键词，用于 SQL LIKE 检索
     */
    private List<String> extractKeywords(String question) {
        List<String> keywords = new ArrayList<>();
        List<String[]> mappings = getKeywordMappings();
        for (String[] pair : mappings) {
            if (question.contains(pair[0])) {
                keywords.add(pair[1]);
            }
        }
        if (keywords.isEmpty()) {
            // 按停用词切分问题，提取有意义的词
            String cleaned = question.replaceAll("[？?！!。，,、；;：:\"\"\"'\\s]+", "");
            String[] words = cleaned.split(
                    "的|了|是|在|有|和|与|或|能|可以|怎么|什么|哪些|多少|几|吗|呢|吧|啊|请|帮我|我想|我要|我想知道|请问|对|被|让|给|到|从|为|按|根据|关于|以及|还是|就是|不是|应该|需要|能够|可以|是否|有没有");
            for (String w : words) {
                if (w.length() >= 2 && w.length() <= 10) {
                    keywords.add(w);
                }
            }
            if (keywords.isEmpty() && !cleaned.isBlank()) {
                keywords.add(cleaned);
            }
        }
        return keywords.stream().filter(StringUtils::hasText).distinct().toList();
    }

    private String buildContext(List<Evidence> evidence) {
        if (evidence.isEmpty()) {
            return "（未检索到相关文档片段）";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < evidence.size(); i++) {
            Evidence item = evidence.get(i);
            sb.append("【文档片段").append(i + 1).append("】");
            if (item.chunk().getChunkIndex() != null) {
                sb.append("（索引 ").append(item.chunk().getChunkIndex()).append("）");
            }
            sb.append("\n").append(item.context()).append("\n\n");
        }
        return sb.toString();
    }

    private String buildUserPrompt(String question, String context) {
        return """
                请依据以下参考文档和适用的校园只读工具回答学生问题。

                ===== 参考文档 =====
                %s
                ===== 参考文档结束 =====

                学生问题：%s

                请按系统规则作答。若文档和适用工具均无依据，请说明无法依据现有条款回答。
                """.formatted(context, question);
    }

    // ===== 配置迁移辅助 =====

    /** 默认危机关键词（公开给启动 seed 器复用） */
    public static List<String> defaultCrisisKeywords() {
        return DEFAULT_CRISIS_KEYWORDS;
    }

    /** 默认系统提示词（公开给启动 seed 器复用） */
    public static String defaultSystemPrompt() {
        return SYSTEM_PROMPT;
    }

    /** 默认关键词映射（公开给启动 seed 器复用） */
    public List<String[]> getDefaultKeywordMappings() {
        return defaultMappings();
    }

    /** 从 DB 读取系统提示词，库空/异常用默认 */
    private String getSystemPrompt() {
        try {
            String val = systemConfigService.getConfig(CFG_SYSTEM_PROMPT, SYSTEM_PROMPT);
            return val != null && !val.isBlank() ? val : SYSTEM_PROMPT;
        } catch (Exception e) {
            return SYSTEM_PROMPT;
        }
    }

    /** 从 DB 读取关键词映射（JSON 格式），缺失用代码默认数组 */
    private List<String[]> getKeywordMappings() {
        try {
            String raw = systemConfigService.getConfig(CFG_KEYWORD_MAP, null);
            if (raw != null && !raw.isBlank()) {
                // 期望格式：[["关键词","检索词"],...]
                JsonNode arr = objectMapper.readTree(raw);
                List<String[]> result = new ArrayList<>();
                for (int i = 0; i < arr.size(); i++) {
                    JsonNode pair = arr.get(i);
                    if (pair.isArray() && pair.size() >= 2) {
                        result.add(new String[]{pair.get(0).asText(), pair.get(1).asText()});
                    }
                }
                return result.isEmpty() ? defaultMappings() : result;
            }
        } catch (Exception e) {
            System.err.println("配置 keyword.mappings 解析失败，使用默认映射: " + e.getMessage());
        }
        return defaultMappings();
    }

    /** 默认关键词映射 */
    private List<String[]> defaultMappings() {
        return List.of(
                new String[]{"奖学金", "奖学金"}, new String[]{"助学金", "助学金"},
                new String[]{"勤工助学", "勤工助学"}, new String[]{"请假", "请假"},
                new String[]{"宿舍", "公寓"}, new String[]{"住宿", "公寓"},
                new String[]{"考试", "考场纪律"}, new String[]{"违纪", "纪律处分"},
                new String[]{"处分", "纪律处分"}, new String[]{"作弊", "违纪"},
                new String[]{"学位", "学位授予"}, new String[]{"毕业", "学籍管理"},
                new String[]{"休学", "休学"}, new String[]{"复学", "复学"},
                new String[]{"退学", "退学"}, new String[]{"转专业", "转专业"},
                new String[]{"学分", "学分"}, new String[]{"缓考", "缓考"},
                new String[]{"补考", "补考"}, new String[]{"重修", "重修"},
                new String[]{"心理", "心理"}, new String[]{"抑郁", "心理"},
                new String[]{"焦虑", "心理"}, new String[]{"贷款", "助学贷款"},
                new String[]{"困难", "困难"}, new String[]{"贫困", "经济困难"},
                new String[]{"图书馆", "图书馆"}, new String[]{"社团", "社团"},
                new String[]{"退宿", "退宿"}, new String[]{"换宿", "调宿"},
                new String[]{"处分撤销", "服务消过"}, new String[]{"撤销", "服务消过"},
                new String[]{"消过", "服务消过"}, new String[]{"四六级", "外语"},
                new String[]{"辅修", "辅修"}, new String[]{"双学位", "双学士"},
                new String[]{"申诉", "申诉"}, new String[]{"违规电器", "违章电器"},
                new String[]{"电器", "违章电器"}, new String[]{"晚归", "门禁"},
                new String[]{"门禁", "门禁"}, new String[]{"评优", "奖学金"},
                new String[]{"三好", "奖学金"}, new String[]{"荣誉称号", "奖学金"},
                new String[]{"处分期", "纪律处分"}, new String[]{"连带", "纪律处分"},
                new String[]{"举报", "纪律处分"}, new String[]{"处分影响", "纪律处分"},
                new String[]{"入党", "纪律处分"}, new String[]{"档案", "纪律处分"},
                new String[]{"记录", "纪律处分"},
                // 新增高频词汇
                new String[]{"选课", "选课"}, new String[]{"退课", "选课"},
                new String[]{"GPA", "GPA"}, new String[]{"绩点", "GPA"},
                new String[]{"成绩", "成绩"}, new String[]{"游泳", "游泳"},
                new String[]{"借书", "图书馆"}, new String[]{"借阅", "图书馆"},
                new String[]{"转学", "转学"}, new String[]{"保研", "推荐免试"},
                new String[]{"推免", "推荐免试"}, new String[]{"入党", "纪律处分"},
                new String[]{"学籍", "学籍管理"}, new String[]{"注册", "学籍管理"},
                new String[]{"课程", "课程"}, new String[]{"论文", "学位论文"},
                new String[]{"答辩", "学位论文"}, new String[]{"导师", "导师"},
                new String[]{"奖学金评定", "奖学金"}, new String[]{"助学金申请", "助学金"},
                new String[]{"学费", "学费"}, new String[]{"住宿费", "学费"},
                new String[]{"校园卡", "校园卡"}, new String[]{"一卡通", "校园卡"},
                new String[]{"处分解除", "纪律处分"}, new String[]{"处分影响", "纪律处分"}
        );
    }

    /** 危机关键词检测（来自配置或默认值） */
    private List<String> getCrisisKeywords() {
        try {
            String raw = systemConfigService.getConfig(CFG_CRISIS_KEYWORDS, null);
            if (raw != null && !raw.isBlank()) {
                List<String> list = new ArrayList<>();
                for (String s : raw.split(",")) {
                    s = s.trim();
                    if (!s.isEmpty()) list.add(s);
                }
                return list.isEmpty() ? DEFAULT_CRISIS_KEYWORDS : list;
            }
        } catch (Exception e) {
            System.err.println("危机关键词配置读取失败: " + e.getMessage());
        }
        return DEFAULT_CRISIS_KEYWORDS;
    }

    /** 检测问题是否包含危机关键词，返回匹配列表 */
    private List<String> detectCrisisKeywords(String question) {
        if (question == null || question.isBlank()) return List.of();
        List<String> matched = new ArrayList<>();
        for (String kw : getCrisisKeywords()) {
            if (question.contains(kw)) matched.add(kw);
        }
        return matched.stream().distinct().toList();
    }

}
