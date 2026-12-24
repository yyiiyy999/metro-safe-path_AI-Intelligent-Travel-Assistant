package com.metrosafepath.service;

import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.bson.Document;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * D1 偏好设置存储（MongoDB 集合 user_preferences，不改 MySQL schema）。
 *
 * 优先用已运行的 MongoDB；Mongo 不可用时退化为应用内并发容器，保证接口始终可用。
 * 读写都走字段白名单，避免前端误传字段污染存储。
 */
@Service
public class PreferenceStore {

    private static final String COLLECTION = "user_preferences";
    private static final Set<String> ALLOWED = Set.of(
            "notify", "theme", "fontSize", "defaultFrom", "defaultTo", "weights", "pace");
    private static final Set<String> THEMES = Set.of("auto", "light", "dark");
    private static final Set<String> FONT_SIZES = Set.of("normal", "small", "large");
    private static final Set<String> PACES = Set.of("slow", "normal", "fast");
    private static final String[] WEIGHT_KEYS = {"safety", "time", "transfer", "crowd"};

    private final MongoTemplate mongoTemplate;
    /** Mongo 不可用时的内存降级容器 */
    private final ConcurrentHashMap<String, Map<String, Object>> memory = new ConcurrentHashMap<>();

    public PreferenceStore(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    /** 读取偏好：不存在或不可用时回读默认值（契约 3.1） */
    public Map<String, Object> get(String deviceId) {
        Map<String, Object> out = defaults(deviceId);
        try {
            Document doc = mongoTemplate.findById(deviceId, Document.class, COLLECTION);
            if (doc != null) {
                return merge(out, doc);
            }
        } catch (Exception ignored) {
            // Mongo 暂不可用 → 用内存容器
        }
        Map<String, Object> cached = memory.get(deviceId);
        if (cached != null) {
            for (String k : ALLOWED) {
                if (cached.containsKey(k)) {
                    out.put(k, cached.get(k));
                }
            }
        }
        return out;
    }

    /**
     * 只返回用户显式保存过的 weights；未保存返回 null。
     * A1 个性化排序需要区分"用户自定义"与"接口默认值"，否则会让所有请求都偏离档位权重。
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> savedWeights(String deviceId) {
        if (deviceId == null || deviceId.isBlank()) return null;
        try {
            Document doc = mongoTemplate.findById(deviceId, Document.class, COLLECTION);
            if (doc != null && doc.get("weights") instanceof Map<?, ?> w) {
                return (Map<String, Object>) w;
            }
        } catch (Exception ignored) {
            // Mongo 不可用 → 回读内存容器
        }
        Map<String, Object> cached = memory.get(deviceId);
        if (cached != null && cached.get("weights") instanceof Map<?, ?> w) {
            return (Map<String, Object>) w;
        }
        return null;
    }

    /** 写入偏好（白名单覆盖），返回回读后的完整偏好 */
    public Map<String, Object> save(String deviceId, Map<String, Object> body) {
        Map<String, Object> clean = sanitize(deviceId, body);
        memory.put(deviceId, new LinkedHashMap<>(clean));
        try {
            Update u = new Update();
            for (Map.Entry<String, Object> e : clean.entrySet()) {
                if (!"deviceId".equals(e.getKey())) {
                    u.set(e.getKey(), e.getValue());
                }
            }
            Query q = Query.query(Criteria.where("_id").is(deviceId));
            mongoTemplate.upsert(q, u, COLLECTION);
        } catch (Exception ignored) {
            // 内存容器已写入，接口仍返回成功
        }
        return new LinkedHashMap<>(clean);
    }

    private static Map<String, Object> defaults(String deviceId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("deviceId", deviceId);
        m.put("notify", true);
        m.put("theme", "auto");
        m.put("fontSize", "normal");
        m.put("pace", "normal");
        m.put("defaultFrom", "春熙路");
        m.put("defaultTo", "犀浦");
        Map<String, Object> w = new LinkedHashMap<>();
        w.put("safety", 0.4);
        w.put("time", 0.25);
        w.put("transfer", 0.2);
        w.put("crowd", 0.15);
        m.put("weights", w);
        return m;
    }

    private static Map<String, Object> sanitize(String deviceId, Map<String, Object> body) {
        Map<String, Object> m = defaults(deviceId);
        if (body == null) {
            return m;
        }
        if (body.get("notify") instanceof Boolean b) {
            m.put("notify", b);
        }
        String theme = str(body.get("theme"));
        if (THEMES.contains(theme)) {
            m.put("theme", theme);
        }
        String fontSize = str(body.get("fontSize"));
        if (FONT_SIZES.contains(fontSize)) {
            m.put("fontSize", fontSize);
        }
        String pace = str(body.get("pace"));
        if (PACES.contains(pace)) {
            m.put("pace", pace);
        }
        String from = str(body.get("defaultFrom"));
        if (!from.isEmpty()) {
            m.put("defaultFrom", from.substring(0, Math.min(64, from.length())));
        }
        String to = str(body.get("defaultTo"));
        if (!to.isEmpty()) {
            m.put("defaultTo", to.substring(0, Math.min(64, to.length())));
        }
        Object wObj = body.get("weights");
        if (wObj instanceof Map<?, ?> src) {
            Map<String, Object> w = new LinkedHashMap<>(defaultWeights());
            for (String key : WEIGHT_KEYS) {
                Object v = src.get(key);
                double d = number(v, (Double) defaultWeights().get(key));
                w.put(key, Math.round(clamp(d, 0, 1) * 100.0) / 100.0);
            }
            m.put("weights", w);
        }
        return m;
    }

    private static Map<String, Object> defaultWeights() {
        Map<String, Object> w = new LinkedHashMap<>();
        w.put("safety", 0.4);
        w.put("time", 0.25);
        w.put("transfer", 0.2);
        w.put("crowd", 0.15);
        return w;
    }

    private static Map<String, Object> merge(Map<String, Object> base, Document doc) {
        for (String k : ALLOWED) {
            if (!doc.containsKey(k)) {
                continue;
            }
            Object v = doc.get(k);
            if ("weights".equals(k)) {
                Map<String, Object> w = new LinkedHashMap<>(defaultWeights());
                if (v instanceof Map<?, ?> wd) {
                    for (String key : WEIGHT_KEYS) {
                        Object x = wd.get(key);
                        if (x instanceof Number n) {
                            w.put(key, n.doubleValue());
                        }
                    }
                }
                base.put(k, w);
            } else {
                base.put(k, v);
            }
        }
        return base;
    }

    private static double number(Object v, double fallback) {
        if (v instanceof Number n) {
            return n.doubleValue();
        }
        if (v instanceof String s) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }
}
