package com.metrosafepath.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 高德真实票价服务（Web 服务 API，需 Key）
 *
 * 链路（两步，均带缓存以节省配额）：
 *  1) 地理编码：站名 → 经纬度  /v3/geocode/geo
 *  2) 公交路径规划：起终点经纬度 → 真实票价/里程  /v3/direction/transit/integrated
 *
 * 配置：metro.amap.key（Web 服务类型 Key），未配置或调用失败时由调用方降级到 ESTIMATED。
 * 返回 basis=REAL、source=AMAP，票价来自高德实时公交数据。
 */
@Service
public class AmapFareService {

    private static final String GEO = "https://restapi.amap.com/v3/geocode/geo";
    private static final String TRANSIT = "https://restapi.amap.com/v3/direction/transit/integrated";
    private static final String CITY = "成都";
    private static final String CITYCODE = "510100";
    private static final long TTL_MS = 24L * 60 * 60 * 1000; // 站点位置一天、票价一天

    /** Web 服务 Key，未配置（空）时 isEnabled()=false */
    @Value("${metro.amap.key:}")
    private String key;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4)).build();
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, CacheEntry> geoCache = new ConcurrentHashMap<>();
    private final Map<String, CacheEntry> fareCache = new ConcurrentHashMap<>();

    public boolean isEnabled() {
        return key != null && !key.isBlank();
    }

    /** 对外：查询真实票价；不可用返回 empty */
    public Optional<Map<String, Object>> query(String from, String to) {
        if (!isEnabled()) return Optional.empty();
        try {
            String ck = from + ">" + to;
            CacheEntry hit = fareCache.get(ck);
            if (hit != null && !hit.expired()) return Optional.of(new LinkedHashMap<>(hit.data));

            String fromLoc = geocode(from);
            String toLoc = geocode(to);
            Map<String, Object> result = transit(fromLoc, toLoc, from, to);
            fareCache.put(ck, new CacheEntry(result));
            return Optional.of(new LinkedHashMap<>(result));
        } catch (Exception e) {
            return Optional.empty(); // 交由调用方降级
        }
    }

    /** 站名 → 经纬度（lon,lat） */
    private String geocode(String station) throws Exception {
        CacheEntry hit = geoCache.get(station);
        if (hit != null && !hit.expired()) return (String) hit.data.get("location");

        String url = GEO + "?key=" + enc(key)
                + "&address=" + enc("成都地铁" + station + "站")
                + "&city=" + enc(CITY);
        JsonNode root = mapper.readTree(get(url));
        if (root.path("status").asInt() != 1) throw new IllegalStateException("geocode status=" + root.path("info").asText());
        JsonNode geocodes = root.path("geocodes");
        if (!geocodes.isArray() || geocodes.size() == 0) throw new IllegalStateException("geocode 无结果");
        String location = geocodes.get(0).path("location").asText();
        if (location == null || !location.contains(",")) throw new IllegalStateException("geocode 无坐标");

        Map<String, Object> c = new LinkedHashMap<>();
        c.put("location", location);
        geoCache.put(station, new CacheEntry(c));
        return location;
    }

    /** 经纬度 → 真实票价/里程；取「地铁优先」方案中票价最低的 */
    private Map<String, Object> transit(String fromLoc, String toLoc, String from, String to) throws Exception {
        String url = TRANSIT + "?key=" + enc(key)
                + "&origin=" + enc(fromLoc) + "&destination=" + enc(toLoc)
                + "&city=" + enc(CITYCODE) + "&strategy=1"; // strategy=1 最经济
        JsonNode root = mapper.readTree(get(url));
        if (root.path("status").asInt() != 1) throw new IllegalStateException("transit status=" + root.path("info").asText());
        JsonNode route = root.path("route");
        JsonNode transits = route.path("transits");
        if (!transits.isArray() || transits.size() == 0) throw new IllegalStateException("transit 无方案");

        // 高德真实返回结构（2026 实测）：
        //   transits[i].cost       —— 字符串，单位「元」（如 "2.0"）
        //   transits[i].distance   —— 字符串，单位「米」（顶层，非 cost 内）
        //   transits[i].duration   —— 字符串，单位「秒」（顶层）
        //   transits[i].segments[].bus.buslines[] —— 线路数组，每条含 type="地铁线路"/"普通公交线路"、name
        // 选「纯地铁方案」中票价最低的；没有纯地铁方案则退回含地铁的最低价方案；再不行用首个。
        JsonNode best = null;
        int bestFeeFen = Integer.MAX_VALUE;
        boolean bestPureMetro = false;
        for (JsonNode t : transits) {
            int yuan = parseYuanToFen(t.path("cost").asText(""));
            if (yuan <= 0) continue;
            boolean pure = isPureMetro(t);
            boolean hasMetro = pure || hasMetro(t);
            if (!hasMetro) continue;
            // 纯地铁优先；同为纯地铁（或同为含地铁）时取票价最低
            if ((pure && !bestPureMetro) || (pure == bestPureMetro && yuan < bestFeeFen)) {
                bestFeeFen = yuan;
                best = t;
                bestPureMetro = pure;
            }
        }
        if (best == null) best = transits.get(0); // 兜底

        int fee = Math.max(1, (int) Math.ceil(bestFeeFen / 100.0));
        if (best == transits.get(0) && bestFeeFen == Integer.MAX_VALUE) {
            // 兜底方案也要算票价
            fee = Math.max(1, (int) Math.ceil(parseYuanToFen(best.path("cost").asText("")) / 100.0));
        }
        double distanceM = parseDouble(best.path("distance").asText(""));
        double km = distanceM > 0 ? Math.round(distanceM / 100.0) / 10.0 : 0;
        long durationSec = parseLong(best.path("duration").asText(""));
        int durationMin = durationSec > 0 ? (int) Math.round(durationSec / 60.0) : 0;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("fee", fee);
        out.put("km", km > 0 ? km : null);
        out.put("durationMin", durationMin > 0 ? durationMin : null);
        out.put("viaStation", extractTransferName(best));
        out.put("basis", "REAL");
        out.put("source", "AMAP");
        out.put("note", "票价与里程来自高德地图实时公交路径规划（优先纯地铁方案），实际以闸机扣费为准。");
        return out;
    }

    /** "2.0"（元）→ 200（分） */
    private static int parseYuanToFen(String s) {
        double yuan = parseDouble(s);
        return yuan > 0 ? (int) Math.round(yuan * 100) : 0;
    }

    private static double parseDouble(String s) {
        if (s == null || s.isBlank()) return 0;
        try { return Double.parseDouble(s.trim()); } catch (Exception e) { return 0; }
    }

    private static long parseLong(String s) {
        if (s == null || s.isBlank()) return 0;
        try { return Math.round(Double.parseDouble(s.trim())); } catch (Exception e) { return 0; }
    }

    /** 方案里所有线路是否都是地铁 */
    private boolean isPureMetro(JsonNode transit) {
        java.util.List<JsonNode> lines = allBusLines(transit);
        if (lines.isEmpty()) return false;
        for (JsonNode bl : lines) if (!isMetroLine(bl)) return false;
        return true;
    }

    private boolean hasMetro(JsonNode transit) {
        for (JsonNode bl : allBusLines(transit)) if (isMetroLine(bl)) return true;
        return false;
    }

    private java.util.List<JsonNode> allBusLines(JsonNode transit) {
        java.util.List<JsonNode> out = new java.util.ArrayList<>();
        JsonNode segs = transit.path("segments");
        if (segs.isArray()) {
            for (JsonNode seg : segs) {
                JsonNode lines = seg.path("bus").path("buslines");
                if (lines.isArray()) for (JsonNode bl : lines) out.add(bl);
            }
        }
        return out;
    }

    private boolean isMetroLine(JsonNode bl) {
        String type = bl.path("type").asText("");
        String name = bl.path("name").asText("");
        return type.contains("地铁") || name.contains("地铁") || name.contains("号线");
    }

    /** 从线路段里取换乘站名（用于"经 X 换乘"展示）：取第一条地铁线的到达站 */
    private String extractTransferName(JsonNode transit) {
        JsonNode segs = transit.path("segments");
        if (!segs.isArray()) return null;
        int metroCount = 0;
        for (JsonNode seg : segs) {
            JsonNode lines = seg.path("bus").path("buslines");
            if (!lines.isArray() || lines.size() == 0) continue;
            for (JsonNode bl : lines) {
                if (!isMetroLine(bl)) continue;
                metroCount++;
                String arrival = bl.path("arrival_stop").path("name").asText("");
                // 非最后一条地铁线的到达站即换乘站
                if (metroCount < countMetroLines(transit) && !arrival.isBlank()) return arrival;
            }
        }
        return null;
    }

    private int countMetroLines(JsonNode transit) {
        int n = 0;
        for (JsonNode bl : allBusLines(transit)) if (isMetroLine(bl)) n++;
        return n;
    }

    private String get(String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(6))
                .header("Accept", "application/json")
                .GET().build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) throw new IllegalStateException("HTTP " + resp.statusCode());
        return resp.body();
    }

    private static String enc(String s) {
        return URLEncoder.encode(String.valueOf(s == null ? "" : s), StandardCharsets.UTF_8);
    }

    private static class CacheEntry {
        final Map<String, Object> data;
        final long at = System.currentTimeMillis();
        CacheEntry(Map<String, Object> data) { this.data = data; }
        boolean expired() { return System.currentTimeMillis() - at > TTL_MS; }
    }
}
