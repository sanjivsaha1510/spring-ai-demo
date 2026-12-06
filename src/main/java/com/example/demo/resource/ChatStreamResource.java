package com.example.demo.resource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.SimpleLoggerAdvisor;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

/**
 * Streams chat model replies token-by-token as Server-Sent Events.
 *
 * <p>Example: {@code curl -N "http://localhost:8080/api/chat/stream?message=Tell%20me%20a%20joke"}
 */
@RestController
@RequestMapping("/api/chat")
public class ChatStreamResource {

    private static final Logger log = LoggerFactory.getLogger(ChatStreamResource.class);

    private final ChatClient chatClient;

    public ChatStreamResource(ChatClient.Builder chatClientBuilder, SimpleLoggerAdvisor loggerAdvisor) {
        // The advisor (see AiLoggingConfig) logs the request and the response at DEBUG level.
        this.chatClient = chatClientBuilder
                .defaultAdvisors(loggerAdvisor)
                .build();
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<String> stream(@RequestParam(defaultValue = "Tell me a short joke") String message) {
        log.info("Streaming chat request: {}", message);
        return chatClient.prompt()
                .user(message)
                .stream()
                .content()
                .doOnNext(chunk -> log.info("Chunk: [{}]", chunk))
                .doOnComplete(() -> log.info("Stream complete"))
                .doOnError(e -> log.error("Stream failed", e));
    }
}
