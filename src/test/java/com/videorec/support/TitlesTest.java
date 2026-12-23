package com.videorec.support;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 标题归一化的三个边界：null、大小写/首尾空白/制表换行、中文标题里的多余空格。
 *
 * <p>中文学习说明：这是最小的“表驱动”单元测试示例。归一化规则被
 * {@link com.videorec.ranking.RerankService} 用来做“同片异名”去重，所以这里只要改规则，
 * 就可能同时影响重排结果；改 {@code Titles.normalize} 时先跑它。</p>
 */
class TitlesTest {

    @Test
    void nullTitleNormalisesToEmptyString() {
        assertThat(Titles.normalize(null)).isEmpty();
    }

    @Test
    void trimsLowercasesAndCollapsesWhitespace() {
        assertThat(Titles.normalize("  Hello   WORLD\t ")).isEqualTo("hello world");
        assertThat(Titles.normalize("A\n B\t\tC")).isEqualTo("a b c");
    }

    @Test
    void chineseTitlesWithDifferentSpacingNormaliseToTheSameKey() {
        assertThat(Titles.normalize("深空  回声")).isEqualTo(Titles.normalize(" 深空 回声 ")).isEqualTo("深空 回声");
    }
}
