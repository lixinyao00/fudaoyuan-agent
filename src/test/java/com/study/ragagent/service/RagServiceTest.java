package com.study.ragagent.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.study.ragagent.config.AiConfig;
import com.study.ragagent.controller.ChatController;
import com.study.ragagent.domain.entity.KnowledgeChunk;
import com.study.ragagent.mapper.KnowledgeChunkMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;

class RagServiceTest {
    private static final String FOLLOW_UP = "交完多久知道受不受理？";
    private static final List<ConversationMemory.Turn> HISTORY = List.of(
            new ConversationMemory.Turn("1", "如何申请奖学金？", "早期主题"),
            new ConversationMemory.Turn("2", "如何提出学生申诉？", "向学生申诉处理委员会提交书面材料。\n" + "详".repeat(500)),
            new ConversationMemory.Turn("3", "提交申诉材料后怎么处理？", "学生会收到书面答复。"));

    private static final String CONTACT_CALLS = """
            {"id":"first","type":"function","function":{"name":"queryCampusContacts","arguments":"{\\\"keyword\\\":\\\"心理中心\\\"}"}},
            {"id":"second","type":"function","function":{"name":"queryCampusContacts","arguments":"{\\\"keyword\\\":\\\"教务\\\"}"}}
            """;
    private static final String RULE_CALLS = """
            {"id":"third","type":"function","function":{"name":"checkLeaveApproval","arguments":"{\\\"days\\\":3,\\\"leaveType\\\":\\\"事假\\\"}"}},
            {"id":"fourth","type":"function","function":{"name":"checkAttendanceWarning","arguments":"{\\\"missedHours\\\":2,\\\"totalHours\\\":6}"}}
            """;

    private final ObjectMapper json = new ObjectMapper();
    private final AnswerCache cache = mock(AnswerCache.class);
    private final EmbeddingService embedding = mock(EmbeddingService.class);
    private final VectorStoreService vectors = mock(VectorStoreService.class);
    private final KnowledgeChunkMapper chunks = mock(KnowledgeChunkMapper.class);

    @Test
    void fusesBothRanksAndKeepsCompletedHitsInTheRequestedDocument() throws Exception {
        String question = "怎么请假？";
        float[] queryVector = {1.0f};
        when(embedding.isConfigured()).thenReturn(true);
        when(vectors.isReady()).thenReturn(true);
        when(embedding.embed(question)).thenReturn(queryVector);
        when(vectors.search(queryVector, 8)).thenReturn(List.of(31L, 42L, 31L, 77L, 99L));
        when(chunks.searchByKeywords(List.of("请假"), 15, 5L))
                .thenReturn(List.of(chunk(1, "关键词首条"), chunk(42, "关键词和向量都命中")));
        when(chunks.findCompletedChunks(List.of(31L, 42L, 77L, 99L), 5L))
                .thenReturn(List.of(chunk(42, "关键词和向量都命中"), chunk(99, " "), chunk(31, "仅向量命中")));

        assertThat(rag(mock(ChatModel.class)).retrieveChunks(question, 5L))
                .extracting(KnowledgeChunk::getId).containsExactly(42L, 31L, 1L);
        verify(chunks).findCompletedChunks(List.of(31L, 42L, 77L, 99L), 5L);
    }

    @Test
    void keepsAllKeywordCandidatesWhenEmbeddingFails() throws Exception {
        String question = "怎么请假？";
        when(embedding.isConfigured()).thenReturn(true);
        when(vectors.isReady()).thenReturn(true);
        when(embedding.embed(question)).thenThrow(new IOException());
        var keywordHits = java.util.stream.LongStream.rangeClosed(1, 15)
                .mapToObj(id -> chunk(id, "请假规定 " + id)).toList();
        when(chunks.searchByKeywords(List.of("请假"), 15, null)).thenReturn(keywordHits);

        assertThat(rag(mock(ChatModel.class)).retrieveChunks(question, null)).isEqualTo(keywordHits);
        verify(vectors, never()).search(any(), anyInt());
    }

    @Test
    void legacyChunksKeepTheMatchedClauseWithinThePromptBudgetAndExposeTheOriginal() {
        String question = "因病怎么请假？";
        String clause = "学生因病请假应当提交医院证明。";
        String original = "有关学籍的其他条款。".repeat(350) + clause + "另附办理规定。".repeat(350);
        var candidates = java.util.stream.LongStream.rangeClosed(1, 5).mapToObj(id -> chunk(id, original)).toList();
        when(chunks.searchByKeywords(List.of("请假"), 15, null)).thenReturn(candidates);
        var model = mock(ChatModel.class);
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage("请提交医院证明。")))));

        var answer = rag(model).chat(question, null, null);
        var reference = json.valueToTree(answer.get("references")).get(0);

        assertThat(reference.path("content").asText()).isEqualTo(original);
        String excerpt = reference.path("excerpt").asText();
        assertThat(excerpt).contains(clause).startsWith("…").endsWith("…");
        assertThat(excerpt.length()).isLessThanOrEqualTo(120);

        var promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(promptCaptor.capture());
        String prompt = promptCaptor.getValue().getUserMessage().getText();
        String evidence = prompt.split("===== 参考文档 =====\\n", 2)[1].split("===== 参考文档结束 =====", 2)[0]
                .replaceAll("【文档片段\\d+】\\n", "").replace("\n", "");
        assertThat(evidence).contains(clause).doesNotContain(original);
        assertThat(evidence.length()).isLessThanOrEqualTo(2200);
    }

    private static KnowledgeChunk chunk(long id, String content) {
        var chunk = new KnowledgeChunk();
        chunk.setId(id);
        chunk.setContent(content);
        return chunk;
    }

    @Test
    void rewritesUsingTwoBoundedHistoryTurnsAsUserTextOnly() {
        var model = mock(ChatModel.class);
        String rewritten = "提交学生申诉材料后多久会收到是否受理的通知？";
        when(model.stream(any(Prompt.class))).thenReturn(textResponse(rewritten));

        assertThat(rag(model).rewrite(FOLLOW_UP, HISTORY)).isEqualTo(rewritten);

        var captured = ArgumentCaptor.forClass(Prompt.class);
        verify(model).stream(captured.capture());
        var prompt = captured.getValue();
        assertThat(prompt.getInstructions()).extracting(message -> message.getMessageType())
                .containsExactly(MessageType.SYSTEM, MessageType.USER);
        assertThat(prompt.getSystemMessage().getText()).contains("具体政策或办理事项", "40 字", "严禁回答", "原样返回");
        assertThat(prompt.getUserMessage().getText()).contains("【最近对话摘要】", "如何提出学生申诉？",
                        "历史答复：向学生申诉处理委员会提交书面材料。 ", "提交申诉材料后怎么处理？", "学生会收到书面答复。",
                        "【当前追问】\n" + FOLLOW_UP)
                .doesNotContain("早期主题", "详".repeat(240));
        assertThat(((OpenAiChatOptions) prompt.getOptions()).getToolCallbacks()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "依据《清华大学学生申诉处理办法》，应当在五个工作日内告知学生。",
            "建议向所在院系提交申诉材料？",
            "申请书提交后五个工作日内能知道是否受理吗？",
            "提交申诉后 5 个工作日内能知道是否受理吗？",
            "学生提交书面申诉申请后多久能知道是否受理？\n可以咨询院系。",
            "学校每学年组织一次转专业工作，统一安排在春季学期进行。",
            "关于学校学生申诉受理的相关流程以及已经提交的书面申请材料是否齐全以及是否符合相关规定以及如何在系统里查询受理的状态和相关进度？",
            " "
    })
    void fallsBackWhenModelOutputsAnswerOrAddsAFactualClaim(String modelOutput) {
        var model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenReturn(textResponse(modelOutput));
        assertThat(rag(model).rewrite(FOLLOW_UP, HISTORY)).isEqualTo(FOLLOW_UP);
    }

    @Test
    void retainsHoursFromCurrentQuestionWhenAddingTopic() {
        var model = mock(ChatModel.class);
        String rewritten = "病假缺课10学时会触发休学吗？";
        when(model.stream(any(Prompt.class))).thenReturn(textResponse(rewritten));
        assertThat(rag(model).rewrite("那缺10学时呢？", HISTORY)).isEqualTo(rewritten);
    }

    @Test
    void preservesOriginalTextWhenTheModelEchoesAnIndependentQuestion() {
        var model = mock(ChatModel.class);
        String question = "  可以申请缓考吗  ";
        when(model.stream(any(Prompt.class))).thenReturn(textResponse(question.strip()));
        assertThat(rag(model).rewrite(question, HISTORY)).isEqualTo(question);
    }

    @Test
    void limitsActualSpringAiToolExecutionAcrossBatches() throws Exception {
        var api = mock(OpenAiApi.class);
        var first = syncResponse(CONTACT_CALLS);
        var second = syncResponse(RULE_CALLS);
        when(api.chatCompletionEntity(any(), any())).thenReturn(ResponseEntity.ok(first)).thenReturn(ResponseEntity.ok(second));
        var service = rag(openAiModel(api));

        var result = service.chat("请查心理中心和教务处电话，以及请假规定", null, null);
        assertThat(result.get("answer")).isEqualTo(AgentToolCalls.LIMIT_MESSAGE);
        assertThat((List<?>) result.get("toolCalls"))
                .extracting(call -> ((AgentToolCalls.ToolCall) call).tool())
                .containsExactly("queryCampusContacts", "queryCampusContacts", "checkLeaveApproval");
        var serializedCalls = json.valueToTree(result).path("toolCalls");
        assertThat(serializedCalls).allSatisfy(call -> {
            assertThat(call.path("durationMs").isIntegralNumber()).isTrue();
            assertThat(call.path("durationMs").asLong()).isNotNegative();
        });
        var requests = ArgumentCaptor.forClass(OpenAiApi.ChatCompletionRequest.class);
        verify(api, times(2)).chatCompletionEntity(requests.capture(), any());
        assertThat(requests.getAllValues().get(0).tools()).extracting(t -> t.getFunction().getName())
                .containsExactlyInAnyOrder("queryCampusContacts", "checkLeaveApproval", "checkAttendanceWarning");
        assertThat(requests.getAllValues().get(1).messages()).filteredOn(m -> "tool".equalsIgnoreCase(m.role().name()))
                .extracting(OpenAiApi.ChatCompletionMessage::content).hasSize(2);
        verify(cache, never()).put(any(), any());
    }

    @Test
    void streamsReferencesBeforeToolEventsAndFinalAnswer() throws Exception {
        var api = mock(OpenAiApi.class);
        var first = streamResponse("\"tool_calls\":[" + CONTACT_CALLS + "]", "tool_calls");
        var last = streamResponse("\"content\":\"这是校方联系方式。\"", "stop");
        when(api.chatCompletionStream(any(), any())).thenReturn(Flux.just(first)).thenReturn(Flux.just(last));

        String body = streamBody(rag(openAiModel(api)));
        assertThat(body.lines().filter(line -> line.startsWith("event:"))).containsExactly(
                "event:references", "event:tool_call", "event:tool_call", "event:chunk", "event:done");
        assertThat(body).contains("\"type\":\"tool_call\"", "\"tool\":\"queryCampusContacts\"", "\"status\":\"done\"",
                "\"data\":\"这是校方联系方式。\"");
        verify(api, times(2)).chatCompletionStream(any(), any());
    }

    @Test
    void endsSseCleanlyWhenToolBudgetIsExhausted() throws Exception {
        var api = mock(OpenAiApi.class);
        var calls = streamResponse("\"tool_calls\":[" + CONTACT_CALLS + "," + RULE_CALLS + "]", "tool_calls");
        when(api.chatCompletionStream(any(), any())).thenReturn(Flux.just(calls));
        String body = streamBody(rag(openAiModel(api)));
        assertThat(body.lines().filter(line -> line.startsWith("event:"))).containsExactly(
                "event:references", "event:tool_call", "event:tool_call", "event:tool_call", "event:chunk", "event:done");
        assertThat(body).contains(AgentToolCalls.LIMIT_MESSAGE).doesNotContain("checkAttendanceWarning");
        verify(api).chatCompletionStream(any(), any());
        verify(cache, never()).put(any(), any());
    }

    @Test
    void returnsEmptyToolListOnCacheHitWithoutContactingModel() {
        var model = mock(ChatModel.class);
        when(cache.key("缓存问题")).thenReturn("cache-key");
        when(cache.get("cache-key")).thenReturn(new AnswerCache.Answer("缓存答案", List.of(Map.of("content", "手册"))));
        assertThat(rag(model).chat("缓存问题", null, null)).containsEntry("toolCalls", List.of());
        verify(model, never()).call(any(Prompt.class));
        verify(model, never()).stream(any(Prompt.class));
    }

    private RagService rag(ChatModel model) {
        var ai = new AiConfig();
        ai.chatProvider().setApiKey("offline-test");
        var rerank = mock(RerankService.class);
        when(rerank.rank(anyString(), anyList())).thenAnswer(invocation -> invocation.getArgument(1));
        var executor = mock(ThreadPoolTaskExecutor.class);
        doAnswer(invocation -> {
            invocation.getArgument(0, Runnable.class).run();
            return null;
        }).when(executor).execute(any(Runnable.class));
        return new RagService(embedding, vectors, chunks,
                ai, mock(SystemConfigService.class), mock(ChatLogService.class), mock(CrisisAlertService.class),
                mock(ConversationMemory.class), cache, rerank, new CampusAgentTools(), ChatClient.create(model),
                executor, Schedulers.immediate(), json);
    }

    private static Flux<ChatResponse> textResponse(String text) {
        return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage(text)))));
    }

    private static OpenAiChatModel openAiModel(OpenAiApi api) {
        return OpenAiChatModel.builder().openAiApi(api).build();
    }

    private OpenAiApi.ChatCompletion syncResponse(String calls) throws Exception {
        return json.readValue("""
                {"id":"test","choices":[{"index":0,"message":{"role":"assistant","tool_calls":[%s]},"finish_reason":"tool_calls"}]}
                """.formatted(calls), OpenAiApi.ChatCompletion.class);
    }

    private OpenAiApi.ChatCompletionChunk streamResponse(String delta, String finishReason) throws Exception {
        return json.readValue("""
                {"id":"test","choices":[{"index":0,"delta":{"role":"assistant",%s},"finish_reason":"%s"}]}
                """.formatted(delta, finishReason), OpenAiApi.ChatCompletionChunk.class);
    }

    private String streamBody(RagService service) throws Exception {
        var controller = new ChatController();
        ReflectionTestUtils.setField(controller, "ragService", service);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        var pending = mvc.perform(post("/api/chat/stream").contentType("application/json")
                        .content("{\"question\":\"心理中心电话是多少？\"}"))
                .andExpect(request().asyncStarted()).andReturn();
        pending.getAsyncResult(5_000);
        return mvc.perform(asyncDispatch(pending)).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }
}
