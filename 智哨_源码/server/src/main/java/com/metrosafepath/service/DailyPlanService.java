package com.metrosafepath.service;

import com.metrosafepath.mapper.RouteMapper;
import com.metrosafepath.mapper.StopMapper;
import com.metrosafepath.mapper.TransferMapper;
import com.metrosafepath.model.entity.Route;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 日常出行方案（与"末班车优先"完全独立的另一套语义）
 *
 * 回答的问题是「我现在/某时刻出发，怎么走、坐哪班、多久、多少钱」，而不是「最晚几点还能走」。
 * 数据同样来自全天时刻表 + 三源合议载客判定（复用 TripService.dailyRides），
 * 但选车策略是「首班 / 指定时刻之后最近一班」，并把当天可用车次、发车间隔一并返回。
 *
 * - 同线：直接按线路取全天车次。
 * - 跨线（单次换乘）：找两线共同站，分段取车并做时刻接续（到站 + 缓冲 <= 下一段发车），
 *   取指定时刻之后最近的可行组合。
 *
 * basis：时刻/车次来自 GTFS 时刻表（REAL/ESTIMATED 以 trips.data_source 为准）；
 *        票价来自 /api/fare（REAL=高德 或 ESTIMATED）。
 */
@Service
public class DailyPlanService {

    private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm");
    private static final int DEFAULT_TRANSFER_MIN = 5;

    private final TripService tripService;
    private final StopMapper stopMapper;
    private final RouteMapper routeMapper;
    private final TransferMapper transferMapper;
    private final StationInfoService stationInfoService;

    public DailyPlanService(TripService tripService, StopMapper stopMapper,
                            RouteMapper routeMapper, TransferMapper transferMapper,
                            StationInfoService stationInfoService) {
        this.tripService = tripService;
        this.stopMapper = stopMapper;
        this.routeMapper = routeMapper;
        this.transferMapper = transferMapper;
        this.stationInfoService = stationInfoService;
    }

    public Map<String, Object> plan(String rawFrom, String rawTo, String date,
                                    String calendarPref, String atTime) {
        String from = TripService.normalizeStation(rawFrom);
        String to = TripService.normalizeStation(rawTo);
        if (from == null || from.isBlank() || to == null || to.isBlank())
            throw new IllegalArgumentException("缺少必填参数: from / to");
        if (from.equals(to)) throw new IllegalArgumentException("出发站与目的站不能相同");

        List<String> fromLines = stopMapper.findLineIdsByStopName(from);
        List<String> toLines = stopMapper.findLineIdsByStopName(to);
        if (fromLines.isEmpty() || toLines.isEmpty())
            throw new IllegalArgumentException("站点不在当前线网数据中："
                    + (fromLines.isEmpty() ? from : to));

        TripService.QueryContext ctx = tripService.resolveContext(date, calendarPref);
        int afterMin = parseAtTime(atTime); // 未指定时用服务器当前时刻（分钟，允许跨天 0-1500）

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", from);
        out.put("to", to);
        out.put("date", ctx.describe().get("date"));
        out.put("atTime", atTime == null || atTime.isBlank() ? TripService.fmt(afterMin) : atTime);
        out.put("mode", "daily");
        out.put("basis", "SCHEDULE");
        out.put("note", "日常出行方案：按指定时刻（默认当前）推荐首班车与最近一班，"
                + "车次来自全天时刻表并经载客判定过滤；末班车安全请用「末班」模式。");

        // 同线优先
        List<String> same = intersect(new HashSet<>(fromLines), new HashSet<>(toLines));
        if (!same.isEmpty()) {
            Map<String, Object> best = null;
            for (String lid : same) {
                Map<String, Object> seg = tripService.dailyRides(from, to, lid, null, ctx);
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> rides = (List<Map<String, Object>>) seg.get("rides");
                if (rides == null || rides.isEmpty()) continue;
                Map<String, Object> m = sameLinePlan(seg, rides, afterMin, lid);
                if (best == null || nextDep(best) > nextDep(m)) best = m; // 取最近一班更早的线
            }
            if (best != null) {
                putCommon(out, best);
                out.put("sameLine", true);
                out.put("detailKind", "DAILY_SAME");
                attachFare(out, from, to);
                out.put("none", false);
                return out;
            }
        }

        // 跨线：单次换乘
        Map<String, Object> cross = crossLinePlan(from, to, fromLines, toLines, afterMin, ctx);
        if (cross != null) {
            putCommon(out, cross);
            out.put("sameLine", false);
            out.put("detailKind", "DAILY_CROSS");
            attachFare(out, from, to);
            out.put("none", false);
            return out;
        }

        out.put("none", true);
        out.put("detailKind", "NONE");
        out.put("message", "当日未找到可用的日常出行方案，请检查站点或更换日期。");
        return out;
    }

    /** 同线方案：首班 + 最近班 + 车次表 + 间隔 */
    private Map<String, Object> sameLinePlan(Map<String, Object> seg,
                                             List<Map<String, Object>> rides,
                                             int afterMin, String lineId) {
        Map<String, Object> first = rides.get(0);
        Map<String, Object> next = first;
        for (Map<String, Object> r : rides) {
            int dep = intOf(r.get("depMin"));
            if (dep >= afterMin) { next = r; break; }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("firstTrain", first);
        out.put("nextTrain", next);
        out.put("rides", rides.size() <= 60 ? rides : new ArrayList<>(rides.subList(0, 60)));
        out.put("rideCount", rides.size());
        out.put("headwayMin", headway(rides));
        out.put("line", seg.get("line"));
        out.put("legs", List.of("line:" + lineId));
        return out;
    }

    /** 跨线单次换乘方案：两段车按到发接续，取 afterMin 之后最近的可行组合 */
    private Map<String, Object> crossLinePlan(String from, String to,
                                              List<String> fromLines, List<String> toLines,
                                              int afterMin, TripService.QueryContext ctx) {
        Map<String, Object> best = null;
        int bestDep = Integer.MAX_VALUE;
        for (String la : fromLines) {
            for (String lb : toLines) {
                if (la.equals(lb)) continue;
                for (String station : stopMapper.findCommonStations(la, lb)) {
                    Map<String, Object> a = tripService.dailyRides(from, station, la, null, ctx);
                    Map<String, Object> b = tripService.dailyRides(station, to, lb, null, ctx);
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> as = (List<Map<String, Object>>) a.get("rides");
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> bs = (List<Map<String, Object>>) b.get("rides");
                    if (as == null || as.isEmpty() || bs == null || bs.isEmpty()) continue;
                    int buffer = transferBuffer(station);
                    for (Map<String, Object> ar : as) {
                        int aDep = intOf(ar.get("depMin"));
                        if (aDep < afterMin) continue;
                        int aArr = intOf(ar.get("arrMin"));
                        for (Map<String, Object> br : bs) {
                            int bDep = intOf(br.get("depMin"));
                            if (bDep < aArr + buffer) continue; // 接不上
                            int total = intOf(br.get("arrMin")) - aDep;
                            Map<String, Object> m = new LinkedHashMap<>();
                            m.put("firstTrain", as.get(0));
                            m.put("nextTrain", ar);
                            m.put("firstTrainB", bs.get(0));
                            m.put("nextTrainB", br);
                            m.put("transferStation", station);
                            m.put("transferBufferMin", buffer);
                            m.put("totalMin", total);
                            m.put("legs", List.of("line:" + la, "line:" + lb));
                            if (aDep < bestDep) { bestDep = aDep; best = m; }
                            break; // 该 ar 已找到最近接续的 br
                        }
                        if (best != null && aDep >= bestDep) break;
                    }
                }
            }
        }
        return best;
    }

    private void attachFare(Map<String, Object> out, String from, String to) {
        try {
            Map<String, Object> fare = stationInfoService.fare(from, to);
            out.put("fare", fare);
        } catch (Exception e) {
            out.put("fare", null);
        }
    }

    private void putCommon(Map<String, Object> out, Map<String, Object> src) {
        for (Map.Entry<String, Object> e : src.entrySet()) out.put(e.getKey(), e.getValue());
    }

    private int transferBuffer(String station) {
        try {
            Integer v = transferMapper.findTransferMin(station);
            return v == null ? DEFAULT_TRANSFER_MIN : v;
        } catch (Exception e) {
            return DEFAULT_TRANSFER_MIN;
        }
    }

    /** 车次表中位数间隔（相邻发车的常见间隔），用于"约 X 分钟一班" */
    private Integer headway(List<Map<String, Object>> rides) {
        if (rides.size() < 2) return null;
        List<Integer> gaps = new ArrayList<>();
        for (int i = 1; i < rides.size(); i++) {
            int g = intOf(rides.get(i).get("depMin")) - intOf(rides.get(i - 1).get("depMin"));
            if (g > 0 && g < 180) gaps.add(g);
        }
        if (gaps.isEmpty()) return null;
        gaps.sort(Integer::compareTo);
        return gaps.get(gaps.size() / 2);
    }

    private int nextDep(Map<String, Object> plan) {
        Object next = plan.get("nextTrain");
        return next instanceof Map ? intOf(((Map<?, ?>) next).get("depMin")) : Integer.MAX_VALUE;
    }

    /** atTime → 分钟；未指定取服务器当前时刻（Asia/Shanghai） */
    private int parseAtTime(String s) {
        if (s != null && !s.matches("\\d{1,2}:\\d{2}")) {
            throw new IllegalArgumentException("atTime 格式应为 HH:mm");
        }
        if (s != null && !s.isBlank()) {
            String t = s.length() == 4 ? "0" + s : s;
            try {
                LocalTime lt = LocalTime.parse(t, HM);
                return lt.getHour() * 60 + lt.getMinute();
            } catch (Exception e) {
                throw new IllegalArgumentException("atTime 格式应为 HH:mm");
            }
        }
        LocalTime now = LocalTime.now(ZoneId.of("Asia/Shanghai"));
        return now.getHour() * 60 + now.getMinute();
    }

    private static int intOf(Object v) {
        if (v instanceof Number n) return n.intValue();
        if (v instanceof String s) { try { return Integer.parseInt(s); } catch (Exception ignored) {} }
        return 0;
    }

    private static <T> List<T> intersect(Set<T> a, Collection<T> b) {
        List<T> out = new ArrayList<>();
        for (T x : a) if (b.contains(x)) out.add(x);
        return out;
    }
}
