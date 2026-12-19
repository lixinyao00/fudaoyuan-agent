package com.study.ragagent.service;

import com.study.ragagent.config.KnowledgeBaseProperties;
import com.study.ragagent.domain.entity.Document;
import com.study.ragagent.domain.entity.KnowledgeChunk;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class CampusMcpToolsTest {
    private final DocumentService documents = mock(DocumentService.class);
    private final RagService rag = mock(RagService.class);
    private final KnowledgeBaseProperties props = new KnowledgeBaseProperties();
    private final CampusMcpTools tools = new CampusMcpTools(rag, documents, props, new CampusAgentTools());

    @Test
    void returnsHandbookExcerptAndSourceFromScopedRetrieval() {
        var document = new Document();
        document.setId(17L);
        document.setTitle(props.getTitle());
        when(documents.findReadyHandbook(props.getTitle())).thenReturn(document);
        var chunk = new KnowledgeChunk();
        chunk.setChunkIndex(3);
        chunk.setContent("学生请假应履行审批手续。" + "详".repeat(400));
        when(rag.retrieveChunks("怎样请假", 17L)).thenReturn(List.of(chunk));

        assertThat(tools.searchStudentHandbook("怎样请假")).singleElement().satisfies(excerpt -> {
            assertThat(excerpt.source()).isEqualTo(props.getTitle());
            assertThat(excerpt.chunkIndex()).isEqualTo(3);
            assertThat(excerpt.excerpt()).startsWith("学生请假").hasSize(351);
        });
    }

    @Test
    void registersBothToolsAndFindsContactByAlias() {
        assertThat(Arrays.stream(tools.campusToolCallbacks().getToolCallbacks())
                .map(tool -> tool.getToolDefinition().name()))
                .containsExactlyInAnyOrder("searchStudentHandbook", "queryCampusContacts");
        assertThat(tools.queryCampusContacts("宿管")).singleElement().satisfies(contact -> {
            assertThat(contact.location()).contains("331");
            assertThat(contact.phone()).startsWith("010-");
            assertThat(contact.scope()).contains("住宿");
        });
        assertThat(tools.queryCampusContacts("不存在的部门")).isEmpty();
        assertThat(tools.searchStudentHandbook("")).isEmpty();
        verifyNoInteractions(rag, documents);
    }
}
