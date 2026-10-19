package com.example.research.tool;

import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 二开工具：URL 规范化 + 标题归一化做证据去重。
 * 同站同 query、同标题前缀视为重复。
 */
@Component
public class SourceDeduplicationTool {

    private static final Pattern TRACKING_PARAMS = Pattern.compile(
            "^(utm_|fbclid|gclid|mc_|_hs|ref|igshid)");
    private static final Set<String> DEFAULT_NOISE_PARAMS = Set.of(
            "from", "source", "spm", "share_source"
    );

    public boolean isDuplicate(String urlA, String titleA, String urlB, String titleB) {
        String normalizedA = normalizeUrl(urlA);
        String normalizedB = normalizeUrl(urlB);
        if (normalizedA.equals(normalizedB)) return true;

        // 标题前缀 30 字相同视为重复
        String t1 = normalizeTitle(titleA);
        String t2 = normalizeTitle(titleB);
        if (t1.length() > 10 && t2.length() > 10 &&
                t1.substring(0, Math.min(30, t1.length()))
                        .equals(t2.substring(0, Math.min(30, t2.length())))) {
            return true;
        }
        return false;
    }

    public <T> List<T> deduplicate(List<T> items,
                                   java.util.function.Function<T, String> urlGetter,
                                   java.util.function.Function<T, String> titleGetter,
                                   java.util.function.BiFunction<T, T, T> mergeFn) {
        Set<String> seenUrls = new HashSet<>();
        List<T> result = new java.util.ArrayList<>();
        for (T item : items) {
            String normUrl = normalizeUrl(urlGetter.apply(item));
            if (seenUrls.add(normUrl)) {
                result.add(item);
            } else {
                // 同 URL：尝试合并
                T existing = result.stream()
                        .filter(r -> normalizeUrl(urlGetter.apply(r)).equals(normUrl))
                        .findFirst().orElse(null);
                if (existing != null) {
                    int idx = result.indexOf(existing);
                    result.set(idx, mergeFn.apply(existing, item));
                }
            }
        }
        return result;
    }

    public String normalizeUrl(String url) {
        if (url == null) return "";
        try {
            URI uri = URI.create(url.trim());
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase()
                    .replaceFirst("^www\\.", "");
            String path = uri.getPath() == null ? "" : uri.getPath()
                    .replaceAll("/$", "").toLowerCase();

            if (uri.getQuery() == null) {
                return host + path;
            }
            StringBuilder cleanQuery = new StringBuilder();
            String[] pairs = uri.getQuery().split("&");
            for (String p : pairs) {
                String[] kv = p.split("=", 2);
                if (kv.length < 1) continue;
                String k = URLDecoder.decode(kv[0], StandardCharsets.UTF_8);
                if (TRACKING_PARAMS.matcher(k).find() || DEFAULT_NOISE_PARAMS.contains(k)) {
                    continue;
                }
                if (cleanQuery.length() > 0) cleanQuery.append("&");
                cleanQuery.append(k);
                if (kv.length > 1) {
                    String v = URLDecoder.decode(kv[1], StandardCharsets.UTF_8);
                    cleanQuery.append("=").append(v);
                }
            }
            return host + path + (cleanQuery.length() > 0 ? "?" + cleanQuery : "");
        } catch (Exception e) {
            return url.toLowerCase();
        }
    }

    public String normalizeTitle(String title) {
        if (title == null) return "";
        return title.replaceAll("[\\s\\-_　|—]+", " ")
                .replaceAll("[\\[\\]【】()()]", "")
                .trim().toLowerCase();
    }
}
