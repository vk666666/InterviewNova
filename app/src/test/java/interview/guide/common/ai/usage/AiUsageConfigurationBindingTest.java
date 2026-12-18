package interview.guide.common.ai.usage;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("AI 用量 YAML 配置绑定")
class AiUsageConfigurationBindingTest {

  @Test
  @DisplayName("真实默认配置可绑定，价格表为空且费用配额不设假值")
  void bindsApplicationDefaults() throws IOException {
    AiUsageProperties properties = bind(new ClassPathResource("application.yml"));

    assertThat(properties.isEnabled()).isTrue();
    assertThat(properties.isStreamUsageEnabled()).isTrue();
    assertThat(properties.getPricing()).isEmpty();
    assertThat(properties.getQuota().getDailyTokensPerUser()).isEqualTo(2_000_000L);
    assertThat(properties.getQuota().getDailyCostCnyPerUser()).isNull();
  }

  @Test
  @DisplayName("带点模型名通过方括号键保留，显式零单价不变为未知")
  void bindsBracketedModelName() throws IOException {
    String yaml = """
        app:
          ai:
            usage:
              pricing:
                "[model.v1]":
                  prompt-per-1m: 1.25
                  completion-per-1m: 0
        """;
    AiUsageProperties properties = bind(new ByteArrayResource(
        yaml.getBytes(StandardCharsets.UTF_8)));

    assertThat(properties.getPricing()).containsOnlyKeys("model.v1");
    assertThat(properties.getPricing().get("model.v1").getPromptPer1m())
        .isEqualByComparingTo(new BigDecimal("1.25"));
    assertThat(properties.getPricing().get("model.v1").getCompletionPer1m())
        .isEqualByComparingTo(BigDecimal.ZERO);
  }

  private AiUsageProperties bind(Resource resource) throws IOException {
    MockEnvironment environment = new MockEnvironment();
    for (var source : new YamlPropertySourceLoader().load("usage-test", resource)) {
      environment.getPropertySources().addLast(source);
    }
    return Binder.get(environment).bind("app.ai.usage", Bindable.of(AiUsageProperties.class)).get();
  }
}
