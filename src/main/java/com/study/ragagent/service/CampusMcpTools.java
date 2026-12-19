package com.study.ragagent.service;

import com.study.ragagent.config.KnowledgeBaseProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@RequiredArgsConstructor
public class CampusMcpTools {
    private final RagService rag;
    private final DocumentService documents;
    private final KnowledgeBaseProperties handbook;

    private final CampusAgentTools campusTools;

    @Bean
    ToolCallbackProvider campusToolCallbacks() {
        return MethodToolCallbackProvider.builder().toolObjects(this).build();
    }

    @Tool(description = "检索清华大学学生手册相关条款，返回原文摘要和出处")
    public List<HandbookExcerpt> searchStudentHandbook(@ToolParam(description = "要查询的完整政策问题") String question) {
        if (question == null || question.isBlank()) return List.of();
        var document = documents.findReadyHandbook(handbook.getTitle());
        if (document == null) return List.of();
        return rag.retrieveChunks(question, document.getId()).stream()
                .map(chunk -> new HandbookExcerpt(document.getTitle(), chunk.getChunkIndex(),
                        chunk.getContent().length() > 350 ? chunk.getContent().substring(0, 350) + "…" : chunk.getContent()))
                .toList();
    }

    @Tool(description = "按部门名称或业务查询清华大学部门的地点、电话和业务范围，传空字符串列出全部")
    public List<CampusAgentTools.CampusContact> queryCampusContacts(
            @ToolParam(description = "部门名或业务关键词") String keyword) {
        return campusTools.queryCampusContacts(keyword);
    }

    public record HandbookExcerpt(String source, Integer chunkIndex, String excerpt) {}
}
