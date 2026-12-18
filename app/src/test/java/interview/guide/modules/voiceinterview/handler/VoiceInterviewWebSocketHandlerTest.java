package interview.guide.modules.voiceinterview.handler;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import interview.guide.common.ai.usage.AiCallContext;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.auth.model.AuthPrincipal;
import interview.guide.modules.voiceinterview.config.VoiceInterviewProperties;
import interview.guide.modules.voiceinterview.model.VoiceInterviewSessionEntity;
import interview.guide.modules.voiceinterview.context.VoiceContextCompressor;
import interview.guide.modules.voiceinterview.service.DashscopeLlmService;
import interview.guide.modules.voiceinterview.service.QwenAsrService;
import interview.guide.modules.voiceinterview.service.QwenTtsService;
import interview.guide.modules.voiceinterview.service.VoiceInterviewService;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.slf4j.LoggerFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.eq;

@ExtendWith(MockitoExtension.class)
class VoiceInterviewWebSocketHandlerTest {

  @Mock
  private ObjectMapper objectMapper;
  @Mock
  private QwenAsrService sttService;
  @Mock
  private QwenTtsService ttsService;
  @Mock
  private DashscopeLlmService llmService;
  @Mock
  private VoiceInterviewService interviewService;
  @Mock
  private VoiceContextCompressor voiceContextCompressor;
  @Mock
  private interview.guide.modules.voiceinterview.context.VoiceHistoryLoader voiceHistoryLoader;
  @Mock
  private ObjectProvider<MeterRegistry> meterRegistryProvider;

  private VoiceInterviewWebSocketHandler handler;

  @AfterEach
  void tearDown() {
    if (handler != null) {
      handler.destroy();
    }
  }

  @Test
  @DisplayName("默认关闭开场音频预热，应用启动时不调用云端 TTS")
  void shouldNotWarmupOpeningAudioByDefault() throws InterruptedException {
    VoiceInterviewProperties properties = new VoiceInterviewProperties();
    CountDownLatch ttsCalled = new CountDownLatch(1);
    lenient().when(ttsService.synthesize(anyString())).thenAnswer(invocation -> {
      ttsCalled.countDown();
      return new byte[0];
    });
    handler = newHandler(properties);

    assertThat(properties.isOpeningAudioWarmupEnabled()).isFalse();

    handler.warmupOpeningAudioCache();

    assertThat(ttsCalled.await(300, TimeUnit.MILLISECONDS)).isFalse();
  }

  @Test
  @DisplayName("显式开启开场音频预热后才调用云端 TTS")
  void shouldWarmupOpeningAudioWhenExplicitlyEnabled() throws InterruptedException {
    VoiceInterviewProperties properties = new VoiceInterviewProperties();
    properties.setOpeningAudioWarmupEnabled(true);
    properties.getOpening().setSkillQuestions(Map.of("java-backend", "你好，开始面试。"));
    properties.getOpening().setAlgorithmQuestion("");
    properties.getOpening().setBackendQuestion("");
    CountDownLatch ttsCalled = new CountDownLatch(1);
    when(ttsService.synthesize("你好，开始面试。")).thenAnswer(invocation -> {
      ttsCalled.countDown();
      return new byte[0];
    });
    handler = newHandler(properties);

    handler.warmupOpeningAudioCache();

    assertThat(ttsCalled.await(1, TimeUnit.SECONDS)).isTrue();
  }

  @Test
  @DisplayName("上一轮提交后到达的临时字幕不会推送到当前轮")
  void shouldIgnoreLatePartialAfterPreviousTurnWasSubmitted() throws Exception {
    WebSocketSession session = mock(WebSocketSession.class);
    handler = newHandler(new VoiceInterviewProperties(), new ObjectMapper());
    prepareSttState("49", session, true);

    invokeHandleSttResult("49", "这是上一轮回答", false);

    verify(session, never()).sendMessage(any(TextMessage.class));
  }

  @Test
  @DisplayName("上一轮处理完成后当前轮临时字幕可以正常推送")
  void shouldSendPartialForCurrentTurnWhenNotProcessing() throws Exception {
    WebSocketSession session = mock(WebSocketSession.class);
    when(session.isOpen()).thenReturn(true);
    handler = newHandler(new VoiceInterviewProperties(), new ObjectMapper());
    prepareSttState("49", session, false);

    invokeHandleSttResult("49", "这是当前轮回答", false);

    ArgumentCaptor<TextMessage> messageCaptor = ArgumentCaptor.forClass(TextMessage.class);
    verify(session).sendMessage(messageCaptor.capture());
    assertThat(messageCaptor.getValue().getPayload())
        .contains("\"type\":\"subtitle\"")
        .contains("这是当前轮回答");
  }

  @Test
  @DisplayName("缺少百炼密钥时只提示一次，定时检查和音频帧均不触发重连")
  void missingKeyStopsRetries() throws Exception {
    var session = mock(WebSocketSession.class);
    when(session.isOpen()).thenReturn(true);
    handler = newHandler(new VoiceInterviewProperties(), new ObjectMapper());
    prepareSttState("49", session, false);
    doAnswer(call -> {
      Consumer<Throwable> error = call.getArgument(4);
      error.accept(new QwenAsrService.MissingApiKeyException());
      return null;
    }).when(sttService).startTranscription(anyString(), any(), any(), any(), any());

    ReflectionTestUtils.invokeMethod(handler, "startDashScopeStt", "49", session);
    var scheduler = (ScheduledThreadPoolExecutor) ReflectionTestUtils.getField(handler, "utteranceMergeScheduler");
    assertThat(scheduler.getQueue()).isEmpty();
    ReflectionTestUtils.invokeMethod(handler, "checkAsrReadyOrRetry", "49", session, 0);
    ReflectionTestUtils.invokeMethod(handler, "handleUserAudio", "49", "AA==");

    var messages = ArgumentCaptor.forClass(TextMessage.class);
    verify(session).sendMessage(messages.capture());
    assertThat(messages.getValue().getPayload()).contains("请先配置百炼 ASR API Key");
    verify(sttService, never()).restartTranscription(anyString(), any(), any(), any(), any());
    verify(sttService, never()).sendAudio(anyString(), any());
  }

  @Test
  @DisplayName("语音连接暂未就绪时保留定时重连")
  void transientFailureStillRetries() throws Exception {
    var session = mock(WebSocketSession.class);
    when(session.isOpen()).thenReturn(true);
    handler = newHandler(new VoiceInterviewProperties(), new ObjectMapper());
    prepareSttState("49", session, false);
    ReflectionTestUtils.invokeMethod(handler, "checkAsrReadyOrRetry", "49", session, 0);
    verify(sttService).restartTranscription(anyString(), any(), any(), any(), any());
    var messages = ArgumentCaptor.forClass(TextMessage.class);
    verify(session).sendMessage(messages.capture());
    assertThat(messages.getValue().getPayload()).contains("asr_reconnecting");
  }

  private VoiceInterviewWebSocketHandler newHandler(VoiceInterviewProperties properties) {
    return newHandler(properties, objectMapper);
  }

  private VoiceInterviewWebSocketHandler newHandler(
      VoiceInterviewProperties properties,
      ObjectMapper handlerObjectMapper) {
    return new VoiceInterviewWebSocketHandler(
        handlerObjectMapper,
        sttService,
        ttsService,
        llmService,
        interviewService,
        voiceContextCompressor,
        voiceHistoryLoader,
        properties,
        meterRegistryProvider
    );
  }

  private void prepareSttState(
      String sessionId,
      WebSocketSession session,
      boolean processing) throws Exception {
    fieldMap("sessions").put(sessionId, session);

    Class<?> stateType = Class.forName(
        VoiceInterviewWebSocketHandler.class.getName() + "$SessionState");
    Constructor<?> constructor = stateType.getDeclaredConstructor();
    constructor.setAccessible(true);
    Object state = constructor.newInstance();
    Method isProcessing = stateType.getDeclaredMethod("isProcessing");
    isProcessing.setAccessible(true);
    ((AtomicBoolean) isProcessing.invoke(state)).set(processing);
    fieldMap("sessionStates").put(sessionId, state);
  }

  private void invokeHandleSttResult(
      String sessionId,
      String text,
      boolean finalSegment) throws Exception {
    Method method = VoiceInterviewWebSocketHandler.class.getDeclaredMethod(
        "handleSttResult", String.class, String.class, boolean.class);
    method.setAccessible(true);
    method.invoke(handler, sessionId, text, finalSegment);
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> fieldMap(String fieldName) throws Exception {
    Field field = VoiceInterviewWebSocketHandler.class.getDeclaredField(fieldName);
    field.setAccessible(true);
    return (Map<String, Object>) field.get(handler);
  }
  @Test
  @DisplayName("语音轮次从握手身份恢复 voice 上下文，退出时恢复原作用域")
  void shouldRestoreVoiceContextFromHandshakePrincipal() throws Exception {
    WebSocketSession session = mock(WebSocketSession.class);
    when(session.isOpen()).thenReturn(true);
    when(session.getAttributes()).thenReturn(Map.of(
        AuthPrincipal.ATTRIBUTE_NAME, new AuthPrincipal(77L, "bob")));
    VoiceInterviewProperties properties = new VoiceInterviewProperties();
    properties.setLlmStreamingEnabled(false);
    handler = newHandler(properties, new ObjectMapper());
    prepareSttState("88", session, false);
    Map<String, Object> states = fieldMap("sessionStates");
    ReflectionTestUtils.invokeMethod(states.get("88"), "setAccumulatedText", "你好");
    VoiceInterviewSessionEntity entity = new VoiceInterviewSessionEntity();
    when(interviewService.getSession(88L)).thenReturn(entity);
    when(voiceHistoryLoader.loadHistory("88", entity.getLlmProvider())).thenReturn(List.of());
    when(llmService.chat(eq("你好"), eq(entity), any())).thenAnswer(invocation -> {
      assertThat(AiCallContext.userId()).isEqualTo(77L);
      assertThat(AiCallContext.scene()).isEqualTo("voice");
      return "回答";
    });
    when(ttsService.synthesize(anyString())).thenReturn(new byte[0]);

    AiCallContext.Snapshot outer = new AiCallContext.Snapshot(99L, "chat", 8L, "outer");
    try (AiCallContext.Scope ignored = AiCallContext.withSnapshot(outer)) {
      ReflectionTestUtils.invokeMethod(handler, "triggerLlmResponse", "88", session, states.get("88"));
      assertThat(AiCallContext.snapshot()).isEqualTo(outer);
    }

    verify(llmService).chat(eq("你好"), eq(entity), any());
  }

  @Test
  @DisplayName("语音异步流式轮次使用握手身份并向客户端返回业务错误")
  void shouldReportStreamingQuotaErrorFromAsyncTurn() throws Exception {
    WebSocketSession session = mock(WebSocketSession.class);
    when(session.isOpen()).thenReturn(true);
    when(session.getAttributes()).thenReturn(Map.of(
        AuthPrincipal.ATTRIBUTE_NAME, new AuthPrincipal(77L, "bob")));
    VoiceInterviewProperties properties = new VoiceInterviewProperties();
    properties.setLlmStreamingEnabled(true);
    properties.setChunkedAudioEnabled(true);
    ObjectMapper mapper = new ObjectMapper();
    handler = newHandler(properties, mapper);
    prepareSttState("88", session, false);
    Object state = fieldMap("sessionStates").get("88");
    ReflectionTestUtils.invokeMethod(state, "appendFinalSttSegment", "你好");
    VoiceInterviewSessionEntity entity = new VoiceInterviewSessionEntity();
    when(interviewService.getSession(88L)).thenReturn(entity);
    when(voiceHistoryLoader.loadHistory("88", entity.getLlmProvider())).thenReturn(List.of());
    BusinessException quota = new BusinessException(ErrorCode.AI_USAGE_QUOTA_EXCEEDED);
    AtomicReference<AiCallContext.Snapshot> modelContext = new AtomicReference<>();
    AtomicReference<Thread> modelThread = new AtomicReference<>();
    when(llmService.chatStreamSentences(eq("你好"), any(), any(), eq(entity), eq(List.of())))
        .thenAnswer(invocation -> {
          modelThread.set(Thread.currentThread());
          modelContext.set(AiCallContext.snapshot());
          throw quota;
        });

    ReflectionTestUtils.invokeMethod(handler, "flushMergedUtteranceToLlm", "88");

    ArgumentCaptor<TextMessage> message = ArgumentCaptor.forClass(TextMessage.class);
    verify(session, timeout(5_000)).sendMessage(message.capture());
    var error = mapper.readTree(message.getValue().getPayload());
    assertThat(error.path("type").asText()).isEqualTo("error");
    assertThat(error.path("code").asInt()).isEqualTo(quota.getCode());
    assertThat(error.path("message").asText()).isEqualTo(quota.getMessage());
    assertThat(modelThread.get()).isNotSameAs(Thread.currentThread());
    assertThat(modelContext.get()).isEqualTo(new AiCallContext.Snapshot(77L, "voice", null));
    verify(interviewService, never()).saveMessage(anyString(), anyString(), anyString());
  }

  @Nested
  @DisplayName("STT 日志隐私")
  class SttLogPrivacy {

    private final Logger handlerLogger =
        (Logger) LoggerFactory.getLogger(VoiceInterviewWebSocketHandler.class);
    private final ListAppender<ILoggingEvent> logAppender = new ListAppender<>();
    private ch.qos.logback.classic.Level originalLevel;

    @BeforeEach
    void setUpAppender() {
      originalLevel = handlerLogger.getLevel();
      handlerLogger.setLevel(ch.qos.logback.classic.Level.DEBUG);
      logAppender.start();
      handlerLogger.addAppender(logAppender);
    }

    @AfterEach
    void tearDownAppender() {
      handlerLogger.setLevel(originalLevel);
      handlerLogger.detachAppender(logAppender);
    }

    @Test
    @DisplayName("迟到与最终转写片段日志不包含转写原文，只记录长度")
    void shouldNotLogSttText() throws Exception {
      String lateMarker = "迟到转写敏感标记MARKER-STT-LATE-2e9b";
      String finalMarker = "最终转写敏感标记MARKER-STT-FINAL-c47a";
      WebSocketSession session = mock(WebSocketSession.class);
      when(session.isOpen()).thenReturn(true);
      handler = newHandler(new VoiceInterviewProperties(), new ObjectMapper());
      prepareSttState("51", session, true);

      invokeHandleSttResult("51", lateMarker, false);

      prepareSttState("52", session, false);
      invokeHandleSttResult("52", finalMarker, true);

      StringBuilder logs = new StringBuilder();
      for (ILoggingEvent event : logAppender.list) {
        logs.append(event.getFormattedMessage()).append('\n');
      }
      assertThat(logs.toString()).doesNotContain(lateMarker);
      assertThat(logs.toString()).doesNotContain(finalMarker);
      assertThat(logs.toString()).contains("textLength=" + lateMarker.length());
      assertThat(logs.toString()).contains("textLength=" + finalMarker.length());
    }
  }
}
