package com.metrosafepath.service;

import com.metrosafepath.mapper.RideFeedbackMapper;
import com.metrosafepath.mapper.UserDataMapper;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 个性化深化（P2）：历史 OD / 通勤习惯学习。
 *
 * 数据源：用户「收藏路线 + 乘车反馈 + 出门提醒」三者的 OD 并集聚合——
 * 查询日志集合不落 deviceId，无法按人归因，故不采用；这里用显式个人数据，
 * 每一份都带来源标注，且完全在用户已授权保存的范围内。
 *
 * 输出两类能力：
 *   1. 常用路线智能推荐：frequentOds —— 按频次排名的 OD 列表；
 *   2. 个性化排序信号：preferredStations —— 常用起终点站集合，供路线排序做有界加成。
 */
@Service
public class PersonalizeService {

    private static final long TTL_MS = 10 * 60 * 1000L;

    private final UserDataMapper userDataMapper;
    private final RideFeedbackMapper feedbackMapper;
    private final Map<String, CacheEntry> cache = new ConcurrentHashMap<>();

    public PersonalizeService(UserDataMapper userDataMapper, RideFeedbackMapper feedbackMapper) {
        this.userDataMapper = userDataMapper;
        this.feedbackMapper = feedbackMapper;
    }

    /** 常用路线智能推荐：收藏/反馈/提醒三源 OD 聚合，按频次倒序 */
    public Map<String, Object> frequentOds(String deviceId, int limit) {
        List<Map<String, Object>> items = new ArrayList<>();
        // ① 收藏（显式偏好，权重最高）
        try {
            List<Map<String, Object>> rows = userDataMapper.listFavorites(deviceId);
            if (rows != null) {
                for (Map<String, Object> r : rows) {
                    items.add(withSource(r, "favorite"));
                }
            }
        } catch (Exception ignored) {
        }
        // ② 乘车反馈（真实历史出行）
        try {
            List<Map<String, Object>> rows = feedbackMapper.listByDevice(deviceId, 500);
            if (rows != null) {
                for (Map<String, Object> r : rows) {
                    items.add(withSource(r, "feedback"));
                }
            }
        } catch (Exception ignored) {
        }
        // ③ 出门提醒（主动设置的规律出行）
        try {
            List<Map<String, Object>> rows = userDataMapper.listReminders(deviceId);
            if (rows != null) {
                for (Map<String, Object> r : rows) {
                    items.add(withSource(r, "reminder"));
                }
            }
        } catch (Exception ignored) {
        }

        Map<String, Agg> aggMap = new LinkedHashMap<>();
        for (Map<String, Object> it : items) {
            String from = str(it.get("from"));
            String to = str(it.get("to"));
            if (from.isBlank() || to.isBlank() || from.equals(to)) {
                continue;
            }
            Agg a = aggMap.computeIfAbsent(from + '\u0001' + to, k -> new Agg(from, to));
            a.count++;
            a.sources.add(str(it.get("source")));
        }

        List<Agg> ranked = new ArrayList<>(aggMap.values());
        ranked.sort((x, y) -> y.count - x.count);
        int cap = Math.max(1, Math.min(20, limit));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Agg a : ranked) {
            if (out.size() >= cap) {
                break;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("from", a.from);
            m.put("to", a.to);
            m.put("count", a.count);
            m.put("sources", new ArrayList<>(a.sources));
            out.add(m);
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("total", ranked.size());
        res.put("items", out);
        res.put("basis", ranked.isEmpty() ? "NONE" : "DERIVED");
        res.put("basisNote", ranked.isEmpty()
                ? "暂无收藏/乘车反馈/出门提醒数据；常用路线会随你的使用自动生成。"
                : "基于本人收藏、乘车反馈与出门提醒聚合（DERIVED），随使用自动更新。");
        return res;
    }

    /** 常用起终点站集合（排序加成信号，带缓存） */
    public Set<String> preferredStations(String deviceId) {
        CacheEntry hit = cache.get(deviceId);
        if (hit != null && System.currentTimeMillis() - hit.at < TTL_MS) {
            return hit.stations;
        }
        Set<String> s = new LinkedHashSet<>();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) frequentOds(deviceId, 6).get("items");
        for (Map<String, Object> o : items) {
            String f = str(o.get("from"));
            String t = str(o.get("to"));
            if (!f.isBlank()) {
                s.add(f);
            }
            if (!t.isBlank()) {
                s.add(t);
            }
        }
        cache.put(deviceId, new CacheEntry(s, System.currentTimeMillis()));
        return s;
    }

    private static Map<String, Object> withSource(Map<String, Object> row, String source) {
        Map<String, Object> m = new LinkedHashMap<>(row);
        m.put("source", source);
        return m;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static final class Agg {
        final String from;
        final String to;
        int count;
        final Set<String> sources = new LinkedHashSet<>();

        Agg(String from, String to) {
            this.from = from;
            this.to = to;
        }
    }

    private static final class CacheEntry {
        final Set<String> stations;
        final long at;

        CacheEntry(Set<String> stations, long at) {
            this.stations = stations;
            this.at = at;
        }
    }
}
