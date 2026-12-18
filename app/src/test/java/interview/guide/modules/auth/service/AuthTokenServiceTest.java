package interview.guide.modules.auth.service;

import static org.assertj.core.api.Assertions.assertThat;

import interview.guide.modules.auth.config.AuthProperties;
import interview.guide.modules.auth.model.AuthPrincipal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("登录令牌签发与校验")
class AuthTokenServiceTest {

  private static final String SECRET = "unit-test-token-secret";

  private AuthTokenService tokenService(String secret) {
    AuthProperties properties = new AuthProperties();
    properties.setTokenSecret(secret);
    properties.setTokenTtlHours(168);
    return new AuthTokenService(properties);
  }

  @Test
  @DisplayName("签发的令牌可以还原登录用户")
  void shouldVerifyIssuedToken() {
    AuthTokenService service = tokenService(SECRET);

    AuthTokenService.IssuedToken issued = service.issue(7L, "admin");
    AuthPrincipal principal = service.verify(issued.token());

    assertThat(principal).isNotNull();
    assertThat(principal.userId()).isEqualTo(7L);
    assertThat(principal.username()).isEqualTo("admin");
    assertThat(issued.expiresAt()).isAfter(Instant.now());
  }

  @Test
  @DisplayName("篡改或换密钥后的令牌校验失败")
  void shouldRejectTamperedToken() {
    AuthTokenService service = tokenService(SECRET);
    String token = service.issue(7L, "admin").token();

    assertThat(service.verify(token + "x")).isNull();
    assertThat(service.verify(token.substring(0, token.length() - 2))).isNull();
    assertThat(service.verify("no-separator")).isNull();
    assertThat(service.verify("")).isNull();
    assertThat(service.verify(null)).isNull();
    assertThat(tokenService("another-secret").verify(token)).isNull();
  }

  @Test
  @DisplayName("过期令牌校验失败")
  void shouldRejectExpiredToken() throws Exception {
    AuthTokenService service = tokenService(SECRET);
    String payload = "7|admin|" + (Instant.now().getEpochSecond() - 10);
    String encodedPayload = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    Mac mac = Mac.getInstance("HmacSHA256");
    mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
    String signature = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(mac.doFinal(encodedPayload.getBytes(StandardCharsets.UTF_8)));

    assertThat(service.verify(encodedPayload + "." + signature)).isNull();
  }
}