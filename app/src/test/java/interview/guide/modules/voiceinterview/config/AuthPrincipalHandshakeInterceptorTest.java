package interview.guide.modules.voiceinterview.config;

import interview.guide.common.ai.usage.AiCallContext;
import interview.guide.modules.auth.config.AuthFilter;
import interview.guide.modules.auth.model.AuthPrincipal;
import interview.guide.modules.auth.service.AuthTokenService;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.socket.WebSocketHandler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AuthPrincipalHandshakeInterceptorTest {

  @Test
  @DisplayName("握手复制过滤器认证的身份，请求结束后会话仍可取到身份")
  void copiesAuthenticatedPrincipalToHandshakeAttributes() throws Exception {
    AuthPrincipal principal = new AuthPrincipal(77L, "bob");
    AuthTokenService tokenService = mock(AuthTokenService.class);
    when(tokenService.verify("test-token")).thenReturn(principal);
    AuthFilter filter = new AuthFilter(tokenService);
    AuthPrincipalHandshakeInterceptor interceptor = new AuthPrincipalHandshakeInterceptor();
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/ws/voice-interview/88");
    request.setParameter("token", "test-token");
    MockHttpServletResponse response = new MockHttpServletResponse();
    Map<String, Object> attributes = new HashMap<>();
    WebSocketHandler handler = mock(WebSocketHandler.class);

    filter.doFilter(request, response, (ignoredRequest, ignoredResponse) -> {
      assertThat(AiCallContext.userId()).isEqualTo(77L);
      assertThat(interceptor.beforeHandshake(new ServletServerHttpRequest(request),
          new ServletServerHttpResponse(response), handler, attributes)).isTrue();
    });

    assertThat(AiCallContext.userId()).isNull();
    assertThat(attributes.get(AuthPrincipal.ATTRIBUTE_NAME)).isSameAs(principal);
  }
}
