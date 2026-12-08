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

    /** 成都（wttr.in 用城市名，Open-Meteo 用坐标） */
    private static final double LAT = 30.6570;
    private static final double LON = 104.0668;
    private static final String WTTR = "https://wttr.in/"
            + URLEncoder.encode("Chengdu", StandardCharsets.UTF_8) + "?format=j1";
    private static final String OPEN_METEO =
            "https://api.open-meteo.com/v1/forecast?latitude=" + LAT + "&longitude=" + LON
                    + "&current=temperature_2m,weather_code"
                    + "&daily=temperature_2m_max,temperature_2m_min"
                    + "&timezone=Asia%2FShanghai&forecast_days=1";

    private static final long CACHE_TTL_MS = 30L * 60 * 1000;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4)).build();
    private final ObjectMapper mapper = new ObjectMapper();

    private volatile Map<String, Object> cache;
    private volatile long cacheAt = 0;

    public Map<String, Object> current() {
        long now = System.currentTimeMillis();
        Map<String, Object> hit = cache;
        if (hit != null && now - cacheAt < CACHE_TTL_MS) return new LinkedHashMap<>(hit);

        try {
            Map<String, Object> fresh;
            try {
                fresh = fromWttr();
            } catch (Exception e1) {
                fresh = fromOpenMeteo(); // 备用源
            }
            cache = fresh;
            cacheAt = now;
            return new LinkedHashMap<>(fresh);
        } catch (Exception e) {
            if (hit != null) {
                Map<String, Object> stale = new LinkedHashMap<>(hit);
                stale.put("stale", true);
                stale.put("basisNote", "天气接口暂不可用，显示最近一次缓存结果。");
                return stale;
            }
            return fallback();
        }
    }

    /* ---------------- 数据源 1：wttr.in ---------------- */
    private Map<String, Object> fromWttr() throws Exception {
        String body = get(WTTR, 7000);
        JsonNode root = mapper.readTree(body);
        JsonNode cur = root.path("current_condition").path(0);
        JsonNode today = root.path("weather").path(0);
        if (cur.isMissingNode()) throw new IllegalStateException("wttr 无 current_condition");

        int temp = cur.path("temp_C").asInt();
        int code = cur.path("weatherCode").asInt(-1);
        int tmax = today.path("maxtempC").asInt(temp);
        int tmin = today.path("mintempC").asInt(temp);
        return build(temp, tmin, tmax, code, "wttr.in 公共气象接口（近实时）");
    }

    /* ---------------- 数据源 2：Open-Meteo ---------------- */
    private Map<String, Object> fromOpenMeteo() throws Exception {
        String body = get(OPEN_METEO, 6000);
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
        return build(temp, tmin, tmax, code, "Open-Meteo 公共气象接口（近实时）");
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

    private Map<String, Object> build(int temp, int tmin, int tmax, int code, String sourceNote) {
        String desc = describe(code);
        String emoji = emoji(code);
        String tempRange = tmin + "–" + tmax + "℃";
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
        data.put("city", "成都");
        data.put("basis", "REAL");
        data.put("basisNote", "实况来自" + sourceNote + "，为近实时观测值。");
        data.put("updatedAt", LocalDateTime.now(ZoneId.of("Asia/Shanghai"))
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        data.put("stale", false);
        return data;
    }

    /** 内置降级：明确标注 FALLBACK */
    private Map<String, Object> fallback() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("text", "🌤 天气查询暂不可用");
        data.put("emoji", "🌤");
        data.put("desc", "天气查询暂不可用");
        data.put("temp", null);
        data.put("tempMin", null);
        data.put("tempMax", null);
        data.put("tempRange", "—");
        data.put("code", -1);
        data.put("tip", "天气服务暂时无法连接，出行请留意现场天气。");
        data.put("city", "成都");
        data.put("basis", "FALLBACK");
        data.put("basisNote", "外网天气接口不可达且无缓存，显示占位内容。");
        data.put("updatedAt", LocalDateTime.now(ZoneId.of("Asia/Shanghai"))
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        data.put("stale", false);
        return data;
    }

    private static String tip(int code, int tmin, int tmax) {
        if (code >= 95 || code == 149) return "有霾或雷雨，能见度较低，预留进站时间、注意防护。";
        if (code >= 51 && code <= 67 || code >= 80 && code <= 82) return "有雨，出门记得带伞，站台口地面湿滑注意脚下。";
        if (code >= 71 && code <= 77 || code >= 85 && code <= 86) return "有降雪，注意防滑保暖，预留额外步行时间。";
        if (code == 45 || code == 48) return "有雾，能见度较低，注意出行安全。";
        if (code >= 113 && code <= 122) return "天气多变，出门前再确认一下天气。";
        if (tmax >= 32) return "气温较高，注意防暑补水。";
        if (tmin <= 3) return "气温较低，注意保暖。";
        return "天气适宜，祝一路顺利。";
    }

    private static String emoji(int code) {
        if (code == 113 || code == 0) return "☀️";
        if (code == 116 || code == 1 || code == 2) return "🌤";
        if (code == 119 || code == 3) return "☁️";
        if (code == 120 || code == 121 || code == 122 || code == 45 || code == 48) return "☁️";
        if (code == 143 || code == 149 || code == 152) return "🌫";
        if (code >= 51 && code <= 57 || code == 176) return "🌦";
        if (code >= 61 && code <= 67 || code >= 178 && code <= 182) return "🌧";
        if (code >= 71 && code <= 77 || code >= 185 && code <= 187) return "🌨";
        if (code >= 80 && code <= 82) return "🌦";
        if (code >= 85 && code <= 86) return "🌨";
        if (code >= 95 || code >= 200) return "⛈";
        return "🌤";
    }

    private static String describe(int code) {
        if (code == 113 || code == 0) return "晴";
        if (code == 116 || code == 1) return "大部晴朗";
        if (code == 119 || code == 2 || code == 3) return "多云";
        if (code == 120 || code == 121 || code == 122) return "阴";
        if (code == 143 || code == 149 || code == 152 || code == 45 || code == 48) return "雾霾";
        if (code >= 51 && code <= 55) return "毛毛雨";
        if (code == 56 || code == 57 || code == 176) return "小雨";
        if (code >= 61 && code <= 65 || code >= 178 && code <= 182) return "降雨";
        if (code >= 71 && code <= 75 || code >= 185 && code <= 187) return "降雪";
        if (code == 77) return "米雪";
        if (code >= 80 && code <= 82) return "阵雨";
        if (code >= 85 && code <= 86) return "阵雪";
        if (code >= 95 || code >= 200) return "雷雨";
        return "天气多变";
    }
}
