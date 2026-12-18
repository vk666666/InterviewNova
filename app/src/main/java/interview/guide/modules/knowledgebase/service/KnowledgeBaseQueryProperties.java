package interview.guide.modules.knowledgebase.service;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Data
@Component
@ConfigurationProperties(prefix = "app.ai.rag")
public class KnowledgeBaseQueryProperties {

    /**
     * RAG 业务指标开关（app.rag.* Micrometer 指标），默认开启。
     */
    private boolean metricsEnabled = true;
    private Rewrite rewrite = new Rewrite();
    private Search search = new Search();
    private Hybrid hybrid = new Hybrid();
    private Rerank rerank = new Rerank();
    private History history = new History();
    private String systemPromptPath = "classpath:prompts/knowledgebase-query-system.st";
    private String userPromptPath = "classpath:prompts/knowledgebase-query-user.st";
    private String rewritePromptPath = "classpath:prompts/knowledgebase-query-rewrite.st";

    @Data
    public static class Rewrite {
        private boolean enabled = true;
    }

    @Data
    public static class Search {
        /**
         * 双路召回融合：开启后改写 Query 与原始 Query 各自检索一次并按 Document 去重融合。
         * 测评证明整体收益成立前默认关闭。
         */
        private boolean mergeOriginalQuery = false;
        private int shortQueryLength = 4;
        private int topkShort = 20;
        private int topkMedium = 12;
        private int topkLong = 8;
        private double minScoreShort = 0.25;
        private double minScoreDefault = 0.28;
    }

    @Data
    public static class Hybrid {
        // 无外部配置时保守关闭；应用的评测后默认值由 application.yml 控制。
        private boolean enabled = false;
        private int lexicalTopK = 20;
        private int rrfK = 60;
    }

    @Data
    public static class Rerank {
        private boolean enabled = false;
        private int rerankCandidates = 10;
        private Duration timeout = Duration.ofSeconds(5);
    }

    @Data
    public static class History {
        private boolean enabled = true;
        private int maxMessages = 10;
    }
}
