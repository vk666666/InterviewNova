package interview.guide.modules.knowledgebase.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ZhBigramTokenizerTest {

  @Test
  @DisplayName("按顺序保留 ASCII 词、中文相邻二元组、单字和重复词")
  void tokenizesMixedText() {
    assertThat(ZhBigramTokenizer.tokenize("Java25并发编程 Redis_7 中 aa aa 中文中文"))
        .containsExactly("java25", "并发", "发编", "编程", "redis", "7", "中", "aa", "aa",
            "中文", "文中", "中文");
  }

  @Test
  @DisplayName("扩展汉字按码点切分，非 ASCII 字母和全角字母作为边界")
  void tokenizesSupplementaryIdeographsWithoutNormalization() {
    assertThat(ZhBigramTokenizer.tokenize("AİBＡCéD😀𠀀中𰀀、丽"))
        .containsExactly("a", "b", "c", "d", "𠀀中", "中𰀀", "丽");
  }

  @Test
  @DisplayName("空值和纯分隔符没有 token")
  void returnsNoTokensForEmptyInput() {
    assertThat(ZhBigramTokenizer.tokenize(null)).isEmpty();
    assertThat(ZhBigramTokenizer.tokenize("")).isEmpty();
    assertThat(ZhBigramTokenizer.tokenize(" Ａ😀、_\n' | & ")).isEmpty();
  }
}
