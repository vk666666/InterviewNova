package interview.guide.modules.voiceinterview.config;

import interview.guide.modules.auth.model.AuthPrincipal;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.util.Map;

/**
* 将鉴权过滤器写入请求的登录身份复制到 WebSocket 会话属性，供异步 LLM 任务恢复调用上下文。
*/
class AuthPrincipalHandshakeInterceptor implements HandshakeInterceptor {

  @Override
  public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
    WebSocketHandler wsHandler, Map<String, Object> attributes) {
    if (request instanceof ServletServerHttpRequest servletRequest) {
      Object principal = servletRequest.getServletRequest().getAttribute(AuthPrincipal.ATTRIBUTE_NAME);
      if (principal instanceof AuthPrincipal authPrincipal) {
        attributes.put(AuthPrincipal.ATTRIBUTE_NAME, authPrincipal);
      }
    }
    return true;
  }

  @Override
  public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
    WebSocketHandler wsHandler, Exception exception) {
  }
}
