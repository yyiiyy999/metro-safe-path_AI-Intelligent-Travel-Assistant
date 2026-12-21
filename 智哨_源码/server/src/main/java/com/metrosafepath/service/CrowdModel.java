package com.metrosafepath.service;

import org.springframework.stereotype.Component;

/**
 * 车站拥挤度推演模型（确定性模拟，basis = SIMULATED）
 *
 * 设计口径：
 * - 同一车站 + 同一时段的输出恒定，不受调用次数与并发影响 —— 排序结果可复现，
 *   用户重复查询不会因为"随机数变了"而拿到不同推荐。
 * - 曲线形状按真实地铁客流规律设定（A2 升级为分钟粒度分段曲线：早高峰 7:30–9:00、
 *   晚高峰 17:30–19:30、午间小回升、22:00 后回落），并加入工作日/周末确定性修正，
 *   峰谷幅度按站名哈希做细粒度抖动，避免所有站一模一样的假数据。
 * - 单独抽成 Component，供车站详情（StationInfoService）与路线偏好引擎
 *   （RoutePlanService）共用同一张"拥挤度地图"，避免两处模型漂移。
 *
 * 接入真实客流数据（AFC 刷卡量 / 车厢载重）后，只需替换 {@link #value} 的实现，
 * 上层排序与展示逻辑无需改动。
 */
@Component
public class CrowdModel {

    /** 运营时段（含末班车收班前后） */
    private static final int OPEN_HOUR = 6;
    private static final int CLOSE_HOUR = 23;

    /**
     * 站点在某一时刻的拥挤度（0–100）。
     *
     * @param station     站名
     * @param minuteOfDay 当天分钟数（0–1439）；跨日运营时刻（如 24:29）由调用方按 24 取模
     */
    public int value(String station, int minuteOfDay) {
        return value(station, minuteOfDay, 1);
    }

    /**
     * 同上，并按"本站有几条线路"加成。
     *
     * 这是模型里唯一的结构项：换乘站的进站客流天然高于普通中间站
     * （两条线的人流在同一处汇集），不体现这一点的话，所有方案的拥挤度
     * 会挤在同一个均值上，"避开拥挤"就退化成永远并列。
     * 线路数来自 stops 表的真实行数，不是编的权重表。
     */
    public int value(String station, int minuteOfDay, int lineCount) {
        return value(station, minuteOfDay, lineCount, 0.0, false);
    }

    /**
     * A2 完整口径：在基础曲线上叠加天气与节假日修正因子（仍为确定性 SIMULATED）。
     *
     * @param weatherSeverity 天气严重度 0–1（0=晴，1=雷雨；来自 WeatherService 的映射）
     * @param holiday         是否节假日（工作日/周末已有星期修正，这里再叠加法定节假日）
     */
    public int value(String station, int minuteOfDay, int lineCount,
                     double weatherSeverity, boolean holiday) {
        int m = Math.floorMod(minuteOfDay, 1440);
        // 运营时段外：按收班前（22:30）处理，避免 3:00 算出"舒适"这种误导
        if (m < OPEN_HOUR * 60 || m > CLOSE_HOUR * 60 + 59) {
            m = 22 * 60 + 30;
        }
        double base = curve(m);                          // 分钟粒度分段客流曲线（0–1）
        // 星期修正：无真实星期输入时，用站名哈希确定性派生（工作日 0–4 / 周末 5–6），
        // 不引入外部时间，保证同输入同输出；接入真实 weekday 后只需替换此判定。
        boolean weekend = (hash(station) % 7) >= 5;
        double dayFactor = weekend ? 0.82 : 1.0;
        // 节假日修正：节假日客流结构更平缓（通勤峰削减），确定性 -12%
        if (holiday) dayFactor *= 0.88;
        // 天气修正：恶劣天气更多人选择地铁，站内客流上浮（0–1 → +0~18%）
        double weatherFactor = 1.0 + Math.max(0, Math.min(1, weatherSeverity)) * 0.18;
        double jitter = ((hash(station + ":" + (m / 30)) % 7) - 3) * 0.02;
        double v = (12 + 78 * base) * dayFactor * weatherFactor * (1 + jitter);
        // 换乘站按真实线路数加权：每多一条线路 +5（保持峰谷形状不变）
        v += Math.max(0, lineCount - 1) * 5;
        return (int) Math.round(Math.max(5, Math.min(95, v)));
    }

    /**
     * A2 分钟粒度分段客流曲线（0–1）：
     * 早高峰 7:30–9:00、晚高峰 17:30–19:30、午间小回升、平峰、22:00 后回落。
     * 分段线性插值保证可复现、无随机数。
     */
    private static double curve(int m) {
        if (m < 450) return lerp(360, 450, 0.20, 0.65, m);       // 6:00–7:30 爬升
        if (m < 490) return lerp(450, 490, 0.65, 1.00, m);       // 7:30–8:10 早高峰升段
        if (m < 540) return lerp(490, 540, 1.00, 0.55, m);       // 8:10–9:00 早高峰降段
        if (m < 690) return lerp(540, 690, 0.55, 0.30, m);       // 9:00–11:30 平峰
        if (m < 750) return lerp(690, 750, 0.30, 0.48, m);       // 11:30–12:30 午间回升
        if (m < 810) return lerp(750, 810, 0.48, 0.32, m);       // 12:30–13:30
        if (m < 1050) return lerp(810, 1050, 0.32, 0.60, m);     // 13:30–17:30 缓升
        if (m < 1100) return lerp(1050, 1100, 0.60, 1.00, m);    // 17:30–18:20 晚高峰升段
        if (m < 1170) return lerp(1100, 1170, 1.00, 0.50, m);    // 18:20–19:30 晚高峰降段
        if (m < 1320) return lerp(1170, 1320, 0.50, 0.22, m);    // 19:30–22:00 回落
        return lerp(1320, 1439, 0.22, 0.08, m);                  // 22:00 后深夜回落
    }

    private static double lerp(int x0, int x1, double y0, double y1, int x) {
        if (x1 == x0) {
            return y0;
        }
        return y0 + (x - x0) * 1.0 / (x1 - x0) * (y1 - y0);
    }

    /** 拥挤度等级文案，与车站详情页保持一致 */
    public String level(int v) {
        if (v < 45) {
            return "舒适";
        }
        if (v < 70) {
            return "正常";
        }
        if (v < 85) {
            return "较拥挤";
        }
        return "拥挤";
    }

    /** 等级对应的视觉严重度，前端据此上色（low / mid / high） */
    public String severity(int v) {
        if (v < 45) {
            return "low";
        }
        if (v < 70) {
            return "mid";
        }
        return "high";
    }

    public static int hash(String s) {
        int h = 7;
        for (char c : s.toCharArray()) {
            h = h * 31 + c;
        }
        return Math.abs(h);
    }
}
