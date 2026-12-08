package com.metrosafepath.service;

import com.metrosafepath.model.entity.QueryLog;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * 查询日志聚类器（AI 赋能模块②的真实算法实现）。
 *
 * <p>此前簇结构只是对日志做 SQL/聚合分组计数，属于"分桶统计"而非聚类。
 * 本类实现标准 K-Means（k-means++ 初始化），把每条日志映射为 7 维行为向量后
 * 迭代划分，用于识别**出行焦虑的行为模式**，而不是简单地按线路/小时切桶。</p>
 *
 * <p>可复现性：随机种子固定（{@link #SEED}），同一批日志任意次运行得到完全相同的簇划分；
 * 迭代次数、簇内平方和（inertia）一并输出，便于复现核对与答辩现场讲解。</p>
 *
 * <p>小样本降级：日志量不足 {@link #MIN_SAMPLES_PER_CLUSTER} × k 时，
 * K-Means 结果不稳定，自动退回"按结果类型分组"并在输出中标注 mode=grouping，
 * 避免为了凑算法而给出不可信的簇。</p>
 */
@Component
public class QueryLogClusterer {

    /** 固定随机种子：保证同一数据集聚类结果可复现 */
    private static final long SEED = 20260923L;

    /** 每个簇至少需要的样本数，低于此值不做 K-Means */
    private static final int MIN_SAMPLES_PER_CLUSTER = 5;

    /** 最大迭代轮数 */
    private static final int MAX_ITER = 100;

    /** 质心位移收敛阈值（归一化空间，1e-6 已是数值精度级） */
    private static final double TOL = 1e-6;

    /** 默认簇数：对应"深夜失联 / 换乘断点 / 虚假末班车敏感 / 常规确认"四类画像 */
    public static final int DEFAULT_K = 4;

    private static final String[] FEATURES = {
            "hour", "missed", "trap", "nonService", "transfer", "risk", "night"
    };

    private static final String[] FEATURE_DESC = {
            "查询时刻（0-23 归一化）",
            "未查到可达末班车（0/1）",
            "坑人车次数（封顶 5 后归一化）",
            "被过滤的非载客车次数（封顶 5 后归一化）",
            "是否跨线换乘（0/1）",
            "末班车风险等级（HIGH=1 / MEDIUM=0.6 / LOW=0.3）",
            "是否夜间 21 点后（0/1）"
    };

    /**
     * 对日志执行聚类。
     *
     * @param logs 查询日志（null 元素会被跳过）
     * @param k    期望簇数，非法值回落到 {@link #DEFAULT_K}
     * @return 结构化聚类结果，含 features / mode / clusters / iterations / inertia
     */
    public Map<String, Object> cluster(List<QueryLog> logs, int k) {
        List<QueryLog> data = new ArrayList<>();
        if (logs != null) {
            for (QueryLog q : logs) {
                if (q != null) {
                    data.add(q);
                }
            }
        }
        int kk = (k <= 1 || k > 8) ? DEFAULT_K : k;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("features", FEATURES);
        out.put("featureDesc", FEATURE_DESC);
        out.put("sampleSize", data.size());

        // 小样本：不硬套算法，退回分组统计并如实标注
        if (data.size() < kk * MIN_SAMPLES_PER_CLUSTER) {
            out.put("mode", "grouping");
            out.put("reason", String.format(
                    "样本量 %d 低于 K-Means 稳定下限（%d 簇 × %d 条），已退回按结果类型分组统计",
                    data.size(), kk, MIN_SAMPLES_PER_CLUSTER));
            out.put("clusters", groupByResultType(data));
            out.put("iterations", 0);
            out.put("inertia", null);
            return out;
        }

        double[][] x = new double[data.size()][];
        for (int i = 0; i < data.size(); i++) {
            x[i] = vector(data.get(i));
        }

        // ---- k-means++ 初始化 ----
        Random rnd = new Random(SEED);
        double[][] cent = new double[kk][];
        int first = rnd.nextInt(x.length);
        cent[0] = x[first].clone();
        double[] nearest = new double[x.length];
        for (int i = 0; i < x.length; i++) {
            nearest[i] = dist2(x[i], cent[0]);
        }
        for (int c = 1; c < kk; c++) {
            double sum = 0;
            for (double d : nearest) {
                sum += d;
            }
            double r = (sum <= 0 ? 0 : rnd.nextDouble() * sum);
            int pick = -1;
            for (int i = 0; i < nearest.length; i++) {
                r -= nearest[i];
                if (r <= 0) {
                    pick = i;
                    break;
                }
            }
            if (pick < 0) {
                pick = rnd.nextInt(x.length);
            }
            cent[c] = x[pick].clone();
            for (int i = 0; i < x.length; i++) {
                nearest[i] = Math.min(nearest[i], dist2(x[i], cent[c]));
            }
        }

        // ---- 迭代 ----
        int[] assign = new int[x.length];
        int iter = 0;
        for (; iter < MAX_ITER; iter++) {
            // 分配
            boolean changed = false;
            for (int i = 0; i < x.length; i++) {
                int best = 0;
                double bd = Double.MAX_VALUE;
                for (int c = 0; c < kk; c++) {
                    double d = dist2(x[i], cent[c]);
                    if (d < bd) {
                        bd = d;
                        best = c;
                    }
                }
                if (assign[i] != best) {
                    assign[i] = best;
                    changed = true;
                }
            }
            // 更新质心
            double[][] next = new double[kk][];
            int[] count = new int[kk];
            for (int c = 0; c < kk; c++) {
                next[c] = new double[FEATURES.length];
            }
            for (int i = 0; i < x.length; i++) {
                count[assign[i]]++;
                for (int d = 0; d < FEATURES.length; d++) {
                    next[assign[i]][d] += x[i][d];
                }
            }
            double shift = 0;
            for (int c = 0; c < kk; c++) {
                if (count[c] == 0) {
                    // 空簇：用距离自身质心最远的点重启该簇，避免退化
                    int far = farthest(x, next, count, assign);
                    next[c] = x[far].clone();
                    assign[far] = c;
                    count[c] = 1;
                } else {
                    for (int d = 0; d < FEATURES.length; d++) {
                        next[c][d] /= count[c];
                    }
                }
                shift = Math.max(shift, dist2(cent[c], next[c]));
                cent[c] = next[c];
            }
            if (!changed || shift < TOL) {
                iter++;
                break;
            }
        }

        double inertia = 0;
        for (int i = 0; i < x.length; i++) {
            inertia += dist2(x[i], cent[assign[i]]);
        }

        out.put("mode", "kmeans");
        out.put("k", kk);
        out.put("iterations", iter);
        out.put("inertia", round(inertia, 3));
        out.put("seed", SEED);
        List<Map<String, Object>> clusters = describe(data, x, cent, assign, kk);
        out.put("clusters", clusters);
        // 簇规模均衡度：最大簇占比过高说明样本同质，结论只能看趋势，不能当作群体分型
        double maxShare = 0;
        for (Map<String, Object> c : clusters) {
            maxShare = Math.max(maxShare, ((Number) c.get("share")).doubleValue());
        }
        out.put("maxClusterShare", round(maxShare, 3));
        out.put("balanced", maxShare < 0.8);
        if (maxShare >= 0.8) {
            out.put("balanceNote", String.format(
                    "最大簇占 %.0f%%，样本高度同质：当前日志尚不足以支撑稳定的群体分型，"
                            + "簇划分宜作趋势参考，建议积累更多时段与线路的查询后重新聚类。",
                    maxShare * 100));
        }
        return out;
    }

    // ------------------------------------------------------------ 画像输出

    private List<Map<String, Object>> describe(List<QueryLog> data, double[][] x,
                                               double[][] cent, int[] assign, int kk) {
        List<Map<String, Object>> out = new ArrayList<>();
        java.util.Set<String> used = new java.util.HashSet<>();
        int total = data.size();
        for (int c = 0; c < kk; c++) {
            List<Integer> members = new ArrayList<>();
            for (int i = 0; i < assign.length; i++) {
                if (assign[i] == c) {
                    members.add(i);
                }
            }
            if (members.isEmpty()) {
                continue;
            }
            // 统计原始量纲下的画像指标，便于人读
            double hourSum = 0, missed = 0, trapSum = 0, nonSvcSum = 0, transfer = 0, riskSum = 0, night = 0;
            for (int i : members) {
                QueryLog q = data.get(i);
                int h = q.getHour() == null ? 0 : q.getHour();
                hourSum += h;
                if (Boolean.FALSE.equals(q.getHasLast())) {
                    missed++;
                }
                trapSum += q.getTrapCount() == null ? 0 : q.getTrapCount();
                nonSvcSum += q.getNonServiceCount() == null ? 0 : q.getNonServiceCount();
                if (isTransfer(q)) {
                    transfer++;
                }
                riskSum += riskWeight(q.getRiskLevel());
                if (h >= 21) {
                    night++;
                }
            }
            int n = members.size();
            Map<String, Object> profile = new LinkedHashMap<>();
            profile.put("hourAvg", round(hourSum / n, 1));
            profile.put("missedRate", round(missed / n, 3));
            profile.put("trapAvg", round(trapSum / n, 2));
            profile.put("nonServiceAvg", round(nonSvcSum / n, 2));
            profile.put("transferRate", round(transfer / n, 3));
            profile.put("riskAvg", round(riskSum / n, 3));
            profile.put("nightRate", round(night / n, 3));

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", c);
            m.put("size", n);
            m.put("share", round((double) n / total, 3));
            String base = label(profile);
            // 两个簇可能落在同一命名规则里，加序号区分，避免周报出现两个同名簇
            String shown = base;
            int dup = 1;
            while (used.contains(shown)) {
                dup++;
                shown = base + "#" + dup;
            }
            used.add(shown);
            m.put("label", shown);
            m.put("labelBase", base);
            m.put("profile", profile);
            m.put("center", roundAll(cent[c]));
            m.put("samples", samples(data, members));
            m.put("suggestion", suggestion(base));
            out.add(m);
        }
        // 大簇在前，便于周报直接取 Top
        out.sort(Comparator.comparingInt(a -> -((Number) a.get("size")).intValue()));
        for (int i = 0; i < out.size(); i++) {
            out.get(i).put("rank", i + 1);
        }
        return out;
    }

    /** 按簇中心的显著特征命名，规则简单可解释（技术说明中可直接列表说明） */
    private String label(Map<String, Object> p) {
        double night = d(p, "nightRate"), missed = d(p, "missedRate");
        double transfer = d(p, "transferRate"), risk = d(p, "riskAvg");
        double nonSvc = d(p, "nonServiceAvg"), trap = d(p, "trapAvg");
        double hour = d(p, "hourAvg");
        // 判定顺序 = 业务优先级：先看"是否真的走不了"，再看"卡在换乘"，最后才是时段
        if (night >= 0.6 && missed >= 0.4) {
            return "深夜失联型";
        }
        if (transfer >= 0.5 && missed >= 0.25) {
            return "换乘断点型";
        }
        if (transfer >= 0.5) {
            return "换乘主导型";
        }
        if (nonSvc >= 0.5 || (trap >= 0.5 && risk >= 0.5)) {
            return "虚假末班车敏感型";
        }
        if (missed >= 0.5) {
            return "可达性焦虑型";
        }
        if (night >= 0.6) {
            return "夜间预演型";
        }
        if (hour < 18) {
            return "白天预演型";
        }
        return "常规确认型";
    }

    private String suggestion(String lb) {
        switch (lb) {
            case "深夜失联型":
                return "该簇集中在 21 点后且多未查到可达车次，建议在末班车前后 30 分钟推送接驳方案与站点值守信息。";
            case "换乘断点型":
                return "该簇以跨线换乘为主且存在未命中，建议核查换乘站末班车到发衔接窗口是否留有安全余量。";
            case "换乘主导型":
                return "该簇查询以跨线换乘为主且多数可达，说明换乘需求集中；建议在换乘站强化引导标识与换乘耗时提示。";
            case "虚假末班车敏感型":
                return "该簇命中坑人车次或被过滤的非载客车次较多，是「虚假末班车」误导的高发场景，建议强化车次运营类型标注。";
            case "可达性焦虑型":
                return "该簇整体可达性偏低，建议对该 OD 组合做实地核验，确认是否存在真实的接续断点。";
            case "夜间预演型":
                return "该簇发生在夜间但多数仍可赶上末班车，属于出发前的紧张确认；建议提供「最近一班可赶上的车」倒计时提示。";
            case "白天预演型":
                return "该簇发生在白天，多为出行前预演查询，可作为科普与出行引导的投放时段。";
            default:
                return "该簇为常规确认型查询，可作为运力与信息服务的基准对照群。";
        }
    }

    // ------------------------------------------------------------ 降级分组

    private List<Map<String, Object>> groupByResultType(List<QueryLog> data) {
        Map<String, List<Integer>> groups = new LinkedHashMap<>();
        for (int i = 0; i < data.size(); i++) {
            String key = data.get(i).getResultType();
            if (key == null || key.isBlank()) {
                key = "unknown";
            }
            groups.computeIfAbsent(key, z -> new ArrayList<>()).add(i);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, List<Integer>> e : groups.entrySet()) {
            List<Integer> idx = e.getValue();
            double missed = 0;
            double hourSum = 0;
            for (int i : idx) {
                if (Boolean.FALSE.equals(data.get(i).getHasLast())) {
                    missed++;
                }
                hourSum += data.get(i).getHour() == null ? 0 : data.get(i).getHour();
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", out.size());
            m.put("size", idx.size());
            m.put("share", round((double) idx.size() / Math.max(1, data.size()), 3));
            m.put("label", "分组：" + e.getKey());
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("hourAvg", round(hourSum / idx.size(), 1));
            p.put("missedRate", round(missed / idx.size(), 3));
            m.put("profile", p);
            m.put("samples", samples(data, idx));
            m.put("suggestion", "样本量不足，仅作分组参考，待日志积累后重新聚类。");
            out.add(m);
        }
        out.sort(Comparator.comparingInt(a -> -((Number) a.get("size")).intValue()));
        for (int i = 0; i < out.size(); i++) {
            out.get(i).put("rank", i + 1);
        }
        return out;
    }

    // ------------------------------------------------------------ 向量与工具

    /** 把一条日志映射为 7 维行为向量（全部归一化到 [0,1]） */
    private double[] vector(QueryLog q) {
        int h = q.getHour() == null ? 0 : Math.max(0, Math.min(23, q.getHour()));
        double[] v = new double[FEATURES.length];
        v[0] = h / 23.0;
        v[1] = Boolean.FALSE.equals(q.getHasLast()) ? 1.0 : 0.0;
        v[2] = Math.min(5, q.getTrapCount() == null ? 0 : Math.max(0, q.getTrapCount())) / 5.0;
        v[3] = Math.min(5, q.getNonServiceCount() == null ? 0 : Math.max(0, q.getNonServiceCount())) / 5.0;
        v[4] = isTransfer(q) ? 1.0 : 0.0;
        v[5] = riskWeight(q.getRiskLevel());
        v[6] = h >= 21 ? 1.0 : 0.0;
        return v;
    }

    private boolean isTransfer(QueryLog q) {
        String rt = q.getResultType();
        return "transfer".equalsIgnoreCase(rt) || "cross".equalsIgnoreCase(q.getLine());
    }

    private double riskWeight(String level) {
        if (level == null) {
            return 0;
        }
        switch (level.toUpperCase()) {
            case "HIGH":
                return 1.0;
            case "MEDIUM":
                return 0.6;
            case "LOW":
                return 0.3;
            default:
                return 0;
        }
    }

    private double dist2(double[] a, double[] b) {
        double s = 0;
        for (int i = 0; i < a.length; i++) {
            double d = a[i] - b[i];
            s += d * d;
        }
        return s;
    }

    /** 找一个距其当前簇心最远的点，用于空簇重启 */
    private int farthest(double[][] x, double[][] cent, int[] count, int[] assign) {
        int far = 0;
        double best = -1;
        for (int i = 0; i < x.length; i++) {
            if (count[assign[i]] <= 1) {
                continue;
            }
            double d = dist2(x[i], cent[assign[i]]);
            if (d > best) {
                best = d;
                far = i;
            }
        }
        return far;
    }

    private List<Map<String, Object>> samples(List<QueryLog> data, List<Integer> members) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int i = 0; i < members.size() && out.size() < 3; i++) {
            QueryLog q = data.get(members.get(i));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("from", q.getFrom());
            m.put("to", q.getTo());
            m.put("hour", q.getHour());
            m.put("resultType", q.getResultType());
            m.put("riskLevel", q.getRiskLevel());
            out.add(m);
        }
        return out;
    }

    private double[] roundAll(double[] v) {
        double[] r = new double[v.length];
        for (int i = 0; i < v.length; i++) {
            r[i] = round(v[i], 3);
        }
        return r;
    }

    private static double d(Map<String, Object> m, String key) {
        Object v = m.get(key);
        return v instanceof Number ? ((Number) v).doubleValue() : 0;
    }

    private static double round(double v, int digits) {
        double f = Math.pow(10, digits);
        return Math.round(v * f) / f;
    }
}
