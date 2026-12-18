package interview.guide.modules.voiceinterview.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import interview.guide.common.config.LlmProviderProperties;
import interview.guide.common.ai.LlmProviderRegistry;
import interview.guide.common.ai.PromptSanitizer;
import interview.guide.common.ai.usage.AiCallContext;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.resume.repository.ResumeRepository;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import interview.guide.modules.voiceinterview.model.VoiceInterviewSessionEntity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("DashscopeLlmService 日志隐私测试")
class DashscopeLlmServiceTest {

  @Mock
  private LlmProviderRegistry llmProviderRegistry;
  @Mock
  private VoiceInterviewPromptService promptService;
  @Mock
  private ResumeRepository resumeRepository;

  private final VoiceInterviewProperties properties = new VoiceInterviewProperties();
  private final PromptSanitizer promptSanitizer = new PromptSanitizer(mock(LlmProviderProperties.class));

  private DashscopeLlmService service;

  private ListAppender<ILoggingEvent> logAppender;
  private Logger serviceLogger;

  @BeforeEach
  void setUp() {
    service = new DashscopeLlmService(
        llmProviderRegistry, promptService, resumeRepository, properties, promptSanitizer);
    serviceLogger = (Logger) LoggerFactory.getLogger(DashscopeLlmService.class);
    logAppender = new ListAppender<>();
    logAppender.start();
    serviceLogger.addAppender(logAppender);
  }

  @AfterEach
  void tearDown() {
    serviceLogger.detachAppender(logAppender);
  }

  private String capturedLogs() {
    StringBuilder sb = new StringBuilder();
    for (ILoggingEvent event : logAppender.list) {
      sb.append(event.getFormattedMessage()).append('\n');
    }
    return sb.toString();
  }

  private ILoggingEvent findEvent(Level level, String keyword) {
    return logAppender.list.stream()
        .filter(event -> event.getLevel() == level && event.getFormattedMessage().contains(keyword))
        .findFirst()
        .orElse(null);
  }

  @Test
  @DisplayName("同步调用日志不包含用户输入与模型回答原文，只记录长度")
  void shouldNotLogUserInputOrModelReply() {
    String userInputMarker = "用户敏感标记MARKER-USER-7f3a";
    String replyMarker = "回答敏感标记MARKER-REPLY-9b2c";
    ChatClient chatClient = mock(ChatClient.class);
    ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
    ChatClient.CallResponseSpec callResponse = mock(ChatClient.CallResponseSpec.class);
    ChatResponse chatResponse = mock(ChatResponse.class);
    Generation generation = mock(Generation.class);
    when(promptService.generateSystemPromptWithContext(anyString(), isNull()))
        .thenReturn("系统提示");
    when(llmProviderRegistry.getVoiceChatClient("dashscope")).thenReturn(chatClient);
    when(chatClient.prompt()).thenReturn(requestSpec);
    when(requestSpec.system(anyString())).thenReturn(requestSpec);
    when(requestSpec.user(anyString())).thenReturn(requestSpec);
    when(requestSpec.call()).thenReturn(callResponse);
    when(callResponse.chatResponse()).thenReturn(chatResponse);
    when(chatResponse.getResult()).thenReturn(generation);
    when(generation.getOutput()).thenReturn(new AssistantMessage(replyMarker));

    VoiceInterviewSessionEntity session = new VoiceInterviewSessionEntity();
    String reply = service.chat(userInputMarker, session, List.of());

    assertThat(reply).contains(replyMarker);
    String logs = capturedLogs();
    assertThat(logs).doesNotContain(userInputMarker);
    assertThat(logs).doesNotContain(replyMarker);
    ILoggingEvent replyEvent = findEvent(Level.INFO, "replyLength");
    assertThat(replyEvent).isNotNull();
    assertThat(replyEvent.getFormattedMessage()).contains("replyLength=" + replyMarker.length());
  }
  @Test
  @DisplayName("同步chat在voice作用域内调用模型并在退出后恢复原上下文")
  void shouldScopeVoiceForChatAndRestore() {
    ChatClient chatClient = mock(ChatClient.class);
    ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
    ChatClient.CallResponseSpec callResponse = mock(ChatClient.CallResponseSpec.class);
    ChatResponse chatResponse = mock(ChatResponse.class);
    Generation generation = mock(Generation.class);
    when(promptService.generateSystemPromptWithContext(anyString(), isNull())).thenReturn("系统提示");
    when(llmProviderRegistry.getVoiceChatClient("dashscope")).thenReturn(chatClient);
    when(chatClient.prompt()).thenReturn(requestSpec);
    when(requestSpec.system(anyString())).thenReturn(requestSpec);
    when(requestSpec.user(anyString())).thenReturn(requestSpec);
    when(requestSpec.call()).thenReturn(callResponse);
    when(callResponse.chatResponse()).thenReturn(chatResponse);
    when(chatResponse.getResult()).thenReturn(generation);
    when(generation.getOutput()).thenAnswer(invocation -> {
      assertThat(AiCallContext.scene()).isEqualTo("voice");
      assertThat(AiCallContext.userId()).isEqualTo(9L);
      return new AssistantMessage("回答");
    });

    try (AiCallContext.Scope scope = AiCallContext.withSnapshot(
        new AiCallContext.Snapshot(9L, "chat", null, null))) {
      service.chat("问题", new VoiceInterviewSessionEntity(), List.of());
      assertThat(AiCallContext.scene()).isEqualTo("chat");
      assertThat(AiCallContext.userId()).isEqualTo(9L);
    }
    assertThat(AiCallContext.userId()).isNull();
  }

  @Test
  @DisplayName("流式chatStreamSentences在voice作用域内订阅模型")
  void shouldScopeVoiceForStream() {
    ChatClient chatClient = mock(ChatClient.class);
    ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
    ChatClient.StreamResponseSpec streamSpec = mock(ChatClient.StreamResponseSpec.class);
    when(promptService.generateSystemPromptWithContext(anyString(), isNull())).thenReturn("系统提示");
    when(llmProviderRegistry.getVoiceChatClient("dashscope")).thenReturn(chatClient);
    when(chatClient.prompt()).thenReturn(requestSpec);
    when(requestSpec.system(anyString())).thenReturn(requestSpec);
    when(requestSpec.user(anyString())).thenReturn(requestSpec);
    when(requestSpec.stream()).thenReturn(streamSpec);
    when(streamSpec.content()).thenReturn(Flux.deferContextual(view -> {
      assertThat(AiCallContext.userId()).isNull();
      AiCallContext.Snapshot snapshot = view.get(AiCallContext.REACTOR_CONTEXT_KEY);
      assertThat(snapshot).isEqualTo(new AiCallContext.Snapshot(9L, "voice", null, null));
      return Flux.just("句子。");
    }).subscribeOn(Schedulers.parallel()));

    try (AiCallContext.Scope scope = AiCallContext.withSnapshot(
        new AiCallContext.Snapshot(9L, "chat", null, null))) {
      String reply = service.chatStreamSentences("问题", null, null,
          new VoiceInterviewSessionEntity(), List.of());
      assertThat(reply).contains("句子");
      assertThat(AiCallContext.scene()).isEqualTo("chat");
    }
    assertThat(AiCallContext.scene()).isEqualTo(AiCallContext.DEFAULT_SCENE);
  }

  @Test
  @DisplayName("chat与chatStreamSentences对配额业务异常原样透传")
  void shouldRethrowBusinessException() {
    ChatClient chatClient = mock(ChatClient.class);
    ChatClient.ChatClientRequestSpec requestSpec = mock(ChatClient.ChatClientRequestSpec.class);
    ChatClient.StreamResponseSpec streamSpec = mock(ChatClient.StreamResponseSpec.class);
    when(promptService.generateSystemPromptWithContext(anyString(), isNull())).thenReturn("系统提示");
    when(llmProviderRegistry.getVoiceChatClient("dashscope")).thenReturn(chatClient);
    when(chatClient.prompt()).thenReturn(requestSpec);
    when(requestSpec.system(anyString())).thenReturn(requestSpec);
    when(requestSpec.user(anyString())).thenReturn(requestSpec);
    BusinessException quota = new BusinessException(ErrorCode.AI_USAGE_QUOTA_EXCEEDED);
    ChatClient.CallResponseSpec callResponse = mock(ChatClient.CallResponseSpec.class);
    when(requestSpec.call()).thenReturn(callResponse);
    IllegalStateException timeout = new IllegalStateException("timeout");
    when(callResponse.chatResponse()).thenThrow(quota).thenThrow(timeout);
    when(requestSpec.stream()).thenReturn(streamSpec);
    when(streamSpec.content()).thenReturn(Flux.error(quota)).thenReturn(Flux.error(timeout));

    Throwable syncThrown = catchThrowable(() ->
        service.chat("问题", new VoiceInterviewSessionEntity(), List.of()));
    assertThat(syncThrown).isSameAs(quota);

    Throwable streamThrown = catchThrowable(() -> service.chatStreamSentences(
        "问题", null, null, new VoiceInterviewSessionEntity(), List.of()));
    assertThat(streamThrown).isSameAs(quota);
    assertThat(service.chat("问题", new VoiceInterviewSessionEntity(), List.of()))
        .isEqualTo("AI 服务响应超时，请稍后重试");
    assertThat(service.chatStreamSentences("问题", null, null,
        new VoiceInterviewSessionEntity(), List.of())).isEqualTo("AI 服务响应超时，请稍后重试");
    assertThat(AiCallContext.scene()).isEqualTo(AiCallContext.DEFAULT_SCENE);
  }

}
