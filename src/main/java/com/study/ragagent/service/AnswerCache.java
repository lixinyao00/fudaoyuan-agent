package com.study.ragagent.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.DigestUtils;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Service
public class AnswerCache {
    private static final String GENERATION = "rag:cache:generation";
    private final RagRedis availability;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final boolean enabled;
    private final Duration ttl;
    private boolean refreshPending;

    AnswerCache(RagRedis availability, StringRedisTemplate redis, ObjectMapper json,
                @Value("${rag.cache.enabled}") boolean enabled, @Value("${rag.cache.ttl}") Duration ttl) {
        this.availability = availability;
        this.redis = redis;
        this.json = json;
        this.enabled = enabled;
        this.ttl = ttl;
    }

    String key(String question) {
        String generation = generation();
        if (generation == null) return null;
        return "rag:cache:answer:" + generation + ":" +
                DigestUtils.md5DigestAsHex(question.strip().getBytes(StandardCharsets.UTF_8));
    }

    Answer get(String key) {
        if (key == null) return null;
        String value = availability.attempt(() -> redis.opsForValue().get(key));
        if (value == null) return null;
        try {
            return json.readValue(value, Answer.class);
        } catch (JsonProcessingException e) {
            log.debug("跳过格式不兼容的问答缓存");
            return null;
        }
    }

    void put(String key, Answer answer) {
        if (key == null || answer.references().isEmpty()) return;
        try {
            String value = json.writeValueAsString(answer);
            availability.attempt(() -> {
                redis.opsForValue().set(key, value, ttl);
                return true;
            });
        } catch (JsonProcessingException e) {
            log.debug("问答缓存序列化失败");
        }
    }

    public synchronized void invalidate() {
        if (enabled) {
            refreshPending = true;
            generation();
        }
    }

    private synchronized String generation() {
        if (!enabled) return null;
        // 切换版本后，旧键由 TTL 回收。更新前正在生成的回答只会写入旧版本。
        if (refreshPending) {
            String next = availability.attempt(() -> {
                String value = UUID.randomUUID().toString();
                redis.opsForValue().set(GENERATION, value);
                return value;
            });
            if (next != null) refreshPending = false;
            return next;
        }
        return availability.attempt(() -> {
            var values = redis.opsForValue();
            String current = values.get(GENERATION);
            if (current != null) return current;
            String value = UUID.randomUUID().toString();
            return Boolean.TRUE.equals(values.setIfAbsent(GENERATION, value)) ? value : values.get(GENERATION);
        });
    }

    record Answer(String answer, List<Map<String, Object>> references) {}
}
