package com.study.ragagent.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AnswerCacheTest {
    @Test
    void anInFlightAnswerCannotRepopulateTheActiveGenerationAfterInvalidation() {
        var redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        Map<String, String> rows = new HashMap<>();
        when(values.get(anyString())).thenAnswer(call -> rows.get(call.getArgument(0)));
        when(values.setIfAbsent(anyString(), anyString()))
                .thenAnswer(call -> rows.putIfAbsent(call.getArgument(0), call.getArgument(1)) == null);
        doAnswer(call -> rows.put(call.getArgument(0), call.getArgument(1)))
                .when(values).set(anyString(), anyString());
        doAnswer(call -> rows.put(call.getArgument(0), call.getArgument(1)))
                .when(values).set(anyString(), anyString(), eq(Duration.ofMinutes(30)));

        var cache = new AnswerCache(new RagRedis(true), redis, new ObjectMapper(), true, Duration.ofMinutes(30));
        String before = cache.key("怎么休学？");
        var answer = new AnswerCache.Answer("请查阅学籍规定", List.of(Map.of("content", "学籍规定", "chunkIndex", 2)));
        cache.put(before, answer);
        assertThat(cache.get(before)).isEqualTo(answer);

        cache.invalidate();
        cache.put(before, answer);
        String after = cache.key("怎么休学？");
        assertThat(after).isNotEqualTo(before);
        assertThat(cache.get(after)).isNull();
    }
}
