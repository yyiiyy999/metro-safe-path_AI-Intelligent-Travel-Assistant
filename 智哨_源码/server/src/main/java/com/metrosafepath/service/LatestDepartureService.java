package com.metrosafepath.service;

import com.metrosafepath.common.Confidence;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 接口：GET /api/latest-departure —— 最晚出发时间反推。
 *
 * 与 /api/last-train 的区别是"回答的方向相反"：
 *   last-train       —— 给定时刻，问"还能不能赶上最后一班"
 *   latest-departure —— 给定目的地，反推"我几点必须出门 / 现在跑还来不来得及"
 *
 * 判定口径（复用，不新建）：
 *   ① 可达性完全复用 TripService 的车次级判定（逐车次校验停靠序列 + 非载客车次过滤），
 *      本类不重新实现任何"这趟车能不能到"的逻辑，避免两套口径打架；
 *   ② 反推链：T_board（最晚可乘车次发车） → T_station（最晚到站） → T_home（最晚出门）
 *      T_station = T_board - buffer（安检与站台余量，默认 2 分钟）
 *      T_home    = T_station - walk（步行到站，默认 8 分钟）
 *   ③ slack = T_board - buffer - walk - now，>= 0 表示现在出发仍赶得上；
 *      这个数就是"还能磨蹭几分钟"，比布尔值有用得多。
 *
 * 时区固定 Asia/Shanghai：系统面向成都地铁，服务器时区可能是 UTC，
 * 用系统默认时区会在凌晨算错一天，所以显式指定。
 */
@Service
public class LatestDepartureService {

    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    public static final int DEFAULT_WALK = 8;
    public static final int DEFAULT_BUFFER = 2;
    /** 找"下一个有服务的日期"时最多往后看几天，避免无服务日历下无限循环 */
    private static final int MAX_LOOKAHEAD_DAYS = 7;

    private final TripService tripService;
    private final CalendarService calendarService;
    private final ProfileService profileService;
    private final OfficialAnnouncementService announcementService;

    public LatestDepartureService(TripService tripService, CalendarService calendarService,
                                  ProfileService profileService,
                                  OfficialAnnouncementService announcementService) {
        this.tripService = tripService;
        this.calendarService = calendarService;
        this.profileService = profileService;
        this.announcementService = announcementService;
    }

    /**
     * 反推主入口。
     *
     * @param time 期望出发时刻 HH:MM；为空表示"就是现在"
     *             允许 24:00–29:59 表示跨日运营时段（与 last-train 口径一致）
     */
    public Map<String, Object> compute(String rawFrom, String rawTo, String date, String time,
                                       Integer walk, Integer buffer, String calendar) {
        return compute(rawFrom, rawTo, date, time, walk, buffer, calendar, null);
    }

    public Map<String, Object> compute(String rawFrom, String rawTo, String date, String time,
                                       Integer walk, Integer buffer, String calendar,
                                       String deviceId) {
        String from = TripService.normalizeStation(rawFrom);
        String to = TripService.normalizeStation(rawTo);
        TripService.QueryContext ctx = tripService.resolveContext(date, calendar);

        int walkMin = walk == null ? DEFAULT_WALK : walk;
        int bufferMin = buffer == null ? DEFAULT_BUFFER : buffer;
        int nowMin = resolveNow(time);

        // O17 个性化缓冲：基于本人真实乘车反馈的"没赶上率"折算安全余量（只增不减）。
        int personalBuf = 0;
        Map<String, Object> pb = null;
        if (deviceId != null && !deviceId.isBlank()) {
            pb = profileService.personalBuffer(deviceId.trim());
            personalBuf = asInt(pb.get("bufferMinutes"));
        }

        // 先按"同线"尝试：能同线就同线，跨线才走换乘反推。
        // 注意这里 minDep 传 null —— 反推要的是"当天最后一班"，不能被用户的期望时刻截断。
        Map<String, Object> sameLine = tripService.lastTrain(from, to, null, ctx);
        if (sameLine.get("error") != null) {
            return errMap(String.valueOf(sameLine.get("error")));
        }

        Map<String, Object> out = (sameLine.get("crossLine") != null)
                ? crossLine(from, to, ctx, nowMin, walkMin, bufferMin, personalBuf)
                : singleLine(from, to, ctx, nowMin, walkMin, bufferMin, personalBuf, sameLine);

        if (out.get("error") != null) {
            return out;
        }
        // 有末班车但已经赶不上，与"当日压根没有车"是两种完全不同的处境：
        // 前者要告诉用户错过多长时间、并指向兜底方案；后者只能给次日信息。
        if (Boolean.FALSE.equals(out.get("feasibleNow")) && out.get("lastTrip") != null
                && out.get("reason") == null) {
            Map<String, Object> lastTrip = asMap(out.get("lastTrip"));
            out.put("reason", "MISSED_LAST_TRAIN");
            out.put("message", "末班车 " + lastTrip.get("boardTime") + " 已发出，当前时刻赶不上；"
                    + "可在下方查看替代方案");
        }
        out.put("from", from);
        out.put("to", to);
        out.put("queriedAt", String.format("%02d:%02d", (nowMin / 60) % 24, nowMin % 60));
        out.put("calendar", ctx.describe().get("calendar"));
        out.put("calendarInfo", ctx.describe().get("calendarInfo"));
        out.put("assumptions", assumptions(walkMin, bufferMin, out.get("transferBasis")));
        // O17 个性化缓冲：随响应返回依据，便于评审追溯"多留这几分钟凭什么"
        if (pb != null) {
            out.put("personalBufferMinutes", pb.get("bufferMinutes"));
            out.put("personalBufferBasis", pb.get("basis"));
            out.put("personalBufferNote", pb.get("note"));
        }
        // P1 官方公告 → 运营事件 overlay：诚实标注 ANNOUNCEMENT，不伪造精确时刻
        Map<String, Object> lastTrip = asMap(out.get("lastTrip"));
        String routeNum = lastTrip == null ? null : String.valueOf(lastTrip.get("routeNum"));
        Map<String, Object> overlay = announcementService.overlayFor(
                (routeNum == null || routeNum.isBlank() || "null".equals(routeNum)) ? null : routeNum);
        if (overlay != null) {
            out.put("operationOverlay", overlay);
            // 公告给出明确线路与延长时间时，给出"可能的最晚发车"参考（仅参考，不改主判定）
            Integer ext = overlay.get("minutes") instanceof Number n ? n.intValue() : null;
            if (ext != null && lastTrip != null && lastTrip.get("depMin") instanceof Number dep) {
                out.put("operationOverlayExtendedBoard", TripService.fmt(dep.intValue() + ext));
            }
        }
        out.put("disclaimer", "以上时刻为推算建议，实际以车站公告与运营方信息为准");
        return out;
    }

    // ================================================================
    //  同线单段反推
    // ================================================================

    private Map<String, Object> singleLine(String from, String to, TripService.QueryContext ctx,
                                           int nowMin, int walkMin, int bufferMin, int personalBuf,
                                           Map<String, Object> lastTrainResult) {
        Map<String, Object> last = asMap(lastTrainResult.get("last"));
        if (last == null) {
            return noService(from, to, ctx, nowMin, walkMin, bufferMin, "TODAY_NO_SERVICE");
        }

        int depMin = asInt(last.get("depMin"));
        int arrMin = asInt(last.get("arrMin"));
        Map<String, Object> line = asMap(lastTrainResult.get("line"));

        // 置信度低（无任何官方实测时刻）时自动加保守余量：
        // 这类 OD 的"能赶上"最可能是错的，宁可让用户早出门 3 分钟。
        Map<String, Object> conf = Confidence.of(tripSources(lastTrainResult));
        int guard = asInt(conf.get("guardMinutes"));
        int baseEffBuffer = bufferMin + guard;
        int effBuffer = baseEffBuffer + personalBuf;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("feasibleNow", depMin - effBuffer - walkMin - nowMin >= 0);
        out.put("feasibleWithoutPersonalBuffer", depMin - baseEffBuffer - walkMin - nowMin >= 0);
        out.put("slackMinutes", depMin - effBuffer - walkMin - nowMin);
        out.put("lastTrip", trip(depMin, arrMin, last, line, from, to, "REAL".equals(
                String.valueOf(last.get("dataSource"))) ? "REAL" : "ESTIMATED"));
        out.put("times", times(depMin, walkMin, effBuffer));
        out.put("steps", singleSteps(from, to, depMin, arrMin, walkMin, effBuffer, last));
        out.put("confidence", conf);
        out.put("effectiveBuffer", effBuffer);
        out.put("guardMinutes", guard);
        // 同线单段没有换乘，直接取车次自身的数据来源作为"依据等级"
        out.put("transferBasis", null);
        out.put("dataBasis", last.get("dataSource"));
        return out;
    }

    /** 单段结论涉及的车次时刻来源：末班车 + 全部告警车次 */
    private List<String> tripSources(Map<String, Object> lastTrainResult) {
        List<String> srcs = new ArrayList<>();
        Map<String, Object> last = asMap(lastTrainResult.get("last"));
        if (last != null) {
            srcs.add(String.valueOf(last.get("dataSource")));
        }
        if (lastTrainResult.get("traps") instanceof List) {
            for (Object o : (List<?>) lastTrainResult.get("traps")) {
                Map<String, Object> t = asMap(o);
                if (t != null) {
                    srcs.add(String.valueOf(t.get("dataSource")));
                }
            }
        }
        return srcs;
    }

    // ================================================================
    //  跨线换乘反推
    // ================================================================

    private Map<String, Object> crossLine(String from, String to, TripService.QueryContext ctx,
                                          int nowMin, int walkMin, int bufferMin, int personalBuf) {
        Map<String, Object> jr = tripService.journey(from, to, ctx);
        if (jr.get("error") != null) {
            return errMap(String.valueOf(jr.get("error")));
        }
        if (jr.get("sameLine") != null) {
            // 理论上不会到这里（sameLine 分支已在入口判掉），留下兜底避免 NPE
            return errMap("两站位于同一线路，请重试（内部路由异常）");
        }
        Map<String, Object> best = asMap(jr.get("best"));
        if (best == null || Boolean.FALSE.equals(jr.get("feasible"))) {
            Map<String, Object> ns = noService(from, to, ctx, nowMin, walkMin, bufferMin,
                    "TRANSFER_INFEASIBLE");
            ns.put("reason", jr.get("reason") == null
                    ? "当日已无可完成接续的换乘方案" : jr.get("reason"));
            return ns;
        }

        int depMin = asInt(best.get("latestDepartureMin"));
        Map<String, Object> transfer = asMap(jr.get("transfer"));
        List<Map<String, Object>> segs = asSegList(jr.get("segs"));
        List<Map<String, Object>> transfers = asSegList(jr.get("transfers"));

        Map<String, Object> conf = Confidence.of(segSources(segs));
        int guard = asInt(conf.get("guardMinutes"));
        int baseEffBuffer = bufferMin + guard;
        int effBuffer = baseEffBuffer + personalBuf;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("feasibleNow", depMin - effBuffer - walkMin - nowMin >= 0);
        out.put("feasibleWithoutPersonalBuffer", depMin - baseEffBuffer - walkMin - nowMin >= 0);
        out.put("slackMinutes", depMin - effBuffer - walkMin - nowMin);
        out.put("lastTrip", crossTrip(depMin, best, segs, from, to));
        out.put("times", times(depMin, walkMin, effBuffer));
        out.put("steps", crossSteps(segs, transfers, from, walkMin, effBuffer));
        out.put("confidence", conf);
        out.put("effectiveBuffer", effBuffer);
        out.put("guardMinutes", guard);
        out.put("transferBasis", "TABLE");
        out.put("dataBasis", segDataBasis(segs));
        out.put("transfer", transfer);
        out.put("alternatives", jr.get("alternatives"));
        // 两次换乘搜索有 2s 时间预算，触顶会提前收束：此时结果可能不是全网最晚方案。
        // 冷启动（线路缓存未预热）更容易触顶，所以必须把这件事告诉调用方，
        // 而不是让用户以为"页面上的时间就是最晚的"。
        boolean budgetHit = Boolean.TRUE.equals(jr.get("budgetHit"));
        out.put("searchComplete", !budgetHit);
        out.put("exploredPaths", jr.get("exploredPaths"));
        if (budgetHit) {
            out.put("searchNote", "两次换乘搜索触及时间预算，已返回当前最优解，可能不是全网最晚方案");
        }
        return out;
    }

    // ================================================================
    //  无服务分支
    // ================================================================

    private Map<String, Object> noService(String from, String to, TripService.QueryContext ctx,
                                          int nowMin, int walkMin, int bufferMin, String reason) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("feasibleNow", false);
        out.put("slackMinutes", null);
        out.put("lastTrip", null);
        out.put("times", null);
        out.put("steps", List.of());
        out.put("reason", reason);
        out.put("message", "TODAY_NO_SERVICE".equals(reason)
                ? "当日该方向已无载客车次可乘"
                : "当日已无能在末班时段完成接续的换乘方案");
        out.put("nextServiceDate", nextServiceDate(ctx.getDate()));
        out.put("assumptions", assumptions(walkMin, bufferMin, null));
        return out;
    }

    /** 往后逐日找第一个有开行车次的日期；7 天内都没有则返回 null（不猜） */
    private String nextServiceDate(LocalDate today) {
        for (int i = 1; i <= MAX_LOOKAHEAD_DAYS; i++) {
            LocalDate d = today.plusDays(i);
            Set<String> ids = calendarService.resolveServiceIds(d, "auto");
            if (ids != null && !ids.isEmpty()) {
                return d.toString();
            }
        }
        return null;
    }

    // ================================================================
    //  组装工具
    // ================================================================

    private Map<String, Object> times(int depMin, int walkMin, int bufferMin) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("latestBoard", TripService.fmt(depMin));
        t.put("latestArriveStation", TripService.fmt(depMin - bufferMin));
        t.put("latestLeaveHome", TripService.fmt(depMin - bufferMin - walkMin));
        return t;
    }

    private Map<String, Object> trip(int depMin, int arrMin, Map<String, Object> last,
                                     Map<String, Object> line, String from, String to,
                                     String basis) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tripId", last.get("tripId"));
        m.put("routeId", line == null ? null : line.get("id"));
        m.put("routeNum", line == null ? null : line.get("num"));
        m.put("headsign", last.get("end"));
        m.put("typeText", last.get("typeText"));
        m.put("boardStop", from);
        m.put("boardTime", TripService.fmt(depMin));
        m.put("arriveStop", to);
        m.put("arriveTime", TripService.fmt(arrMin));
        m.put("depMin", depMin);
        m.put("arrMin", arrMin);
        m.put("rideMinutes", arrMin - depMin);
        m.put("dataBasis", basis);
        m.put("serviceProb", last.get("serviceProb"));
        // 相隔站数：给兜底方案的里程估算用。取自车次真实停靠序列的段数，
        // 比"乘车时长 ÷ 平均站间时长"准确，也让出租车距离估算有据可依。
        m.put("stopHops", hopsOf(last));
        return m;
    }

    /** 车次停靠序列的段数（起终点之间隔了几站）；拿不到序列时返回 null，不猜 */
    private Integer hopsOf(Map<String, Object> last) {
        Object stops = last.get("stops");
        if (stops instanceof List && ((List<?>) stops).size() > 1) {
            return ((List<?>) stops).size() - 1;
        }
        return null;
    }

    private Map<String, Object> crossTrip(int depMin, Map<String, Object> best,
                                          List<Map<String, Object>> segs,
                                          String from, String to) {
        Map<String, Object> first = segLast(segs, 0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tripId", first == null ? null : first.get("tripId"));
        m.put("routeId", segLineId(segs, 0));
        m.put("routeNum", segLineNum(segs, 0));
        m.put("secondTripId", segTripId(segs, 1));
        m.put("secondRouteNum", segLineNum(segs, 1));
        m.put("thirdTripId", segTripId(segs, 2));
        m.put("thirdRouteNum", segLineNum(segs, 2));
        m.put("transferStations", best.get("transferStations"));
        m.put("transferPath", best.get("transferStation"));
        // TripService 的 transferStation 是"成都东客站 → 太平园"这种整条路径的展示串，
        // 本接口里单数语义更常用，所以取第一个换乘站，完整路径另放 transferPath。
        Object stations = best.get("transferStations");
        m.put("transferStation", stations instanceof List && !((List<?>) stations).isEmpty()
                ? ((List<?>) stations).get(0) : best.get("transferStation"));
        m.put("transferCount", Math.max(0, segs.size() - 1));
        m.put("boardStop", from);
        m.put("boardTime", TripService.fmt(depMin));
        m.put("arriveStop", to);
        m.put("arriveTime", String.valueOf(best.get("arriveDestination")));
        m.put("depMin", depMin);
        m.put("rideMinutes", asInt(best.get("totalMin")));
        m.put("dataBasis", segDataBasis(segs));
        // 跨线：各段段数之和，任何一段拿不到序列就整体返回 null（不拿部分和当全长）
        Integer hops = 0;
        for (int i = 0; i < segs.size(); i++) {
            Integer h = segLast(segs, i) == null ? null : hopsOf(segLast(segs, i));
            if (h == null) {
                hops = null;
                break;
            }
            hops += h;
        }
        m.put("stopHops", segs.isEmpty() ? null : hops);
        return m;
    }

    private List<Map<String, Object>> singleSteps(String from, String to, int depMin, int arrMin,
                                                  int walkMin, int bufferMin,
                                                  Map<String, Object> last) {
        List<Map<String, Object>> steps = new ArrayList<>();
        steps.add(walkStep(1, from, walkMin));
        steps.add(waitStep(2, from, bufferMin));
        Map<String, Object> ride = new LinkedHashMap<>();
        ride.put("seq", 3);
        ride.put("type", "RIDE");
        ride.put("tripId", last.get("tripId"));
        ride.put("from", from);
        ride.put("to", to);
        ride.put("depTime", TripService.fmt(depMin));
        ride.put("arrTime", TripService.fmt(arrMin));
        ride.put("minutes", arrMin - depMin);
        steps.add(ride);
        return steps;
    }

    /**
     * 跨线步骤：按 segs 通用生成，天然支持 1 次与 2 次换乘。
     * 早期版本按"固定两段 + 一次换乘"硬拼，遇到必须两次换乘的 OD 会输出
     * 「换乘站=成都东客站 → 太平园」这种把两个换乘站塞进一个字段的错误，
     * 所以这里改成完全由 segs 与 transfers 的长度驱动。
     */
    private List<Map<String, Object>> crossSteps(List<Map<String, Object>> segs,
                                                 List<Map<String, Object>> transfers,
                                                 String from, int walkMin, int bufferMin) {
        List<Map<String, Object>> steps = new ArrayList<>();
        int seq = 1;
        steps.add(walkStep(seq++, from, walkMin));
        steps.add(waitStep(seq++, from, bufferMin));

        for (int i = 0; i < segs.size(); i++) {
            Map<String, Object> seg = segNode(segs, i);
            Map<String, Object> last = segLast(segs, i);
            Map<String, Object> ride = new LinkedHashMap<>();
            ride.put("seq", seq++);
            ride.put("type", "RIDE");
            ride.put("tripId", last == null ? null : last.get("tripId"));
            ride.put("routeNum", segLineNum(segs, i));
            ride.put("from", seg == null ? null : seg.get("from"));
            ride.put("to", seg == null ? null : seg.get("to"));
            ride.put("depTime", last == null ? null : last.get("depTime"));
            ride.put("arrTime", last == null ? null : last.get("arrTime"));
            steps.add(ride);

            if (i < transfers.size()) {
                Map<String, Object> t = transfers.get(i);
                Map<String, Object> tr = new LinkedHashMap<>();
                tr.put("seq", seq++);
                tr.put("type", "TRANSFER");
                tr.put("station", t.get("station"));
                tr.put("minutes", t.get("minTransferMin"));
                tr.put("lines", t.get("lines"));
                tr.put("note", "站内换乘步行，取自 transfers.min_transfer_min");
                steps.add(tr);
            }
        }
        return steps;
    }

    private Map<String, Object> walkStep(int seq, String from, int walkMin) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("seq", seq);
        s.put("type", "WALK");
        s.put("from", "当前位置");
        s.put("to", from);
        s.put("minutes", walkMin);
        return s;
    }

    private Map<String, Object> waitStep(int seq, String from, int bufferMin) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("seq", seq);
        s.put("type", "WAIT");
        s.put("from", from);
        s.put("minutes", bufferMin);
        s.put("note", "安检与站台余量");
        return s;
    }

    private Map<String, Object> assumptions(int walkMin, int bufferMin, Object transferBasis) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("walk", walkMin);
        a.put("buffer", bufferMin);
        a.put("transferBasis", transferBasis == null ? "NONE" : transferBasis);
        a.put("formula", "latestLeaveHome = 最晚可乘车次发车 - buffer - walk");
        a.put("note", "walk 与 buffer 可由请求参数覆盖，用于慢行者或大站安检排队场景");
        return a;
    }

    // ================================================================
    //  参数与类型工具
    // ================================================================

    /**
     * time 为空时取服务器当前时刻（Asia/Shanghai）；跨日运营时段原样保留。
     * 设为 public static：兜底方案等外部服务要与其共用同一个"现在几点"的口径，
     * 各算各的会出现同一份响应里两个时间基准的情况。
     */
    public static int resolveNow(String time) {
        if (time == null || time.isBlank()) {
            ZonedDateTime now = ZonedDateTime.now(ZONE);
            return now.getHour() * 60 + now.getMinute();
        }
        String[] p = time.trim().split(":");
        if (p.length != 2) {
            throw new IllegalArgumentException("time 格式应为 HH:MM");
        }
        int h = Integer.parseInt(p[0].trim());
        int m = Integer.parseInt(p[1].trim());
        if (h < 0 || h > 29 || m < 0 || m > 59) {
            throw new IllegalArgumentException("time 应为 00:00–29:59 之间的时刻");
        }
        return h * 60 + m;
    }

    /** 跨线结论涉及的车次时刻来源（各段推荐车次） */
    private List<String> segSources(List<Map<String, Object>> segs) {
        List<String> srcs = new ArrayList<>();
        for (int i = 0; i < segs.size(); i++) {
            Map<String, Object> last = segLast(segs, i);
            if (last != null && last.get("dataSource") != null) {
                srcs.add(String.valueOf(last.get("dataSource")));
            }
        }
        return srcs;
    }

    private Map<String, Object> errMap(String msg) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("error", msg);
        return e;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> asSegList(Object o) {
        if (!(o instanceof List)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : (List<Object>) o) {
            Map<String, Object> m = asMap(item);
            if (m != null) {
                out.add(m);
            }
        }
        return out;
    }

    /** segs[i].seg.last */
    private Map<String, Object> segLast(List<Map<String, Object>> segs, int i) {
        if (i >= segs.size()) {
            return null;
        }
        Map<String, Object> seg = asMap(segs.get(i).get("seg"));
        return seg == null ? null : asMap(seg.get("last"));
    }

    private Map<String, Object> segNode(List<Map<String, Object>> segs, int i) {
        return i >= segs.size() ? null : asMap(segs.get(i).get("seg"));
    }

    private Object segTripId(List<Map<String, Object>> segs, int i) {
        Map<String, Object> last = segLast(segs, i);
        return last == null ? null : last.get("tripId");
    }

    private Object segLineNum(List<Map<String, Object>> segs, int i) {
        Map<String, Object> seg = segNode(segs, i);
        Map<String, Object> line = seg == null ? null : asMap(seg.get("line"));
        return line == null ? null : line.get("num");
    }

    private Object segLineId(List<Map<String, Object>> segs, int i) {
        Map<String, Object> seg = segNode(segs, i);
        Map<String, Object> line = seg == null ? null : asMap(seg.get("line"));
        return line == null ? null : line.get("id");
    }

    /**
     * 跨线方案的数据依据。
     *
     * 用分段所属线路的 dataCoverage 判定（journey 的分段结果里不带车次级 data_source），
     * 只有所有分段都是 REAL 才宣称 REAL —— 不做"一段实测就宣称整条链实测"的过度承诺。
     * 口径是线路级而非车次级，属于偏保守的估计。
     */
    private String segDataBasis(List<Map<String, Object>> segs) {
        if (segs.isEmpty()) {
            return "UNKNOWN";
        }
        boolean allReal = true;
        for (int i = 0; i < segs.size(); i++) {
            Map<String, Object> seg = segNode(segs, i);
            Map<String, Object> line = seg == null ? null : asMap(seg.get("line"));
            String cov = line == null ? null : String.valueOf(line.get("dataCoverage"));
            if (!"REAL".equalsIgnoreCase(cov)) {
                allReal = false;
            }
        }
        return allReal ? "REAL" : "ESTIMATED";
    }

    private int asInt(Object o) {
        return o instanceof Number ? ((Number) o).intValue() : 0;
    }
}
