package interview.guide.modules.auth.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import org.springframework.stereotype.Component;

/**
 * 登录密码哈希与校验，使用 PBKDF2-HMAC-SHA256。
 */
@Component
public class PasswordHasher {

  private static final String ALGORITHM = "PBKDF2WithHmacSHA256";
  private static final String PREFIX = "pbkdf2";
  private static final int DEFAULT_ITERATIONS = 120_000;
  private static final int SALT_BYTES = 16;
  private static final int HASH_BITS = 256;
  private static final Base64.Encoder ENCODER = Base64.getEncoder();
  private static final Base64.Decoder DECODER = Base64.getDecoder();

  private final SecureRandom secureRandom = new SecureRandom();

  /**
   * 生成格式如 pbkdf2$120000$saltBase64$hashBase64 的密码哈希。
   */
  public String hash(String rawPassword) {
    byte[] salt = new byte[SALT_BYTES];
    secureRandom.nextBytes(salt);
    byte[] derived = derive(rawPassword, salt, DEFAULT_ITERATIONS, HASH_BITS);
    return String.join("$", PREFIX, String.valueOf(DEFAULT_ITERATIONS),
        ENCODER.encodeToString(salt), ENCODER.encodeToString(derived));
  }

  /**
   * 校验明文密码与存储哈希是否匹配，格式非法时按不匹配处理。
   */
  public boolean matches(String rawPassword, String encodedPassword) {
    if (rawPassword == null || encodedPassword == null) {
      return false;
    }
    String[] parts = encodedPassword.split("\\$");
    if (parts.length != 4 || !PREFIX.equals(parts[0])) {
      return false;
    }
    int iterations;
    byte[] salt;
    byte[] expected;
    try {
      iterations = Integer.parseInt(parts[1]);
      salt = DECODER.decode(parts[2]);
      expected = DECODER.decode(parts[3]);
    } catch (IllegalArgumentException e) {
      return false;
    }
    if (iterations <= 0 || salt.length == 0 || expected.length == 0) {
      return false;
    }
    byte[] actual = derive(rawPassword, salt, iterations, expected.length * 8);
    return MessageDigest.isEqual(expected, actual);
  }

  private byte[] derive(String rawPassword, byte[] salt, int iterations, int keyLengthBits) {
    PBEKeySpec spec = new PBEKeySpec(rawPassword.toCharArray(), salt, iterations, keyLengthBits);
    try {
      return SecretKeyFactory.getInstance(ALGORITHM).generateSecret(spec).getEncoded();
    } catch (GeneralSecurityException e) {
      throw new BusinessException(ErrorCode.INTERNAL_ERROR, "密码加密失败", e);
    } finally {
      spec.clearPassword();
    }
  }
}