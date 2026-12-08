package com.metrosafepath.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 接口：GET /api/data/quality —— 数据体检。
 *
 * 这不是一个"好看"的接口，而是一个"诚实"的接口：
 * 全网 4701 条车次里官方实测只有 48 条（约 1%），其余为推导/估算。
 * 把这个事实摆在页面上，比在算法上再堆特征更能提升系统的可信度——
 * 用户有权知道屏幕上的时刻是"查到的"还是"算出来的"。
 *
 * 用 JdbcTemplate 直接聚合而不是加 Mapper：
 * 这是只读统计，没有领域对象，写 XML 反而增加维护面。
 */
@Service
public class DataQualityService {

    private final JdbcTemplate jdbc;

    public DataQualityService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Map<String, Object> quality() {
        Map<String, Object> out = new LinkedHashMap<>();

        // ① 数据集版本与生成时间（data_manifest 只有几行，直接读成 map）
        Map<String, String> manifest = new LinkedHashMap<>();
        Map<String, String> manifestUpdated = new LinkedHashMap<>();
        jdbc.query("SELECT item, value, updated_at FROM data_manifest",
                (java.sql.ResultSet rs) -> {
                    manifest.put(rs.getString("item"), rs.getString("value"));
                    manifestUpdated.put(rs.getString("item"), String.valueOf(rs.getDate("updated_at")));
                });
        out.put("datasetVersion", manifest.get("dataset_version"));
        out.put("generatedAt", manifest.get("generated_at"));
        out.put("anomalyCount", asInt(manifest.get("anomaly_count")));
        out.put("updatedAt", manifestUpdated);

        // ② 整体来源分布
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT COUNT(*) AS total,"
                        + " SUM(CASE WHEN data_source = 'REAL' THEN 1 ELSE 0 END) AS real_n,"
                        + " SUM(CASE WHEN data_source = 'DERIVED' THEN 1 ELSE 0 END) AS derived_n,"
                        + " SUM(CASE WHEN data_source = 'ESTIMATED' THEN 1 ELSE 0 END) AS estimated_n"
                        + " FROM trips");
        Map<String, Object> overall = new LinkedHashMap<>();
        int total = 0;
        if (!rows.isEmpty()) {
            Map<String, Object> r = rows.get(0);
            int real = asInt(r.get("real_n"));
            int derived = asInt(r.get("derived_n"));
            int estimated = asInt(r.get("estimated_n"));
            total = asInt(r.get("total"));
            overall.put("real", real);
            overall.put("derived", derived);
            overall.put("estimated", estimated);
            overall.put("total", total);
            overall.put("realRatio", total == 0 ? 0.0 : round4((double) real / total));
            overall.put("nonRealRatio", total == 0 ? 0.0 : round4((double) (total - real) / total));
        }
        out.put("overall", overall);

        // ③ 分线路来源分布（前端做占比条形图）
        List<Map<String, Object>> byRoute = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT route_id, COUNT(*) AS total,"
                        + " SUM(CASE WHEN data_source = 'REAL' THEN 1 ELSE 0 END) AS real_n,"
                        + " SUM(CASE WHEN data_source = 'DERIVED' THEN 1 ELSE 0 END) AS derived_n,"
                        + " SUM(CASE WHEN data_source = 'ESTIMATED' THEN 1 ELSE 0 END) AS estimated_n"
                        + " FROM trips GROUP BY route_id ORDER BY route_id")) {
            int rowTotal = asInt(r.get("total"));
            int rowReal = asInt(r.get("real_n"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("routeId", r.get("route_id"));
            m.put("total", rowTotal);
            m.put("real", rowReal);
            m.put("derived", asInt(r.get("derived_n")));
            m.put("estimated", asInt(r.get("estimated_n")));
            m.put("realRatio", rowTotal == 0 ? 0.0 : round4((double) rowReal / rowTotal));
            byRoute.add(m);
        }
        out.put("byRoute", byRoute);

        // ④ 换乘步行时间的数据依据（功能性 5「换乘分级」会用到，一次给出便于自查）
        List<Map<String, Object>> transferBasis = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT basis, COUNT(*) AS n, MIN(min_transfer_min) AS min_v,"
                        + " MAX(min_transfer_min) AS max_v, ROUND(AVG(min_transfer_min), 2) AS avg_v"
                        + " FROM transfers GROUP BY basis")) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("basis", r.get("basis"));
            m.put("count", asInt(r.get("n")));
            m.put("minMinutes", asInt(r.get("min_v")));
            m.put("maxMinutes", asInt(r.get("max_v")));
            m.put("avgMinutes", r.get("avg_v"));
            transferBasis.add(m);
        }
        out.put("transferBasis", transferBasis);

        out.put("legend", Map.of(
                "REAL", "官方实测时刻表",
                "DERIVED", "由区间运行时分推导",
                "ESTIMATED", "按经验估计"));
        out.put("note", "置信度分级：全部实测=high；含推导/估算=medium；无实测=low（自动加 3 分钟余量）");
        return out;
    }

    private int asInt(Object o) {
        if (o instanceof Number) {
            return ((Number) o).intValue();
        }
        if (o == null) {
            return 0;
        }
        try {
            return Integer.parseInt(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private double round4(double v) {
        return BigDecimal.valueOf(v).setScale(4, java.math.RoundingMode.HALF_UP).doubleValue();
    }
}
