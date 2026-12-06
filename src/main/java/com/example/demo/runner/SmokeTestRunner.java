package com.example.demo.runner;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("smoke")   // runs only when explicitly activated; delete after Step 1
class SmokeTestRunner implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(SmokeTestRunner.class);

    private final ChatClient chatClient;
    private final EmbeddingModel embeddingModel;

    SmokeTestRunner(ChatClient.Builder chatClientBuilder, EmbeddingModel embeddingModel) {
        this.chatClient = chatClientBuilder.build();
        this.embeddingModel = embeddingModel;
    }

    @Override
    public void run(String... args) {
        String reply = chatClient.prompt()
                .user("Reply with exactly one word: READY")
                .call()
                .content();

        float[] vector = embeddingModel.embed("Spring AI makes RAG approachable.");

        log.info("Chat model replied: {}", reply);
        log.info("Embedding vector length: {} | first 5 values: {}, {}, {}, {}, {}",
                vector.length, vector[0], vector[1], vector[2], vector[3], vector[4]);
    }
}