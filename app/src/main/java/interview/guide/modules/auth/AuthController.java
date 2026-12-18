package interview.guide.modules.auth;

import interview.guide.common.annotation.RateLimit;
import interview.guide.common.result.Result;
import interview.guide.modules.auth.model.AuthDTO;
import interview.guide.modules.auth.model.AuthPrincipal;
import interview.guide.modules.auth.service.AuthService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 登录鉴权控制器。
 */
@Slf4j
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

  private final AuthService authService;

  @PostMapping("/login")
  @RateLimit(dimension = RateLimit.Dimension.IP, count = 10, interval = 1,
      timeUnit = RateLimit.TimeUnit.MINUTES)
  public Result<AuthDTO.LoginResponse> login(@Valid @RequestBody AuthDTO.LoginRequest request) {
    return Result.success(authService.login(request));
  }

  @PostMapping("/register")
  @RateLimit(dimension = RateLimit.Dimension.IP, count = 5, interval = 1,
      timeUnit = RateLimit.TimeUnit.MINUTES)
  public Result<AuthDTO.LoginResponse> register(@Valid @RequestBody AuthDTO.RegisterRequest request) {
    return Result.success(authService.register(request));
  }

  @GetMapping("/me")
  public Result<AuthDTO.CurrentUserResponse> me(
      @RequestAttribute(AuthPrincipal.ATTRIBUTE_NAME) AuthPrincipal principal) {
    return Result.success(authService.currentUser(principal));
  }

  @PostMapping("/logout")
  public Result<Void> logout() {
    return Result.success();
  }
}