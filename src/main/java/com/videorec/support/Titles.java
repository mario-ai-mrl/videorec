package com.videorec.support;

import java.util.Locale;

/**
 * Shared title normalisation used by rerank dedupe and hot fallback dedupe.
 *
 * <p><b>中文学习说明：</b>重排和兜底都要判“标题重复”，规则必须一致，所以抽成这一个工具类。
 * 规范化 = 去首尾空白 → 转小写 → 把连续空白折叠成一个空格。用 {@link Locale#ROOT} 而不是默认
 * locale，避免土耳其语等环境下 {@code I} 的小写规则不同导致结果随机器变化。注意这里是“宽松相等”，
 * 不处理标点/同义词/续集编号——真实系统可能需要更复杂的去重策略。</p>
 */
public final class Titles {

    private Titles() {
    }

    public static String normalize(String title) {
        if (title == null) {
            // null 标题归为空串：调用方可用 Set.add 的布尔结果直接去重，不必到处判空。
            return "";
        }
        // \\s+ 匹配任意连续空白（含全角空格之外的常见空白）；替换成单个普通空格后比较。
        return title.trim().toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
    }
}
