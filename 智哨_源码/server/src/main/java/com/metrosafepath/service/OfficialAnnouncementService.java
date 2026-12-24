package com.metrosafepath.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 成都轨道集团官网公告抓取服务（保守方案）。
 *
 * 合规边界：
 *   - 只抓公开的新闻中心首页（xwzx.htm）的「轨道动态」板块，无需登录、不碰用户数据；
 *   - 低频：缓存 30 分钟 + 每天一次后台刷新，不对官网造成负载；
 *   - 只取标题 / 日期 / 链接，正文不落地，页面上标注来源并链回官网原文；
 *   - 不绕过任何反爬（无验证码破解、无伪造签名）。
 *
 * 抓取失败时返回 empty，由 StationInfoService.announcements() 降级到固化 JSON。
 */
@Service
public class OfficialAnnouncementService {

    private static final String HOME = "https://www.chengdurail.com/xwzx.htm";
    private static final String BASE = "https://www.chengdurail.com/";
    private static final long TTL_MS = 30L * 60 * 1000; // 30 分钟缓存
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    // href="info/1151/ID.htm" ... <time><span>date</span></time> ... <h4...><span>title</span>
    private static final Pattern ITEM = Pattern.compile(
            "href=\"(info/1151/\\d+\\.htm)\"[\\s\\S]{0,500}?<time><span>([^<]+)</span></time>[\\s\\S]{0,300}?<h4[^>]*><span[^>]*>([^<]+)</span>",
            Pattern.DOTALL);

    private volatile List<Map<String, Object>> cache = null;
    private volatile long cacheAt = 0L;

    /** 对外：返回官网最新公告；命中缓存直接返回，过期则抓取 */
    public List<Map<String, Object>> current() {
        long now = System.currentTimeMillis();
        List<Map<String, Object>> c = cache;
        if (c != null && now - cacheAt < TTL_MS) return c;
        List<Map<String, Object>> fresh = fetch();
        if (fresh != null && !fresh.isEmpty()) {
            cache = fresh;
            cacheAt = now;
            return fresh;
        }
        return c; // 抓取失败，返回旧缓存（哪怕已过期）由上层决定是否降级
    }

    /** 后台定时刷新：每天 06:10 一次，低频，避免给官网压力 */
    @Scheduled(cron = "0 10 6 * * ?", zone = "Asia/Shanghai")
    public void scheduledRefresh() {
        try {
            List<Map<String, Object>> fresh = fetch();
            if (fresh != null && !fresh.isEmpty()) {
                cache = fresh;
                cacheAt = System.currentTimeMillis();
            }
        } catch (Exception ignored) { /* 定时刷新失败不影响在线服务 */ }
    }

    private List<Map<String, Object>> fetch() {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(HOME))
                    .timeout(Duration.ofSeconds(12))
                    .header("User-Agent", "Mozilla/5.0 (compatible; ZhishaoAnnouncementReader/1.0)")
                    .header("Accept", "text/html,charset=UTF-8")
                    .GET().build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) return null;
            String html = resp.body();
            if (html == null || html.length() < 2000) return null;

            Matcher m = ITEM.matcher(html);
            List<Map<String, Object>> out = new ArrayList<>();
            while (m.find() && out.size() < 12) {
                String href = m.group(1).trim();
                String date = m.group(2).trim();
                String title = m.group(3).trim();
                if (title.isEmpty() || date.isEmpty()) continue;
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("type", classify(title));
                item.put("title", title);
                item.put("date", date);
                item.put("summary", "官网最新发布，点击“查看官网原文”核对全文。");
                item.put("url", href.startsWith("http") ? href : BASE + href.replaceFirst("^/+", ""));
                item.put("basis", "REAL_LIVE");
                out.add(item);
            }
            return out.isEmpty() ? null : out;
        } catch (Exception e) {
            return null;
        }
    }

    private String classify(String title) {
        if (title.contains("调整") || title.contains("暂停") || title.contains("恢复")) return "运营调整";
        if (title.contains("开通") || title.contains("贯通")) return "新线开通";
        if (title.contains("客流") || title.contains("人次") || title.contains("延时")) return "运营信息";
        return "官方消息";
    }

    /** 缓存更新时间，供前端标注 */
    public String cacheTime() {
        long t = cacheAt;
        return t == 0 ? "" : LocalDateTime.now().minusNanos((System.currentTimeMillis() - t) * 1_000_000L).format(TS);
    }

    // ================================================================
    //  运营事件 overlay：把"实时延误源"降级为"官网公告标题解析"
    // ================================================================

    private static final Pattern LINE_IN_TITLE = Pattern.compile("(\\d+)\\s*号线|S\\d+线");
    private static final Pattern MINUTE_IN_TITLE = Pattern.compile("(\\d+)\\s*分钟|延时\\s*(\\d+)");

    /**
     * 从公告标题解析运营事件（延时/加开/停运/临时调整等）。
     * 不伪造实时数据：只能解析出"事件类型 / 涉及的线路（若有）/ 延长时间（若有）"，
     * 全部标注 basis=ANNOUNCEMENT，结论以官网原文为准。
     */
    public List<Map<String, Object>> events() {
        List<Map<String, Object>> out = new ArrayList<>();
        List<Map<String, Object>> items = current();
        if (items == null) {
            items = List.of();
        }
        appendEvents(out, items);
        // 实时抓取未命中运营事件（官网首页多为非运营类动态）时，回看近期固化公告兜底
        if (out.isEmpty()) {
            appendEvents(out, fallbackAnnouncements());
        }
        return out;
    }

    private void appendEvents(List<Map<String, Object>> out, List<Map<String, Object>> items) {
        for (Map<String, Object> it : items) {
            String title = String.valueOf(it.getOrDefault("title", ""));
            String summary = String.valueOf(it.getOrDefault("summary", ""));
            // 先按标题判型；标题无运营关键词时再落到摘要（如"延时列车"常在摘要里）
            Map<String, Object> p = parseEvent(title);
            if (p == null) {
                p = parseEvent(summary);
            }
            if (p == null) {
                continue;   // 与运营事件无关（如纯宣传）不进入 overlay
            }
            Map<String, Object> e = new LinkedHashMap<>(p);
            e.put("title", title);
            e.put("date", it.getOrDefault("date", ""));
            e.put("url", it.getOrDefault("url", ""));
            e.put("basis", "ANNOUNCEMENT");
            out.add(e);
        }
    }

    /** 固化 JSON 兜底（官网不可达时仍可解析运营事件） */
    private List<Map<String, Object>> fallbackAnnouncements() {
        try {
            ObjectMapper om = new ObjectMapper();
            ClassPathResource res = new ClassPathResource("data/official_announcements.json");
            Object items = om.readValue(res.getInputStream(), Map.class).get("announcements");
            if (items instanceof List) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> list = (List<Map<String, Object>>) items;
                return list;
            }
        } catch (Exception ignored) {
        }
        return List.of();
    }

    /**
     * 取与某条线路相关的运营事件（未标线路的事件视为全网相关）。
     * 无相关事件返回 null，不输出空壳。
     */
    public Map<String, Object> overlayFor(String lineNum) {
        List<Map<String, Object>> evs = events();
        Map<String, Object> lineSpecific = null;
        Map<String, Object> lineAgnostic = null;
        for (Map<String, Object> e : evs) {
            String line = str(e.get("line"));
            if (!line.isEmpty()) {
                if (lineNum != null && line.equals(lineNum)
                        && (lineSpecific == null || eventRank(e) < eventRank(lineSpecific))) {
                    lineSpecific = e;
                }
            } else if (lineAgnostic == null || eventRank(e) < eventRank(lineAgnostic)) {
                lineAgnostic = e;
            }
        }
        // 查询线路有专属事件时优先，否则用全网事件兜底
        Map<String, Object> best = lineSpecific != null ? lineSpecific : lineAgnostic;
        if (best == null) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("active", true);
        out.put("eventType", best.get("eventType"));
        out.put("line", best.get("line"));
        out.put("minutes", best.get("minutes"));
        out.put("title", best.get("title"));
        out.put("date", best.get("date"));
        out.put("basis", "ANNOUNCEMENT");
        out.put("note", overlayNote(best));
        return out;
    }

    /** 从标题解析一条运营事件；与运营事件无关返回 null（包内可见，便于单测） */
    static Map<String, Object> parseEvent(String title) {
        String type = eventTypeOf(title);
        if (type == null) {
            return null;
        }
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("eventType", type);
        e.put("line", extractLine(title));
        e.put("minutes", extractMinutes(title));
        return e;
    }

    static String eventTypeOf(String title) {
        if (containsAny(title, "停运", "暂停", "取消")) return "SUSPEND";
        if (containsAny(title, "恢复")) return "RESUME";
        if (containsAny(title, "延时", "延长", "加开")) return "DELAY_EXTEND";
        if (containsAny(title, "调整", "临时")) return "TEMP_ADJUST";
        return null;
    }

    static String extractLine(String title) {
        Matcher m = LINE_IN_TITLE.matcher(title);
        return m.find() ? m.group().replaceAll("\\s", "") : null;
    }

    static Integer extractMinutes(String title) {
        Matcher m = MINUTE_IN_TITLE.matcher(title);
        if (!m.find()) {
            return null;
        }
        String g = m.group(1) != null ? m.group(1) : m.group(2);
        try {
            return Integer.parseInt(g);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 事件严重度排序：停运最重、临时调整次之、延时加开再次、恢复最轻 */
    private static int eventRank(Map<String, Object> e) {
        switch (String.valueOf(e.get("eventType"))) {
            case "SUSPEND": return 0;
            case "TEMP_ADJUST": return 1;
            case "DELAY_EXTEND": return 2;
            default: return 3;   // RESUME
        }
    }

    private static String overlayNote(Map<String, Object> e) {
        String type = String.valueOf(e.get("eventType"));
        String line = str(e.get("line"));
        Integer minutes = e.get("minutes") instanceof Number n ? n.intValue() : null;
        switch (type) {
            case "SUSPEND":
                return "官网公告显示" + (line.isEmpty() ? "部分线路" : line) + "有停运/暂停，请以车站公告为准。";
            case "RESUME":
                return "官网公告显示" + (line.isEmpty() ? "相关线路" : line) + "恢复运营。";
            case "TEMP_ADJUST":
                return "官网公告显示" + (line.isEmpty() ? "相关线路" : line) + "有临时调整，末班时刻可能变化。";
            default:
                return "官网公告显示" + (line.isEmpty() ? "相关线路" : line) + "延时/加开"
                        + (minutes != null ? "约 " + minutes + " 分钟" : "")
                        + "，末班车可能晚于时刻表。";
        }
    }

    private static boolean containsAny(String s, String... keys) {
        for (String k : keys) {
            if (s.contains(k)) {
                return true;
            }
        }
        return false;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }
}
