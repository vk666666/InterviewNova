package interview.guide.modules.auth.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("登录密码哈希")
class PasswordHasherTest {

  private final PasswordHasher passwordHasher = new PasswordHasher();

  @Test
  @DisplayName("明文密码哈希后可以校验通过")
  void shouldMatchHashedPassword() {
    String hash = passwordHasher.hash("admin123");

    assertThat(hash).startsWith("pbkdf2$120000$");
    assertThat(passwordHasher.matches("admin123", hash)).isTrue();
    assertThat(passwordHasher.matches("wrong-password", hash)).isFalse();
  }

  @Test
  @DisplayName("相同密码每次哈希使用随机盐")
  void shouldUseRandomSalt() {
    assertThat(passwordHasher.hash("admin123")).isNotEqualTo(passwordHasher.hash("admin123"));
  }

  @Test
  @DisplayName("非法哈希格式按不匹配处理")
  void shouldRejectMalformedHash() {
    assertThat(passwordHasher.matches("admin123", "not-a-hash")).isFalse();
    assertThat(passwordHasher.matches(null, "pbkdf2$1$a$b")).isFalse();
    assertThat(passwordHasher.matches("admin123", null)).isFalse();
  }

  @Test
  @DisplayName("迁移脚本内置的默认账号哈希可校验 admin123")
  void shouldVerifySeededAdminHash() {
    String seededHash =
        "pbkdf2$120000$PVZoYhDWERdueON2KM63Jg==$k6X6lXjkhJNo80OS3kColrE2Wg8bZJYddAmmF79Uql4=";

    assertThat(passwordHasher.matches("admin123", seededHash)).isTrue();
    assertThat(passwordHasher.matches("admin124", seededHash)).isFalse();
  }
}