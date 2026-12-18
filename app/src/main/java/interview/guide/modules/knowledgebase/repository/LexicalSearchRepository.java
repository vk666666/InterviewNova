package interview.guide.modules.knowledgebase.repository;

import interview.guide.modules.knowledgebase.service.ZhBigramTokenizer;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import org.springframework.ai.document.Document;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

@Repository
public class LexicalSearchRepository {

  private static final TypeReference<Map<String, Object>> METADATA_TYPE = new TypeReference<>() {};
  private static final String SEARCH_SQL = """
      SELECT v.id::text AS id, v.content, v.metadata
      FROM vector_store v
      CROSS JOIN to_tsquery('pg_catalog.simple', :query) AS q(tsq)
      WHERE v.content_tsv @@ q.tsq
        AND (v.metadata->>'kb_id') COLLATE "C" IN (:kbIds)
      ORDER BY ts_rank_cd(v.content_tsv, q.tsq) DESC, v.id ASC
      LIMIT :topK
      """;

  private final NamedParameterJdbcTemplate jdbc;
  private final ObjectMapper objectMapper;

  public LexicalSearchRepository(JdbcTemplate jdbcTemplate, ObjectMapper objectMapper) {
    this.jdbc = new NamedParameterJdbcTemplate(jdbcTemplate);
    this.objectMapper = objectMapper;
  }

  public List<Document> search(String query, List<Long> knowledgeBaseIds, int topK) {
    if (knowledgeBaseIds == null || knowledgeBaseIds.isEmpty() || topK <= 0) {
      return List.of();
    }
    List<String> kbIds = knowledgeBaseIds.stream()
        .filter(Objects::nonNull).map(String::valueOf).distinct().toList();
    if (kbIds.isEmpty()) {
      return List.of();
    }

    String tsQuery = ZhBigramTokenizer.tokenize(query).stream()
        .distinct()
        .map(LexicalSearchRepository::quoteLexeme)
        .collect(Collectors.joining(" | "));
    if (tsQuery.isEmpty()) {
      return List.of();
    }

    var parameters = Map.of("query", tsQuery, "topK", topK, "kbIds", kbIds);
    return jdbc.query(SEARCH_SQL, parameters, (row, rowNumber) -> {
      Map<String, Object> metadata = objectMapper.readValue(row.getString("metadata"), METADATA_TYPE);
      metadata.put("rag_lexical_only", true);
      return Document.builder().id(row.getString("id")).text(row.getString("content"))
          .metadata(metadata).build();
    });
  }

  private static String quoteLexeme(String token) {
    return "'" + token.replace("\\", "\\\\").replace("'", "''") + "'";
  }
}
