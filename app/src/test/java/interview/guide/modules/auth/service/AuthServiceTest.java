package interview.guide.modules.auth.service;

import static org.assertj.core.api.ThrowableAssert.catchThrowableOfType;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.auth.model.AppUserEntity;
import interview.guide.modules.auth.model.AuthDTO;
import interview.guide.modules.auth.repository.AppUserRepository;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

@ExtendWith(MockitoExtension.class)
@DisplayName("登录注册业务")
class AuthServiceTest {

  @Mock
  private AppUserRepository userRepository;

  @Mock
  private PasswordHasher passwordHasher;

  @Mock
  private AuthTokenService tokenService;

  @InjectMocks
  private AuthService authService;

  @Test
  @DisplayName("注册成功后自动登录并默认昵称为用户名")
  void shouldRegisterAndLogin() {
    when(userRepository.existsByUsername("new_user")).thenReturn(false);
    when(passwordHasher.hash("secret123")).thenReturn("hashed");
    when(userRepository.saveAndFlush(any(AppUserEntity.class))).thenAnswer(invocation -> {
      AppUserEntity entity = invocation.getArgument(0);
      entity.setId(9L);
      return entity;
    });
    when(tokenService.issue(9L, "new_user"))
        .thenReturn(new AuthTokenService.IssuedToken("token-value", Instant.now().plusSeconds(60)));

    AuthDTO.LoginResponse response = authService.register(
        new AuthDTO.RegisterRequest("new_user", "secret123", " "));

    assertThat(response.token()).isEqualTo("token-value");
    assertThat(response.username()).isEqualTo("new_user");
    assertThat(response.displayName()).isEqualTo("new_user");
    ArgumentCaptor<AppUserEntity> captor = ArgumentCaptor.forClass(AppUserEntity.class);
    verify(userRepository).saveAndFlush(captor.capture());
    assertThat(captor.getValue().getPasswordHash()).isEqualTo("hashed");
    assertThat(captor.getValue().isEnabled()).isTrue();
  }

  @Test
  @DisplayName("用户名已存在时拒绝注册")
  void shouldRejectDuplicateUsername() {
    when(userRepository.existsByUsername("admin")).thenReturn(true);

    BusinessException exception = catchThrowableOfType(
        () -> authService.register(new AuthDTO.RegisterRequest("admin", "secret123", "管理员")),
        BusinessException.class);

    assertThat(exception.getMessage()).isEqualTo("用户名已被注册");
    assertThat(exception.getCode()).isEqualTo(ErrorCode.USERNAME_ALREADY_EXISTS.getCode());
    verify(userRepository, never()).saveAndFlush(any());
  }

  @Test
  @DisplayName("并发注册同名用户时由唯一约束兜底")
  void shouldTranslateConstraintViolation() {
    when(userRepository.existsByUsername("race")).thenReturn(false);
    when(passwordHasher.hash("secret123")).thenReturn("hashed");
    when(userRepository.saveAndFlush(any(AppUserEntity.class)))
        .thenThrow(new DataIntegrityViolationException("duplicate"));

    BusinessException exception = catchThrowableOfType(
        () -> authService.register(new AuthDTO.RegisterRequest("race", "secret123", null)),
        BusinessException.class);

    assertThat(exception.getMessage()).isEqualTo("用户名已被注册");
    assertThat(exception.getCode()).isEqualTo(ErrorCode.USERNAME_ALREADY_EXISTS.getCode());
  }

  @Test
  @DisplayName("密码错误时登录失败")
  void shouldRejectWrongPassword() {
    AppUserEntity user = AppUserEntity.builder()
        .id(1L).username("admin").passwordHash("hashed").enabled(true).build();
    when(userRepository.findByUsername("admin")).thenReturn(Optional.of(user));
    when(passwordHasher.matches("wrong", "hashed")).thenReturn(false);

    BusinessException exception = catchThrowableOfType(
        () -> authService.login(new AuthDTO.LoginRequest("admin", "wrong")),
        BusinessException.class);

    assertThat(exception.getMessage()).isEqualTo("用户名或密码错误");
    assertThat(exception.getCode()).isEqualTo(ErrorCode.UNAUTHORIZED.getCode());
    verify(tokenService, never()).issue(any(), any());
  }

  @Test
  @DisplayName("登录成功返回令牌与昵称")
  void shouldLoginSuccessfully() {
    AppUserEntity user = AppUserEntity.builder()
        .id(1L).username("admin").passwordHash("hashed").displayName("管理员").enabled(true).build();
    when(userRepository.findByUsername("admin")).thenReturn(Optional.of(user));
    when(passwordHasher.matches("admin123", "hashed")).thenReturn(true);
    when(tokenService.issue(1L, "admin"))
        .thenReturn(new AuthTokenService.IssuedToken("token-value", Instant.now().plusSeconds(60)));

    AuthDTO.LoginResponse response = authService.login(
        new AuthDTO.LoginRequest("admin", "admin123"));

    assertThat(response.username()).isEqualTo("admin");
    assertThat(response.displayName()).isEqualTo("管理员");
    assertThat(response.token()).isEqualTo("token-value");
  }
}