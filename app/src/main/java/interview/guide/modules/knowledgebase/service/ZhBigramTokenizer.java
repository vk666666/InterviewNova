package interview.guide.modules.knowledgebase.service;

import java.util.ArrayList;
import java.util.List;

public final class ZhBigramTokenizer {

  private ZhBigramTokenizer() {
  }

  public static List<String> tokenize(String text) {
    if (text == null || text.isEmpty()) {
      return List.of();
    }

    List<String> tokens = new ArrayList<>();
    int start = 0;
    while (start < text.length()) {
      int codePoint = text.codePointAt(start);
      int end = start + Character.charCount(codePoint);
      if (isAsciiWordCharacter(codePoint)) {
        StringBuilder word = new StringBuilder();
        word.append(asciiLowercase(codePoint));
        while (end < text.length() && isAsciiWordCharacter(text.charAt(end))) {
          word.append(asciiLowercase(text.charAt(end++)));
        }
        tokens.add(word.toString());
      } else if (isCjk(codePoint)) {
        int previous = start;
        while (end < text.length() && isCjk(text.codePointAt(end))) {
          int next = end + Character.charCount(text.codePointAt(end));
          tokens.add(text.substring(previous, next));
          previous = end;
          end = next;
        }
        if (previous == start) {
          tokens.add(text.substring(start, end));
        }
      }
      start = end;
    }
    return tokens;
  }

  private static boolean isAsciiWordCharacter(int codePoint) {
    return codePoint >= 'A' && codePoint <= 'Z'
        || codePoint >= 'a' && codePoint <= 'z'
        || codePoint >= '0' && codePoint <= '9';
  }

  private static char asciiLowercase(int codePoint) {
    return (char) (codePoint >= 'A' && codePoint <= 'Z' ? codePoint + ('a' - 'A') : codePoint);
  }

  // Match zh_bigram_text in V20261218.3: unified ideograph and compatibility blocks.
  private static boolean isCjk(int codePoint) {
    return codePoint >= 0x3400 && codePoint <= 0x4DBF
        || codePoint >= 0x4E00 && codePoint <= 0x9FFF
        || codePoint >= 0xF900 && codePoint <= 0xFAFF
        || codePoint >= 0x20000 && codePoint <= 0x2A6DF
        || codePoint >= 0x2A700 && codePoint <= 0x2EBEF
        || codePoint >= 0x2EBF0 && codePoint <= 0x2EE5F
        || codePoint >= 0x2F800 && codePoint <= 0x2FA1F
        || codePoint >= 0x30000 && codePoint <= 0x3347F;
  }
}
