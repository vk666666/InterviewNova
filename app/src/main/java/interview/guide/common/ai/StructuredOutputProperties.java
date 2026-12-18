package interview.guide.common.ai;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Data
@Component
@ConfigurationProperties(prefix = "app.ai")
public class StructuredOutputProperties {

    private int structuredMaxAttempts = 2;
    private boolean structuredIncludeLastError = true;
    private boolean structuredRetryUseRepairPrompt = true;
    private boolean structuredRetryAppendStrictJsonInstruction = true;
    private int structuredErrorMessageMaxLength = 200;
    private boolean structuredMetricsEnabled = true;
    private boolean structuredSchemaValidationEnabled = true;
    /**
     * 结构化调用是否启用服务端 JSON 模式（response_format=json_object）。
     * 仅靠 Prompt 约束时，弱模型会输出未转义引号等非法 JSON，导致解析反复失败。
     */
    private boolean structuredJsonModeEnabled = true;
    /**
     * 结构化调用的最大输出 token。推理模型的 reasoning token 也计入该额度，
     * 沿用服务端默认值会把正文挤掉，导致 JSON 不完整。
     */
    private int structuredMaxOutputTokens = 8192;
}
