package com.metrosafepath.service;

import com.metrosafepath.mapper.BoardingActionMapper;
import com.metrosafepath.mapper.RideFeedbackMapper;
import org.bson.Document;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.text.SimpleDateFormat;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * C1 个人时间线 / 画像统计。
 *
 * 数据源：
 *   - query_logs    （MongoDB，集合本身无 deviceId 字段 → 按 deviceId 查不到时优雅降级为空）
 *   - boarding_actions（MySQL，通过 BoardingActionMapper）
 *   - ride_feedback  （MySQL，通过 RideFeedbackMapper）
 *
 * 契约要求：type 取 query / action / feedback，时间倒序；任一分片不可用时返回空列表，不抛异常。
 */
@Service
public class ProfileService {

    private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final RideFeedbackMapper feedbackMapper;
    private final BoardingActionMapper actionMapper;
    private final MongoTemplate mongoTemplate;

    public ProfileService(RideFeedbackMapper feedbackMapper, BoardingActionMapper actionMapper,
                          MongoTemplate mongoTemplate) {
        this.feedbackMapper = feedbackMapper;
        this.actionMapper = actionMapper;
        this.mongoTemplate = mongoTemplate;
    }

    /** 时间线：三源合并，按时间倒序，最多 limit 条 */
    public Map<String, Object> timeline(String deviceId, int limit) {
        int cap = Math.max(1, Math.min(200, limit));
        List<Map<String, Object>> items = new ArrayList<>();

        // ① 乘车反馈（MySQL）
        try {
            List<Map<String, Object>> rows = feedbackMapper.listByDevice(deviceId, cap);
            if (rows != null) {
                for (Map<String, Object> r : rows) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("type", "feedback");
                    m.put("time", minuteOf(r.get("createdAt")));
                    m.put("from", str(r.get("from")));
                    m.put("to", str(r.get("to")));
                    boolean caught = "caught".equals(str(r.get("result")));
                    m.put("title", "反馈：" + (caught ? "赶上了" : "没赶上"));
                    String reason = str(r.get("reason"));
                    m.put("detail", reason.isEmpty() ? "已记录乘车结果" : reason);
                    m.put("refId", str(r.get("feedbackNo")));
                    items.add(m);
                }
            }
        } catch (Exception ignored) {
            // 表缺失 / DB 暂不可用 → 该分片降级为空
        }

        // ② 闭环动作（MySQL）
        try {
            List<Map<String, Object>> rows = actionMapper.listByDevice(deviceId, cap);
            if (rows != null) {
                for (Map<String, Object> r : rows) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("type", "action");
                    m.put("time", minuteOf(r.get("createdAt")));
                    m.put("from", str(r.get("from")));
                    m.put("to", str(r.get("to")));
                    m.put("title", "叫车闭环动作");
                    String detail = str(r.get("detail"));
                    m.put("detail", detail.isEmpty() ? str(r.get("status")) : detail);
                    m.put("refId", str(r.get("actionNo")));
                    items.add(m);
                }
            }
        } catch (Exception ignored) {
        }

        // ③ 查询日志（MongoDB）。QueryLog 实体无 deviceId 字段，直接按文档同名属性过滤；
        //    历史数据若没有该属性，find 返回空列表，自然降级，不报错。
        try {
            Query q = new Query(Criteria.where("deviceId").is(deviceId))
                    .with(Sort.by(Sort.Direction.DESC, "queryTime"))
                    .limit(cap);
            List<Document> docs = mongoTemplate.find(q, Document.class, "query_logs");
            if (docs != null) {
                for (Document d : docs) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("type", "query");
                    m.put("time", minuteOf(d.get("queryTime")));
                    m.put("from", str(d.get("from")));
                    m.put("to", str(d.get("to")));
                    String api = str(d.get("api"));
                    m.put("title", "journey".equals(api) ? "换乘末班车查询" : "查询末班车");
                    String dep = str(d.get("depTime"));
                    m.put("detail", dep.isEmpty() ? api : dep + " 出发方案");
                    Object id = d.get("_id");
                    m.put("refId", id == null ? "" : String.valueOf(id));
                    items.add(m);
                }
            }
        } catch (Exception ignored) {
        }

        items.sort((a, b) -> String.valueOf(b.get("time")).compareTo(String.valueOf(a.get("time"))));
        int total = items.size();
        List<Map<String, Object>> page = items.subList(0, Math.min(cap, total));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total);
        out.put("items", page);
        return out;
    }

    /** 画像汇总：查询/动作/反馈次数、赶上率、热门 OD、加入天数 */
    public Map<String, Object> summary(String deviceId) {
        int queryCount = 0;
        int actionCount = 0;
        int feedbackCount = 0;
        int caught = 0;
        Map<String, Integer> fromCount = new LinkedHashMap<>();
        Map<String, Integer> toCount = new LinkedHashMap<>();
        List<String> allTimes = new ArrayList<>();

        // 查询日志（MongoDB，deviceId 无字段时降级为 0）
        try {
            Query q = new Query(Criteria.where("deviceId").is(deviceId))
                    .with(Sort.by(Sort.Direction.DESC, "queryTime"))
                    .limit(1000);
            List<Document> docs = mongoTemplate.find(q, Document.class, "query_logs");
            if (docs != null) {
                queryCount = docs.size();
                for (Document d : docs) {
                    bump(fromCount, str(d.get("from")));
                    bump(toCount, str(d.get("to")));
                    allTimes.add(minuteOf(d.get("queryTime")));
                }
            }
        } catch (Exception ignored) {
        }

        // 乘车反馈
        try {
            List<Map<String, Object>> rows = feedbackMapper.listByDevice(deviceId, 1000);
            if (rows != null) {
                feedbackCount = rows.size();
                for (Map<String, Object> r : rows) {
                    if ("caught".equals(str(r.get("result")))) caught++;
                    bump(fromCount, str(r.get("from")));
                    bump(toCount, str(r.get("to")));
                    allTimes.add(minuteOf(r.get("createdAt")));
                }
            }
        } catch (Exception ignored) {
        }

        // 闭环动作
        try {
            List<Map<String, Object>> rows = actionMapper.listByDevice(deviceId, 1000);
            if (rows != null) {
                actionCount = rows.size();
                for (Map<String, Object> r : rows) {
                    bump(fromCount, str(r.get("from")));
                    bump(toCount, str(r.get("to")));
                    allTimes.add(minuteOf(r.get("createdAt")));
                }
            }
        } catch (Exception ignored) {
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("queryCount", queryCount);
        out.put("actionCount", actionCount);
        out.put("feedbackCount", feedbackCount);
        out.put("caughtRate", feedbackCount == 0 ? 0.0
                : Math.round(caught * 100.0 / feedbackCount) / 100.0);
        out.put("topFrom", topKey(fromCount));
        out.put("topTo", topKey(toCount));
        out.put("joinDays", joinDays(allTimes));
        return out;
    }

    private static void bump(Map<String, Integer> map, String key) {
        if (key == null || key.isBlank()) {
            return;
        }
        map.put(key, map.getOrDefault(key, 0) + 1);
    }

    private static String topKey(Map<String, Integer> map) {
        String best = "";
        int max = -1;
        for (Map.Entry<String, Integer> e : map.entrySet()) {
            if (e.getValue() > max) {
                max = e.getValue();
                best = e.getKey();
            }
        }
        return best;
    }

    /** 最早记录日期到今天（含）的天数；无记录返回 0 */
    private static long joinDays(List<String> times) {
        LocalDate earliest = null;
        for (String t : times) {
            if (t == null || t.length() < 10) {
                continue;
            }
            try {
                LocalDate d = LocalDate.parse(t.substring(0, 10));
                if (earliest == null || d.isBefore(earliest)) {
                    earliest = d;
                }
            } catch (Exception ignored) {
            }
        }
        return earliest == null ? 0 : ChronoUnit.DAYS.between(earliest, LocalDate.now()) + 1;
    }

    /** 统一时间文案：兼容 String / Date / LocalDateTime，输出 yyyy-MM-dd HH:mm */
    private static String minuteOf(Object o) {
        if (o instanceof Date d) {
            return new SimpleDateFormat("yyyy-MM-dd HH:mm").format(d);
        }
        if (o instanceof LocalDateTime ldt) {
            return ldt.format(MINUTE);
        }
        String s = str(o);
        return s.length() >= 16 ? s.substring(0, 16) : s;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }
}
