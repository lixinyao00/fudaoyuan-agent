package com.study.ragagent.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ConversationMemoryTest {
    @Test
    void keepsSixWholeTurnsInOrderWhenRedisConnectionFails() {
        var redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ListOperations<String, String> lists = mock(ListOperations.class);
        when(redis.opsForList()).thenReturn(lists);
        when(lists.range("rag:memory:{7:session}", 0, -1)).thenThrow(new RedisConnectionFailureException("offline"));
        var memory = new ConversationMemory(redis, new RagRedis(true), new ObjectMapper(), 6, Duration.ofMinutes(30), 10);
        String session = "rag:memory:{7:session}";

        assertThat(memory.history(session)).isEmpty();
        for (int i = 1; i <= 8; i++) memory.add(session, "问题" + i, "回答" + i);

        var history = memory.history(session);
        assertThat(history).extracting(ConversationMemory.Turn::question)
                .containsExactly("问题3", "问题4", "问题5", "问题6", "问题7", "问题8");
        assertThat(ConversationMemory.messages(history)).hasSize(12)
                .first().satisfies(message -> assertThat(message.getText()).isEqualTo("问题3"));
        assertThat(memory.history("rag:memory:{8:session}")).isEmpty();
        verify(lists, times(1)).range(session, 0, -1);
    }

    @Test
    void evictsLeastRecentlyUsedLocalSessionAtCapacity() {
        var memory = new ConversationMemory(mock(StringRedisTemplate.class), new RagRedis(false),
                new ObjectMapper(), 6, Duration.ofMinutes(30), 2);
        memory.add("a", "问题", "回答");
        memory.add("b", "问题", "回答");
        assertThat(memory.history("a")).hasSize(1);
        memory.add("c", "问题", "回答");

        assertThat(memory.history("b")).isEmpty();
        assertThat(memory.history("a")).hasSize(1);
        assertThat(memory.history(null)).isEmpty();
    }
}
