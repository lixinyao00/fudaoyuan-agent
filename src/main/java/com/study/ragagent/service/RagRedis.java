package com.study.ragagent.service;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

import java.util.function.Supplier;

@Slf4j
@Component
class RagRedis {
    private final boolean enabled;
    private volatile long retryAt;

    RagRedis(@Value("${rag.redis.enabled}") boolean enabled) {
        this.enabled = enabled;
    }

    @PostConstruct
    void logDisabled() {
        if (!enabled) log.warn("Redis 未启用：会话使用本地内存，问答缓存已跳过");
    }

    <T> T attempt(Supplier<T> operation) {
        if (!enabled || System.currentTimeMillis() < retryAt) return null;
        try {
            T result = operation.get();
            if (retryAt != 0) markRecovered();
            return result;
        } catch (DataAccessException e) {
            pause(e);
            return null;
        }
    }

    private synchronized void pause(DataAccessException error) {
        long now = System.currentTimeMillis();
        if (now >= retryAt) {
            if (retryAt == 0) {
                log.warn("Redis 暂不可用：会话使用本地内存，问答缓存已跳过（{}）", error.getClass().getSimpleName());
            }
            retryAt = now + 10_000;
        }
    }

    private synchronized void markRecovered() {
        if (retryAt != 0) {
            log.info("Redis 已恢复，会话和问答缓存重新使用 Redis");
            retryAt = 0;
        }
    }
}
