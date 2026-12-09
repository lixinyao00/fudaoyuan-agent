package com.study.ragagent.config;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

@Configuration
public class ChatClientConfig {
    @Bean
    ChatClient campusChatClient(AiConfig ai) {
        var provider = ai.chatProvider();
        var http = new SimpleClientHttpRequestFactory();
        http.setConnectTimeout(3000);
        http.setReadTimeout(60_000);
        var api = OpenAiApi.builder()
                .baseUrl(provider.getBaseUrl().replaceAll("/+$", ""))
                .completionsPath("/chat/completions")
                .apiKey(StringUtils.hasText(provider.getApiKey()) ? provider.getApiKey() : "unconfigured")
                .restClientBuilder(RestClient.builder().requestFactory(http))
                .build();
        var model = OpenAiChatModel.builder()
                .openAiApi(api)
                .defaultOptions(OpenAiChatOptions.builder()
                        .model(provider.getModel()).maxTokens(provider.getMaxTokens())
                        .temperature(Math.min(provider.getTemperature(), 0.3)).build())
                .retryTemplate(RetryTemplate.builder().maxAttempts(1).build())
                .build();
        return ChatClient.create(model);
    }

    @Bean
    ThreadPoolTaskExecutor chatExecutor() {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(12);
        executor.setQueueCapacity(32);
        executor.setThreadNamePrefix("rag-chat-");
        return executor;
    }

    @Bean(destroyMethod = "dispose")
    Scheduler chatScheduler(ThreadPoolTaskExecutor chatExecutor) {
        // 检索、SSE 写出和数据库回填都使用受控线程池。
        return Schedulers.fromExecutor(chatExecutor);
    }
}
