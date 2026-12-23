package com.videorec.support;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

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
