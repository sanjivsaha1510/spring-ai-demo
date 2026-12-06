package com.example.demo.config;

import com.example.demo.interceptor.ClaudeHttpLoggingInterceptor;
import org.springframework.ai.anthropic.http.okhttp.AnthropicHttpClientBuilderCustomizer;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.advisor.SimpleLoggerAdvisor;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.stream.Collectors;

/**
 * Two layers of AI logging:
 * <ul>
 *   <li>Spring AI level ({@link SimpleLoggerAdvisor}): what the application asked and what it got back.</li>
 *   <li>HTTP level ({@link ClaudeHttpLoggingInterceptor}): what actually went to the Claude API.</li>
 * </ul>
 */
@Configuration
class AiLoggingConfig {

    /** Spring AI picks this bean up and applies it to the HTTP client behind the Claude chat model. */
    @Bean
    AnthropicHttpClientBuilderCustomizer claudeHttpLogging() {
        ClaudeHttpLoggingInterceptor interceptor = new ClaudeHttpLoggingInterceptor();
        return builder -> builder.interceptor(interceptor);
    }

    /** Add to a ChatClient with {@code defaultAdvisors(...)}. Logs at DEBUG. */
    @Bean
    SimpleLoggerAdvisor springAiLoggerAdvisor() {
        return SimpleLoggerAdvisor.builder()
                .requestToString(AiLoggingConfig::describe)
                .responseToString(AiLoggingConfig::describe)
                .build();
    }

    private static String describe(ChatClientRequest request) {
        ChatOptions options = request.prompt().getOptions();
        String settings = options == null ? "model defaults"
                : "model=" + options.getModel() + ", maxTokens=" + options.getMaxTokens();
        String messages = request.prompt().getInstructions().stream()
                .map(message -> "  " + message.getMessageType() + ": " + message.getText())
                .collect(Collectors.joining("\n"));
        return "[spring-ai] " + settings + "\n" + messages;
    }

    private static String describe(ChatResponse response) {
        if (response == null) {
            return "[spring-ai] no response";
        }
        String answer = response.getResults().stream()
                .map(generation -> generation.getOutput().getText())
                .filter(text -> text != null && !text.isEmpty())
                .collect(Collectors.joining());
        String finishReason = response.getResults().stream()
                .map(Generation::getMetadata)
                .map(metadata -> metadata.getFinishReason())
                .filter(reason -> reason != null && !reason.isEmpty())
                .findFirst()
                .orElse("unknown");
        Usage usage = response.getMetadata().getUsage();
        return "[spring-ai] model=" + response.getMetadata().getModel()
                + ", finishReason=" + finishReason
                + ", tokens in=" + usage.getPromptTokens() + " out=" + usage.getCompletionTokens()
                + "\n  ASSISTANT: " + answer;
    }
}
