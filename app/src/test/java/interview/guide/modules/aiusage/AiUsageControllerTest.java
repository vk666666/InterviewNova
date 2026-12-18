package interview.guide.modules.aiusage;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import interview.guide.common.ai.usage.AiUsageQueryService;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.exception.GlobalExceptionHandler;
import interview.guide.common.ai.usage.AiUsageSummaryResponse;
import interview.guide.common.ai.usage.AiUsageSummaryResponse.DailyUsage;
import interview.guide.common.ai.usage.AiUsageSummaryResponse.QuotaStatus;
import interview.guide.modules.auth.model.AuthPrincipal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class AiUsageControllerTest {

  private static final String PATH = "/api/ai-usage/me/summary";
  private static final AuthPrincipal PRINCIPAL = new AuthPrincipal(42L, "test-user");

  private final AiUsageQueryService service = mock(AiUsageQueryService.class);
  private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new AiUsageController(service))
      .setControllerAdvice(new GlobalExceptionHandler())
      .build();

  @Test
  @DisplayName("以鉴权用户查询并返回严格匹配协议的字段与显式 null")
  void usesPrincipalAndSerializesContract() throws Exception {
    LocalDate from = LocalDate.of(2026, 12, 16);
    LocalDate to = from.plusDays(1);
    var daily = new DailyUsage(from.toString(), 1, 1, null, 8L, null, null, 1, 1);
    var quota = new QuotaStatus(true, 100L, null, null, null, null, null);
    when(service.summary(PRINCIPAL.userId(), from, to))
        .thenReturn(new AiUsageSummaryResponse(
            true, from.toString(), to.toString(), List.of(daily), quota));

    mvc.perform(get(PATH)
            .requestAttr(AuthPrincipal.ATTRIBUTE_NAME, PRINCIPAL)
            .param("userId", "77")
            .param("from", from.toString())
            .param("to", to.toString()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.success").value(true))
        .andExpect(content().json("""
            {
              "code": 200,
              "message": "success",
              "success": true,
              "data": {
                "enabled": true,
                "from": "2026-12-16",
                "to": "2026-12-17",
                "daily": [{
                  "date": "2026-12-16",
                  "calls": 1,
                  "failedCalls": 1,
                  "promptTokens": null,
                  "completionTokens": 8,
                  "totalTokens": null,
                  "costCny": null,
                  "missingUsageCalls": 1,
                  "unpricedCalls": 1
                }],
                "quota": {
                  "enabled": true,
                  "dailyTokensPerUser": 100,
                  "dailyCostCnyPerUser": null,
                  "usedTokensToday": null,
                  "usedCostCnyToday": null,
                  "remainingTokensToday": null,
                  "remainingCostCnyToday": null
                }
              }
            }
            """, JsonCompareMode.STRICT));
    verify(service).summary(PRINCIPAL.userId(), from, to);
  }

  @Test
  @DisplayName("省略查询参数时把默认日期计算交给服务")
  void delegatesOmittedDates() throws Exception {
    mvc.perform(get(PATH).requestAttr(AuthPrincipal.ATTRIBUTE_NAME, PRINCIPAL))
        .andExpect(status().isOk());
    verify(service).summary(PRINCIPAL.userId(), null, null);
  }

  @Test
  @DisplayName("无效的日期按统一错误响应拒绝")
  void rejectsInvalidDate() throws Exception {
    mvc.perform(get(PATH).requestAttr(AuthPrincipal.ATTRIBUTE_NAME, PRINCIPAL)
            .param("from", "2026-02-30"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value(ErrorCode.BAD_REQUEST.getCode()));
    verifyNoInteractions(service);
  }
}
