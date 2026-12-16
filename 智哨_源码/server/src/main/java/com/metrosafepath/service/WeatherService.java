package com.metrosafepath.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 实时天气服务（零 Key 方案）
 *
 * 数据源（按优先级自动切换，均无需注册/Key）：
 *  1) wttr.in  —— 国内网络可达，返回 current_condition + weather[0] 的 JSON
 *  2) Open-Meteo —— 国际公共气象接口，作为备用
 *
 * - 成功：当前温度 + 当日最高/最低温 + 天气码，映射为中文文案与出行提示。
 * - 缓存：成功结果缓存 30 分钟；失败时若有旧缓存则返回并标注 stale。
 * - 降级：外网不可达且无缓存时，返回内置占位值，basis=FALLBACK，前端永不空白。
 *
 * 响应统一带 basis：REAL（实时接口）/ FALLBACK（内置降级）。
 */
@Service
public class WeatherService {

    /** 默认城市成都（wttr.in 用城市名，Open-Meteo 用坐标）；无定位参数时使用 */
    private static final double LAT = 30.6570;
    private static final double LON = 104.0668;
    private static final String WTTR_CITY = "https://wttr.in/"
            + URLEncoder.encode("Chengdu", StandardCharsets.UTF_8) + "?format=j1";

    private static final long CACHE_TTL_MS = 10L * 60 * 1000; // 10 分钟，实况更及时

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4)).build();
    private final ObjectMapper mapper = new ObjectMapper();

    /** 缓存按位置区分，避免不同城市串味；key 由经纬度四舍五入到 0.1 度生成 */
    private final java.util.concurrent.ConcurrentHashMap<String, CacheEntry> caches =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static class CacheEntry {
        Map<String, Object> data;
        long at;
        CacheEntry(Map<String, Object> data, long at) { this.data = data; this.at = at; }
    }

    /** 无坐标：查询默认城市成都（保持原有行为） */
    public Map<String, Object> current() {
        return current(LAT, LON, "成都", true);
    }

    /**
     * 按用户坐标查询实时天气。
     * @param lat 纬度（浏览器 geolocation）
     * @param lon 经度
     */
    public Map<String, Object> current(double lat, double lon) {
        // 逆地理编码：坐标 → 中文区/市名（零 Key）；失败返回 null，交由天气源兜底
        String area = reverseGeocodeZh(lat, lon);
        return current(lat, lon, area, false);
    }

    /**
     * BigDataCloud 免费逆地理编码（无需 Key），localityLanguage=zh 返回中文地名。
     * 优先区级 locality（如「青羊区」），没有再退市级 city；并做繁→简转换。
     * 任何异常返回 null 走兜底。
     */
    private String reverseGeocodeZh(double lat, double lon) {
        String url = "https://api.bigdatacloud.net/data/reverse-geocode-client?latitude=" + lat
                + "&longitude=" + lon + "&localityLanguage=zh";
        try {
            String body = get(url, 5000);
            JsonNode root = mapper.readTree(body);
            String[] fields = {"locality", "city", "principalSubdivision"};
            for (String f : fields) {
                JsonNode n = root.path(f);
                if (n.isTextual() && !n.asText().isBlank()) {
                    return toSimplified(n.asText().trim());
                }
            }
        } catch (Exception ignored) {
            // 逆地理失败不影响天气主流程
        }
        return null;
    }

    /** 常见繁体字 → 简体（按单字映射，覆盖行政区名常用字；零依赖） */
    private static final char[] TRAD_CHARS = {
            '區','錦','東','陽','陰','雲','貴','廣','蘇','遼','寧','陝','肅','島','門','馬','龍','鳳',
            '臺','灣','國','際','運','師','長','鄭','漢','滿','爾','濱','齊','煙','蕪','錫','甯',
            '廈','橄','欖','慶','韶','關','遼','縮','裡','面','個','们','為','與','並','點','過'};
    private static final char[] SIMP_CHARS = {
            '区','锦','东','阳','阴','云','贵','广','苏','辽','宁','陕','肃','岛','门','马','龙','凤',
            '台','湾','国','际','运','师','长','郑','汉','满','尔','滨','齐','烟','芜','锡','宁',
            '厦','橄','榄','庆','韶','关','辽','缩','里','面','个','们','为','与','并','点','过'};
    private static String toSimplified(String s) {
        if (s == null) return null;
        char[] cs = s.toCharArray();
        for (int i = 0; i < cs.length; i++) {
            for (int j = 0; j < TRAD_CHARS.length; j++) {
                if (cs[i] == TRAD_CHARS[j]) { cs[i] = SIMP_CHARS[j]; break; }
            }
        }
        return new String(cs);
    }

    private Map<String, Object> current(double lat, double lon, String cityName, boolean isDefault) {
        String key = key(lat, lon);
        long now = System.currentTimeMillis();
        CacheEntry hit = caches.get(key);
        if (hit != null && now - hit.at < CACHE_TTL_MS) return new LinkedHashMap<>(hit.data);

        String wttrUrl = "https://wttr.in/" + String.format(java.util.Locale.ROOT, "%.4f,%.4f", lat, lon) + "?format=j1&lang=zh";
        String openMeteoUrl = "https://api.open-meteo.com/v1/forecast?latitude=" + lat + "&longitude=" + lon
                + "&current=temperature_2m,weather_code"
                + "&daily=temperature_2m_max,temperature_2m_min"
                + "&timezone=auto&forecast_days=1";

        try {
            Map<String, Object> fresh;
            try {
                fresh = fromWttr(wttrUrl, cityName, isDefault);
            } catch (Exception e1) {
                fresh = fromOpenMeteo(openMeteoUrl, cityName, isDefault); // 备用源
            }
            caches.put(key, new CacheEntry(fresh, now));
            return new LinkedHashMap<>(fresh);
        } catch (Exception e) {
            if (hit != null) {
                Map<String, Object> stale = new LinkedHashMap<>(hit.data);
                stale.put("stale", true);
                stale.put("basisNote", "天气接口暂不可用，显示最近一次缓存结果。");
                return stale;
            }
            return fallback(cityName);
        }
    }

    private static String key(double lat, double lon) {
        // 0.01 度（约 1km）区分，区级不串味
        return String.format(java.util.Locale.ROOT, "%.2f,%.2f", lat, lon);
    }

    /* ---------------- 数据源 1：wttr.in ---------------- */
    private Map<String, Object> fromWttr(String url, String cityName, boolean isDefault) throws Exception {
        String body = get(url, 7000);
        JsonNode root = mapper.readTree(body);
        JsonNode cur = root.path("current_condition").path(0);
        JsonNode today = root.path("weather").path(0);
        if (cur.isMissingNode()) throw new IllegalStateException("wttr 无 current_condition");

        int temp = cur.path("temp_C").asInt();
        int code = wttrToWmo(cur.path("weatherCode").asInt(-1)); // 归一化，避免与 Open-Meteo 编码混用
        int tmax = today.path("maxtempC").asInt(temp);
        int tmin = today.path("mintempC").asInt(temp);
        // 定位模式下从 wttr.in 的 nearest_area 反查城市名
        String city = cityName;
        if (city == null) {
            JsonNode area = root.path("nearest_area").path(0).path("areaName").path(0).path("value");
            if (area.isTextual() && !area.asText().isBlank()) city = area.asText();
            if (city == null) {
                JsonNode region = root.path("nearest_area").path(0).path("region").path(0).path("value");
                if (region.isTextual() && !region.asText().isBlank()) city = region.asText();
            }
        }
        return build(temp, tmin, tmax, code, "wttr.in 公共气象接口（近实时）", city, isDefault);
    }

    /* ---------------- 数据源 2：Open-Meteo ---------------- */
    private Map<String, Object> fromOpenMeteo(String url, String cityName, boolean isDefault) throws Exception {
        String body = get(url, 6000);
        JsonNode root = mapper.readTree(body);
        JsonNode cur = root.path("current");
        JsonNode daily = root.path("daily");
        if (cur.isMissingNode()) throw new IllegalStateException("Open-Meteo 无 current");

        int temp = (int) Math.round(cur.path("temperature_2m").asDouble());
        int code = cur.path("weather_code").asInt(-1);
        JsonNode maxArr = daily.path("temperature_2m_max");
        JsonNode minArr = daily.path("temperature_2m_min");
        int tmax = maxArr.isArray() && maxArr.size() > 0 ? (int) Math.round(maxArr.get(0).asDouble()) : temp;
        int tmin = minArr.isArray() && minArr.size() > 0 ? (int) Math.round(minArr.get(0).asDouble()) : temp;
        return build(temp, tmin, tmax, code, "Open-Meteo 公共气象接口（近实时）",
                cityName == null ? "当前位置" : cityName, isDefault);
    }

    private String get(String url, int timeoutMs) throws Exception {
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMillis(timeoutMs))
                .header("Accept", "application/json")
                .header("User-Agent", "Mozilla/5.0 (MetroSafePath weather client)")
                .GET().build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) throw new IllegalStateException("HTTP " + resp.statusCode());
        return resp.body();
    }

    private Map<String, Object> build(int temp, int tmin, int tmax, int code, String sourceNote,
                                      String city, boolean isDefault) {
        String desc = describe(code);
        String emoji = emoji(code);
        String tempRange = tmin + "–" + tmax + "℃";
        String citySafe = city == null || city.isBlank() ? (isDefault ? "成都" : "当前位置") : city;
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("text", emoji + " " + desc + " " + temp + "℃");
        data.put("emoji", emoji);
        data.put("desc", desc);
        data.put("temp", temp);
        data.put("tempMin", tmin);
        data.put("tempMax", tmax);
        data.put("tempRange", tempRange);
        data.put("code", code);
        data.put("tip", tip(code, tmin, tmax));
        data.put("city", citySafe);
        data.put("located", !isDefault);
        data.put("basis", "REAL");
        data.put("basisNote", citySafe + "实况来自" + sourceNote + "，为近实时观测值。");
        data.put("updatedAt", LocalDateTime.now(ZoneId.of("Asia/Shanghai"))
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        data.put("stale", false);
        return data;
    }

    /** 内置降级：明确标注 FALLBACK */
    private Map<String, Object> fallback(String city) {
        Map<String, Object> data = new LinkedHashMap<>();
        String citySafe = city == null || city.isBlank() ? "成都" : city;
        data.put("text", "🌤 天气查询暂不可用");
        data.put("emoji", "🌤");
        data.put("desc", "天气查询暂不可用");
        data.put("temp", null);
        data.put("tempMin", null);
        data.put("tempMax", null);
        data.put("tempRange", "—");
        data.put("code", -1);
        data.put("tip", "天气服务暂时无法连接，出行请留意现场天气。");
        data.put("city", citySafe);
        data.put("basis", "FALLBACK");
        data.put("basisNote", "外网天气接口不可达且无缓存，显示占位内容。");
        data.put("updatedAt", LocalDateTime.now(ZoneId.of("Asia/Shanghai"))
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        data.put("stale", false);
        return data;
    }

    /**
     * wttr.in 使用 weather.com 编码（113–395），Open-Meteo 使用 WMO 编码（0–99）。
     * 两套编码体系数值范围重叠但含义完全不同 —— 例如 wttr 的 176=小雨、263=毛毛雨，
     * 若被当成 WMO 或简单用 code>=200 判断，就会把普通降雨误判成雷雨。
     * 这里统一把 wttr 编码映射成 WMO，之后 describe/emoji/tip 只认 WMO 一种体系。
     */
    private static int wttrToWmo(int c) {
        if (c == 113) return 0;                                  // 晴
        if (c == 116) return 1;                                  // 大部晴朗
        if (c == 119) return 2;                                  // 多云
        if (c == 120 || c == 121 || c == 122) return 3;          // 阴
        if (c == 143 || c == 149 || c == 152 || c == 248) return 45; // 雾/霾
        if (c == 260 || c == 185) return 48;                     // 冻雾
        if (c == 176 || c == 263 || c == 266) return 51;         // 小雨/毛毛雨
        if (c == 281 || c == 284) return 57;                     // 冻毛毛雨
        if (c == 293 || c == 296 || c == 353) return 61;         // 小雨/阵雨
        if (c == 299 || c == 302 || c == 356) return 63;         // 中雨
        if (c == 305 || c == 308 || c == 359) return 65;         // 大雨
        if (c == 311 || c == 314) return 67;                     // 冻雨
        if (c == 227 || c == 179 || c == 323 || c == 326) return 71; // 小雪
        if (c == 329 || c == 332) return 73;                     // 中雪
        if (c == 335 || c == 338 || c == 365) return 75;         // 大雪
        if (c == 350 || c == 374 || c == 377) return 77;         // 米雪/冰粒
        if (c == 182 || c == 317 || c == 362 || c == 368) return 85; // 阵雪
        if (c == 320 || c == 371) return 86;                     // 强阵雪
        if (c == 200 || c == 386 || c == 389 || c == 392 || c == 395) return 95; // 雷雨
        if (c >= 0 && c <= 99) return c;                         // 已是 WMO 编码
        return 3;                                                // 未知按阴处理，绝不误判成雷雨
    }

    private static String tip(int code, int tmin, int tmax) {
        if (code >= 95) return "有雷雨，能见度较低，预留进站时间、注意防护。";
        if ((code >= 51 && code <= 67) || (code >= 80 && code <= 82)) return "有雨，出门记得带伞，站台口地面湿滑注意脚下。";
        if ((code >= 71 && code <= 77) || (code >= 85 && code <= 86)) return "有降雪，注意防滑保暖，预留额外步行时间。";
        if (code == 45 || code == 48) return "有雾，能见度较低，注意出行安全。";
        if (code >= 0 && code <= 3) return "天气多变，出门前再确认一下天气。";
        if (tmax >= 32) return "气温较高，注意防暑补水。";
        if (tmin <= 3) return "气温较低，注意保暖。";
        return "天气适宜，祝一路顺利。";
    }

    private static String emoji(int code) {
        if (code == 0) return "☀️";
        if (code == 1 || code == 2) return "🌤";
        if (code == 3) return "☁️";
        if (code == 45 || code == 48) return "🌫";
        if (code >= 51 && code <= 57) return "🌦";
        if (code >= 61 && code <= 67) return "🌧";
        if (code >= 71 && code <= 77) return "🌨";
        if (code >= 80 && code <= 82) return "🌦";
        if (code >= 85 && code <= 86) return "🌨";
        if (code >= 95) return "⛈";
        return "🌤";
    }

    private static String describe(int code) {
        if (code == 0) return "晴";
        if (code == 1) return "大部晴朗";
        if (code == 2) return "多云";
        if (code == 3) return "阴";
        if (code == 45 || code == 48) return "雾霾";
        if (code >= 51 && code <= 55) return "毛毛雨";
        if (code == 56 || code == 57) return "冻雨";
        if (code == 61) return "小雨";
        if (code == 63) return "中雨";
        if (code == 65) return "大雨";
        if (code == 66 || code == 67) return "冻雨";
        if (code >= 71 && code <= 75) return "降雪";
        if (code == 77) return "米雪";
        if (code >= 80 && code <= 82) return "阵雨";
        if (code >= 85 && code <= 86) return "阵雪";
        if (code >= 95) return "雷雨";
        return "天气多变";
    }
}
