package com.study.ragagent.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class DocumentServiceTest {
    @Test
    void splitsAnOversizedFirstParagraphWithEightyCharacterOverlap() {
        String text = "甲".repeat(520) + "乙".repeat(80) + "丙".repeat(520) + "丁".repeat(81);
        var chunks = DocumentService.chunkText(text);

        assertThat(chunks).hasSize(3).allSatisfy(chunk -> assertThat(chunk.length()).isLessThanOrEqualTo(600));
        assertThat(chunks.get(0)).hasSize(600);
        assertThat(chunks.get(1)).startsWith(chunks.get(0).substring(520));
        assertThat(chunks.get(2)).startsWith(chunks.get(1).substring(520)).endsWith("丁".repeat(81));
        assertThat(chunks.get(0) + chunks.get(1).substring(80) + chunks.get(2).substring(80)).isEqualTo(text);
    }

    @Test
    void handlesBlankAndShortText() {
        assertThat(DocumentService.chunkText(" \t\n")).isEmpty();
        assertThat(DocumentService.chunkText(" 第一条\r\n 第二条 ")).containsExactly("第一条\n 第二条");
    }
}
