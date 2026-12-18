package interview.guide.modules.auth.model;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 登录鉴权接口数据传输对象。
 */
public final class AuthDTO {

  private AuthDTO() {
  }

  public record LoginRequest(
      @NotBlank(message = "用户名不能为空") String username,
      @NotBlank(message = "密码不能为空") String password) {
  }

  public record RegisterRequest(
      @NotBlank(message = "用户名不能为空")
      @Size(min = 3, max = 32, message = "用户名长度需为 3-32 位")
      @Pattern(regexp = "^[A-Za-z0-9_]+$", message = "用户名只能包含字母、数字和下划线")
      String username,
      @NotBlank(message = "密码不能为空")
      @Size(min = 6, max = 64, message = "密码长度需为 6-64 位")
      String password,
      @Size(max = 32, message = "昵称长度不能超过 32 位")
      String displayName) {
  }

  public record LoginResponse(
      String token,
      String username,
      String displayName,
      long expiresAt) {
  }

  public record CurrentUserResponse(
      Long id,
      String username,
      String displayName) {
  }
}