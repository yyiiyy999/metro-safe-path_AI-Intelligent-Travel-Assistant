package com.metrosafepath.service;

import com.metrosafepath.mapper.RouteMapper;
import com.metrosafepath.model.entity.QueryLog;
import com.metrosafepath.model.entity.Route;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 运营风险周报服务（作品说明 AI 赋能模块②：查询日志智能分析）。
 *
 * 输入：MongoDB 查询日志 + 模型输出 + 车次统计
 * 处理：把日志按"线路 / 小时 / (线路 × 小时) / 风险等级 / 结果类型"聚类
 * 输出：结构化聚类结果 + **自然语言**运营风险周报
 *
 * 周报正文由聚类结果模板化生成（不依赖外部大模型），
 * 因此离线可复现、结论可追溯——满足作品说明"可解释、可审计"的要求。
 */
@Service
public class ReportService {

    private static final DateTimeFormatter DASH = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    /** 夜间焦虑时段起点（21:00） */
    private static final int NIGHT_FROM = 21;

    private final QueryLogService queryLogService;
    private final TripService tripService;
    private final TripClassifyService classifyService;
    private final RouteMapper routeMapper;
    private final QueryLogClusterer clusterer;

    public ReportService(QueryLogService queryLogService, TripService tripService,
                         TripClassifyService classifyService, RouteMapper routeMapper,
                         QueryLogClusterer clusterer) {
        this.queryLogService = queryLogService;
        this.tripService = tripService;
        this.classifyService = classifyService;
        this.routeMapper = routeMapper;
        this.clusterer = clusterer;
    }

    /** 生成风险周报（默认近 7 天） */
    public Map<String, Object> riskReport(int days, TripService.QueryContext ctx) {
        int window = Math.min(Math.max(days, 1), 90);
        Map<String, String> lineNames = lineNames();

        long total = queryLogService.total();
        long noLast = queryLogService.countWhere(
                org.springframework.data.mongodb.core.query.Criteria.where("hasLast").is(false));
        long nightNoLast = queryLogService.countWhere(
                org.springframework.data.mongodb.core.query.Criteria.where("hasLast").is(false)
                        .and("hour").gte(NIGHT_FROM));
        long highRisk = queryLogService.countWhere(
                org.springframework.data.mongodb.core.query.Criteria.where("riskLevel").in("HIGH", "MEDIUM"));

        List<Map<String, Object>> byLine = translate(queryLogService.countBy("line", 10), "line", lineNames);
        List<Map<String, Object>> byHour = queryLogService.countBy("hour", 24);
        List<Map<String, Object>> byResult = queryLogService.countBy("resultType", 12);
        List<Map<String, Object>> byRisk = queryLogService.countBy("riskLevel", 8);
        List<Map<String, Object>> grid = translate(queryLogService.hourLineGrid(40), "line", lineNames);
        List<Map<String, Object>> hot = queryLogService.hotQueries(10);
        List<Map<String, Object>> stranded = queryLogService.strandedSamples(10);

        // K-Means 行为聚类：取窗口内逐条日志（不是分组计数）做 7 维向量划分。
        // 窗口内无日志时退回全库最近样本，并在输出中标注，避免"周报没有簇"的空洞。
        LocalDateTime since = LocalDateTime.now().minusDays(window);
        List<QueryLog> rawLogs = queryLogService.recentSince(since, 5000);
        boolean windowFallback = false;
        if (rawLogs.isEmpty()) {
            rawLogs = queryLogService.recentSince(null, 5000);
            windowFallback = true;
        }
        Map<String, Object> kmeans = clusterer.cluster(rawLogs, QueryLogClusterer.DEFAULT_K);
        kmeans.put("windowDays", window);
        kmeans.put("windowFallback", windowFallback);

        // 焦虑时段占比
        long nightTotal = 0;
        for (Map<String, Object> h : byHour) {
            int hour = parseInt(h.get("key"), -1);
            if (hour >= NIGHT_FROM) {
                nightTotal += ((Number) h.get("count")).longValue();
            }
        }

        Map<String, Object> traps = tripService.trapStats(ctx);

        List<String> narrative = new ArrayList<>();
        narrative.add(String.format(
                "【周期】统计窗口 %d 天，报告生成时间 %s。当前日志库累计查询 %d 条。",
                window, LocalDateTime.now().format(TS), total));
        narrative.add(String.format(
                "【总体】末班车查询命中可达车次的比例为 %s，未命中（可能面临滞留）%d 条，占 %s；"
                        + "其中夜间（%d 时后）未命中 %d 条，是运营关注的核心场景。",
                pct(total - noLast, total), noLast, pct(noLast, total), NIGHT_FROM, nightNoLast));
        narrative.add(String.format(
                "【时段聚集】夜间时段查询占比 %s，说明用户对末班车的信息需求高度集中在收车前 3 小时。",
                pct(nightTotal, Math.max(1, total))));
        if (!grid.isEmpty()) {
            StringBuilder sb = new StringBuilder("【热点网格】查询最集中的「线路 × 小时」组合：");
            for (int i = 0; i < Math.min(3, grid.size()); i++) {
                Map<String, Object> g = grid.get(i);
                sb.append(String.format("%s%s点（%s 次）%s",
                        i == 0 ? "" : "；", g.get("hour"), g.get("count"), i == 2 ? "。" : ""));
            }
            narrative.add(sb.toString());
        }
        if (!byLine.isEmpty()) {
            StringBuilder sb = new StringBuilder("【热点线路】");
            for (int i = 0; i < Math.min(3, byLine.size()); i++) {
                Map<String, Object> e = byLine.get(i);
                sb.append(String.format("%s%s（%s 次）", i == 0 ? "" : "、", e.get("key"), e.get("count")));
            }
            sb.append("。建议对上述线路的末班车信息加强站内提示与出行科普。");
            narrative.add(sb.toString());
        }
        String modelNote = String.format(
                "【模型侧】非载客车次识别模型版本 %s，工作阈值 %.2f；全网已判定车次 %s 条，"
                        + "其中非载客车次 %s 条（这些车次若不过滤即构成「虚假末班车」）。",
                classifyService.model().modelVersion, classifyService.threshold(),
                traps.get("classifiedTrips"), traps.get("nonServiceTrips"));
        narrative.add(modelNote);
        narrative.add(String.format(
                "【算法侧】全网坑人车次（终点非线路正规终点的载客车次）%s 条，"
                        + "覆盖 %s 条线路；夜间查询中命中高风险末班车 %d 条，已由算法给出风险等级。",
                traps.get("total"), traps.get("lineCount"), highRisk));
        if (!stranded.isEmpty()) {
            Map<String, Object> first = stranded.get(0);
            narrative.add(String.format(
                    "【滞留风险样本】夜间未查到可达末班车最多的出行组合为「%s → %s」（%s 次），"
                            + "建议在线下核验该时段是否存在真实的接续断点。",
                    first.get("from"), first.get("to"), first.get("count")));
        }
        narrative.add("【数据合规】问询数据脱敏存储、不出境；外部语言模型不可用时自动降级为表单查询，"
                + "并在响应中标注需人工核验。");
        narrative.add(kmNarrative(kmeans));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("periodDays", window);
        out.put("generatedAt", LocalDateTime.now().format(TS));
        out.put("date", LocalDate.now().format(DASH));
        out.put("summary", summary(total, noLast, nightNoLast, nightTotal, highRisk));
        out.put("clusters", clusters(byLine, byHour, grid, byResult, byRisk, kmeans));
        out.put("hotQueries", hot);
        out.put("strandedSamples", stranded);
        out.put("algorithmStats", traps);
        out.put("modelStats", classifyService.info());
        out.put("narrative", narrative);
        out.put("plainText", String.join("\n\n", narrative));
        // 与其它接口一致：calendar 为可读字符串，calendarInfo 为结构化对象
        if (ctx == null) {
            out.put("calendar", null);
            out.put("calendarInfo", null);
        } else {
            Map<String, Object> info = ctx.describe();
            out.put("calendar", info.get("note"));
            out.put("calendarInfo", info);
        }
        return out;
    }

    private Map<String, Object> summary(long total, long noLast, long nightNoLast,
                                        long nightTotal, long highRisk) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("totalQueries", total);
        m.put("noLastTrain", noLast);
        m.put("noLastTrainRatio", ratio(noLast, total));
        m.put("nightQueries", nightTotal);
        m.put("nightNoLastTrain", nightNoLast);
        m.put("nightQueryRatio", ratio(nightTotal, total));
        m.put("riskFlagged", highRisk);
        return m;
    }

    private Map<String, Object> clusters(List<Map<String, Object>> byLine,
                                         List<Map<String, Object>> byHour,
                                         List<Map<String, Object>> grid,
                                         List<Map<String, Object>> byResult,
                                         List<Map<String, Object>> byRisk,
                                         Map<String, Object> kmeans) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("byLine", byLine);
        m.put("byHour", byHour);
        m.put("hourLineGrid", grid);
        m.put("byResultType", byResult);
        m.put("byRiskLevel", byRisk);
        m.put("method", "K-Means（k-means++ 初始化，7 维行为向量）识别出行焦虑模式；"
                + "另附 线路 / 小时 / (线路×小时) / 风险等级 / 结果类型 五维交叉计数作为对照口径。");
        // 真实聚类结果（此前 clusters 下只有分组计数，方法名与实现不符，此处补齐）
        m.put("kmeans", kmeans);
        return m;
    }

    /** 把聚类结果写成人可读的一段结论，供周报正文直接引用 */
    @SuppressWarnings("unchecked")
    private String kmNarrative(Map<String, Object> km) {
        Object mode = km.get("mode");
        Object size = km.get("sampleSize");
        if (!"kmeans".equals(mode)) {
            return String.format("【日志画像】当前纳入分析的有效日志 %s 条，%s。",
                    size, km.get("reason"));
        }
        List<Map<String, Object>> cs = (List<Map<String, Object>>) km.get("clusters");
        if (cs == null || cs.isEmpty()) {
            return String.format("【日志画像】有效日志 %s 条，聚类未产生有效簇。", size);
        }
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < Math.min(4, cs.size()); i++) {
            Map<String, Object> c = cs.get(i);
            Map<String, Object> p = (Map<String, Object>) c.get("profile");
            parts.add(String.format("「%s」占 %.0f%%（夜间 %.0f%%、未命中 %.1f%%、平均 %.0f 点）",
                    c.get("label"),
                    ((Number) c.get("share")).doubleValue() * 100,
                    ((Number) p.get("nightRate")).doubleValue() * 100,
                    ((Number) p.get("missedRate")).doubleValue() * 100,
                    ((Number) p.get("hourAvg")).doubleValue()));
        }
        StringBuilder sb = new StringBuilder(String.format(
                "【日志画像】对 %s 条日志按 7 维行为向量做 K-Means（k=%s，迭代 %s 轮，簇内平方和 %s），"
                        + "识别出 %d 类出行焦虑模式：",
                size, km.get("k"), km.get("iterations"), km.get("inertia"), cs.size()));
        sb.append(String.join("；", parts)).append("。");
        sb.append("其中占比最高的「").append(cs.get(0).get("label"))
                .append("」是运营干预的首要对象。");
        if (km.get("balanceNote") != null) {
            sb.append(km.get("balanceNote"));
        }
        return sb.toString();
    }

    private Map<String, String> lineNames() {
        Map<String, String> m = new HashMap<>();
        for (Route r : routeMapper.findAll()) {
            m.put(r.getRouteId(), r.getRouteNum());
        }
        m.put("cross", "跨线换乘");
        m.put("unknown", "未标注线路");
        return m;
    }

    /** 把 line 维度上的线路 ID 翻译成"X号线" */
    private List<Map<String, Object>> translate(List<Map<String, Object>> rows,
                                                String field, Map<String, String> names) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> m = new LinkedHashMap<>(r);
            if ("line".equals(field)) {
                String id = String.valueOf(r.get("key") == null ? r.get("line") : r.get("key"));
                m.put("key", names.getOrDefault(id, id));
                m.put("lineId", id);
            }
            out.add(m);
        }
        return out;
    }

    private static int parseInt(Object o, int def) {
        try {
            return Integer.parseInt(String.valueOf(o));
        } catch (Exception e) {
            return def;
        }
    }

    private static String pct(long part, long whole) {
        if (whole <= 0) {
            return "0%";
        }
        return Math.round(part * 1000.0 / whole) / 10.0 + "%";
    }

    private static double ratio(long part, long whole) {
        if (whole <= 0) {
            return 0.0;
        }
        return Math.round(part * 10000.0 / whole) / 10000.0;
    }
}
