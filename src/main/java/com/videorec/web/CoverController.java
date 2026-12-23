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
        Matcher matcher = COVER_FILE.matcher(file);
        if (!matcher.matches()) {
            throw new NotFoundException("COVER_NOT_FOUND", "No cover named '" + file + "'");
        }
        Video video;
        try {
            video = store.video(Long.parseLong(matcher.group(1)));
        } catch (NumberFormatException e) {
            throw new NotFoundException("COVER_NOT_FOUND", "No cover named '" + file + "'");
        }
        if (video == null) {
            throw new NotFoundException("COVER_NOT_FOUND", "No cover named '" + file + "'");
        }
        byte[] svg = render(video).getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("image/svg+xml;charset=UTF-8"))
                .cacheControl(CacheControl.maxAge(1, TimeUnit.HOURS).cachePublic())
                .body(svg);
    }

    private static String render(Video video) {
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
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }
}
