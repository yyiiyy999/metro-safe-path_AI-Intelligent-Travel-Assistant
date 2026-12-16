package com.metrosafepath.service;

import com.fasterxml.jackson.databind.ObjectMapper;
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
}
