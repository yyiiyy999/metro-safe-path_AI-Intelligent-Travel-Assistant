package com.metrosafepath.service;

import org.springframework.stereotype.Component;

/**
 * 车站拥挤度推演模型（确定性模拟，basis = SIMULATED）
 *
 * 设计口径：
 * - 同一车站 + 同一时段的输出恒定，不受调用次数与并发影响 —— 排序结果可复现，
 *   用户重复查询不会因为"随机数变了"而拿到不同推荐。
 * - 曲线形状按真实地铁客流规律设定（早高峰 8:00、晚高峰 18:00 双峰，午间小回升，
 *   22:00 后回落），峰谷幅度按站名哈希做 ±3 抖动，避免所有站一模一样的假数据。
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
        int hour = Math.floorDiv(minuteOfDay, 60) % 24;
        // 运营时段外：按收班前最后一小时处理，避免 3:00 算出"舒适"这种误导
        if (hour < OPEN_HOUR) {
            hour = CLOSE_HOUR;
        } else if (hour > CLOSE_HOUR) {
            hour = CLOSE_HOUR;
        }
        int h = hash(station);
        int v = 22 + h % 12;
        if (hour == 8) {
            v += 30;
        }
        if (hour == 9) {
            v += 18;
        }
        if (hour == 12 || hour == 13) {
            v += 10;
        }
        if (hour == 18) {
            v += 32;
        }
        if (hour == 19) {
            v += 20;
        }
        if (hour == 22) {
            v += 6;
        }
        v += (h + hour) % 7 - 3;
        // 每多一条线路 +6：三线换乘站比普通站高一档，但不改变峰谷形状
        v += Math.max(0, lineCount - 1) * 6;
        return Math.max(5, Math.min(95, v));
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
