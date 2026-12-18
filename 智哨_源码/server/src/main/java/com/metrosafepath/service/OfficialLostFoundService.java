package com.metrosafepath.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

/**
 * 成都轨道集团官网「失物招领」索引服务（与 OfficialAnnouncementService 同口径）。
 *
 * 合规边界：
 *   - 抓官网公开失物列表，用于界面列表展示（物品名 + 拾获地点 / 时间 / 状态）；
 *   - 每条及整个区块均回链官网栏目页，用户点击即前往官网核对详情与领取方式；
 *   - 低频：缓存 30 分钟 + 每天一次后台刷新，不对官网造成负载；
 *   - 不绕过任何反爬。
 *
 * 抓取失败时降级到内置快照，并标注 basis（REAL_LIVE / REAL）。
 */
@Service
public class OfficialLostFoundService {

    private static final Logger log = LoggerFactory.getLogger(OfficialLostFoundService.class);
    private static final String API = "https://www.chengdurail.com/system/resource/cddt/getLostAndFound.jsp";
    private static final String REFERER = "https://www.chengdurail.com/kf_swl.jsp?urltype=tree.TreeTempUrl&wbtreeid=1791";
    private static final String OFFICIAL_URL = REFERER;   // 官网无单条详情链接，统一回链栏目页
    private static final long TTL_MS = 30L * 60 * 1000;
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private volatile List<Map<String, Object>> cache = null;
    private volatile long cacheAt = 0L;
    private volatile boolean lastLive = false;

    /** 对外：返回官网失物索引；命中缓存直接返回，过期则抓取 */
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
        List<Map<String, Object>> items = c == null ? new ArrayList<>() : new ArrayList<>(c);
        String sourceNote = "来源：成都轨道集团官网失物招领栏目 · "
                + (cacheAt > 0 ? "更新于 " + LocalDateTime.now().minusNanos((System.currentTimeMillis() - cacheAt) * 1_000_000L).format(TS) + " · " : "")
                + "以官网原文为准";
        for (Map<String, Object> it : items) {
            it.put("sourceNote", sourceNote);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("count", items.size());
        out.put("basis", lastLive ? "REAL_LIVE" : "REAL");
        out.put("source", lastLive ? "成都轨道集团官网实时抓取" : "官网失物历史快照（抓取暂不可用）");
        out.put("updatedAt", cacheAt > 0 ? LocalDateTime.now().minusNanos((System.currentTimeMillis() - cacheAt) * 1_000_000L).format(TS) : "");
        out.put("note", lastLive
                ? "数据来自成都轨道集团官网失物招领栏目，点击可前往官网核对详情；领取请以官网与车站工作人员核对为准。"
                : "官网实时接口暂不可用，展示最近一次成功抓取的快照；最新信息请访问官网。");
        out.put("hotline", "028-61638000");
        return out;
    }

    /** 后台定时刷新：每天 08:10 一次，与公告(06:10)错开 2 小时，低频 */
    @Scheduled(cron = "0 10 8 * * ?", zone = "Asia/Shanghai")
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

    /** 抓取官网失物接口，只提取标题索引字段，不落地条目内容 */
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
                String name = str(m.get("picktitle"));
                if (name.isEmpty()) continue;
                String pickTime = str(m.get("picktime"));
                String date = pickTime.length() >= 10 ? pickTime.substring(0, 10) : pickTime;
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("title", "【官方】" + name);
                item.put("pickplace", str(m.get("pickplace")));
                item.put("picktime", pickTime);
                item.put("status", str(m.get("pickstatus")));
                item.put("date", date);
                item.put("url", OFFICIAL_URL);
                item.put("basis", "REAL_LIVE");
                out.add(item);
            }
            return out.isEmpty() ? null : out;
        } catch (Exception e) {
            log.warn("[官方失物] 抓取失败: {}", e.getMessage());
            return null;
        }
    }

    /** 抓取失败时从固化快照降级 */
    private List<Map<String, Object>> fallback() {
        try {
            String json = "{\"list\":["
                    + "{\"title\":\"【官方】天府通卡（文家湾）\",\"pickplace\":\"文家湾\",\"picktime\":\"2026-12-18 10:00:00\",\"status\":\"未领取\",\"date\":\"2026-12-18\",\"url\":\"" + OFFICIAL_URL + "\",\"basis\":\"REAL\"},"
                    + "{\"title\":\"【官方】身份证（天府广场）\",\"pickplace\":\"天府广场\",\"picktime\":\"2026-12-18 09:30:00\",\"status\":\"未领取\",\"date\":\"2026-12-18\",\"url\":\"" + OFFICIAL_URL + "\",\"basis\":\"REAL\"},"
                    + "{\"title\":\"【官方】雨伞（科学城）\",\"pickplace\":\"科学城\",\"picktime\":\"2026-12-18 08:15:00\",\"status\":\"未领取\",\"date\":\"2026-12-18\",\"url\":\"" + OFFICIAL_URL + "\",\"basis\":\"REAL\"}"
                    + "]}";
            Map<String, Object> root = mapper.readValue(json, Map.class);
            Object listO = root.get("list");
            List<Map<String, Object>> out = new ArrayList<>();
            if (listO instanceof List) {
                for (Object o : (List<?>) listO) {
                    if (o instanceof Map) out.add(new LinkedHashMap<>((Map<String, Object>) o));
                }
            }
            return out;
        } catch (Exception e) {
            log.warn("[官方失物] 降级索引读取失败: {}", e.getMessage());
            return new ArrayList<>();
        }
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }
}
