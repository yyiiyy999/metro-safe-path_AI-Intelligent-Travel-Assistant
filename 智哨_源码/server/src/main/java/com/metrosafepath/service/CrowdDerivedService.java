package com.metrosafepath.service;

import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 拥挤度 DERIVED 层：在确定性模拟（SIMULATED）曲线上叠加"查询日志热度"修正。
 *
 * 设计口径（O 级加码，带门控降级）：
 *   - 底座仍是 {@link CrowdModel} 的确定性推演（可复现、无随机）；
 *   - 查询日志热度是"自产真实数据"——某站作为起/终点被查询的次数越多，
 *     代表该站出行需求越集中，据此对推演值做有界偏移；
 *   - 门控：该站查询样本 &lt; {@link #MIN_HEAT} 条时不修正，原样返回 SIMULATED，
 *     避免用几条噪声日志去覆盖一个相对稳定的推演值（宁可不升级，不把数据改坏）。
 *
 * 高德 POI/实时路况修正为可选增强：未配置高德 Key 时自然跳过（本类不依赖它）。
 */
@Component
public class CrowdDerivedService {

    /** 站点最少查询样本数，低于此值不做 DERIVED 修正 */
    private static final int MIN_HEAT = 3;
    /** 统计窗口（天） */
    private static final int DAYS = 14;
    /** 热度缓存 TTL（毫秒）：聚合走 MongoDB，不宜逐请求重算 */
    private static final long TTL_MS = 5 * 60 * 1000L;

    private final CrowdModel crowdModel;
    private final QueryLogService queryLogService;

    private volatile Map<String, Integer> heatCache;
    private volatile int maxHeat;
    private volatile long heatAt;

    public CrowdDerivedService(CrowdModel crowdModel, QueryLogService queryLogService) {
        this.crowdModel = crowdModel;
        this.queryLogService = queryLogService;
    }

    /**
     * 站点拥挤度评估（含依据标注）。
     *
     * @return {value, basis(SIMULATED/DERIVED), heatCount?, heatAdjust?}
     */
    public Map<String, Object> evaluate(String station, int minuteOfDay, int lineCount,
                                        double weatherSeverity, boolean holiday) {
        int base = crowdModel.value(station, minuteOfDay, lineCount, weatherSeverity, holiday);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("value", base);
        out.put("basis", "SIMULATED");
        Map<String, Integer> heat = heatMap();
        if (heat == null || heat.isEmpty()) {
            return out;
        }
        Integer cnt = heat.get(station);
        if (cnt == null || cnt < MIN_HEAT || maxHeat <= 0) {
            return out;
        }
        double ratio = Math.min(1.0, cnt * 1.0 / maxHeat);
        // 热度分位映射到 ±6 的有界偏移：热门站上浮、冷门站下调，幅度小且可解释
        int adjust = (int) Math.round((ratio - 0.5) * 12);
        int derived = clamp(base + adjust);
        out.put("value", derived);
        out.put("basis", "DERIVED");
        out.put("heatCount", cnt);
        out.put("heatAdjust", adjust);
        return out;
    }

    /** 站点热度地图（缓存）。Mongo 不可用时返回空表，不抛异常。 */
    public Map<String, Integer> heatMap() {
        if (heatCache != null && System.currentTimeMillis() - heatAt < TTL_MS) {
            return heatCache;
        }
        Map<String, Integer> h;
        try {
            h = queryLogService.stationHeat(DAYS);
        } catch (Exception e) {
            h = new LinkedHashMap<>();
        }
        int mx = 0;
        for (int v : h.values()) {
            mx = Math.max(mx, v);
        }
        this.heatCache = h;
        this.maxHeat = mx;
        this.heatAt = System.currentTimeMillis();
        return h;
    }

    private static int clamp(int v) {
        return Math.max(5, Math.min(95, v));
    }
}
