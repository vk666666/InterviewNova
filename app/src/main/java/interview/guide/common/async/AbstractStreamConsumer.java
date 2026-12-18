package interview.guide.common.async;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import interview.guide.common.constant.AsyncTaskStreamConstants;
import interview.guide.common.log.ErrorLogSanitizer;
import interview.guide.common.observability.AiObservations;
import interview.guide.infrastructure.redis.RedisService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.stream.StreamMessageId;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

@Slf4j
public abstract class AbstractStreamConsumer<T> {

    private static final Pattern SESSION_ID = Pattern.compile("[0-9a-fA-F]{16}");
    private static final Pattern NUMERIC_ID = Pattern.compile("[0-9]{1,19}");
    private final RedisService redisService;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ObservationRegistry observationRegistry = ObservationRegistry.NOOP;
    private ExecutorService executorService;
    private String consumerName;

    protected AbstractStreamConsumer(RedisService redisService) {
        this.redisService = redisService;
    }

    // 现有消费者的构造器继续只传 RedisService，由 Spring 在启动消费前注入注册表。
    @Autowired(required = false)
    final void setObservationRegistry(ObservationRegistry observationRegistry) {
        this.observationRegistry = observationRegistry;
    }

    @PostConstruct
    public void init() {
        this.consumerName = consumerPrefix() + UUID.randomUUID().toString().substring(0, 8);
        this.executorService = new ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>(),
            r -> {
                Thread t = new Thread(r, threadName());
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.AbortPolicy()
        );

        running.set(true);
        executorService.submit(this::startConsumer);
        log.info("{} consumer started: consumerName={}", taskDisplayName(), consumerName);
    }

    @PreDestroy
    public void shutdown() {
        running.set(false);
        if (executorService != null) {
            executorService.shutdown();
        }
        log.info("{} consumer stopped: consumerName={}", taskDisplayName(), consumerName);
    }

    private void startConsumer() {
        try {
            redisService.createStreamGroup(streamKey(), groupName());
            log.info("Redis Stream group is ready: {}", groupName());
        } catch (Exception e) {
            log.warn("Failed to prepare Redis Stream group: groupName={}", groupName(), e);
        }

        consumeLoop();
    }

    private void consumeLoop() {
        while (running.get()) {
            try {
                redisService.streamConsumeMessages(
                    streamKey(),
                    groupName(),
                    consumerName,
                    AsyncTaskStreamConstants.BATCH_SIZE,
                    AsyncTaskStreamConstants.POLL_INTERVAL_MS,
                    AsyncTaskStreamConstants.PENDING_IDLE_TIMEOUT_MS,
                    AsyncTaskStreamConstants.PENDING_CLAIM_BATCH_SIZE,
                    this::processMessage
                );
            } catch (Exception e) {
                if (Thread.currentThread().isInterrupted()) {
                    log.info("Consumer thread interrupted");
                    break;
                }
                log.error("Failed to consume message", e);
            }
        }
    }

    private void processMessage(StreamMessageId messageId, Map<String, String> data) {
        Observation observation = Observation.createNotStarted("stream.consume", observationRegistry)
            .parentObservation(null)
            .lowCardinalityKeyValue("stream", streamKey())
            .lowCardinalityKeyValue("task", taskDisplayName());
        String previousTraceId = MDC.get("traceId");
        String previousSpanId = MDC.get("spanId");
        try (Scope root = Context.root().makeCurrent()) {
            MDC.remove("traceId");
            MDC.remove("spanId");
            try (Observation.Scope scope = observation.start().openScope()) {
                processObservedMessage(messageId, data, observation);
            } catch (RuntimeException | Error failure) {
                AiObservations.recordError(observation, failure);
                throw failure;
            } finally {
                observation.stop();
            }
        } finally {
            restoreMdc("traceId", previousTraceId);
            restoreMdc("spanId", previousSpanId);
        }
    }

    private static void restoreMdc(String key, String previousValue) {
        if (previousValue == null) {
            MDC.remove(key);
        } else {
            MDC.put(key, previousValue);
        }
    }

    private void processObservedMessage(StreamMessageId messageId, Map<String, String> data,
        Observation observation) {
        T payload;
        try {
            payload = parsePayload(messageId, data);
        } catch (Exception e) {
            AiObservations.recordError(observation, e);
            Object fields = data == null ? null : data.keySet();
            log.warn("Failed to parse {} stream message, ack and discard: messageId={}, fields={}",
                taskDisplayName(), messageId, fields, e);
            ackMessage(messageId);
            return;
        }

        if (payload == null) {
            ackMessage(messageId);
            return;
        }

        int retryCount = parseRetryCount(data);
        int maxRetries = AsyncTaskStreamConstants.MAX_RETRY_COUNT;
        observation.lowCardinalityKeyValue("retryCount", retryCount < 0 || retryCount > maxRetries
            ? "out_of_range" : Integer.toString(retryCount));
        addCorrelationIds(observation, data);
        log.info("Processing {} task: payload={}, messageId={}, retryCount={}",
            taskDisplayName(), payloadIdentifier(payload), messageId, retryCount);

        try {
            if (shouldSkip(payload)) {
                ackMessage(messageId);
                log.info("{} task skipped: {}", taskDisplayName(), payloadIdentifier(payload));
                return;
            }
            if (!tryMarkProcessing(payload)) {
                ackMessage(messageId);
                log.info("{} task was not claimed: {}", taskDisplayName(), payloadIdentifier(payload));
                return;
            }
            processBusiness(payload);
            markCompleted(payload);
            ackMessage(messageId);
            log.info("{} task completed: {}", taskDisplayName(), payloadIdentifier(payload));
        } catch (Exception e) {
            AiObservations.recordError(observation, e);
            log.error("{} task failed: {}, error={}", taskDisplayName(), payloadIdentifier(payload),
                ErrorLogSanitizer.summarize(e), ErrorLogSanitizer.forLogging(e));
            if (retryCount < AsyncTaskStreamConstants.MAX_RETRY_COUNT) {
                retryMessage(payload, retryCount + 1);
            } else {
                markFailed(payload, truncateError(
                    taskDisplayName() + " failed after retry " + retryCount
                ));
            }
            ackMessage(messageId);
        }
    }

    private static void addCorrelationIds(Observation observation, Map<String, String> data) {
        if (observation.isNoop() || data == null) {
            return;
        }
        String sessionId = data.get(AsyncTaskStreamConstants.FIELD_SESSION_ID);
        String voiceSessionId = data.get(AsyncTaskStreamConstants.FIELD_VOICE_SESSION_ID);
        if (sessionId != null && SESSION_ID.matcher(sessionId).matches()) {
            observation.highCardinalityKeyValue("sessionId", sessionId);
        } else if (voiceSessionId != null && NUMERIC_ID.matcher(voiceSessionId).matches()) {
            observation.highCardinalityKeyValue("sessionId", voiceSessionId);
        }
        String resumeId = data.get(AsyncTaskStreamConstants.FIELD_RESUME_ID);
        if (resumeId != null && NUMERIC_ID.matcher(resumeId).matches()) {
            observation.highCardinalityKeyValue("resumeId", resumeId);
        }
    }

    protected int parseRetryCount(Map<String, String> data) {
        if (data == null) {
            return 0;
        }
        try {
            return Integer.parseInt(data.getOrDefault(AsyncTaskStreamConstants.FIELD_RETRY_COUNT, "0"));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    protected String truncateError(String error) {
        if (error == null) {
            return null;
        }
        return error.length() > 500 ? error.substring(0, 500) : error;
    }

    private void ackMessage(StreamMessageId messageId) {
        try {
            redisService.streamAck(streamKey(), groupName(), messageId);
        } catch (Exception e) {
            log.error("Failed to ack stream message: messageId={}", messageId, e);
        }
    }

    protected RedisService redisService() {
        return redisService;
    }

    protected abstract String taskDisplayName();

    protected abstract String streamKey();

    protected abstract String groupName();

    protected abstract String consumerPrefix();

    protected abstract String threadName();

    protected abstract T parsePayload(StreamMessageId messageId, Map<String, String> data);

    protected abstract String payloadIdentifier(T payload);

    protected boolean shouldSkip(T payload) {
        return false;
    }

    protected abstract void markProcessing(T payload);

    /**
     * 尝试领取任务。默认保持原有消费者的状态更新语义。
     */
    protected boolean tryMarkProcessing(T payload) {
        markProcessing(payload);
        return true;
    }

    protected abstract void processBusiness(T payload);

    protected abstract void markCompleted(T payload);

    protected abstract void markFailed(T payload, String error);

    protected abstract void retryMessage(T payload, int retryCount);
}
