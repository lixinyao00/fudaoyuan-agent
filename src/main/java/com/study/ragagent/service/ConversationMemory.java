package com.study.ragagent.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

@Service
public class ConversationMemory {
    // 整轮追加、截断和续期在 Redis 中原子执行。重试时用同一条序列化记录去重。
    private static final DefaultRedisScript<Long> APPEND = new DefaultRedisScript<>("""
            for i = 3, #ARGV do
              if not redis.call('LPOS', KEYS[1], ARGV[i]) then
                redis.call('RPUSH', KEYS[1], ARGV[i])
              end
            end
            redis.call('LTRIM', KEYS[1], -tonumber(ARGV[1]), -1)
            return redis.call('PEXPIRE', KEYS[1], ARGV[2])
            """, Long.class);

    private final StringRedisTemplate redis;
    private final RagRedis availability;
    private final ObjectMapper json;
    private final int rounds;
    private final Duration ttl;
    private final int localCapacity;
    private final LinkedHashMap<String, Session> local = new LinkedHashMap<>(16, 0.75f, true);
    private final List<Object> locks = Stream.generate(Object::new).limit(32).toList();

    ConversationMemory(StringRedisTemplate redis, RagRedis availability, ObjectMapper json,
            @Value("${rag.memory.rounds}") int rounds, @Value("${rag.memory.ttl}") Duration ttl,
            @Value("${rag.memory.local-capacity}") int localCapacity) {
        this.redis = redis;
        this.availability = availability;
        this.json = json;
        this.rounds = Math.max(1, rounds);
        this.ttl = ttl;
        this.localCapacity = Math.max(1, localCapacity);
    }

    List<Turn> history(String key) {
        if (key == null) return List.of();
        synchronized (lock(key)) {
            Session session = getLocal(key);
            List<String> rows = availability.attempt(() -> {
                flush(key, session.pending());
                return redis.opsForList().range(key, 0, -1);
            });
            if (rows == null) return session.turns();
            List<Turn> history = rows.stream().map(this::readTurn).toList();
            // 保留最近读到的 Redis 快照，便于短时故障时继续对话。
            if (!history.isEmpty()) {
                long expireAt = session.pending().isEmpty() && session.turns().equals(history)
                        ? session.expireAt() : System.currentTimeMillis() + ttl.toMillis();
                putLocal(key, new Session(history, List.of(), expireAt));
            } else {
                synchronized (local) {
                    local.remove(key);
                }
            }
            return history;
        }
    }

    void add(String key, String question, String answer) {
        if (key == null) return;
        synchronized (lock(key)) {
            Session session = getLocal(key);
            Turn turn = new Turn(UUID.randomUUID().toString(), question, answer);
            List<Turn> pending = append(session.pending(), turn);
            Boolean saved = availability.attempt(() -> {
                flush(key, pending);
                return true;
            });
            putLocal(key, new Session(append(session.turns(), turn), saved == null ? pending : List.of(),
                    System.currentTimeMillis() + ttl.toMillis()));
        }
    }

    static List<Message> messages(List<Turn> turns) {
        List<Message> messages = new ArrayList<>();
        for (Turn turn : turns) {
            messages.add(new UserMessage(turn.question()));
            messages.add(new AssistantMessage(turn.answer()));
        }
        return messages;
    }

    private void flush(String key, List<Turn> pending) {
        if (pending.isEmpty()) return;
        List<String> args = new ArrayList<>(List.of(Integer.toString(rounds), Long.toString(ttl.toMillis())));
        pending.forEach(turn -> args.add(writeTurn(turn)));
        redis.execute(APPEND, List.of(key), args.toArray());
    }

    private List<Turn> append(List<Turn> old, Turn turn) {
        List<Turn> copy = new ArrayList<>(old);
        copy.add(turn);
        return List.copyOf(copy.subList(Math.max(0, copy.size() - rounds), copy.size()));
    }

    private Object lock(String key) {
        return locks.get(Math.floorMod(key.hashCode(), locks.size()));
    }

    private Session getLocal(String key) {
        synchronized (local) {
            Session session = local.get(key);
            if (session != null && session.expireAt() > System.currentTimeMillis()) return session;
            local.remove(key);
            return new Session(List.of(), List.of(), 0);
        }
    }

    private void putLocal(String key, Session session) {
        synchronized (local) {
            local.put(key, session);
            if (local.size() > localCapacity) local.remove(local.keySet().iterator().next());
        }
    }

    private Turn readTurn(String text) {
        try {
            return json.readValue(text, Turn.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("会话记录格式无效", e);
        }
    }

    private String writeTurn(Turn turn) {
        try {
            return json.writeValueAsString(turn);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("会话记录无法序列化", e);
        }
    }

    record Turn(String id, String question, String answer) {}
    private record Session(List<Turn> turns, List<Turn> pending, long expireAt) {}
}
