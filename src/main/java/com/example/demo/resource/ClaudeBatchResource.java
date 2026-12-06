package com.example.demo.resource;

import com.anthropic.client.AnthropicClient;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.core.http.StreamResponse;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.batches.BatchCreateParams;
import com.anthropic.models.messages.batches.MessageBatch;
import com.anthropic.models.messages.batches.MessageBatchIndividualResponse;
import com.anthropic.models.messages.batches.MessageBatchRequestCounts;
import com.anthropic.models.messages.batches.MessageBatchResult;
import com.example.demo.interceptor.ClaudeHttpLoggingInterceptor;
import io.micrometer.observation.ObservationRegistry;
import jakarta.annotation.PreDestroy;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.anthropic.AnthropicSetup;
import org.springframework.ai.anthropic.http.okhttp.AnthropicHttpClientBuilderCustomizer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Claude Message Batches API: submit many prompts at once, processed asynchronously at lower cost.
 *
 * <p>Spring AI has no batch abstraction, so this calls the Anthropic Java SDK directly. For the same
 * reason the Spring AI logger advisor does not see these calls; {@link ClaudeHttpLoggingInterceptor}
 * logs their HTTP traffic and this class logs a readable summary.
 *
 * <ol>
 *   <li>{@code POST /api/claude/batches} with {@code {"prompts":["...","..."]}} returns a batch id</li>
 *   <li>{@code GET /api/claude/batches/{id}} until {@code status} is {@code ended}</li>
 *   <li>{@code GET /api/claude/batches/{id}/results}</li>
 * </ol>
 */
@RestController
@RequestMapping("/api/claude/batches")
public class ClaudeBatchResource {

    private static final Logger log = LoggerFactory.getLogger(ClaudeBatchResource.class);

    public record BatchRequest(@NotEmpty @Size(max = 100) List<@NotBlank String> prompts) {
    }

    public record BatchStatus(String batchId, String status, long processing, long succeeded,
                              long errored, long canceled, long expired) {
    }

    /** {@code customId} is "prompt-N", where N is the position of the prompt in the submitted list. */
    public record BatchResult(String customId, String outcome, String answer, String stopReason,
                              Long inputTokens, Long outputTokens, String error) {
    }

    private final AnthropicClient client;
    private final String model;
    private final long maxTokens;

    public ClaudeBatchResource(
            @Value("${spring.ai.anthropic.api-key}") String apiKey,
            @Value("${spring.ai.anthropic.base-url:https://api.anthropic.com}") String baseUrl,
            @Value("${spring.ai.anthropic.chat.model}") String model,
            @Value("${spring.ai.anthropic.chat.max-tokens:1024}") long maxTokens,
            List<AnthropicHttpClientBuilderCustomizer> httpCustomizers) {
        // Same client factory Spring AI uses, so the HTTP logging applies here too.
        this.client = AnthropicSetup.setupSyncClient(baseUrl, apiKey, Duration.ofSeconds(60), 2, null,
                Map.of(), ObservationRegistry.NOOP, null, null, httpCustomizers);
        this.model = model;
        this.maxTokens = maxTokens;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.ACCEPTED)
    public BatchStatus create(@Valid @RequestBody BatchRequest request) {
        BatchCreateParams.Builder params = BatchCreateParams.builder();
        List<String> prompts = request.prompts();
        log.info("[batch] Creating batch: {} prompt(s), model={}, maxTokens={}", prompts.size(), model, maxTokens);

        for (int i = 0; i < prompts.size(); i++) {
            String customId = "prompt-" + i;
            log.info("[batch]   {} : {}", customId, prompts.get(i));
            params.addRequest(BatchCreateParams.Request.builder()
                    .customId(customId)
                    .params(BatchCreateParams.Request.Params.builder()
                            .model(model)
                            .maxTokens(maxTokens)
                            .addUserMessage(prompts.get(i))
                            .build())
                    .build());
        }

        MessageBatch batch = client.messages().batches().create(params.build());
        log.info("[batch] Created {} (expires {})", batch.id(), batch.expiresAt());
        return toStatus(batch);
    }

    @GetMapping("/{batchId}")
    public BatchStatus status(@PathVariable String batchId) {
        return toStatus(client.messages().batches().retrieve(batchId));
    }

    @GetMapping("/{batchId}/results")
    public List<BatchResult> results(@PathVariable String batchId) {
        BatchStatus status = status(batchId);
        if (!MessageBatch.ProcessingStatus.ENDED.asString().equals(status.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "Batch is still " + status.status() + "; results are available once it has ended");
        }
        // Results arrive in any order; match them to prompts by customId.
        try (StreamResponse<MessageBatchIndividualResponse> response =
                     client.messages().batches().resultsStreaming(batchId)) {
            List<BatchResult> results = response.stream().map(ClaudeBatchResource::toResult).toList();
            log.info("[batch] {} returned {} result(s)", batchId, results.size());
            return results;
        }
    }

    /** Passes Claude's own error status (401, 404, 429, ...) on to the caller. */
    @ExceptionHandler(AnthropicServiceException.class)
    ProblemDetail claudeError(AnthropicServiceException e) {
        log.error("[batch] Claude API error {}: {}", e.statusCode(), e.getMessage());
        return ProblemDetail.forStatusAndDetail(HttpStatus.valueOf(e.statusCode() == 529 ? 503 : e.statusCode()),
                e.getMessage());
    }

    @PreDestroy
    void close() {
        client.close();
    }

    private static BatchStatus toStatus(MessageBatch batch) {
        MessageBatchRequestCounts counts = batch.requestCounts();
        BatchStatus status = new BatchStatus(batch.id(), batch.processingStatus().asString(), counts.processing(),
                counts.succeeded(), counts.errored(), counts.canceled(), counts.expired());
        log.info("[batch] {} status={} (processing={}, succeeded={}, errored={}, canceled={}, expired={})",
                status.batchId(), status.status(), status.processing(), status.succeeded(),
                status.errored(), status.canceled(), status.expired());
        return status;
    }

    private static BatchResult toResult(MessageBatchIndividualResponse item) {
        String id = item.customId();
        MessageBatchResult result = item.result();

        if (result.isSucceeded()) {
            Message message = result.asSucceeded().message();
            String answer = message.content().stream()
                    .flatMap(block -> block.text().stream())
                    .map(text -> text.text())
                    .collect(Collectors.joining());
            String stopReason = message.stopReason().map(reason -> reason.asString()).orElse(null);
            long in = message.usage().inputTokens();
            long out = message.usage().outputTokens();
            log.info("[batch]   {} succeeded (stopReason={}, tokens in={} out={}): {}", id, stopReason, in, out, answer);
            return new BatchResult(id, "succeeded", answer, stopReason, in, out, null);
        }

        String outcome = result.isErrored() ? "errored" : result.isCanceled() ? "canceled" : "expired";
        String error = result.errored().map(errored -> errored.error().toString()).orElse(null);
        log.warn("[batch]   {} {}{}", id, outcome, error == null ? "" : ": " + error);
        return new BatchResult(id, outcome, null, null, null, null, error);
    }
}
