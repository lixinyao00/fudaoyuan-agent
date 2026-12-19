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

    @Test
    void separatesArticlesAndKeepsTheirRegulationAndChapter() {
        String text = """
                ---
                title: 校规汇编
                ---
                # 本科生学籍管理规定
                ## 第一章 注册
                ### 第一条
                未能按时注册，应向所在院系请假。
                ### 第二条
                暂缓注册的期限按本规定执行。
                # 学生公寓管理规定
                ### 第一条
                学生办理入住登记。
                """;

        assertThat(HandbookChunker.isStructuredPolicy(text)).isTrue();
        assertThat(HandbookChunker.split(text)).containsExactly(
                "本科生学籍管理规定\n第一章 注册\n第一条\n\n未能按时注册，应向所在院系请假。",
                "本科生学籍管理规定\n第一章 注册\n第二条\n\n暂缓注册的期限按本规定执行。",
                "学生公寓管理规定\n第一条\n\n学生办理入住登记。");
    }

    @Test
    void splitsLongArticlesAtSentenceBoundariesWithoutLosingText() {
        String body = ("第一项应当提交证明。" + "第二项由所在院系审核；").repeat(54);
        String headings = "# 学籍管理规定\n## 复学\n### 第六条\n";
        String prefix = "学籍管理规定\n复学\n第六条\n\n";
        var chunks = HandbookChunker.split(headings + body);

        assertThat(chunks).hasSizeGreaterThan(1).allSatisfy(chunk -> {
            assertThat(chunk).startsWith(prefix).hasSizeLessThanOrEqualTo(600);
            assertThat(chunk.endsWith("。") || chunk.endsWith("；")).isTrue();
        });
        assertThat(String.join("", chunks.stream().map(chunk -> chunk.substring(prefix.length())).toList()))
                .isEqualTo(body);
    }

    @Test
    void splitsPdfTextByArticleAndUsesMarkdownChapterOrder() {
        String markdown = """
                # 测试手册（2025）
                # 学籍管理规定
                ## 第一章 总则
                ### 第一条
                ### 第二条
                ## 第二章 退学
                ### 第三条
                # 学生准则
                # 学生文明公约
                # 学生管理规定
                ### 第一条
                """;
        String pdf = """
                测试手册
                第1页
                学籍管理规定
                第一章 总则
                第一条 为了规范学籍管理，制定本规定。
                第2页
                第二条 本规定适用于本科生。
                第二章 退学
                第三条 未达到要求者，应予退学。
                第3页
                学生准则
                一、爱国守法。
                二、诚实守信。
                第4页
                学生文明公约
                要文明礼貌。
                第5页
                学生管理规定
                第一条 学生应当遵守规定。
                第6页
                """;
        var chunks = HandbookChunker.splitPdf(pdf, markdown);

        assertThat(chunks).containsExactly(
                "学籍管理规定\n第一章 总则\n\n第一条 为了规范学籍管理，制定本规定。",
                "学籍管理规定\n第一章 总则\n\n第二条 本规定适用于本科生。",
                "学籍管理规定\n第二章 退学\n\n第三条 未达到要求者，应予退学。",
                "学生准则\n\n一、爱国守法。\n二、诚实守信。",
                "学生文明公约\n\n要文明礼貌。",
                "学生管理规定\n\n第一条 学生应当遵守规定。");
    }
}
