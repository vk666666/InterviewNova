package interview.guide.modules.auth.config;

import interview.guide.common.ai.usage.AiCallContext;
import interview.guide.modules.auth.model.AuthPrincipal;
import interview.guide.modules.auth.service.AuthTokenService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import java.io.IOException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("AuthFilter 上下文清理测试")
class AuthFilterTest {

  private AuthTokenService tokenService;
  private AuthFilter filter;

  @BeforeEach
  void setUp() {
    tokenService = mock(AuthTokenService.class);
    filter = new AuthFilter(tokenService);
  }

  @AfterEach
  void tearDown() {
    AiCallContext.clear();
  }

  @Test
  @DisplayName("认证通过的请求设置用户并在异常退出时清理上下文")
  void shouldClearContextAfterAuthenticatedFailure() throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/test");
    MockHttpServletResponse response = new MockHttpServletResponse();
    FilterChain chain = mock(FilterChain.class);
    AuthPrincipal principal = new AuthPrincipal(12L, "alice");
    when(tokenService.verify("token")).thenReturn(principal);
    request.addHeader("Authorization", "Bearer token");
    doThrow(new ServletException("boom")).when(chain).doFilter(any(), any());

    Throwable thrown = capture(() -> filter.doFilter(request, response, chain));

    assertThat(thrown).isInstanceOf(ServletException.class);
    assertThat(request.getAttribute(AuthPrincipal.ATTRIBUTE_NAME)).isSameAs(principal);
    assertThat(AiCallContext.userId()).isNull();
  }

  @Test
  @DisplayName("认证通过时链内可见上下文，链后清理")
  void shouldExposeContextDuringChainAndClearAfter() throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/test");
    MockHttpServletResponse response = new MockHttpServletResponse();
    FilterChain chain = mock(FilterChain.class);
    when(tokenService.verify("token")).thenReturn(new AuthPrincipal(12L, "alice"));
    request.addHeader("Authorization", "Bearer token");
    doAnswer(invocation -> {
      assertThat(AiCallContext.userId()).isEqualTo(12L);
      return null;
    }).when(chain).doFilter(any(), any());

    filter.doFilter(request, response, chain);

    assertThat(AiCallContext.userId()).isNull();
  }

  @Test
  @DisplayName("公开路径、OPTIONS 与未认证分支均清理遗留上下文")
  void shouldClearContextForEveryOtherBranch() throws Exception {
    AiCallContext.setUserId(99L);
    MockHttpServletRequest publicRequest = new MockHttpServletRequest("GET", "/api/auth/login");
    filter.doFilter(publicRequest, new MockHttpServletResponse(), mock(FilterChain.class));
    assertThat(AiCallContext.userId()).isNull();

    AiCallContext.setUserId(99L);
    MockHttpServletRequest optionsRequest = new MockHttpServletRequest("OPTIONS", "/api/test");
    filter.doFilter(optionsRequest, new MockHttpServletResponse(), mock(FilterChain.class));
    assertThat(AiCallContext.userId()).isNull();

    AiCallContext.setUserId(99L);
    MockHttpServletRequest missingTokenRequest = new MockHttpServletRequest("GET", "/api/test");
    when(tokenService.verify(null)).thenReturn(null);
    MockHttpServletResponse missingTokenResponse = new MockHttpServletResponse();
    filter.doFilter(missingTokenRequest, missingTokenResponse, mock(FilterChain.class));
    assertThat(missingTokenResponse.getStatus()).isEqualTo(200);
    assertThat(AiCallContext.userId()).isNull();
  }

  private Throwable capture(ThrowingFilterCall call) {
    try {
      call.run();
      return null;
    } catch (Throwable thrown) {
      return thrown;
    }
  }

  @FunctionalInterface
  private interface ThrowingFilterCall {
    void run() throws ServletException, IOException;
  }
}
