package interview.guide.modules.auth.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.auth.config.AuthProperties;
import interview.guide.modules.auth.model.AuthPrincipal;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 无状态登录令牌签发与校验，令牌格式为 base64url(payload).base64url(HMAC-SHA256)。
 */
@Slf4j
@Component
public class AuthTokenService {

  private static final String HMAC_ALGORITHM = "HmacSHA256";
  private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
  private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

  private final SecretKeySpec secretKey;
  private final long ttlSeconds;

  public AuthTokenService(AuthProperties properties) {
    this.secretKey = new SecretKeySpec(resolveSecret(properties.getTokenSecret()), HMAC_ALGORITHM);
    this.ttlSeconds = Math.max(1L, properties.getTokenTtlHours()) * 3600L;
  }

  public IssuedToken issue(Long userId, String username) {
    Instant expiresAt = Instant.now().plusSeconds(ttlSeconds);
    String payload = userId + "|" + username + "|" + expiresAt.getEpochSecond();
    String encodedPayload = ENCODER.encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    String token = encodedPayload + "." + ENCODER.encodeToString(sign(encodedPayload));
    return new IssuedToken(token, expiresAt);
  }

  /**
   * 校验令牌，非法或过期时返回 null。
   */
  public AuthPrincipal verify(String token) {
    if (token == null || token.isBlank()) {
      return null;
    }
    int separator = token.indexOf('.');
    if (separator <= 0 || separator != token.lastIndexOf('.') || separator == token.length() - 1) {
      return null;
    }
    String encodedPayload = token.substring(0, separator);
    byte[] signature;
    try {
      signature = DECODER.decode(token.substring(separator + 1));
    } catch (IllegalArgumentException e) {
      return null;
    }
    if (!MessageDigest.isEqual(sign(encodedPayload), signature)) {
      return null;
    }
    String payload;
    try {
      payload = new String(DECODER.decode(encodedPayload), StandardCharsets.UTF_8);
    } catch (IllegalArgumentException e) {
      return null;
    }
    int firstSeparator = payload.indexOf('|');
    int lastSeparator = payload.lastIndexOf('|');
    if (firstSeparator <= 0 || lastSeparator <= firstSeparator + 1
        || lastSeparator == payload.length() - 1) {
      return null;
    }
    try {
      Long userId = Long.valueOf(payload.substring(0, firstSeparator));
      String username = payload.substring(firstSeparator + 1, lastSeparator);
      long expiresAtEpochSecond = Long.parseLong(payload.substring(lastSeparator + 1));
      if (Instant.now().getEpochSecond() >= expiresAtEpochSecond) {
        return null;
      }
      return new AuthPrincipal(userId, username);
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private byte[] sign(String encodedPayload) {
    try {
      Mac mac = Mac.getInstance(HMAC_ALGORITHM);
      mac.init(secretKey);
      return mac.doFinal(encodedPayload.getBytes(StandardCharsets.UTF_8));
    } catch (GeneralSecurityException e) {
      throw new BusinessException(ErrorCode.INTERNAL_ERROR, "生成登录令牌失败", e);
    }
  }

  private byte[] resolveSecret(String configuredSecret) {
    if (configuredSecret != null && !configuredSecret.isBlank()) {
      return configuredSecret.trim().getBytes(StandardCharsets.UTF_8);
    }
    byte[] randomSecret = new byte[32];
    new SecureRandom().nextBytes(randomSecret);
    log.warn("APP_AUTH_TOKEN_SECRET 未配置，已生成临时登录令牌密钥，服务重启后需要重新登录");
    return randomSecret;
  }

  public record IssuedToken(String token, Instant expiresAt) {
  }
}