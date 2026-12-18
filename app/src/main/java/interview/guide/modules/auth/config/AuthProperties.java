package interview.guide.modules.auth.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 登录鉴权配置。
 */
@Data
@Component
@ConfigurationProperties(prefix = "app.auth")
public class AuthProperties {

  /**
   * 登录令牌签名密钥；为空时启动阶段生成临时随机密钥，服务重启后旧令牌失效。
   */
  private String tokenSecret = "";

  /**
   * 登录令牌有效期（小时），默认 7 天。
   */
  private long tokenTtlHours = 168;
}