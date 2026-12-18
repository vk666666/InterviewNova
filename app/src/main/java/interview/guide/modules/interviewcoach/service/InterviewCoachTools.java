package interview.guide.modules.interviewcoach.service;

import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.interview.model.InterviewDetailDTO;
import interview.guide.modules.knowledgebase.service.KnowledgeBaseQueryService;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

final class InterviewCoachTools {

  static final String REPORT = "getInterviewReport";
  static final String SEARCH = "searchKnowledgeBase";
  static final String NO_KNOWLEDGE = "没有已完成向量化的知识库，本计划仅依据面试报告。";
  private static final int MAX_REPORT_QUESTIONS = 30;
  private static final int MAX_WEAK_QUESTIONS = 3;
  private static final int MAX_SNIPPETS = 6;
  private static final int MAX_QUERY_LENGTH = 500;

  private final KnowledgeBaseQueryService retrieval;
  private final ObjectMapper json;
  private final List<Long> knowledgeBaseIds;
  private final String report;
  private final Map<String, ToolCallback> callbacks = new LinkedHashMap<>();

  InterviewCoachTools(InterviewDetailDTO detail, List<Long> knowledgeBaseIds,
                      KnowledgeBaseQueryService retrieval, ObjectMapper json) {
    this.retrieval = retrieval;
    this.json = json;
    this.knowledgeBaseIds = List.copyOf(knowledgeBaseIds);
    this.report = boundary(snapshot(detail));
    callbacks.put(REPORT, FunctionToolCallback.builder(REPORT, () -> report)
        .description("读取当前会话已保存的评分、逐题反馈与最薄弱的题目")
        .inputSchema("""
            {"type":"object","properties":{},"additionalProperties":false}
            """)
        .toolCallResultConverter((result, type) -> (String) result)
        .build());
    callbacks.put(SEARCH, FunctionToolCallback.builder(SEARCH, (SearchInput input) -> search(input))
        .description("围绕一个薄弱点搜索本次复盘允许访问的知识库，返回可引用的片段和来源")
        .inputType(SearchInput.class)
        .inputSchema("""
            {"type":"object","properties":{"query":{"type":"string","minLength":1,"maxLength":500}},
             "required":["query"],"additionalProperties":false}
            """)
        .toolCallResultConverter((result, type) -> (String) result)
        .build());
  }

  String initialMessage() {
    String availability = knowledgeBaseIds.isEmpty()
        ? NO_KNOWLEDGE : "知识库可用，可围绕薄弱项调用检索工具。";
    return "请根据此面试报告生成复习计划。\n" + availability + "\n" + report;
  }

  List<ToolCallback> callbacks() {
    return List.copyOf(callbacks.values());
  }

  boolean hasKnowledgeBase() {
    return !knowledgeBaseIds.isEmpty();
  }

  String call(String name, String arguments) {
    ToolCallback callback = callbacks.get(name);
    if (callback == null) {
      throw new BusinessException(ErrorCode.AI_AGENT_RUN_FAILED, "模型请求了未注册的工具");
    }
    JsonNode input;
    try {
      input = arguments == null ? null : json.readTree(arguments);
    } catch (JacksonException e) {
      throw new BusinessException(ErrorCode.AI_AGENT_RUN_FAILED, "工具参数不是有效的 JSON 对象");
    }
    int fieldCount = SEARCH.equals(name) ? 1 : 0;
    if (input == null || !input.isObject() || input.size() != fieldCount
        || (fieldCount == 1 && !input.path("query").isString())) {
      throw new BusinessException(ErrorCode.AI_AGENT_RUN_FAILED, "工具参数不符合当前工具定义");
    }
    return callback.call(arguments);
  }

  private String search(SearchInput input) {
    if (input == null || input.query() == null || input.query().isBlank()
        || input.query().length() > MAX_QUERY_LENGTH) {
      throw new BusinessException(ErrorCode.AI_AGENT_RUN_FAILED, "检索问题须为 1 至 500 个字符");
    }
    if (!hasKnowledgeBase()) {
      return boundary(new SearchResult(NO_KNOWLEDGE, List.of()));
    }
    var execution = retrieval.retrieveOnly(knowledgeBaseIds, input.query().strip(), List.of());
    var snippets = execution.retrievedDocs().stream().limit(MAX_SNIPPETS).map(doc -> {
      var metadata = doc.metadata();
      return new Snippet(doc.rank(), truncate(doc.text(), 900),
          source(metadata, "kb_id"), source(metadata, "source_kb_id"),
          source(metadata, "source_name"), source(metadata, "source_filename"),
          source(metadata, "chunk_index"));
    }).toList();
    return boundary(new SearchResult(snippets.isEmpty() ? "没有找到可引用的片段" : null, snippets));
  }

  private static ReportSnapshot snapshot(InterviewDetailDTO detail) {
    List<InterviewDetailDTO.AnswerDetailDTO> answers =
        detail.answers() == null ? List.of() : detail.answers();
    var questions = answers.stream().limit(MAX_REPORT_QUESTIONS)
        .map(InterviewCoachTools::question).toList();
    var weakest = answers.stream().filter(answer -> answer.score() != null)
        .sorted(Comparator.comparing(InterviewDetailDTO.AnswerDetailDTO::score))
        .limit(MAX_WEAK_QUESTIONS).map(InterviewCoachTools::question).toList();
    return new ReportSnapshot(detail.overallScore(), truncate(detail.overallFeedback(), 800),
        shortItems(detail.strengths()), shortItems(detail.improvements()),
        questions, weakest, answers.size() > questions.size());
  }

  private static QuestionSnapshot question(InterviewDetailDTO.AnswerDetailDTO answer) {
    Integer number = answer.questionIndex() == null ? null : answer.questionIndex() + 1;
    return new QuestionSnapshot(number, truncate(answer.question(), 180),
        truncate(answer.category(), 80), answer.score(), truncate(answer.feedback(), 240));
  }

  private static List<String> shortItems(List<String> items) {
    return items == null ? List.of() : items.stream().limit(5)
        .map(item -> truncate(item, 180)).toList();
  }

  private static String source(Map<String, Object> metadata, String key) {
    Object value = metadata == null ? null : metadata.get(key);
    return value == null ? null : truncate(value.toString(), 180);
  }

  static String truncate(String value, int limit) {
    if (value == null) {
      return null;
    }
    // PostgreSQL text rejects NUL. Keep summaries valid and avoid splitting surrogate pairs.
    String clean = value.replace("\u0000", "");
    if (clean.length() <= limit) {
      return clean;
    }
    int end = limit - 1;
    if (Character.isHighSurrogate(clean.charAt(end - 1))) {
      end--;
    }
    return clean.substring(0, end) + "…";
  }

  private String boundary(Object value) {
    String data = json.writeValueAsString(value).replace("<", "\\u003c").replace(">", "\\u003e");
    return "<data-boundary>\n" + data + "\n</data-boundary>";
  }

  record SearchInput(String query) {}

  private record ReportSnapshot(Integer overallScore, String overallFeedback,
                                List<String> strengths, List<String> improvements,
                                List<QuestionSnapshot> questions, List<QuestionSnapshot> weakest,
                                boolean questionsTruncated) {}

  private record QuestionSnapshot(Integer number, String question, String category,
                                  Integer score, String feedback) {}

  private record SearchResult(String note, List<Snippet> snippets) {}

  private record Snippet(int rank, String text, String kbId, String sourceKbId, String sourceName,
                         String sourceFilename, String chunkIndex) {}
}
