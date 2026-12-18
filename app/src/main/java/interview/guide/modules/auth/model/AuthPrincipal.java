package interview.guide.modules.auth.model;

/**
 * 鉴权通过后的当前登录用户信息，写入请求属性供 Controller 读取。
 */
public record AuthPrincipal(Long userId, String username) {

  public static final String ATTRIBUTE_NAME = "authPrincipal";
}