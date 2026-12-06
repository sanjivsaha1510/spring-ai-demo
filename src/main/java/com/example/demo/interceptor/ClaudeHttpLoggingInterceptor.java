package com.example.demo.interceptor;

import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;
import okio.ForwardingSource;
import okio.Okio;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Logs the raw HTTP traffic between this application and the Claude API.
 *
 * <p>Every call gets a number, so the lines of concurrent calls can be told apart:
 * <pre>
 * [claude #1] --&gt; POST https://api.anthropic.com/v1/messages
 * [claude #1] --&gt; body: {...}
 * [claude #1] &lt;-- 200 POST /v1/messages (845 ms, request-id: req_...)
 * [claude #1] &lt;-- body: {...}          (or one "event:" line per streaming event)
 * </pre>
 *
 * <p>INFO shows the request and status lines; DEBUG adds the bodies. Headers are never logged,
 * so the API key cannot leak. Bodies do contain prompts and answers.
 */
public class ClaudeHttpLoggingInterceptor implements Interceptor {

    private static final Logger log = LoggerFactory.getLogger("claude.http");
    private static final int MAX_BODY_CHARS = 4_000;

    private final AtomicLong sequence = new AtomicLong();

    @Override
    public Response intercept(Chain chain) throws IOException {
        long id = sequence.incrementAndGet();
        Request request = chain.request();

        log.info("[claude #{}] --> {} {}", id, request.method(), request.url());
        if (log.isDebugEnabled() && request.body() != null) {
            log.debug("[claude #{}] --> body: {}", id, read(request.body()));
        }

        long start = System.nanoTime();
        Response response;
        try {
            response = chain.proceed(request);
        } catch (IOException e) {
            log.warn("[claude #{}] <-- no response after {} ms: {}", id, millisSince(start), e.toString());
            throw e;
        }

        log.info("[claude #{}] <-- {} {} {} ({} ms, request-id: {})", id, response.code(),
                request.method(), request.url().encodedPath(), millisSince(start), response.header("request-id", "none"));

        ResponseBody body = response.body();
        if (body == null) {
            return response;
        }
        if (!response.isSuccessful()) {
            log.warn("[claude #{}] <-- error body: {}", id, peek(response));
            return response;
        }
        if (!log.isDebugEnabled()) {
            return response;
        }
        MediaType type = body.contentType();
        if (type != null && "event-stream".equals(type.subtype())) {
            return logEventsAsTheyArrive(id, response, body);
        }
        log.debug("[claude #{}] <-- body: {}", id, peek(response));
        return response;
    }

    /** A streaming body can be read only once, so log each line as the real consumer reads it. */
    private Response logEventsAsTheyArrive(long id, Response response, ResponseBody body) {
        BufferedSource logged = Okio.buffer(new ForwardingSource(body.source()) {
            private final Buffer pending = new Buffer();

            @Override
            public long read(Buffer sink, long byteCount) throws IOException {
                long read = super.read(sink, byteCount);
                if (read > 0) {
                    sink.copyTo(pending, sink.size() - read, read);
                    long newline;
                    while ((newline = pending.indexOf((byte) '\n')) != -1) {
                        String line = pending.readUtf8(newline);
                        pending.skip(1);
                        // Only "data:" lines carry content; "ping" is just a keep-alive.
                        if (line.startsWith("data:") && !line.contains("\"ping\"")) {
                            log.debug("[claude #{}] <-- event: {}", id, line.substring(5).trim());
                        }
                    }
                }
                return read;
            }
        });
        return response.newBuilder()
                .body(ResponseBody.create(logged, body.contentType(), body.contentLength()))
                .build();
    }

    private static String read(RequestBody body) throws IOException {
        if (body.isOneShot() || body.isDuplex()) {
            return "(not logged: body can only be sent once)";
        }
        try (Buffer buffer = new Buffer()) {
            body.writeTo(buffer);
            return truncate(buffer.readUtf8());
        }
    }

    /** Reads a copy of the body, leaving the original for the caller. */
    private static String peek(Response response) throws IOException {
        // Up to 4 bytes per character in UTF-8, plus one character to detect truncation.
        return truncate(response.peekBody((MAX_BODY_CHARS + 1L) * 4).string().strip());
    }

    private static String truncate(String text) {
        return text.length() <= MAX_BODY_CHARS ? text : text.substring(0, MAX_BODY_CHARS) + "... (truncated)";
    }

    private static long millisSince(long startNanos) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
    }
}
