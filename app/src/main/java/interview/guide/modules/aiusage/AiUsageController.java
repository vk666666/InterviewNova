package interview.guide.modules.aiusage;

import interview.guide.common.ai.usage.AiUsageQueryService;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.common.result.Result;
import interview.guide.common.ai.usage.AiUsageSummaryResponse;
import interview.guide.modules.auth.model.AuthPrincipal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/ai-usage/me")
@RequiredArgsConstructor
public class AiUsageController {

  private static final Pattern DATE_FORMAT = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");

  private final AiUsageQueryService usageQueryService;

  @GetMapping("/summary")
  public Result<AiUsageSummaryResponse> summary(
      @RequestAttribute(AuthPrincipal.ATTRIBUTE_NAME) AuthPrincipal principal,
      @RequestParam(name = "from", required = false) String from,
      @RequestParam(name = "to", required = false) String to) {
    return Result.success(usageQueryService.summary(
        principal.userId(), parseDate(from, "from"), parseDate(to, "to")));
  }

  private static LocalDate parseDate(String value, String parameter) {
    if (value == null) {
      return null;
    }
    if (DATE_FORMAT.matcher(value).matches()) {
      try {
        LocalDate date = LocalDate.parse(value);
        if (date.getYear() > 0) {
          return date;
        }
      } catch (DateTimeParseException e) {
        throw invalidDate(parameter);
      }
    }
    throw invalidDate(parameter);
  }

  private static BusinessException invalidDate(String parameter) {
    return new BusinessException(ErrorCode.BAD_REQUEST, parameter + " 必须是有效的 YYYY-MM-DD 日期");
  }
}
