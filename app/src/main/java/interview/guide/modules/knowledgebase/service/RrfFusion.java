package interview.guide.modules.knowledgebase.service;

import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.ai.document.Document;

public final class RrfFusion {

  private static final String LEXICAL_ONLY = "rag_lexical_only";

  private RrfFusion() {
  }

  public static List<Document> fuse(List<Document> vector, List<Document> lexical, int rrfK,
      int topK) {
    if (topK <= 0) {
      return List.of();
    }

    Map<String, Candidate> candidates = new LinkedHashMap<>();
    addRanks(vector, true, rrfK, candidates);
    addRanks(lexical, false, rrfK, candidates);
    return candidates.values().stream()
        .sorted(Comparator.comparingDouble((Candidate candidate) -> candidate.fusionScore)
            .reversed()
            .thenComparingInt(candidate -> candidate.firstSeen)
            .thenComparing(candidate -> candidate.document.getId()))
        .limit(topK)
        .map(candidate -> candidate.document)
        .toList();
  }

  private static void addRanks(List<Document> documents, boolean vectorArm, int rrfK,
      Map<String, Candidate> candidates) {
    Set<String> seen = new HashSet<>();
    int rank = 0;
    for (Document document : documents) {
      rank++;
      String id = document.getId();
      if (seen.add(id)) {
        // The vector arm is visited first so its original document wins on overlap.
        Candidate candidate = candidates.computeIfAbsent(id,
            ignored -> new Candidate(vectorArm ? document : lexicalOnly(document),
                candidates.size()));
        candidate.fusionScore += 1.0 / ((double) rrfK + rank);
      }
    }
  }

  private static Document lexicalOnly(Document document) {
    if (document.getScore() == null
        && Boolean.TRUE.equals(document.getMetadata().get(LEXICAL_ONLY))) {
      return document;
    }
    Map<String, Object> metadata = new LinkedHashMap<>(document.getMetadata());
    metadata.put(LEXICAL_ONLY, true);
    return Document.builder().id(document.getId()).text(document.getText())
        .metadata(metadata).build();
  }

  private static final class Candidate {
    private final Document document;
    private final int firstSeen;
    private double fusionScore;

    private Candidate(Document document, int firstSeen) {
      this.document = document;
      this.firstSeen = firstSeen;
    }
  }
}
