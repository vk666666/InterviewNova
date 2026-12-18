package interview.guide.modules.auth.config;

import interview.guide.common.ai.usage.AiCallContext;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.auth.model.AuthPrincipal;
import interview.guide.modules.auth.service.AuthTokenService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 登录令牌校验过滤器：保护 /api/** 与 /ws/**，登录、健康检查与接口文档除外。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuthFilter extends OncePerRequestFilter {

  private static final String BEARER_PREFIX = "Bearer ";
  private static final String API_PREFIX = "/api/";
  private static final String WS_PREFIX = "/ws/";
  private static final List<String> PUBLIC_PATH_PREFIXES = List.of(
      "/api/auth/login",
      "/api/auth/register",
      "/actuator/",
      "/swagger-ui/",
      "/swagger-ui.html",
      "/v3/api-docs");

  private final AuthTokenService tokenService;

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
      FilterChain filterChain) throws ServletException, IOException {
    AiCallContext.clear();
    try {
      String path = request.getRequestURI();
      if (isPublicRequest(request, path)) {
        filterChain.doFilter(request, response);
        return;
      }
      AuthPrincipal principal = tokenService.verify(resolveToken(request, path));
      if (principal == null) {
        log.debug("登录校验未通过: {} {}", request.getMethod(), path);
        writeUnauthorized(response, path);
        return;
      }
      request.setAttribute(AuthPrincipal.ATTRIBUTE_NAME, principal);
      AiCallContext.setUserId(principal.userId());
      filterChain.doFilter(request, response);
    } finally {
      AiCallContext.clear();
    }
  }

  private boolean isPublicRequest(HttpServletRequest request, String path) {
    if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
      return true;
    }
    if (!path.startsWith(API_PREFIX) && !path.startsWith(WS_PREFIX)) {
      return true;
    }
    return PUBLIC_PATH_PREFIXES.stream().anyMatch(path::startsWith);
  }

  private String resolveToken(HttpServletRequest request, String path) {
    if (path.startsWith(WS_PREFIX)) {
      return request.getParameter("token");
    }
    String header = request.getHeader(HttpHeaders.AUTHORIZATION);
    if (header == null || !header.startsWith(BEARER_PREFIX)) {
      return null;
    }
    return header.substring(BEARER_PREFIX.length()).trim();
  }

  private void writeUnauthorized(HttpServletResponse response, String path) throws IOException {
    if (path.startsWith(WS_PREFIX)) {
      response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
      return;
    }
    response.setStatus(HttpServletResponse.SC_OK);
    response.setContentType("application/json;charset=UTF-8");
    response.getWriter().write("{\"code\":" + ErrorCode.UNAUTHORIZED.getCode()
        + ",\"message\":\"未登录或登录已过期，请重新登录\",\"data\":null}");
  }
}
