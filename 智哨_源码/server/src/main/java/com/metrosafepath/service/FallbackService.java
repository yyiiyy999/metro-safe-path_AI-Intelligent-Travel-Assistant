package com.metrosafepath.service;

import com.metrosafepath.mapper.StopMapper;
import com.metrosafepath.model.entity.Stop;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 接口：GET /api/fallback —— 赶不上末班车时的兜底方案。
 *
 * 定位：/api/last-train 与 /api/latest-departure 回答的是"能不能"，
 * 本类回答的是"不能的话我还能怎么办"。夜间乘客真正需要的是后者。
 *
 * 四类方案，能算的算，算不了的必须明说算不了：
 *   EARLIER_TRIP   压缩步行与安检余量后仍可赶上的同一次车（"跑两步还来得及"）
 *   NEIGHBOR_STOP  走到相邻站上车，换取更晚的发车时刻
 *   TAXI_ESTIMATE  按站间里程粗估的出租车/网约车时间区间
 *   UNAVAILABLE    本系统确实没有数据的能力（夜间公交），给出原因而非编造
 *
 * 三条硬规矩：
 *   ① 判定口径统一 —— "能不能赶上"一律由 LatestDepartureService 给，本类不另立标准，
 *      只在它给出的假设（walk / buffer）之上做"如果换个假设呢"的重算，且把假设写在返回里。
 *   ② 不编造 —— 公交线路号、班次时刻这类没有数据支撑的内容一律走 UNAVAILABLE。
 *   ③ 估算必须自称估算 —— 距离、车速、站间步行时间都是代理值，全部带 basis 与 note。
 */
@Service
public class FallbackService {

    /**
     * 站间步行分钟数的代理值。
     * 没有站点坐标，只能按平均站间距 1.2km、步行 6km/h 折算（约 12 分钟/站）。
     * 这是"最坏侧"的估计：宁可让用户觉得远，也不要让他按乐观值走出去却赶不上。
     */
    private static final int MIN_PER_STOP_WALK = 12;
    /** 平均站间距（km），出租车距离估算的唯一来源 */
    private static final double KM_PER_HOP = 1.2;
    /** 夜间市区平均车速区间（km/h）：含红绿灯与拥堵的保守区间，不是高速通行能力 */
    private static final double TAXI_KMH_LOW = 24.0;
    private static final double TAXI_KMH_HIGH = 34.0;
    /** 压缩后的最小步行时间：再快也不能假设"瞬移"，至少留 2 分钟 */
    private static final int MIN_SPRINT_WALK = 2;
    /** 邻近站最多看前后各几站：再多，走过去的收益必然为负 */
    private static final int MAX_NEIGHBOR_HOPS = 2;

    private final LatestDepartureService latestDepartureService;
    private final TripService tripService;
    private final StopMapper stopMapper;

    public FallbackService(LatestDepartureService latestDepartureService,
                           TripService tripService,
                           StopMapper stopMapper) {
        this.latestDepartureService = latestDepartureService;
        this.tripService = tripService;
        this.stopMapper = stopMapper;
    }

    public Map<String, Object> compute(String rawFrom, String rawTo, String date, String time,
                                       Integer walk, Integer buffer, String calendar) {
        String from = TripService.normalizeStation(rawFrom);
        String to = TripService.normalizeStation(rawTo);
        if (from == null || from.isBlank() || to == null || to.isBlank()) {
            return err("出发站与目的站均不能为空");
        }
        if (from.equals(to)) {
            return err("出发站与目的站不能相同");
        }

        TripService.QueryContext ctx = tripService.resolveContext(date, calendar);
        int walkMin = walk == null ? LatestDepartureService.DEFAULT_WALK : walk;
        int bufferMin = buffer == null ? LatestDepartureService.DEFAULT_BUFFER : buffer;

        // 主判定：完全交给反推服务，保证两个接口不会出现"A 说赶不上、B 说能赶上"
        Map<String, Object> main = latestDepartureService.compute(from, to, date, time,
                walkMin, bufferMin, calendar);
        if (main.get("error") != null) {
            return main;
        }

        boolean feasible = Boolean.TRUE.equals(main.get("feasibleNow"));
        String reason = str(main.get("reason"));
        String status = feasible ? "FEASIBLE"
                : ("TODAY_NO_SERVICE".equals(reason) || "TRANSFER_INFEASIBLE".equals(reason))
                ? "NO_SERVICE" : "MISSED";

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", status);
        out.put("reason", feasible ? "ALREADY_FEASIBLE" : (reason == null ? "MISSED_LAST_TRAIN" : reason));
        out.put("from", from);
        out.put("to", to);
        out.put("queriedAt", main.get("queriedAt"));
        out.put("calendar", main.get("calendar"));
        out.put("calendarInfo", main.get("calendarInfo"));
        out.put("assumedWalk", walkMin);
        out.put("assumedBuffer", bufferMin);

        // 基准：主判定的结论，前端拿它和兜底方案对比
        Map<String, Object> baseline = new LinkedHashMap<>();
        Map<String, Object> mainTrip = asMap(main.get("lastTrip"));
        baseline.put("feasibleNow", feasible);
        baseline.put("slackMinutes", main.get("slackMinutes"));
        baseline.put("tripId", mainTrip == null ? null : mainTrip.get("tripId"));
        baseline.put("boardTime", mainTrip == null ? null : mainTrip.get("boardTime"));
        baseline.put("latestLeaveHome", main.get("times") == null ? null
                : asMap(main.get("times")).get("latestLeaveHome"));
        out.put("baseline", baseline);

        if (feasible) {
            out.put("message", "按当前假设仍赶得上，无需兜底方案；"
                    + "如需更稳的时间安排可用 /api/latest-departure");
            out.put("options", List.of());
            out.put("disclaimer", disclaimer());
            return out;
        }

        Object slack = main.get("slackMinutes");
        out.put("missedByMinutes", slack instanceof Number ? -((Number) slack).intValue() : null);
        out.put("nextServiceDate", main.get("nextServiceDate"));

        List<Map<String, Object>> options = new ArrayList<>();
        Map<String, Object> sprint = sprintOption(from, to, date, time, walkMin, bufferMin, calendar);
        if (sprint != null) {
            options.add(sprint);
        }
        // 统一用同一个"现在几点"，否则同一份响应里各方案的时间基准可能跨分钟
        int nowMin = LatestDepartureService.resolveNow(time);
        options.addAll(neighborOptions(from, to, ctx, mainTrip, walkMin, bufferMin,
                intOf(main.get("effectiveBuffer")), nowMin));
        // 换乘失败联程退路：跨线且主判定无方案时，给出"地铁坐到最近换乘站 + 打车"的分段方案，
        // 而不是把用户丢给一句"无可用方案"。
        boolean crossLineNoService = mainTrip == null && "NO_SERVICE".equals(status);
        if (crossLineNoService) {
            List<Map<String, Object>> plans = partialPlans(from, to, ctx);
            options.addAll(partialTaxiOptions(from, to, plans, walkMin, bufferMin, nowMin));
            if (!plans.isEmpty()) {
                Map<String, Object> best = plans.get(0);
                options.add(taxiOptionHops(from, to,
                        intOf(best.get("hopsA")) + intOf(best.get("hopsB")), "TRANSFER_ROUTE"));
            } else {
                options.add(taxiOption(from, to, mainTrip));
            }
        } else {
            options.add(taxiOption(from, to, mainTrip));
        }
        options.add(busUnavailable());
        options.sort(OPTION_ORDER);

        out.put("options", options);
        // 有几条是真能用的，直接告诉调用方，前端不用自己数
        out.put("actionableCount", options.stream()
                .filter(o -> Boolean.TRUE.equals(o.get("feasible"))).count());
        out.put("message", buildMessage(status, out.get("missedByMinutes"), options));
        out.put("assumptions", assumptions(walkMin, bufferMin));
        out.put("disclaimer", disclaimer());
        return out;
    }

    // ================================================================
    //  ① EARLIER_TRIP —— 压缩余量后仍可赶上
    // ================================================================

    /**
     * 与提示词原文的差异，写在这里以免后来者误解：
     *
     * 原文把这一类叫作"还能赶上更早一班"，但末班车场景下"更早一班"永远比末班车更早，
     * 对已经错过末班车的人毫无意义。真正可执行的同类方案只有一个方向——
     * <b>把步行与安检余量压缩到极限，看同一班车还赶不赶得上</b>。
     * 因此本实现保留 type=EARLIER_TRIP（保持接口契约稳定），但语义是"立刻动身还来得及"，
     * 并把压缩后的假设（walkTight / bufferTight）明写在 detail 里，
     * 满足"口径与 latest-departure 不同时必须用 note 说明差异"的要求。
     */
    private Map<String, Object> sprintOption(String from, String to, String date, String time,
                                             int walkMin, int bufferMin, String calendar) {
        int walkTight = Math.max(MIN_SPRINT_WALK, walkMin / 2);
        int bufferTight = Math.min(bufferMin, 1);
        if (walkTight >= walkMin && bufferTight >= bufferMin) {
            return null;        // 已经是最紧假设，重算没有意义
        }
        Map<String, Object> tight = latestDepartureService.compute(from, to, date, time,
                walkTight, bufferTight, calendar);
        if (tight.get("error") != null
                || !Boolean.TRUE.equals(tight.get("feasibleNow"))) {
            return null;        // 连跑都赶不上，就别给幻觉方案了
        }
        Map<String, Object> lt = asMap(tight.get("lastTrip"));
        Map<String, Object> times = asMap(tight.get("times"));
        if (lt == null || times == null) {
            return null;
        }

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("tripId", lt.get("tripId"));
        detail.put("routeNum", lt.get("routeNum"));
        detail.put("boardTime", lt.get("boardTime"));
        detail.put("arriveTime", lt.get("arriveTime"));
        detail.put("mustLeaveBy", times.get("latestLeaveHome"));
        detail.put("savedWalkMinutes", walkMin - walkTight);
        detail.put("savedBufferMinutes", bufferMin - bufferTight);
        detail.put("walkTight", walkTight);
        detail.put("bufferTight", bufferTight);
        detail.put("urgencyMinutes", tight.get("slackMinutes"));

        Map<String, Object> o = option("EARLIER_TRIP", "立刻动身还赶得上", detail,
                str(lt.get("dataBasis")), true);
        o.put("note", "与 /api/latest-departure 默认假设不同：这里把步行从 " + walkMin
                + " 分钟压到 " + walkTight + " 分钟、安检余量压到 " + bufferTight
                + " 分钟。只有你真的能走这么快才成立，宁早勿晚。");
        return o;
    }

    // ================================================================
    //  ② NEIGHBOR_STOP —— 走到相邻站上车
    // ================================================================

    /**
     * 沿"出发 → 目的"的行驶方向，取前方 1–2 站作为替代上车站。
     *
     * 只在前方站看，是因为只有前方的站才可能"发车更晚"：
     * 后方站的车次必然更早经过，对赶不上末班车的人没有价值。
     *
     * 换来的时间是有代价的：多走 k 站 ≈ k × 12 分钟。
     * 因此这里不只要给出"邻站末班车几点"，还要给出净收益（gain - walkExtra）——
     * 净收益为负时如实说明"不划算"，而不是把一个更晚的时刻包装成解决方案。
     */
    private List<Map<String, Object>> neighborOptions(String from, String to,
                                                      TripService.QueryContext ctx,
                                                      Map<String, Object> mainTrip,
                                                      int walkMin, int bufferMin,
                                                      int effectiveBuffer, int nowMin) {
        List<Map<String, Object>> out = new ArrayList<>();
        Integer baseBoard = mainTrip == null ? null : intOrNull(mainTrip.get("depMin"));

        List<String> fromLines = stopMapper.findLineIdsByStopName(from);
        List<String> toLines = stopMapper.findLineIdsByStopName(to);
        List<String> same = new ArrayList<>(fromLines);
        same.retainAll(toLines);

        if (same.isEmpty()) {
            // 跨线行程的替代上车站会连带改变换乘站，结果不可靠 —— 不做，并说明原因
            Map<String, Object> o = option("NEIGHBOR_STOP", "从邻近站上车",
                    detailNote("跨线行程不做邻近站推算：换乘站点会随之变化，"
                            + "结果无法保证与换乘校验口径一致"), "NONE", false);
            out.add(o);
            return out;
        }

        Set<String> seen = new LinkedHashSet<>();
        for (String lineId : same) {
            List<Stop> stops = stopMapper.findByLine(lineId);
            int iFrom = indexOf(stops, from);
            int iTo = indexOf(stops, to);
            if (iFrom < 0 || iTo < 0) {
                continue;
            }
            int dir = iTo > iFrom ? 1 : -1;
            for (int k = 1; k <= MAX_NEIGHBOR_HOPS; k++) {
                int j = iFrom + k * dir;
                if (j < 0 || j >= stops.size()) {
                    break;
                }
                String name = stops.get(j).getStopName();
                if (name == null || name.equals(from) || name.equals(to) || !seen.add(name)) {
                    continue;
                }
                Map<String, Object> r = tripService.lastTrain(name, to, null, ctx);
                if (r.get("error") != null || r.get("crossLine") != null) {
                    continue;       // 邻站到目的站跨线了，走的是另一条路径，不能用
                }
                Map<String, Object> last = asMap(r.get("last"));
                if (last == null) {
                    continue;
                }
                int board = intOf(last.get("depMin"));
                if (baseBoard != null && board <= baseBoard) {
                    continue;       // 不比原方案晚，等于没帮上忙
                }
                int walkExtra = k * MIN_PER_STOP_WALK;
                int mustLeaveBy = board - (walkMin + walkExtra) - effectiveBuffer;
                boolean ok = mustLeaveBy >= nowMin;

                Map<String, Object> detail = new LinkedHashMap<>();
                detail.put("stopName", name);
                detail.put("lineId", lineId);
                detail.put("hopsAway", k);
                detail.put("walkExtraMinutes", walkExtra);
                detail.put("boardTime", last.get("depTime"));
                detail.put("arriveTime", last.get("arrTime"));
                detail.put("tripId", last.get("tripId"));
                detail.put("mustLeaveBy", TripService.fmt(mustLeaveBy));
                detail.put("gainMinutes", baseBoard == null ? null : board - baseBoard);
                detail.put("netGainMinutes", baseBoard == null ? null : board - baseBoard - walkExtra);

                Map<String, Object> o = option("NEIGHBOR_STOP", "走到「" + name + "」上车",
                        detail, str(last.get("dataSource")), ok);
                o.put("note", ok
                        ? "多走约 " + walkExtra + " 分钟，换来 " + (baseBoard == null ? "更晚" :
                        (board - baseBoard) + " 分钟") + " 的发车余量"
                        : "该站末班车虽晚于原方案，但多走的 " + walkExtra
                        + " 分钟超过延后的 " + (baseBoard == null ? 0 : board - baseBoard)
                        + " 分钟，实际不划算；仅列出供你判断");
                out.add(o);
            }
        }
        return out;
    }

    // ================================================================
    //  ③ TAXI_ESTIMATE —— 按站间里程粗估
    // ================================================================

    /**
     * 站间里程估算：相隔站数 × 1.2km。
     * 相隔站数优先取车次停靠序列的真实段数（准确），拿不到时按乘车时长折算（近似）。
     * 输出区间而不是单点值 —— 夜间路况的不确定性比"平均车速"这个词本身大得多。
     */
    private Map<String, Object> taxiOption(String from, String to, Map<String, Object> mainTrip) {
        Integer hops = null;
        String hopsBasis = "UNKNOWN";
        if (mainTrip != null) {
            // 优先用真实停靠序列段数（latest-departure 已算好并随 lastTrip 返回）
            hops = intOrNull(mainTrip.get("stopHops"));
            if (hops != null && hops > 0) {
                hopsBasis = "STOP_SEQUENCE";
            } else {
                hops = null;
                int rideMin = intOf(mainTrip.get("rideMinutes"));
                if (rideMin > 0) {
                    hops = Math.max(1, (int) Math.round(rideMin / 2.0));
                    hopsBasis = "RIDE_MINUTES_PROXY";
                }
            }
        }
        return taxiOptionHops(from, to, hops, hopsBasis);
    }

    /** 站间里程估算的公共出口：mainTrip 缺失（如换乘失败）时由调用方显式传 hops 与依据 */
    private Map<String, Object> taxiOptionHops(String from, String to, Integer hops, String hopsBasis) {
        if (hops == null || hops <= 0) {
            return option("TAXI_ESTIMATE", "打车预估",
                    detailNote("缺少可用的站间里程信息，无法估算车程"), "NONE", false);
        }

        double km = round1(hops * KM_PER_HOP);
        int lo = (int) Math.ceil(km / TAXI_KMH_HIGH * 60);
        int hi = (int) Math.ceil(km / TAXI_KMH_LOW * 60);

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("from", from);
        detail.put("to", to);
        detail.put("hops", hops);
        detail.put("distanceKm", km);
        detail.put("minutesRange", List.of(lo, hi));
        detail.put("hopsBasis", hopsBasis);
        detail.put("note", "按相隔 " + hops + " 站 × 1.2km 估算里程，夜间市区平均车速取 "
                + (int) TAXI_KMH_LOW + "–" + (int) TAXI_KMH_HIGH
                + "km/h；不含等车、上下车与绕行时间");
        return option("TAXI_ESTIMATE", "打车/网约车（估算）", detail, "ESTIMATED", true);
    }

    // ================================================================
    //  ⑤ PARTIAL_TAXI —— 换乘失败联程退路
    // ================================================================

    /**
     * 跨线换乘在末班时段接续失败时，把"先坐一段地铁到最近换乘站，剩余里程打车"作为一个可执行选项。
     *
     * 为什么不直接判死：换乘失败只说明"整条换乘链"走不通，第一段地铁本身往往还能坐；
     * 让用户坐到最后一段能到的最远站，再用出租车覆盖剩余距离，比空手等车强得多。
     */
    private List<Map<String, Object>> partialTaxiOptions(String from, String to,
                                                         List<Map<String, Object>> plans,
                                                         int walkMin, int bufferMin, int nowMin) {
        List<Map<String, Object>> out = new ArrayList<>();
        int shown = 0;
        for (Map<String, Object> p : plans) {
            if (shown >= 2) {
                break;
            }
            String station = p.get("station") == null ? "" : String.valueOf(p.get("station"));
            String lineNum = p.get("lineNum") == null ? "地铁" : String.valueOf(p.get("lineNum"));
            int boardMin = intOf(p.get("boardMin"));
            int hopsB = intOf(p.get("hopsB"));
            double km = round1(hopsB * KM_PER_HOP);
            int lo = (int) Math.ceil(km / TAXI_KMH_HIGH * 60);
            int hi = (int) Math.ceil(km / TAXI_KMH_LOW * 60);
            int mustLeaveBy = boardMin - walkMin - bufferMin;
            boolean ok = mustLeaveBy >= nowMin;

            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("railTo", station);
            detail.put("lineNum", lineNum);
            detail.put("tripId", p.get("tripId"));
            detail.put("boardTime", p.get("boardTime"));
            detail.put("arriveTransfer", p.get("arriveTime"));
            detail.put("taxiFrom", station);
            detail.put("taxiTo", to);
            detail.put("taxiDistanceKm", km);
            detail.put("taxiMinutesRange", List.of(lo, hi));
            detail.put("mustLeaveBy", TripService.fmt(mustLeaveBy));
            detail.put("remainingHops", hopsB);
            detail.put("urgencyMinutes", boardMin - nowMin);

            Map<String, Object> o = option("PARTIAL_TAXI", "坐地铁到「" + station + "」再打车",
                    detail, "ESTIMATED", ok);
            o.put("note", ok
                    ? "末班接续已断，但可先乘 " + lineNum + " 到「" + station + "」（"
                    + p.get("arriveTime") + " 到），再打车约 " + km + " 公里到「" + to + "」"
                    : "第一段末班 " + p.get("boardTime") + " 也赶不上（需 "
                    + TripService.fmt(mustLeaveBy) + " 前出门），仅列出供参考");
            out.add(o);
            shown++;
        }
        return out;
    }

    /** 枚举"起点线 → 换乘站"的第一段可行末班车，并计算换乘站到目的站的剩余站间里程 */
    private List<Map<String, Object>> partialPlans(String from, String to, TripService.QueryContext ctx) {
        List<Map<String, Object>> plans = new ArrayList<>();
        List<String> fromLines = stopMapper.findLineIdsByStopName(from);
        List<String> toLines = stopMapper.findLineIdsByStopName(to);
        Set<String> seen = new LinkedHashSet<>();
        for (String a : fromLines) {
            for (String b : toLines) {
                if (a.equals(b)) {
                    continue;
                }
                for (String t : stopMapper.findCommonStations(a, b)) {
                    if (t == null || t.equals(from) || t.equals(to)) {
                        continue;
                    }
                    if (!seen.add(a + '|' + b + '|' + t)) {
                        continue;
                    }
                    Map<String, Object> leg = tripService.lastTrainInLine(from, t, a, null, ctx);
                    if (leg == null || leg.get("error") != null || leg.get("crossLine") != null) {
                        continue;
                    }
                    Map<String, Object> last = asMap(leg.get("last"));
                    if (last == null) {
                        continue;
                    }
                    Integer hopsA = hopsBetween(a, from, t);
                    Integer hopsB = hopsBetween(b, t, to);
                    if (hopsA == null || hopsB == null) {
                        continue;
                    }
                    Map<String, Object> line = asMap(leg.get("line"));
                    Map<String, Object> plan = new LinkedHashMap<>();
                    plan.put("station", t);
                    plan.put("lineNum", line == null ? null : line.get("num"));
                    plan.put("boardMin", last.get("depMin"));
                    plan.put("boardTime", last.get("depTime"));
                    plan.put("arriveMin", last.get("arrMin"));
                    plan.put("arriveTime", last.get("arrTime"));
                    plan.put("tripId", last.get("tripId"));
                    plan.put("dataSource", last.get("dataSource"));
                    plan.put("hopsA", hopsA);
                    plan.put("hopsB", hopsB);
                    plans.add(plan);
                }
            }
        }
        // 剩余打车里程越小越优；同里程取第一段发车更晚者
        plans.sort((x, y) -> {
            int hx = intOf(x.get("hopsB"));
            int hy = intOf(y.get("hopsB"));
            if (hx != hy) {
                return Integer.compare(hx, hy);
            }
            return Integer.compare(intOf(y.get("boardMin")), intOf(x.get("boardMin")));
        });
        return plans;
    }

    /** 同一条线上两站相隔的站数；任一站不在该线返回 null（不猜） */
    private Integer hopsBetween(String lineId, String s1, String s2) {
        List<Stop> stops = stopMapper.findByLine(lineId);
        int i1 = -1, i2 = -1;
        for (int i = 0; i < stops.size(); i++) {
            String n = stops.get(i).getStopName();
            if (s1.equals(n)) {
                i1 = i;
            }
            if (s2.equals(n)) {
                i2 = i;
            }
        }
        return (i1 < 0 || i2 < 0) ? null : Math.abs(i2 - i1);
    }

    // ================================================================
    //  ④ UNAVAILABLE —— 老实说没有
    // ================================================================

    private Map<String, Object> busUnavailable() {
        return option("UNAVAILABLE", "夜间公交接驳",
                detailNote("本系统只接入了轨道交通时刻数据，未接入公交线路与实时班次，"
                        + "无法给出可信的夜间公交线路号与发车时刻。"
                        + "如需公交方案，请使用地图类应用或当地公交官方渠道查询。"),
                "NONE", false);
    }

    // ================================================================
    //  组装工具
    // ================================================================

    /** 排序：能用的在前，其次按发车时刻/净收益，信息类与"没有数据"类靠后 */
    private static final Comparator<Map<String, Object>> OPTION_ORDER = (a, b) -> {
        int ra = rank(a);
        int rb = rank(b);
        if (ra != rb) {
            return Integer.compare(ra, rb);
        }
        return Double.compare(score(b), score(a));
    };

    private static int rank(Map<String, Object> o) {
        String type = str(o.get("type"));
        boolean ok = Boolean.TRUE.equals(o.get("feasible"));
        if ("EARLIER_TRIP".equals(type)) {
            return 0;
        }
        if ("PARTIAL_TAXI".equals(type)) {
            return ok ? 1 : 3;
        }
        if ("NEIGHBOR_STOP".equals(type)) {
            return ok ? 1 : 3;
        }
        if ("TAXI_ESTIMATE".equals(type)) {
            return 2;
        }
        return 9;
    }

    private static double score(Map<String, Object> o) {
        Map<String, Object> d = asMap(o.get("detail"));
        if (d == null) {
            return 0;
        }
        Object g = d.get("netGainMinutes");
        if (g instanceof Number) {
            return ((Number) g).doubleValue();
        }
        Object u = d.get("urgencyMinutes");
        if (u instanceof Number) {
            return ((Number) u).doubleValue();
        }
        return 0;
    }

    private Map<String, Object> option(String type, String title, Map<String, Object> detail,
                                      String basis, boolean feasible) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("type", type);
        o.put("title", title);
        o.put("detail", detail);
        o.put("basis", basis);
        o.put("feasible", feasible);
        return o;
    }

    private Map<String, Object> detailNote(String reason) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("reason", reason);
        return d;
    }

    private Map<String, Object> assumptions(int walkMin, int bufferMin) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("walk", walkMin);
        a.put("buffer", bufferMin);
        a.put("walkPerStopProxyMinutes", MIN_PER_STOP_WALK);
        a.put("kmPerHop", KM_PER_HOP);
        a.put("taxiSpeedRangeKmh", List.of((int) TAXI_KMH_LOW, (int) TAXI_KMH_HIGH));
        a.put("note", "站间步行时间与里程均为代理值（无站点坐标），仅用于排序与量级判断");
        return a;
    }

    private String buildMessage(String status, Object missedBy, List<Map<String, Object>> options) {
        if ("NO_SERVICE".equals(status)) {
            return "当日该方向已无载客车次，以下是可考虑的替代方式";
        }
        StringBuilder sb = new StringBuilder("末班车已发出");
        if (missedBy instanceof Number) {
            sb.append(" ").append(((Number) missedBy).intValue()).append(" 分钟");
        }
        sb.append("，以下是可考虑的替代方式");
        long actionable = options.stream().filter(o -> Boolean.TRUE.equals(o.get("feasible"))).count();
        sb.append(actionable == 0 ? "（其中没有一条能保证让你今晚到达，请优先考虑打车）" : "");
        return sb.toString();
    }

    private String disclaimer() {
        return "以上为推算建议，实际以运营方公告与现场为准；打车时间为估算区间，不含等待";
    }

    private int indexOf(List<Stop> stops, String name) {
        for (int i = 0; i < stops.size(); i++) {
            if (name.equals(stops.get(i).getStopName())) {
                return i;
            }
        }
        return -1;
    }

    private Map<String, Object> err(String msg) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("error", msg);
        return e;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static int intOf(Object o) {
        return o instanceof Number ? ((Number) o).intValue() : 0;
    }

    private static Integer intOrNull(Object o) {
        return o instanceof Number ? ((Number) o).intValue() : null;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }
}
