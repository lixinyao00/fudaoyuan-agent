package com.study.ragagent.service;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

import java.util.Arrays;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

/** One budget shared by all tool callbacks for a single answer, including batched calls. */
final class AgentToolCalls {
    static final int LIMIT = 3;
    static final String LIMIT_MESSAGE = "本次问答已达到 " + LIMIT + " 次工具调用上限，请拆分问题后重试。";

    private final AtomicInteger attempts = new AtomicInteger();
    private final Queue<ToolCall> calls = new ConcurrentLinkedQueue<>();

    ToolCallback[] wrap(ToolCallback[] callbacks, Consumer<String> onDone) {
        return Arrays.stream(callbacks).<ToolCallback>map(callback -> new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return callback.getToolDefinition();
            }

            @Override
            public ToolMetadata getToolMetadata() {
                return callback.getToolMetadata();
            }

            @Override
            public String call(String arguments) {
                return call(arguments, null);
            }

            @Override
            public String call(String arguments, ToolContext context) {
                // Spring AI passes ToolExecutionException back to the model and continues the loop.
                // A separate exception stops the loop before a fourth callback can run.
                if (attempts.incrementAndGet() > LIMIT) throw new LimitReached();
                String name = getToolDefinition().name();
                long started = System.nanoTime();
                String result;
                try {
                    result = callback.call(arguments, context);
                } finally {
                    calls.add(new ToolCall(name, NANOSECONDS.toMillis(System.nanoTime() - started)));
                }
                onDone.accept(name);
                return result;
            }
        }).toArray(ToolCallback[]::new);
    }

    List<ToolCall> calls() {
        return List.copyOf(calls);
    }

    boolean limitReached() {
        return attempts.get() > LIMIT;
    }

    record ToolCall(String tool, long durationMs) {}

    static final class LimitReached extends RuntimeException {
        LimitReached() {
            super(LIMIT_MESSAGE);
        }
    }
}
