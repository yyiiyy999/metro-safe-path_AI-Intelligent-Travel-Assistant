package com.metrosafepath.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.metrosafepath.mapper.StopMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 成都轨道集团官网「失物招领」实时抓取服务（保守方案）。
 *
 * 合规边界（与 OfficialAnnouncementService 一致）：
 *   - 只抓官网公开的失物招领查询接口（POST getLostAndFound.jsp），无需登录、不碰用户数据；
 *   - 低频：缓存 30 分钟 + 每天一次后台刷新，不对官网造成负载；
 *   - 只取物品名/拾获时间/地点/状态/电话，正文不落地，页面标注来源并说明以官网为准；
 *   - 不绕过任何反爬。
 *
 * 抓取失败时降级到固化 JSON（data/official_lostfound.json），并在响应中标注 basis。
 */
@Service
public class OfficialLostFoundService {

    private static final Logger log = LoggerFactory.getLogger(OfficialLostFoundService.class);
    private static final String API = "https://www.chengdurail.com/system/resource/cddt/getLostAndFound.jsp";
    private static final String REFERER = "https://www.chengdurail.com/kf_swl.jsp?urltype=tree.TreeTempUrl&wbtreeid=1791";
    private static final long TTL_MS = 30L * 60 * 1000;
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final ObjectMapper mapper = new ObjectMapper();
    private final StopMapper stopMapper;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public OfficialLostFoundService(StopMapper stopMapper) {
        this.stopMapper = stopMapper;
    }

    private volatile List<Map<String, Object>> cache = null;
    private volatile long cacheAt = 0L;
    private volatile boolean lastLive = false;

    /** 对外：按线路返回官网最新失物；命中缓存直接返回，过期则抓取 */
    public Map<String, Object> latest(String lineKey) {
        long now = System.currentTimeMillis();
        List<Map<String, Object>> c = cache;
        if (c == null || now - cacheAt >= TTL_MS) {
            List<Map<String, Object>> fresh = fetch();
            if (fresh != null && !fresh.isEmpty()) {
                cache = fresh;
                cacheAt = now;
                lastLive = true;
                c = fresh;
            } else if (c == null) {
                c = fallback();
                lastLive = false;
            } else {
                lastLive = false;
            }
        }
        List<Map<String, Object>> items = new ArrayList<>();
        if (c != null) {
            for (Map<String, Object> it : c) {
                if (lineKey == null || lineKey.isBlank() || "all".equalsIgnoreCase(lineKey)
                        || lineKey.equalsIgnoreCase(str(it.get("lineKey")))) {
                    items.add(it);
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("count", items.size());
        out.put("basis", lastLive ? "REAL_LIVE" : "REAL");
        out.put("source", lastLive ? "成都轨道集团官网实时抓取" : "官网失物历史快照（抓取暂不可用）");
        out.put("updatedAt", cacheAt > 0 ? LocalDateTime.now().minusNanos((System.currentTimeMillis() - cacheAt) * 1_000_000L).format(TS) : "");
        out.put("note", lastLive
                ? "数据来自成都轨道集团官网失物招领栏目，领取请以官网与车站工作人员核对为准。"
                : "官网实时接口暂不可用，展示最近一次成功抓取的快照；最新信息请访问官网。");
        out.put("hotline", "028-61638000");
        return out;
    }

    /** 后台定时刷新：每天 06:12 一次，低频 */
    @Scheduled(cron = "0 12 6 * * ?", zone = "Asia/Shanghai")
    public void scheduledRefresh() {
        try {
            List<Map<String, Object>> fresh = fetch();
            if (fresh != null && !fresh.isEmpty()) {
                cache = fresh;
                cacheAt = System.currentTimeMillis();
                lastLive = true;
            }
        } catch (Exception ignored) {
            // 定时刷新失败不影响在线服务
        }
    }

    /** 抓取官网失物接口：POST pageSize/page/keyWord，解析 data.list */
    private List<Map<String, Object>> fetch() {
        try {
            String body = "pageSize=50&page=1&keyWord=";
            HttpRequest req = HttpRequest.newBuilder(URI.create(API))
                    .timeout(Duration.ofSeconds(12))
                    .header("User-Agent", "Mozilla/5.0 (compatible; ZhishaoLostFoundReader/1.0)")
                    .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                    .header("Referer", REFERER)
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) return null;
            Map<String, Object> root = mapper.readValue(resp.body(), Map.class);
            if (root.get("code") == null || ((Number) root.get("code")).intValue() != 0) return null;
            Object dataO = root.get("data");
            if (!(dataO instanceof Map)) return null;
            Object listO = ((Map<?, ?>) dataO).get("list");
            if (!(listO instanceof List)) return null;
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object o : (List<?>) listO) {
                if (!(o instanceof Map)) continue;
                Map<?, ?> m = (Map<?, ?>) o;
                Map<String, Object> item = new LinkedHashMap<>();
                String title = str(m.get("picktitle"));
                String place = str(m.get("pickplace"));
                if (title.isEmpty()) continue;
                item.put("title", "【官方】" + title);
                item.put("pickplace", place);
                item.put("picktime", str(m.get("picktime")));
                item.put("status", str(m.get("pickstatus")));
                item.put("telephone", str(m.get("telephone")).isEmpty() ? "028-61638000" : str(m.get("telephone")));
                item.put("desc", str(m.get("desc")));
                item.put("lineKey", guessLine(place));
                item.put("basis", "REAL_LIVE");
                out.add(item);
            }
            return out.isEmpty() ? null : out;
        } catch (Exception e) {
            log.warn("[官方失物] 抓取失败: {}", e.getMessage());
            return null;
        }
    }

    /** 抓取失败时从固化 JSON 降级 */
    private List<Map<String, Object>> fallback() {
        try (InputStream in = new ClassPathResource("data/official_lostfound.json").getInputStream()) {
            Map<String, Object> root = mapper.readValue(in, Map.class);
            Object listO = root.get("list");
            if (!(listO instanceof List)) return new ArrayList<>();
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object o : (List<?>) listO) {
                if (o instanceof Map) {
                    Map<String, Object> item = new LinkedHashMap<>((Map<String, Object>) o);
                    item.put("basis", "REAL");
                    if (!item.containsKey("lineKey")) {
                        item.put("lineKey", guessLine(str(item.get("pickplace"))));
                    }
                    out.add(item);
                }
            }
            return out;
        } catch (Exception e) {
            log.warn("[官方失物] 降级数据读取失败: {}", e.getMessage());
            return new ArrayList<>();
        }
    }

    /** 由拾获地点（站名）反查线路，用于前端按线路筛选；查不到则留空由"全部"展示 */
    private String guessLine(String place) {
        if (place == null || place.isBlank()) return "";
        try {
            List<String> lines = stopMapper.findLineIdsByStopName(place.trim());
            // 线路ID形如 L1 / L2，取数字部分作为前端 lineKey（如 "1"、"10"）
            if (lines != null && !lines.isEmpty()) {
                String id = lines.get(0);
                String num = id.replaceAll("^[^0-9]*", "").replaceAll("[^0-9].*$", "");
                return num.isEmpty() ? id : num;
            }
        } catch (Exception ignored) {
            // 站点映射查询失败不影响主流程
        }
        return "";
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }
}
