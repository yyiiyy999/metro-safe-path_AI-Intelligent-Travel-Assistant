package com.metrosafepath.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.metrosafepath.service.TripService.QueryContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 热门 OD 末班车结果的缓存存储（MySQL 表 + 内存热门名单）。
 *
 * 定位是"加速不改语义"：
 *   ① 只缓存"当天最后一班"类查询（minDep=null、查今天），带时间约束的查询语义不同，不进缓存；
 *   ② service_hash 区分工作日/周末/节假日运行图，日历变了缓存自动失效；
 *   ③ TTL 由 computed_at + ttl_minutes 控制，每天预热刷新；
 *   ④ 任何缓存侧异常（表不存在 / JSON 损坏 / 连接抖动）一律静默降级为实时计算——
 *      缓存是为了快，不是为了成为新的故障点，绝不允许因缓存返回 500。
 *
 * 表结构（@PostConstruct 自动建，无外部迁移工具依赖）：
 *   od_hot             (od_key PK, from_stop, to_stop, hit_count, updated_at)
 *   od_last_train_cache(od_key PK, service_hash, payload_json, computed_at, ttl_minutes)
 */
@Component
public class OdCacheStore {

    /** 冷门阈值：30 天内查询次数低于该值的 OD 不进缓存，避免给无用组合浪费存储 */
    public static final int HOT_THRESHOLD = 3;
    /** 默认 TTL：预热每日一次，24 小时内有效 */
    public static final int DEFAULT_TTL_MINUTES = 24 * 60;

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    /** 单线程写库：缓存回填不需要并发度，串行化反而避免瞬时写风暴 */
    private final ExecutorService writer = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "od-cache-writer");
        t.setDaemon(true);
        return t;
    });

    /** 热门 OD 键集合（内存副本），miss 回填前先看它，冷门 OD 不写 */
    private volatile Set<String> hotKeys = Set.of();

    @Autowired
    public OdCacheStore(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        try {
            ensureTables();
            refreshHotKeys();
        } catch (Exception e) {
            // 表建不出来（无权限/库不可达）不阻止启动：所有读写都会走静默降级
            System.err.println("[od-cache] 初始化失败，缓存功能降级为直查: " + e.getMessage());
        }
    }

    private void ensureTables() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS od_hot ("
                + "od_key     VARCHAR(64) NOT NULL PRIMARY KEY,"
                + "from_stop  VARCHAR(50) NOT NULL,"
                + "to_stop    VARCHAR(50) NOT NULL,"
                + "hit_count  INT         NOT NULL DEFAULT 0,"
                + "updated_at DATETIME    NOT NULL DEFAULT CURRENT_TIMESTAMP"
                + " ON UPDATE CURRENT_TIMESTAMP) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
        jdbc.execute("CREATE TABLE IF NOT EXISTS od_last_train_cache ("
                + "od_key       VARCHAR(64)  NOT NULL PRIMARY KEY,"
                + "service_hash VARCHAR(32)  NOT NULL,"
                + "payload_json MEDIUMTEXT   NOT NULL,"
                + "computed_at  DATETIME     NOT NULL,"
                + "ttl_minutes  INT          NOT NULL DEFAULT " + DEFAULT_TTL_MINUTES
                + ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
    }

    /** 重建热门名单后调用，内存副本与表保持一致 */
    public void refreshHotKeys() {
        try {
            List<String> keys = jdbc.queryForList("SELECT od_key FROM od_hot", String.class);
            hotKeys = Set.copyOf(keys);
        } catch (Exception ignored) {
            // 读不到就沿用旧名单，最坏情况是少写几条缓存
        }
    }

    public boolean isHot(String from, String to) {
        return hotKeys.contains(odKey(from, to));
    }

    public int hotCount() {
        return hotKeys.size();
    }

    /** upsert 热门名单（批量） */
    public void saveHotOds(List<Map<String, Object>> ods) {
        List<Object[]> args = new ArrayList<>();
        for (Map<String, Object> o : ods) {
            args.add(new Object[]{
                    odKey(String.valueOf(o.get("from")), String.valueOf(o.get("to"))),
                    String.valueOf(o.get("from")),
                    String.valueOf(o.get("to")),
                    o.get("count") instanceof Number ? ((Number) o.get("count")).intValue() : 0});
        }
        jdbc.batchUpdate(
                "INSERT INTO od_hot (od_key, from_stop, to_stop, hit_count) VALUES (?,?,?,?) "
                        + "ON DUPLICATE KEY UPDATE from_stop=VALUES(from_stop), to_stop=VALUES(to_stop), "
                        + "hit_count=VALUES(hit_count)", args);
    }

    /** 读取缓存：未命中 / 过期 / 日历不符 / JSON 损坏 一律返回 null（降级为实时计算） */
    public Map<String, Object> get(String from, String to, QueryContext ctx) {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT service_hash, payload_json, computed_at, ttl_minutes "
                            + "FROM od_last_train_cache WHERE od_key = ?",
                    odKey(from, to));
            if (rows.isEmpty()) {
                return null;
            }
            Map<String, Object> row = rows.get(0);
            if (!serviceHash(ctx).equals(row.get("service_hash"))) {
                return null;        // 运行图变了，缓存自动失效
            }
            LocalDateTime computedAt = toLocalDateTime(row.get("computed_at"));
            int ttl = row.get("ttl_minutes") instanceof Number
                    ? ((Number) row.get("ttl_minutes")).intValue() : DEFAULT_TTL_MINUTES;
            if (computedAt == null
                    || computedAt.plusMinutes(ttl).isBefore(LocalDateTime.now())) {
                return null;
            }
            Map<String, Object> payload = objectMapper.readValue(
                    String.valueOf(row.get("payload_json")),
                    new TypeReference<Map<String, Object>>() { });
            // 命中标记是唯一允许的差异：调用方据此知道这次没走实时计算
            payload.put("cached", true);
            payload.put("computedAt", computedAt.toString());
            return payload;
        } catch (Exception e) {
            return null;            // 静默降级，包括 JSON 损坏
        }
    }

    /** 异步回填：只写热门 OD；写失败不影响主流程 */
    public void putAsync(String from, String to, QueryContext ctx, Map<String, Object> data) {
        if (!isHot(from, to)) {
            return;                 // 冷门 OD 不写缓存（验收③）
        }
        String key = odKey(from, to);
        String hash = serviceHash(ctx);
        String json;
        try {
            json = objectMapper.writeValueAsString(data);
        } catch (Exception e) {
            return;                 // 序列化不了的直接放弃，绝不影响查询主流程
        }
        String payload = json;
        writer.execute(() -> {
            try {
                jdbc.update("INSERT INTO od_last_train_cache "
                                + "(od_key, service_hash, payload_json, computed_at, ttl_minutes) "
                                + "VALUES (?,?,?,?,?) ON DUPLICATE KEY UPDATE service_hash=VALUES(service_hash), "
                                + "payload_json=VALUES(payload_json), computed_at=VALUES(computed_at), "
                                + "ttl_minutes=VALUES(ttl_minutes)",
                        key, hash, payload, Timestamp.valueOf(LocalDateTime.now()), DEFAULT_TTL_MINUTES);
            } catch (Exception ignored) {
            }
        });
    }

    /**
     * 把某条缓存改坏（验收②用）：只污染 payload_json，保留正确的 service_hash 与 computed_at。
     * 必须保留指纹，否则请求会在哈希校验那一关就返回未命中，根本走不到 JSON 解析分支，
     * 这样测的就不是"缓存损坏能否降级"，而是"指纹不符能否失效"——两件事。
     */
    public void corruptForTest(String from, String to, String serviceHash) {
        try {
            int n = jdbc.update("UPDATE od_last_train_cache SET payload_json = ? WHERE od_key = ?",
                    "{\"broken\": not-json", odKey(from, to));
            if (n == 0) {
                jdbc.update("INSERT INTO od_last_train_cache "
                                + "(od_key, service_hash, payload_json, computed_at, ttl_minutes) "
                                + "VALUES (?,?,?,?,?)",
                        odKey(from, to), serviceHash, "{\"broken\": not-json",
                        Timestamp.valueOf(LocalDateTime.now()), DEFAULT_TTL_MINUTES);
            }
        } catch (Exception ignored) {
        }
    }

    public long cacheRowCount() {
        try {
            Long n = jdbc.queryForObject("SELECT COUNT(*) FROM od_last_train_cache", Long.class);
            return n == null ? 0 : n;
        } catch (Exception e) {
            return -1;
        }
    }

    /** 运维快照：热门名单 + 已缓存条目（od_key / 日历指纹 / 计算时间），本机 status 接口用 */
    public Map<String, Object> snapshot() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("hotCount", hotKeys.size());
        out.put("hotKeys", new ArrayList<>(hotKeys));
        try {
            out.put("cacheRows", jdbc.queryForList(
                    "SELECT od_key, service_hash, computed_at, ttl_minutes "
                            + "FROM od_last_train_cache ORDER BY computed_at DESC"));
        } catch (Exception e) {
            out.put("cacheRows", List.of());
            out.put("error", e.getMessage());
        }
        return out;
    }

    // ------------------------------------------------------------ 工具

    /**
     * DATETIME 列的取值类型随驱动/版本而变：
     * Connector/J 8.0.23+ 的 getObject() 返回 LocalDateTime，老版本返回 java.sql.Timestamp。
     * 这里一律归一成 LocalDateTime——写死某一种会在另一环境下抛 ClassCastException，
     * 而 get() 的 catch 会把异常当"未命中"吞掉，表现为"缓存永远不生效"。
     */
    private static LocalDateTime toLocalDateTime(Object v) {
        if (v instanceof LocalDateTime) {
            return (LocalDateTime) v;
        }
        if (v instanceof Timestamp) {
            return ((Timestamp) v).toLocalDateTime();
        }
        if (v instanceof java.sql.Date) {
            return ((java.sql.Date) v).toLocalDate().atStartOfDay();
        }
        if (v instanceof java.util.Date) {
            return LocalDateTime.ofInstant(((java.util.Date) v).toInstant(),
                    java.time.ZoneId.systemDefault());
        }
        return null;
    }

    public static String odKey(String from, String to) {
        String f = from == null ? "" : from.trim();
        String t = to == null ? "" : to.trim();
        return (f + ">" + t).substring(0, Math.min(64, f.length() + t.length() + 1));
    }

    /**
     * 运行图指纹：service_id 集合 + 日历偏好 + 查询日期。
     * 集合排序后哈希，保证"同一张运行图"无论 service_id 顺序如何都得到同一个指纹。
     * BUG-01 修复：纳入 date，杜绝指定日期查询命中另一天的缓存（响应里的 calendarInfo.date 串日期）。
     */
    public String serviceHash(QueryContext ctx) {
        try {
            List<String> ids = new ArrayList<>(ctx.getServiceIds());
            ids.sort(String::compareTo);
            String dateKey = ctx.getDate() == null ? "" : ctx.getDate().toString();
            String raw = String.join(",", ids) + "|" + ctx.getCalendarPref() + "|" + dateKey;
            byte[] d = MessageDigest.getInstance("MD5")
                    .digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return "unknown";
        }
    }
}
