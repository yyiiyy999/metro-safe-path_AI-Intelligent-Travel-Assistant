package com.metrosafepath.service;

import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 动态登车窗口聚合服务。
 *
 * 把「最晚出门反推 + 站点拥挤 + 模型载客概率 + 赶不上兜底」收敛成一个面向个人的决策结果：
 *   - pBoard        ：推演登车概率（模型 serviceProb × 拥挤 × 个人状态 × 时间压力）
 *   - actionSeconds ：剩余可行动秒数（含延误、个人步速、拥挤排队扰动）
 *   - decision      ：走哪个出口、几分钟到站台、坐哪班车
 *   - options       ：赶不上时的可执行方案（复用 fallback 引擎）
 *
 * 数据口径：
 *   时刻 / 车次 / serviceProb 来自真实 MySQL + 模型（REAL）；
 *   拥挤度目前为演示推演（SIMULATED），可由请求参数 crowd 覆盖；
 *   延误为请求参数模拟（INPUT），未接入 ATS 实时信号前默认 0。
 */
@Service
public class BoardingWindowService {

    private final LatestDepartureService latestDepartureService;
    private final FallbackService fallbackService;
    private final StationInfoService stationInfoService;

    public BoardingWindowService(LatestDepartureService latestDepartureService,
                                 FallbackService fallbackService,
                                 StationInfoService stationInfoService) {
        this.latestDepartureService = latestDepartureService;
        this.fallbackService = fallbackService;
        this.stationInfoService = stationInfoService;
    }

    /** 个人状态 → 步速系数 / 登车折减系数 */
    private static double[] profile(String p) {
        if (p == null) return new double[]{1.0, 1.0};
        return switch (p) {
            case "luggage"    -> new double[]{1.25, 0.91};
            case "elderly"    -> new double[]{1.45, 0.84};
            case "accessible" -> new double[]{1.60, 0.78};
            default           -> new double[]{1.0, 1.0};
        };
    }

    public Map<String, Object> compute(String rawFrom, String rawTo, String date, String time,
                                       Integer walk, Integer buffer, String calendar,
                                       String profile, Integer delay, Integer crowd) {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> latest = latestDepartureService.compute(
                rawFrom, rawTo, date, time, walk, buffer, calendar);
        if (latest.get("error") != null) {
            out.put("error", latest.get("error"));
            return out;
        }
        String from = String.valueOf(latest.getOrDefault("from", rawFrom));
        String to = String.valueOf(latest.getOrDefault("to", rawTo));

        int delayMin = delay == null ? 0 : Math.max(0, Math.min(60, delay));
        int walkMin = walk == null ? LatestDepartureService.DEFAULT_WALK : walk;
        int bufferMin = buffer == null ? LatestDepartureService.DEFAULT_BUFFER : buffer;
        double[] pf = profile(profile);
        double paceFactor = pf[0], personalFactor = pf[1];

        // 站点拥挤：默认取站点服务推演值，允许请求覆盖
        int crowdVal = 36;
        String crowdBasis = "SIMULATED";
        Map<String, Object> station = stationInfoService.stationInfo(from, date, calendar);
        if (station.get("error") == null && station.get("crowd") instanceof Map<?, ?> cm) {
            Object cur = cm.get("current");
            if (cur instanceof Number n) crowdVal = n.intValue();
            if (cm.get("basis") != null) crowdBasis = String.valueOf(cm.get("basis"));
        }
        if (crowd != null) { crowdVal = Math.max(0, Math.min(100, crowd)); crowdBasis = "INPUT"; }
        double crowdFactor = 1 - crowdVal / 200.0;

        // 出口建议（站点真实/演示设施数据）
        String exit = "就近出口";
        if (station.get("exits") instanceof List<?> exits && !exits.isEmpty()
                && exits.get(0) instanceof Map<?, ?> e0 && e0.get("name") != null) {
            exit = String.valueOf(e0.get("name"));
        }

        Map<String, Object> lt = asMap(latest.get("lastTrip"));
        Map<String, Object> times = asMap(latest.get("times"));
        int nowMin = LatestDepartureService.resolveNow(time);
        double effWalk = walkMin * paceFactor + (crowdVal > 60 ? (crowdVal - 60) / 10.0 : 0);
        int effBuffer = bufferMin + (crowdVal > 75 ? 1 : 0);

        String latestBoard = times == null ? null : String.valueOf(times.getOrDefault("latestBoard", ""));
        int boardMin = parseMin(latestBoard);
        int adjBoard = boardMin + delayMin;
        int leaveHome = adjBoard - effBuffer - (int) Math.ceil(effWalk);
        double actionMin = leaveHome - nowMin;

        double serviceProb = 0.5;
        if (lt != null && lt.get("serviceProb") instanceof Number n) serviceProb = n.doubleValue();
        double timeFactor = actionMin >= 8 ? 1.0 : Math.max(0, actionMin / 8.0);
        double pBoard = actionMin < 0 ? 0.0
                : Math.min(0.99, serviceProb * crowdFactor * personalFactor * timeFactor);

        boolean missed = actionMin < 0;
        String status = missed ? "MISSED" : "OK";
        String level = pBoard >= 0.7 ? "high" : pBoard >= 0.4 ? "medium" : pBoard > 0 ? "low" : "none";

        // 决策文案
        String arrive = lt == null ? "" : String.valueOf(lt.getOrDefault("arriveTime", ""));
        String tripId = lt == null ? "" : String.valueOf(lt.getOrDefault("tripId", ""));
        String decision = missed
                ? "末班车已错过，建议立即启用下方兜底方案。"
                : "从 " + exit + " 口进站，约 " + String.format("%.1f", effWalk)
                  + " 分钟到站台；" + fmt(adjBoard) + " 发车"
                  + (tripId.isEmpty() ? "" : "（" + tripId + "）")
                  + (arrive.isEmpty() ? "" : "，" + arrive + " 到达") + "。";

        // 兜底方案：仅赶不上时才计算。
        // fallback 内部会重复跑 2–3 次 latestDeparture（全量列车扫描，约 4 秒/次），
        // 赶得上时这些方案用不到，预加载会让接口白等十几秒，因此改为按需计算。
        List<Object> options = new ArrayList<>();
        String fbMessage = "按当前假设仍赶得上，无需兜底方案；赶不上后将自动计算";
        if (missed) {
            Map<String, Object> fb = fallbackService.compute(
                    rawFrom, rawTo, date, time, walk, buffer, calendar);
            if (fb.get("options") instanceof List<?> list) options.addAll(list);
            if (fb.get("message") != null) fbMessage = String.valueOf(fb.get("message"));
        }

        out.put("from", from);
        out.put("to", to);
        out.put("status", status);
        out.put("pBoard", Math.round(pBoard * 1000) / 1000.0);
        out.put("pBoardPct", (int) Math.round(pBoard * 100));
        out.put("level", level);
        out.put("actionSeconds", missed ? 0 : (int) Math.round(actionMin * 60));
        out.put("actionMinutes", missed ? 0 : Math.round(actionMin * 10) / 10.0);
        out.put("latestBoard", fmt(adjBoard));
        out.put("baseBoard", latestBoard);
        out.put("leaveHome", fmt(leaveHome));
        out.put("recommendedExit", exit);
        out.put("decision", decision);
        out.put("tripId", tripId);
        out.put("arriveTime", arrive);
        out.put("serviceProb", serviceProb);
        out.put("crowd", crowdVal);
        out.put("crowdLevel", station.get("crowd") instanceof Map<?, ?> cm ? cm.get("currentLevel") : "");
        out.put("profile", profile == null ? "normal" : profile);
        out.put("delayMinutes", delayMin);
        out.put("effectiveWalkMinutes", Math.round(effWalk * 10) / 10.0);
        out.put("effectiveBufferMinutes", effBuffer);
        out.put("fallbackOptions", options);
        out.put("fallbackMessage", fbMessage);

        Map<String, Object> basis = new LinkedHashMap<>();
        basis.put("time", "REAL");
        basis.put("trip", "REAL");
        basis.put("serviceProb", "REAL_MODEL");
        basis.put("crowd", crowdBasis);
        basis.put("delay", delay == null ? "DEFAULT_0" : "INPUT");
        basis.put("profile", profile == null ? "DEFAULT_NORMAL" : "INPUT");
        out.put("dataBasis", basis);
        out.put("disclaimer", "登车概率为推演值，非官方承诺；时刻与车次经真实列车级校验，拥挤与延误为模拟/输入信号。");
        return out;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    private static int parseMin(String s) {
        if (s == null || s.isBlank()) return 0;
        String[] p = s.split(":");
        try {
            int h = Integer.parseInt(p[0].trim());
            int m = p.length > 1 ? Integer.parseInt(p[1].trim()) : 0;
            return h >= 24 ? h * 60 + m : h * 60 + m;
        } catch (Exception e) { return 0; }
    }

    private static String fmt(int min) {
        int m = min;
        if (m < 0) m += 1440;
        int h = (m / 60) % 24;
        return String.format("%02d:%02d", h, m % 60);
    }
}
