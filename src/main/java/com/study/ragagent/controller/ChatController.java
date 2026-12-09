package com.study.ragagent.controller;

import com.study.ragagent.service.ChatLogService;
import com.study.ragagent.service.RagService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.HashMap;
import java.util.Map;

/**
 * 问答接口
 */
@RestController
@RequestMapping("/api/chat")
public class ChatController {

    @Autowired
    private RagService ragService;

    @Autowired
    private ChatLogService chatLogService;

    /** 从鉴权拦截器写入的 request attribute 取当前用户ID */
    private Long currentUserId(HttpServletRequest request) {
        Object attr = request.getAttribute("userId");
        return attr instanceof Long l ? l : null;
    }

    /**
     * RAG 问答接口（普通）
     */
    @PostMapping
    public Map<String, Object> chat(@RequestBody Map<String, String> request, HttpServletRequest http) {
        return ragService.chat(request.get("question"), currentUserId(http), request.get("sessionId"));
    }

    /**
     * RAG 问答接口（流式 SSE）
     */
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chatStream(@RequestBody Map<String, String> request, HttpServletRequest http) {
        return ragService.chatStream(request.get("question"), currentUserId(http), request.get("sessionId"));
    }

    /**
     * 学生反馈（普通用户）
     */
    @PostMapping("/feedback")
    public Map<String, Object> feedback(@RequestBody Map<String, Object> request, HttpServletRequest http) {
        Map<String, Object> response = new HashMap<>();
        Long userId = currentUserId(http);
        Object logIdRaw = request.get("logId");
        if (userId == null || logIdRaw == null) {
            response.put("success", false);
            response.put("message", "缺少必要信息");
            return response;
        }
        try {
            Long logId = Long.valueOf(logIdRaw.toString());
            String feedback = request.get("feedback") != null ? request.get("feedback").toString() : null;
            String note = request.get("note") != null ? request.get("note").toString() : null;
            chatLogService.updateFeedback(logId, feedback, note);
            response.put("success", true);
        } catch (NumberFormatException e) {
            response.put("success", false);
            response.put("message", "日志ID不合法");
        }
        return response;
    }
}