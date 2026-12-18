package interview.guide.common.ai;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import interview.guide.common.ai.usage.AiCallContext;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.log.ErrorLogSanitizer;
import interview.guide.common.observability.AiObservations;
import org.slf4j.Logger;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 统一封装结构化输出调用与重试策略。
 */
@Component
public class StructuredOutputInvoker {

    private static final String STRICT_JSON_INSTRUCTION = """
请仅返回可被 JSON 解析器直接解析的 JSON 对象，并严格满足字段结构要求：
1) 不要输出 Markdown 代码块（如 ```json）。
2) 不要输出任何解释文字、前后缀、注释。
3) 所有字符串内引号必须正确转义。
    """;

    private static final String METRIC_INVOCATIONS = "app.ai.structured_output.invocations";
    private static final String METRIC_ATTEMPTS = "app.ai.structured_output.attempts";
    private static final String METRIC_LATENCY = "app.ai.structured_output.latency";
    private static final String STATUS_SUCCESS = "success";
    private static final String STATUS_FAILURE = "failure";
    private static final int MAX_CONTEXT_TAG_LENGTH = 48;
    private static final int MAX_OBSERVED_ATTEMPT = 5;
    private static final Pattern NON_ALNUM_PATTERN = Pattern.compile("[^a-z0-9_]+");
    private static final Pattern MULTI_UNDERSCORE = Pattern.compile("_+");

    private final int maxAttempts;
    private final boolean includeLastErrorInRetryPrompt;
    private final boolean retryUseRepairPrompt;
    private final boolean retryAppendStrictJsonInstruction;
    private final int errorMessageMaxLength;
    private final boolean metricsEnabled;
    private final boolean schemaValidationEnabled;
    private final boolean jsonModeEnabled;
    private final int maxOutputTokens;
    private final MeterRegistry meterRegistry;
    private final ObservationRegistry observationRegistry;

    public StructuredOutputInvoker(
        StructuredOutputProperties properties,
        MeterRegistry meterRegistry
    ) {
        this(properties, meterRegistry, ObservationRegistry.NOOP);
    }

    @Autowired
    public StructuredOutputInvoker(
        StructuredOutputProperties properties,
        ObjectProvider<MeterRegistry> meterRegistry,
        ObjectProvider<ObservationRegistry> observationRegistry
    ) {
        this(properties, meterRegistry.getIfAvailable(),
            observationRegistry.getIfAvailable(() -> ObservationRegistry.NOOP));
    }

    StructuredOutputInvoker(
        StructuredOutputProperties properties,
        MeterRegistry meterRegistry,
        ObservationRegistry observationRegistry
    ) {
        this.maxAttempts = Math.max(1, properties.getStructuredMaxAttempts());
        this.includeLastErrorInRetryPrompt = properties.isStructuredIncludeLastError();
        this.retryUseRepairPrompt = properties.isStructuredRetryUseRepairPrompt();
        this.retryAppendStrictJsonInstruction = properties.isStructuredRetryAppendStrictJsonInstruction();
        this.errorMessageMaxLength = Math.max(20, properties.getStructuredErrorMessageMaxLength());
        this.metricsEnabled = properties.isStructuredMetricsEnabled();
        this.schemaValidationEnabled = properties.isStructuredSchemaValidationEnabled();
        this.jsonModeEnabled = properties.isStructuredJsonModeEnabled();
        this.maxOutputTokens = properties.getStructuredMaxOutputTokens();
        this.meterRegistry = meterRegistry;
        this.observationRegistry = observationRegistry;
    }

    public <T> T invoke(
        ChatClient chatClient,
        String systemPromptWithFormat,
        String userPrompt,
        BeanOutputConverter<T> outputConverter,
        ErrorCode errorCode,
        String errorPrefix,
        String logContext,
        Logger log
    ) {
        long startNanos = System.nanoTime();
        String contextTag = normalizeContextTag(logContext);
        String securedSystemPrompt = systemPromptWithFormat
            + PromptSecurityConstants.ANTI_INJECTION_INSTRUCTION;
        Observation observation = Observation.createNotStarted("ai.structured_output",
            observationRegistry).lowCardinalityKeyValue("context", observationContext(logContext));
        try (AiCallContext.Scope ignored = AiCallContext.withScene("structured_" + contextTag);
             Observation.Scope scope = observation.start().openScope()) {
            Exception lastError = null;
            for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                observation.lowCardinalityKeyValue("attempt", attempt <= MAX_OBSERVED_ATTEMPT
                    ? Integer.toString(attempt) : "6+");
                String attemptSystemPrompt = attempt == 1
                    ? securedSystemPrompt
                    : buildRetrySystemPrompt(securedSystemPrompt, lastError);
                try {
                    T result = callStructuredOutput(
                        chatClient, attemptSystemPrompt, userPrompt, outputConverter, logContext, log);
                    recordAttempt(contextTag, STATUS_SUCCESS);
                    recordInvocation(contextTag, STATUS_SUCCESS, startNanos);
                    observation.lowCardinalityKeyValue("status", STATUS_SUCCESS);
                    return result;
                } catch (BusinessException businessException) {
                    // 配额等业务异常必须原样上抛，不能被重试或“请稍后重试”掩盖
                    throw businessException;
                } catch (Exception e) {
                    lastError = e;
                    recordAttempt(contextTag, STATUS_FAILURE);
                    if (attempt < maxAttempts) {
                        log.warn("{}结构化解析失败，准备重试: attempt={}/{}, error={}",
                            logContext, attempt, maxAttempts, ErrorLogSanitizer.summarize(e),
                            ErrorLogSanitizer.forLogging(e));
                    } else {
                        log.error("{}结构化解析失败，已达最大重试次数: attempts={}, error={}",
                            logContext, maxAttempts, ErrorLogSanitizer.summarize(e),
                            ErrorLogSanitizer.forLogging(e));
                    }
                }
            }

            recordInvocation(contextTag, STATUS_FAILURE, startNanos);
            throw new BusinessException(
                errorCode,
                errorPrefix + "请稍后重试"
            );
        } catch (RuntimeException | Error failure) {
            observation.lowCardinalityKeyValue("status", STATUS_FAILURE);
            AiObservations.recordError(observation, failure);
            throw failure;
        } finally {
            observation.stop();
        }
    }

    private static String observationContext(String context) {
        return switch (context == null ? "" : context) {
            case "批次评估" -> "batch_evaluation";
            case "总结评估" -> "summary_evaluation";
            case "简历分析" -> "resume_analysis";
            case "JD 解析" -> "jd_parsing";
            case "简历题" -> "resume_questions";
            case "方向题" -> "category_questions";
            case "知识库题库生成" -> "knowledgebase_questions";
            default -> "other";
        };
    }

    private <T> T callStructuredOutput(
        ChatClient chatClient,
        String systemPrompt,
        String userPrompt,
        BeanOutputConverter<T> outputConverter,
        String logContext,
        Logger log
    ) {
        var promptSpec = chatClient.prompt()
            .system(systemPrompt)
            .user(userPrompt);
        if (jsonModeEnabled || maxOutputTokens > 0) {
            // 运行时 options 会覆盖默认值，因此这里必须同时显式带上输出上限：
            // 推理模型的 reasoning token 也占额度，沿用服务端默认值会截断正文 JSON。
            var optionsBuilder = OpenAiChatOptions.builder();
            if (jsonModeEnabled) {
                optionsBuilder.responseFormat(OpenAiChatModel.ResponseFormat.builder()
                    .type(OpenAiChatModel.ResponseFormat.Type.JSON_OBJECT)
                    .build());
            }
            if (maxOutputTokens > 0) {
                optionsBuilder.maxTokens(maxOutputTokens);
            }
            promptSpec = promptSpec.options(optionsBuilder);
        }
        var call = promptSpec.call();
        if (schemaValidationEnabled) {
            return call.entity(outputConverter, spec -> spec.validateSchema());
        }
        String content = call.content();
        return convertWithRepair(content, outputConverter, logContext, log);
    }

    private <T> T convertWithRepair(
        String content,
        BeanOutputConverter<T> outputConverter,
        String logContext,
        Logger log
    ) {
        try {
            return outputConverter.convert(content);
        } catch (Exception firstError) {
            String repaired = repairUnescapedQuotesInJsonStrings(content);
            if (!repaired.equals(content)) {
                try {
                    T result = outputConverter.convert(repaired);
                    log.warn("{}结构化 JSON 存在未转义引号，已在本地修复后解析成功", logContext);
                    return result;
                } catch (Exception repairError) {
                    firstError.addSuppressed(repairError);
                }
            }
            throw firstError;
        }
    }

    private String repairUnescapedQuotesInJsonStrings(String content) {
        if (content == null || content.isBlank()) {
            return content;
        }
        StringBuilder repaired = new StringBuilder(content.length() + 16);
        boolean inString = false;
        boolean escaping = false;
        for (int i = 0; i < content.length(); i++) {
            char ch = content.charAt(i);
            if (!inString) {
                if (ch == '"') {
                    inString = true;
                }
                repaired.append(ch);
                continue;
            }

            if (escaping) {
                repaired.append(ch);
                escaping = false;
                continue;
            }
            if (ch == '\\') {
                repaired.append(ch);
                escaping = true;
                continue;
            }
            if (ch == '"') {
                if (isLikelyJsonStringTerminator(content, i + 1)) {
                    inString = false;
                    repaired.append(ch);
                } else {
                    repaired.append("\\\"");
                }
                continue;
            }
            repaired.append(ch);
        }
        return repaired.toString();
    }

    private boolean isLikelyJsonStringTerminator(String content, int start) {
        for (int i = start; i < content.length(); i++) {
            char next = content.charAt(i);
            if (Character.isWhitespace(next)) {
                continue;
            }
            return next == ',' || next == '}' || next == ']' || next == ':';
        }
        return true;
    }

    private String buildRetrySystemPrompt(String systemPromptWithFormat, Exception lastError) {
        if (!retryUseRepairPrompt) {
            return systemPromptWithFormat;
        }

        StringBuilder prompt = new StringBuilder(systemPromptWithFormat)
            .append("\n\n");

        if (retryAppendStrictJsonInstruction) {
            prompt.append(STRICT_JSON_INSTRUCTION).append('\n');
        }
        prompt.append("上次输出解析失败，请仅返回合法 JSON。");

        if (includeLastErrorInRetryPrompt && lastError != null && lastError.getMessage() != null) {
            prompt.append("\n上次失败原因：")
                .append(sanitizeErrorMessage(lastError.getMessage()));
        }
        return prompt.toString();
    }

    private String sanitizeErrorMessage(String message) {
        String oneLine = message.replace('\n', ' ').replace('\r', ' ').trim();
        if (oneLine.length() > errorMessageMaxLength) {
            return oneLine.substring(0, errorMessageMaxLength) + "...";
        }
        return oneLine;
    }

    private void recordAttempt(String contextTag, String status) {
        if (!isMetricsAvailable()) {
            return;
        }
        meterRegistry.counter(
            METRIC_ATTEMPTS,
            Tags.of("context", contextTag, "status", status)
        ).increment();
    }

    private void recordInvocation(String contextTag, String status, long startNanos) {
        if (!isMetricsAvailable()) {
            return;
        }
        Tags tags = Tags.of("context", contextTag, "status", status);
        meterRegistry.counter(METRIC_INVOCATIONS, tags).increment();
        meterRegistry.timer(METRIC_LATENCY, tags)
            .record(System.nanoTime() - startNanos, java.util.concurrent.TimeUnit.NANOSECONDS);
    }

    private boolean isMetricsAvailable() {
        return metricsEnabled && meterRegistry != null;
    }

    private String normalizeContextTag(String raw) {
        String source = (raw == null || raw.isBlank()) ? "unknown" : raw;
        String normalized = source.toLowerCase(Locale.ROOT).trim().replace(' ', '_');
        normalized = NON_ALNUM_PATTERN.matcher(normalized).replaceAll("_");
        normalized = MULTI_UNDERSCORE.matcher(normalized).replaceAll("_");
        normalized = normalized.replaceAll("^_+|_+$", "");
        if (normalized.isBlank()) {
            normalized = "unknown";
        }
        if (normalized.length() > MAX_CONTEXT_TAG_LENGTH) {
            normalized = normalized.substring(0, MAX_CONTEXT_TAG_LENGTH);
        }
        return normalized;
    }
}
