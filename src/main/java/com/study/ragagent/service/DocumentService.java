package com.study.ragagent.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.study.ragagent.config.KnowledgeBaseProperties;
import com.study.ragagent.domain.entity.Document;
import com.study.ragagent.domain.entity.KnowledgeChunk;
import com.study.ragagent.domain.enums.DocumentStatus;
import com.study.ragagent.mapper.DocumentMapper;
import com.study.ragagent.mapper.KnowledgeChunkMapper;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 文档服务
 * 负责文档上传、解析、切分、向量化
 */
@Service
public class DocumentService {

    @Autowired
    private DocumentMapper documentMapper;

    @Autowired
    private KnowledgeChunkMapper chunkMapper;

    @Autowired
    private EmbeddingService embeddingService;

    @Autowired
    private VectorStoreService vectorStoreService;

    @Autowired
    private AnswerCache answerCache;

    @Autowired
    private KnowledgeBaseProperties knowledgeBase;

    /**
     * 保存文档记录
     */
    public Document save(Document document) {
        document.setCreatedAt(LocalDateTime.now());
        document.setUpdatedAt(LocalDateTime.now());
        document.setStatus(DocumentStatus.UPLOADED);
        documentMapper.insert(document);
        return document;
    }

    /**
     * 根据ID查询文档
     */
    public Document getById(Long id) {
        return documentMapper.selectById(id);
    }

    /**
     * 查询所有文档
     */
    public List<Document> listAll() {
        return documentMapper.selectList(null);
    }

    /**
     * 上传并解析文档
     * 保存文件到 uploads/ 后转调 ingest
     */
    public Document uploadAndParse(MultipartFile file) {
        try {
            String fileName = file.getOriginalFilename();
            if (fileName == null || fileName.isBlank() || fileName.contains("/") || fileName.contains("\\")
                    || knowledgeBase.getTitle().equalsIgnoreCase(fileName.strip())) {
                throw new IllegalArgumentException("文件名无效或与内置知识库重名");
            }
            String uploadDir = System.getProperty("user.dir") + "/uploads/";
            File dir = new File(uploadDir);
            if (!dir.exists()) {
                dir.mkdirs();
            }
            String filePath = uploadDir + System.currentTimeMillis() + "_" + fileName;
            File dest = new File(filePath);
            file.transferTo(dest);
            return ingest(fileName, Files.readAllBytes(Paths.get(filePath)));
        } catch (Exception e) {
            throw new RuntimeException("文件上传失败: " + e.getMessage());
        }
    }

    /**
     * 导入一份文档内容
     * 完整流程：建记录 -> 解析 -> 切分 -> 向量化 -> 存储
     */
    public Document ingest(String title, byte[] content) {
        try {
            // 1. 创建文档记录
            Document document = new Document();
            document.setTitle(title);
            document.setFileName(title);
            document.setFileSize((long) content.length);
            document = save(document);

            // 2. 解析文档并切分
            List<String> chunks = parseDocument(title, content);

            // 3. 保存分块到数据库
            List<KnowledgeChunk> savedChunks = new ArrayList<>();
            for (int i = 0; i < chunks.size(); i++) {
                KnowledgeChunk chunk = new KnowledgeChunk();
                chunk.setDocumentId(document.getId());
                chunk.setContent(chunks.get(i));
                chunk.setChunkIndex(i);
                chunk.setTokenCount(chunks.get(i).length());
                chunk.setCreatedAt(LocalDateTime.now());
                chunkMapper.insert(chunk);
                savedChunks.add(chunk);
            }

            // 4. 向量化并存储（只有 Embedding 和 Milvus 都就绪时执行）
            if (embeddingService.isConfigured() && vectorStoreService.isReady()) {
                for (KnowledgeChunk chunk : savedChunks) {
                    try {
                        float[] vector = embeddingService.embed(chunk.getContent());
                        vectorStoreService.insert(chunk.getId(), vector);
                    } catch (Exception e) {
                        System.err.println("向量化中断，已保存的分块仍可通过关键词检索（" + e.getClass().getSimpleName() + "）");
                        break;
                    }
                }
            } else {
                System.out.println("Embedding 或 Milvus 未就绪，跳过向量化，仅使用关键词检索");
            }

            // 5. 更新文档状态
            document.setStatus(DocumentStatus.COMPLETED);
            document.setUpdatedAt(LocalDateTime.now());
            documentMapper.updateById(document);
            answerCache.invalidate();

            return document;
        } catch (Exception e) {
            throw new RuntimeException("文档导入失败: " + e.getMessage());
        }
    }

    /**
     * 删除文档：删除数据库分块与文档记录，并清理 Milvus 中的向量
     */
    public void deleteDocument(Long id) {
        Document document = documentMapper.selectById(id);
        if (document == null) {
            throw new RuntimeException("文档不存在: " + id);
        }
        List<KnowledgeChunk> chunks = chunkMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<KnowledgeChunk>()
                        .eq("document_id", id));
        for (KnowledgeChunk chunk : chunks) {
            try {
                vectorStoreService.deleteByChunkId(chunk.getId());
            } catch (Exception e) {
                System.err.println("删除向量失败 chunkId=" + chunk.getId() + ": " + e.getMessage());
            }
        }
        chunkMapper.delete(
                new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<KnowledgeChunk>()
                        .eq("document_id", id));
        try {
            documentMapper.deleteById(id);
        } finally {
            // 分块已删除，即便删除元数据失败，旧答案也应失效。
            answerCache.invalidate();
        }
    }

    /**
     * 查询某个文档下的分块数
     */
    public long countChunks(Long documentId) {
        Long count = chunkMapper.selectCount(
                new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<KnowledgeChunk>()
                        .eq("document_id", documentId));
        return count == null ? 0 : count;
    }

    /**
     * 判断知识库是否已就绪：存在同名 COMPLETED 文档且有分块
     */
    public boolean isKbReady(String title) {
        return findReadyHandbook(title) != null;
    }

    public Document findReadyHandbook(String title) {
        return documentMapper.selectList(new LambdaQueryWrapper<Document>()
                        .eq(Document::getTitle, title)
                        .eq(Document::getStatus, DocumentStatus.COMPLETED)
                        .orderByAsc(Document::getId)).stream()
                .filter(doc -> countChunks(doc.getId()) > 0)
                .findFirst().orElse(null);
    }

    /**
     * 解析文档内容
     * 支持 PDF 和普通文本文件
     */
    private List<String> parseDocument(String title, byte[] content) throws Exception {
        String text;
        boolean pdf = title != null && title.toLowerCase().endsWith(".pdf");
        if (pdf) {
            try (PDDocument document = Loader.loadPDF(content)) {
                text = extractPdfText(document);
                String structured = readStructuredHandbook();
                if (!structured.isBlank()) {
                    List<String> chunks = HandbookChunker.splitPdf(text, structured);
                    if (!chunks.isEmpty()) return chunks;
                }
            }
        } else {
            text = new String(content, StandardCharsets.UTF_8);
        }
        text = cleanText(text);
        return HandbookChunker.isStructuredPolicy(text) ? HandbookChunker.split(text) : chunkText(text);
    }

    private static String extractPdfText(PDDocument document) throws Exception {
        PDFTextStripper stripper = new PDFTextStripper();
        stripper.setSortByPosition(true);
        int pages = document.getNumberOfPages();
        var text = new StringBuilder();
        for (int page = 1; page <= pages; page++) {
            stripper.setStartPage(page);
            stripper.setEndPage(page);
            text.append(stripper.getText(document)).append("\n第").append(page).append("页\n");
        }
        return text.toString();
    }

    private static String readStructuredHandbook() {
        try {
            var resource = new org.springframework.core.io.ClassPathResource("kb/student-handbook.md");
            if (!resource.exists()) return "";
            try (var input = resource.getInputStream()) {
                return new String(input.readAllBytes(), StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            return "";
        }
    }

    /** 过滤分块前的确定性噪声行 */
    private String cleanText(String text) {
        String[] lines = text.split("\n");
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            String trimmed = line.trim();
            // 过滤纯页码
            if (trimmed.matches("^\\d{1,3}$")) {
                continue;
            }
            // 过滤签发部门连写（无标点的纯部门名组合）
            if (trimmed.matches("^(?:注册中心|教务处|研究生院|学生处|体育部|信息化技术中心|学生社区管理中心|语言教学中心|图书馆|党委武装部|保卫处|党委宣传部)+$")) {
                continue;
            }
            // 过滤重复表头
            if (trimmed.contains("所在院、系名称序号专业代码") || trimmed.contains("序号专业代码专业名称学制")) {
                continue;
            }
            // 过滤 HTML 注释中的页码标记（保留在原文中用于回溯，但不进入分块）
            if (trimmed.startsWith("<!-- source-page:")) {
                continue;
            }
            sb.append(line).append("\n");
        }
        return sb.toString();
    }

    /**
     * 按固定窗口切分，保留重叠，避免政策条文被截断
     */
    static List<String> chunkText(String text) {
        if (text == null || text.isBlank()) return List.of();
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n')
                .replaceAll("[ \\t]+", " ").replaceAll("\\n{3,}", "\n\n").trim();
        List<String> chunks = new ArrayList<>();
        int maxLength = 600;
        int overlap = 80;
        int start = 0;
        while (start < normalized.length()) {
            int end = Math.min(start + maxLength, normalized.length());
            if (end < normalized.length()) {
                // 靠近切片尾部有换行时，优先在那里断开。
                int newline = normalized.lastIndexOf('\n', end - 1);
                if (newline >= end - overlap) end = newline + 1;
                if (Character.isLowSurrogate(normalized.charAt(end))) end--;
            }
            chunks.add(normalized.substring(start, end));
            if (end == normalized.length()) break;
            start = end - overlap;
            if (Character.isLowSurrogate(normalized.charAt(start))) start--;
        }
        return chunks;
    }
}
