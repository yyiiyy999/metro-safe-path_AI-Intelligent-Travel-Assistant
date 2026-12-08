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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 高德地点服务（Web 服务 API）：站点真实坐标 + 周边 POI 搜索。
 *
 * - /v3/geocode/geo        站名 → 真实经纬度（替换前端硬编码坐标）
 * - /v3/place/text         关键词 → 真实 POI（含坐标/地址）
 *
 * 均带 24h 缓存以节省免费配额（个人认证 5000 次/月）。
 * Key 从 metro.amap.key 读取，未配置时全部返回空，由调用方降级。
 */
@Service
public class AmapPlaceService {

    private static final String GEO = "https://restapi.amap.com/v3/geocode/geo";
    private static final String PLACE_TEXT = "https://restapi.amap.com/v3/place/text";
    private static final String CITY = "成都";
    private static final long TTL_MS = 24L * 60 * 60 * 1000;

    @Value("${metro.amap.key:}")
    private String key;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4)).build();
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, CacheEntry> geoCache = new ConcurrentHashMap<>();
    private final Map<String, CacheEntry> poiCache = new ConcurrentHashMap<>();

    public boolean isEnabled() { return key != null && !key.isBlank(); }

    /** 站名 → 真实坐标 [lng,lat]；不可用返回 null */
    public double[] geocode(String name) {
        if (!isEnabled() || name == null || name.isBlank()) return null;
        try {
            CacheEntry hit = geoCache.get(name);
            if (hit != null && !hit.expired()) return (double[]) hit.data.get("ll");
            String addr = name.endsWith("站") ? name : name + "站";
            String url = GEO + "?key=" + enc(key)
                    + "&address=" + enc("成都" + addr)
                    + "&city=" + enc(CITY);
            JsonNode root = mapper.readTree(get(url));
            if (root.path("status").asInt() != 1) return null;
            JsonNode geos = root.path("geocodes");
            if (!geos.isArray() || geos.size() == 0) return null;
            String loc = geos.get(0).path("location").asText("");
            double[] ll = parseLL(loc);
            if (ll == null) return null;
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("ll", ll);
            geoCache.put(name, new CacheEntry(c));
            return ll;
        } catch (Exception e) {
            return null;
        }
    }

    /** 关键词 → 真实 POI 列表（最多 limit 条）；不可用返回空列表 */
    public List<Map<String, Object>> search(String keyword, int limit) {
        List<Map<String, Object>> empty = new ArrayList<>();
        if (!isEnabled() || keyword == null || keyword.isBlank()) return empty;
        try {
            String ck = keyword + "#" + limit;
            CacheEntry hit = poiCache.get(ck);
            if (hit != null && !hit.expired()) return (List<Map<String, Object>>) hit.data.get("list");
            String url = PLACE_TEXT + "?key=" + enc(key)
                    + "&keywords=" + enc(keyword)
                    + "&city=" + enc(CITY)
                    + "&offset=" + Math.min(limit, 25) + "&page=1"
                    + "&extensions=base";
            JsonNode root = mapper.readTree(get(url));
            if (root.path("status").asInt() != 1) return empty;
            JsonNode pois = root.path("pois");
            List<Map<String, Object>> out = new ArrayList<>();
            if (pois.isArray()) {
                for (JsonNode p : pois) {
                    if (out.size() >= limit) break;
                    double[] ll = parseLL(p.path("location").asText(""));
                    if (ll == null) continue;
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("name", p.path("name").asText(""));
                    m.put("address", p.path("address").asText(""));
                    m.put("lng", ll[0]);
                    m.put("lat", ll[1]);
                    out.add(m);
                }
            }
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("list", out);
            poiCache.put(ck, new CacheEntry(c));
            return out;
        } catch (Exception e) {
            return empty;
        }
    }

    private static double[] parseLL(String s) {
        if (s == null || !s.contains(",")) return null;
        try {
            String[] a = s.split(",");
            return new double[]{Double.parseDouble(a[0]), Double.parseDouble(a[1])};
        } catch (Exception e) { return null; }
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

    @SuppressWarnings("unchecked")
    private static class CacheEntry {
        final Map<String, Object> data;
        final long at = System.currentTimeMillis();
        CacheEntry(Map<String, Object> data) { this.data = data; }
        boolean expired() { return System.currentTimeMillis() - at > TTL_MS; }
    }
}
