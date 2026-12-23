package com.videorec.web;

import com.videorec.data.InMemoryStore;
import com.videorec.domain.Video;
import com.videorec.support.NotFoundException;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Serves deterministic, locally generated SVG cover art so the demo has no external image
 * dependency. Only {@code /covers/<videoId>.svg} for an existing catalog video is valid.
 *
 * <p><b>中文学习说明：</b>封面不落盘、不依赖外网图床：对每个 video 用它的 id 选调色板、用标题/类目
 * 生成一张 SVG。因为是“按需生成”（函数式），同一 id 永远同图，也不需要预先准备 3,883 个文件。
 * 安全注意：视频标题来自数据集，拼进 SVG/XML 前必须 {@link #escape(String)}（否则 `&`/`<` 会破坏 XML，
 * 甚至注入脚本）；`shorten` 按 Unicode code point 截断（而不是 char），避免截断 emoji 代理对；
 * 路径参数用正则 `^(\d+)\.svg$` 严格限定文件名（拒绝 `../` 等），`Long.parseLong` 溢出/非数字走 404。
 * 只对目录中存在的 video 返回；Cache-Control 公共缓存 1 小时。`floorMod` 处理负数 id 的调色板下标
 * （正常不会出现，但避免 ArrayIndexOutOfBounds）。</p>
 */
@RestController
public class CoverController {

    private static final Pattern COVER_FILE = Pattern.compile("^(\\d+)\\.svg$");
    private static final String[][] PALETTES = {
            {"#1e3a8a", "#3b82f6", "#facc15"},
            {"#7c2d12", "#ea580c", "#fde68a"},
            {"#14532d", "#16a34a", "#bbf7d0"},
            {"#581c87", "#9333ea", "#f0abfc"},
            {"#164e63", "#0891b2", "#a5f3fc"},
            {"#7f1d1d", "#dc2626", "#fecaca"},
            {"#3f3f46", "#71717a", "#e4e4e7"},
            {"#713f12", "#ca8a04", "#fef08a"}
    };

    private final InMemoryStore store;

    public CoverController(InMemoryStore store) {
        this.store = store;
    }

    @GetMapping("/covers/{file}")
    public ResponseEntity<byte[]> cover(@PathVariable("file") String file) {
        // 只接受 "<数字>.svg"；其它文件名一律 404 COVER_NOT_FOUND（不泄露文件系统/目录信息）。
        Matcher matcher = COVER_FILE.matcher(file);
        if (!matcher.matches()) {
            throw new NotFoundException("COVER_NOT_FOUND", "No cover named '" + file + "'");
        }
        Video video;
        try {
            // 先匹配再 parse；超长数字 parseLong 会抛 NumberFormatException，也按“没有这张封面”处理。
            video = store.video(Long.parseLong(matcher.group(1)));
        } catch (NumberFormatException e) {
            throw new NotFoundException("COVER_NOT_FOUND", "No cover named '" + file + "'");
        }
        if (video == null) {
            // 目录里不存在的 id 返回 404；这里不按 available() 过滤——封面资源只要视频存在即可访问，
            // 封面可访问与否不代表推荐资格（是否可推由 RankingService/FallbackService 判断）。
            throw new NotFoundException("COVER_NOT_FOUND", "No cover named '" + file + "'");
        }
        byte[] svg = render(video).getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                // SVG 是 XML 文本；明确 charset 并允许公共缓存 1 小时（封面内容确定、不随用户变化）。
                .contentType(MediaType.parseMediaType("image/svg+xml;charset=UTF-8"))
                .cacheControl(CacheControl.maxAge(1, TimeUnit.HOURS).cachePublic())
                .body(svg);
    }

    private static String render(Video video) {
        // 调色板按下标取（floorMod 保证随机/负 id 安全）；标题/类目先截断再转义，避免 XML 注入与过长文本。
        String[] palette = PALETTES[(int) Math.floorMod(video.id(), PALETTES.length)];
        String title = shorten(video.title(), 16);
        String category = shorten(video.categoryName(), 8);
        String escapedTitle = escape(title);
        String escapedCategory = escape(category);
        return "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"480\" height=\"270\" viewBox=\"0 0 480 270\" role=\"img\" aria-label=\""
                + escapedTitle + "\">"
                + "<defs><linearGradient id=\"g" + video.id() + "\" x1=\"0\" y1=\"0\" x2=\"1\" y2=\"1\">"
                + "<stop offset=\"0\" stop-color=\"" + palette[0] + "\"/>"
                + "<stop offset=\"1\" stop-color=\"" + palette[1] + "\"/>"
                + "</linearGradient></defs>"
                + "<rect width=\"480\" height=\"270\" fill=\"url(#g" + video.id() + ")\"/>"
                + "<circle cx=\"410\" cy=\"46\" r=\"84\" fill=\"" + palette[2] + "\" fill-opacity=\"0.18\"/>"
                + "<circle cx=\"56\" cy=\"232\" r=\"58\" fill=\"" + palette[2] + "\" fill-opacity=\"0.14\"/>"
                + "<text x=\"28\" y=\"40\" fill=\"" + palette[2] + "\" font-family=\"Segoe UI, Arial, sans-serif\" "
                + "font-size=\"17\" font-weight=\"700\" letter-spacing=\"2\">VideoRec · " + escapedCategory + "</text>"
                + "<text x=\"28\" y=\"150\" fill=\"#ffffff\" font-family=\"Segoe UI, Arial, sans-serif\" "
                + "font-size=\"30\" font-weight=\"700\">" + escapedTitle + "</text>"
                + "<text x=\"28\" y=\"238\" fill=\"" + palette[2] + "\" font-family=\"Segoe UI, Arial, sans-serif\" "
                + "font-size=\"15\" opacity=\"0.9\"># " + video.id() + " · " + video.durationSec() + "s</text>"
                + "</svg>";
    }

    private static String shorten(String value, int maxCodePoints) {
        // 按 code point 计数：String.length() 是 UTF-16 code unit，emoji 会被算 2；用 codePointCount 才
        // 符合“最多 N 个字符”的直觉；截断位置也用 offsetByCodePoints，避免把代理对切成半个。
        if (value == null) {
            return "";
        }
        int codePoints = value.codePointCount(0, value.length());
        if (codePoints <= maxCodePoints) {
            return value;
        }
        int end = value.offsetByCodePoints(0, maxCodePoints - 1);
        return value.substring(0, end) + "…";
    }

    private static String escape(String value) {
        // XML 文本/属性转义五字符；顺序很重要：& 必须最先替换（否则后面替换产生的 & 会被再转义成 &amp;）。
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }
}
