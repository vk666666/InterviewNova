package interview.guide.modules.auth.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.auth.model.AppUserEntity;
import interview.guide.modules.auth.model.AuthDTO;
import interview.guide.modules.auth.model.AuthPrincipal;
import interview.guide.modules.auth.repository.AppUserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 登录与注册业务编排。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuthService {

  private static final int DISPLAY_NAME_MAX_LENGTH = 32;

  private final AppUserRepository userRepository;
  private final PasswordHasher passwordHasher;
  private final AuthTokenService tokenService;

  @Transactional(readOnly = true)
  public AuthDTO.LoginResponse login(AuthDTO.LoginRequest request) {
    String username = request.username().trim();
    AppUserEntity user = userRepository.findByUsername(username).orElse(null);
    if (user == null || !user.isEnabled()
        || !passwordHasher.matches(request.password(), user.getPasswordHash())) {
      log.warn("登录失败: username={}", username);
      throw new BusinessException(ErrorCode.UNAUTHORIZED, "用户名或密码错误");
    }
    log.info("登录成功: username={}", user.getUsername());
    return issueLoginResponse(user);
  }

  @Transactional
  public AuthDTO.LoginResponse register(AuthDTO.RegisterRequest request) {
    String username = request.username().trim();
    if (userRepository.existsByUsername(username)) {
      throw new BusinessException(ErrorCode.USERNAME_ALREADY_EXISTS, "用户名已被注册");
    }
    AppUserEntity user = AppUserEntity.builder()
        .username(username)
        .passwordHash(passwordHasher.hash(request.password()))
        .displayName(normalizeDisplayName(request.displayName(), username))
        .enabled(true)
        .build();
    try {
      userRepository.saveAndFlush(user);
    } catch (DataIntegrityViolationException e) {
      // 并发注册同名用户时由唯一索引兜底
      throw new BusinessException(ErrorCode.USERNAME_ALREADY_EXISTS, "用户名已被注册", e);
    }
    log.info("注册成功: username={}", user.getUsername());
    return issueLoginResponse(user);
  }

  @Transactional(readOnly = true)
  public AuthDTO.CurrentUserResponse currentUser(AuthPrincipal principal) {
    AppUserEntity user = userRepository.findById(principal.userId())
        .filter(AppUserEntity::isEnabled)
        .orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHORIZED, "登录已失效，请重新登录"));
    return new AuthDTO.CurrentUserResponse(user.getId(), user.getUsername(), user.getDisplayName());
  }

  private AuthDTO.LoginResponse issueLoginResponse(AppUserEntity user) {
    AuthTokenService.IssuedToken issued = tokenService.issue(user.getId(), user.getUsername());
    return new AuthDTO.LoginResponse(
        issued.token(),
        user.getUsername(),
        user.getDisplayName(),
        issued.expiresAt().toEpochMilli());
  }

  private String normalizeDisplayName(String displayName, String username) {
    if (displayName == null || displayName.isBlank()) {
      return username;
    }
    String trimmed = displayName.trim();
    return trimmed.length() > DISPLAY_NAME_MAX_LENGTH
        ? trimmed.substring(0, DISPLAY_NAME_MAX_LENGTH)
        : trimmed;
  }
}