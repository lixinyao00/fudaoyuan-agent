package com.study.ragagent.service;

import com.study.ragagent.config.KnowledgeBaseProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;

@Component
@RequiredArgsConstructor
public class CampusMcpTools {
    private final RagService rag;
    private final DocumentService documents;
    private final KnowledgeBaseProperties handbook;

    private static final List<Contact> CONTACTS = List.of(
            new Contact("教务处学籍管理办公室", "李兆基科技大楼 B329-1", "010-62785581",
                    "本科生学籍、转专业、毕业资格", "教务,学籍,转专业,毕业",
                    "https://www.tsinghua.edu.cn/jwc/info/1071/1198.htm"),
            new Contact("学生部（处）事务办公室", "李兆基科技大楼 B330-1", "010-62782028",
                    "学生事务、资助咨询", "学生处,学生部,资助,助学",
                    "https://www.tsinghua.edu.cn/xsb/lxwm.htm"),
            new Contact("学生社区管理服务中心", "学生服务中心 C 楼 331", "010-62782461",
                    "学生公寓与住宿服务", "宿管,宿舍,公寓,住宿,社区",
                    "https://www.tsinghua.edu.cn/xssqglfwzx/info/1045/1178.htm"),
            new Contact("学生心理发展指导中心", "紫荆公寓学生综合服务楼 404", "010-62782007",
                    "心理咨询与心理健康指导", "心理,咨询,心理中心",
                    "https://www.tsinghua.edu.cn/xsb/lxwm.htm"),
            new Contact("保卫处校园安全指挥中心", "清华大学校内中南部保卫处", "010-62782001 / 010-62799119",
                    "校园安全与报警求助", "保卫,安保,报警",
                    "https://peace.tsinghua.edu.cn/bmgk/kszn.htm"),
            new Contact("校医院急诊", "清华大学校内，近西北门", "010-62782185",
                    "校内急诊医疗服务", "校医,医院,急诊,医疗",
                    "https://www.tsinghua.edu.cn/zjqh/syxx/fwxx.htm"));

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
    public List<CampusContact> queryCampusContacts(@ToolParam(description = "部门名或业务关键词") String keyword) {
        String query = keyword == null ? "" : keyword.strip();
        return CONTACTS.stream().filter(c -> query.isEmpty() || c.name().contains(query) || c.scope().contains(query)
                        || Arrays.stream(c.aliases().split(",")).anyMatch(query::contains))
                .map(c -> new CampusContact(c.name(), c.location(), c.phone(), c.scope(), c.source())).toList();
    }

    record Contact(String name, String location, String phone, String scope, String aliases, String source) {}
    public record CampusContact(String name, String location, String phone, String scope, String source) {}
    public record HandbookExcerpt(String source, Integer chunkIndex, String excerpt) {}
}
