package com.metrosafepath.common;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 时刻数据可信度评估（时间轴上的"这条结论有多可信"）。
 *
 * 为什么需要它：全网 4701 条车次里只有 48 条是官方实测（data_source=REAL），
 * 其余是推导（DERIVED）与估算（ESTIMATED）。如果接口不区分，
 * 用户会把"推算出来的 23:32"当成和"实测的 23:32"一样权威，
 * 而末班车场景里 3 分钟的误差就是滞留在站厅和顺利到家的差别。
 *
 * 分级口径（与作品说明一致，保守优先）：
 *   全部 REAL                        → high
 *   有 REAL，但含 DERIVED / ESTIMATED → medium
 *   一条 REAL 都没有                  → low（并自动加 3 分钟安全余量）
 */
public final class Confidence {

    public static final int LOW_GUARD_MINUTES = 3;

    private Confidence() {
    }

    public static Map<String, Object> of(List<String> dataSources) {
        int real = 0;
        int derived = 0;
        int estimated = 0;
        int unknown = 0;
        if (dataSources != null) {
            for (String s : dataSources) {
                String v = s == null ? "" : s.trim().toUpperCase();
                switch (v) {
                    case "REAL":
                        real++;
                        break;
                    case "DERIVED":
                        derived++;
                        break;
                    case "ESTIMATED":
                        estimated++;
                        break;
                    default:
                        unknown++;
                }
            }
        }

        int total = real + derived + estimated + unknown;
        String level;
        if (total == 0) {
            level = "unknown";
        } else if (real == 0) {
            level = "low";
        } else if (derived == 0 && estimated == 0) {
            level = "high";
        } else {
            level = "medium";
        }

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("level", level);
        m.put("realCount", real);
        m.put("derivedCount", derived);
        m.put("estimatedCount", estimated);
        m.put("unknownCount", unknown);
        m.put("totalCount", total);
        m.put("guardMinutes", "low".equals(level) ? LOW_GUARD_MINUTES : 0);
        m.put("basisField", "trips.data_source");
        m.put("note", note(level, real, derived, estimated));
        return m;
    }

    private static String note(String level, int real, int derived, int estimated) {
        switch (level) {
            case "high":
                return "参与判定的车次时刻全部来自官方时刻表";
            case "medium":
                return "参与判定的 " + (real + derived + estimated) + " 个车次中，"
                        + real + " 个为官方实测，其余为推导/估算，建议适当留出余量";
            case "low":
                return "参与判定的车次时刻中没有官方实测数据，已自动增加 "
                        + LOW_GUARD_MINUTES + " 分钟保守余量";
            default:
                return "缺少数据来源信息，无法评估可信度";
        }
    }

    /** 便捷构造：单个车次 */
    public static Map<String, Object> ofOne(String dataSource) {
        List<String> l = new ArrayList<>();
        if (dataSource != null) {
            l.add(dataSource);
        }
        return of(l);
    }
}
