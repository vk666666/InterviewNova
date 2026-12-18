package interview.guide.common.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.converter.BeanOutputConverter;

class StructuredOutputInvokerTest {

  private final ObservationRegistry registry = ObservationRegistry.create();
  private final List<Observation.Context> stopped = new ArrayList<>();
  private final StructuredOutputProperties properties = new StructuredOutputProperties();
  private final ChatClient chat = mock(ChatClient.class);

  StructuredOutputInvokerTest() {
    registry.observationConfig().observationHandler(new ObservationHandler<Observation.Context>() {
      @Override
      public boolean supportsContext(Observation.Context context) {
        return "ai.structured_output".equals(context.getName());
      }

      @Override
      public void onStop(Observation.Context context) {
        stopped.add(context);
      }
    });
  }

  @Test
  @DisplayName("重试计数在一个 span 内归档，配置较高重试次数时标签仍有界")
  void recordsOneBoundedObservationForAllAttempts() {
    properties.setStructuredMaxAttempts(8);
    when(chat.prompt()).thenThrow(new IllegalStateException("private model response"));

    assertThat(invokeAndCapture("arbitrary user text 1842"))
        .isInstanceOf(BusinessException.class).hasMessage("调用失败：请稍后重试");
    verify(chat, times(8)).prompt();
    assertThat(stopped).singleElement().satisfies(span -> {
      assertThat(span.getLowCardinalityKeyValue("context").getValue()).isEqualTo("other");
      assertThat(span.getLowCardinalityKeyValue("attempt").getValue()).isEqualTo("6+");
      assertThat(span.getLowCardinalityKeyValue("status").getValue()).isEqualTo("failure");
      assertThat(span.getError()).hasMessage(BusinessException.class.getName()).hasNoCause();
    });
  }

  @Test
  @DisplayName("业务异常保持同一对象且不重试，观测不保留异常原文")
  void keepsBusinessExceptionUnchanged() {
    BusinessException failure = new BusinessException(ErrorCode.AI_SERVICE_ERROR, "private data");
    when(chat.prompt()).thenThrow(failure);

    assertThat(invokeAndCapture("简历分析")).isSameAs(failure);
    verify(chat).prompt();
    assertThat(stopped).singleElement().satisfies(span -> {
      assertThat(span.getLowCardinalityKeyValue("context").getValue()).isEqualTo("resume_analysis");
      assertThat(span.getLowCardinalityKeyValue("attempt").getValue()).isEqualTo("1");
      assertThat(span.getError()).isNotSameAs(failure).hasMessage(BusinessException.class.getName());
    });
    assertThat(registry.getCurrentObservation()).isNull();
  }

  private Throwable invokeAndCapture(String context) {
    var invoker = new StructuredOutputInvoker(properties, null, registry);
    return catchThrowable(() -> invoker.invoke(chat, "system", "user",
        new BeanOutputConverter<>(Answer.class), ErrorCode.AI_SERVICE_ERROR,
        "调用失败：", context, mock(Logger.class)));
  }

  private record Answer(String value) {
  }
}
