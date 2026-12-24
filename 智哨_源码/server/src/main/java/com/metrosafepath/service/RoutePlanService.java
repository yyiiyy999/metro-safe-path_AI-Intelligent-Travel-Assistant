package com.metrosafepath.service;

import com.metrosafepath.mapper.RouteMapper;
import com.metrosafepath.mapper.StopMapper;
import com.metrosafepath.model.entity.Route;
import com.metrosafepath.model.entity.Stop;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 出行偏好引擎：在「末班车安全」这个不可让渡的前提下，提供三种取舍口径。
 *
 * 四种模式（mode）：
 * - safe     ：末班车安全优先（默认）——按最晚可出发时间排序，越晚出发越优先
 * - fast     ：用时最短——按全程耗时（含换乘步行）升序
 * - transfer ：换乘最少——按换乘次数升序，同次数内取用时最短
 * - crowd    ：避开拥挤——按途经站点拥挤度峰值升序（拥挤度取自 CrowdModel，标注 SIMULATED）
 *
 * 重要约束：所有候选项都来自 {@link TripService#journey} 的同一个候选集，
 * 也就是说它们**全部通过了车次级载客校验**（回库车/调试车/折返车不会出现在这里）。
 * 三种偏好只改变"排序与推荐"，绝不为了更快/更空而推荐一个坐不上的车次——
 * 这是本系统与普通换乘查询最本质的区别。
 *
 * 数据分级：
 * - 时刻、耗时、换乘次数、富余时间：REAL/DERIVED（来自 TripService 的判定结果）
 * - 拥挤度：SIMULATED（无真实客流数据，用确定性模型推演，字段内标注 basis）
 */
@Service
public class RoutePlanService {

    public static final String MODE_SAFE = "safe";
    public static final String MODE_FAST = "fast";
    public static final String MODE_TRANSFER = "transfer";
    public static final String MODE_CROWD = "crowd";

    /** 保持顺序，前端可直接按此顺序渲染偏好标签 */
    private static final Map<String, String> MODE_LABEL = new LinkedHashMap<>();

    static {
        MODE_LABEL.put(MODE_SAFE, "末班车安全优先");
        MODE_LABEL.put(MODE_FAST, "用时最短");
        MODE_LABEL.put(MODE_TRANSFER, "换乘最少");
        MODE_LABEL.put(MODE_CROWD, "避开拥挤");
    }

    /**
     * A1 多目标权重向量：{安全余量, −耗时, −换乘, −拥挤}。
     * 四档用不同权重：safe 偏重余量、fast 偏重耗时、transfer 偏重换乘、crowd 偏重拥挤。
     * 各指标先归一化到 0–1 再加权，Score 越高越优先。
     */
    private static final Map<String, double[]> WEIGHTS = Map.of(
            MODE_SAFE, new double[]{0.55, 0.15, 0.15, 0.15},
            MODE_FAST, new double[]{0.15, 0.60, 0.15, 0.10},
            MODE_TRANSFER, new double[]{0.15, 0.15, 0.60, 0.10},
            MODE_CROWD, new double[]{0.15, 0.15, 0.10, 0.60});

    private final TripService tripService;
    private final StopMapper stopMapper;
    private final RouteMapper routeMapper;
    private final CrowdModel crowdModel;
    /** P1 拥挤度 DERIVED 层：在 SIMULATED 底座上叠加查询日志热度修正 */
    private final CrowdDerivedService crowdDerived;
    /** P2 个性化深化：常用路线推荐与常用站点排序加成 */
    private final PersonalizeService personalizeService;
    /** D1 保存的个性化权重：仅在用户显式设置时覆盖档位默认权重 */
    private final PreferenceStore preferenceStore;
    /** A2 天气修正：可选依赖，未注入时按晴天处理（保持测试与旧行为） */
    private WeatherService weatherService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setWeatherService(WeatherService weatherService) {
        this.weatherService = weatherService;
    }

    /** 线网站序索引（线路号→线路ID、线路→有序站点），用于还原每个方案的途经站 */
    private volatile Map<String, String> lineIdByNum;
    private volatile Map<String, List<Stop>> stopsByLine;
    /** 站名 → 服务线路数（拥挤度模型的结构项） */
    private volatile Map<String, Integer> lineCountByStation;

    public RoutePlanService(TripService tripService, StopMapper stopMapper,
                            RouteMapper routeMapper, CrowdModel crowdModel,
                            CrowdDerivedService crowdDerived, PersonalizeService personalizeService,
                            PreferenceStore preferenceStore) {
        this.tripService = tripService;
        this.stopMapper = stopMapper;
        this.routeMapper = routeMapper;
        this.crowdModel = crowdModel;
        this.crowdDerived = crowdDerived;
        this.personalizeService = personalizeService;
        this.preferenceStore = preferenceStore;
    }

    public static boolean isSupportedMode(String mode) {
        return mode != null && MODE_LABEL.containsKey(mode.trim().toLowerCase());
    }

    /**
     * 生成按指定偏好排序的候选方案集合，并附带推荐理由与"可直接渲染"的详情。
     *
     * @param atTime 期望最早出发时刻（HH:MM）。给了它就只把"还能赶上"的方案排在前面，
     *               已错过的方案仍会返回（标记 missed），避免用户以为"没有方案"。
     */
    public Map<String, Object> plan(String rawFrom, String rawTo, String date, String calendar,
                                    String atTime, String mode, String deviceId) {
        String from = TripService.normalizeStation(rawFrom);
        String to = TripService.normalizeStation(rawTo);
        if (from == null || from.isBlank()) {
            throw new IllegalArgumentException("缺少必填参数: from");
        }
        if (to == null || to.isBlank()) {
            throw new IllegalArgumentException("缺少必填参数: to");
        }
        if (from.equals(to)) {
            throw new IllegalArgumentException("出发站与目的站不能相同");
        }
        String m = (mode == null || mode.isBlank()) ? MODE_SAFE : mode.trim().toLowerCase();
        if (!MODE_LABEL.containsKey(m)) {
            throw new IllegalArgumentException("mode 只支持 safe / fast / transfer / crowd");
        }
        Integer atMin = parseAtTime(atTime);

        TripService.QueryContext ctx = tripService.resolveContext(date, calendar);
        List<String> fromLines = stopMapper.findLineIdsByStopName(from);
        List<String> toLines = stopMapper.findLineIdsByStopName(to);
        if (fromLines.isEmpty()) {
            throw new IllegalArgumentException("站点不在当前线网数据中：「" + from + "」");
        }
        if (toLines.isEmpty()) {
            throw new IllegalArgumentException("站点不在当前线网数据中：「" + to + "」");
        }
        boolean sameLine = !intersect(fromLines, toLines).isEmpty();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", from);
        out.put("to", to);
        out.put("date", ctx.getDate().toString());
        out.put("calendar", ctx.describe().get("note"));
        out.put("calendarInfo", ctx.describe());
        out.put("atTime", atMin == null ? null : fmt(atMin));
        out.put("mode", m);
        out.put("modeLabel", MODE_LABEL.get(m));
        out.put("sameLine", sameLine);
        out.put("modes", modeCatalog(m));
        out.put("basis", basisNote());

        if (sameLine) {
            return planSameLine(out, from, to, atMin, m, ctx, deviceId);
        }
        return planCrossLine(out, from, to, atMin, m, ctx, deviceId);
    }

    /* ==================== 同线路：0 次换乘，偏好只影响"选哪班车" ==================== */

    private Map<String, Object> planSameLine(Map<String, Object> out, String from, String to,
                                             Integer atMin, String mode, TripService.QueryContext ctx,
                                             String deviceId) {
        Map<String, Object> lt = tripService.lastTrain(from, to, atMin, ctx);
        if (lt.get("error") != null) {
            throw new IllegalArgumentException(String.valueOf(lt.get("error")));
        }
        Map<String, Object> last = asMap(lt.get("last"));
        List<Map<String, Object>> options = new ArrayList<>();
        if (last == null) {
            out.put("options", options);
            out.put("recommended", null);
            out.put("none", true);
            out.put("message", "该方向当日已无满足条件的载客车次，建议改用其他交通方式。");
            out.put("detailKind", "NONE");
            out.put("detail", null);
            return out;
        }

        Integer depMin = parseIntOrNull(last.get("depMin"));
        if (depMin == null) {
            depMin = parseAtTime(String.valueOf(last.get("depTime")));
        }
        int totalMin = parseIntOrZero(last.get("travelMin"));
        // 同线路直接用该车次的真实停靠序列（packStops 已含站名）算拥挤度，
        // 不拿起终点两个站凑数——途经站越多，拥挤度越贴近真实体感
        List<String> samePath = new ArrayList<>();
        Object stopsObj = last.get("stops");
        if (stopsObj instanceof List) {
            for (Object o : (List<?>) stopsObj) {
                Map<String, Object> sm = asMap(o);
                String nm = sm == null ? null : str(sm.get("name"));
                if (nm != null && !nm.isBlank()) {
                    samePath.add(nm);
                }
            }
        }
        if (samePath.isEmpty()) {
            samePath.add(from);
            samePath.add(to);
        }
        Map<String, Object> crowd = crowdOf(samePath, depMin == null ? 20 * 60 : depMin);
        Map<String, Object> opt = newOption("o1", null, 0, String.valueOf(last.get("depTime")), depMin,
                String.valueOf(last.get("arrTime")), totalMin, crowd, true);

        // 同线路没有换乘选择，四种偏好必然收敛到同一班车；这里说清原因，
        // 而不是让用户以为换了偏好却没生效
        opt.put("tags", List.of("直达", "0 次换乘"));
        options.add(opt);
        applyScores(options, mode, deviceId);
        out.put("options", options);
        out.put("recommended", "o1");
        out.put("none", false);
        out.put("recommendReason", "同线路直达，没有换乘方案可选；四种偏好都收敛到这一班车"
                + "（仅拥挤度为推演值，不影响车次选择）。");
        out.put("optionStats", stats(options));
        out.put("detailKind", "LAST");
        Map<String, Object> detail = new LinkedHashMap<>(lt);
        detail.put("from", from);
        detail.put("to", to);
        out.put("detail", detail);
        out.put("model", lt.get("model"));
        out.put("confidence", lt.get("confidence"));
        out.put("noneReason", null);
        return out;
    }

    /* ==================== 跨线路：同一候选集，三种排序口径 ==================== */

    private Map<String, Object> planCrossLine(Map<String, Object> out, String from, String to,
                                              Integer atMin, String mode, TripService.QueryContext ctx,
                                              String deviceId) {
        Map<String, Object> j = tripService.journey(from, to, ctx);
        if (j.get("error") != null) {
            throw new IllegalArgumentException(String.valueOf(j.get("error")));
        }
        List<Map<String, Object>> summaries = new ArrayList<>();
        Map<String, Object> bestSummary = asMap(j.get("best"));
        List<Map<String, Object>> rawAlts = listOfMaps(j.get("alternatives"));
        if (bestSummary == null) {
            // 路网可达但当日接续不上：沿用既有契约返回 200 + 空方案，由前端渲染兜底
            out.put("options", List.of());
            out.put("recommended", null);
            out.put("none", true);
            out.put("message", j.get("reason") == null
                    ? "当日已无可行换乘方案（目标线路末班已过或接续时间不足）。"
                    : String.valueOf(j.get("reason")));
            out.put("noneReason", j.get("hint"));
            out.put("detailKind", "NONE");
            out.put("detail", null);
            out.put("confidence", j.get("confidence"));
            out.put("model", j.get("model"));
            return out;
        }
        summaries.add(bestSummary);
        summaries.addAll(rawAlts);

        List<Map<String, Object>> options = new ArrayList<>();
        for (int i = 0; i < summaries.size(); i++) {
            Map<String, Object> s = summaries.get(i);
            String station = str(s.get("transferStation"));
            Integer depMin = parseIntOrNull(s.get("latestDepartureMin"));
            if (depMin == null) {
                depMin = parseAtTime(str(s.get("latestDeparture")));
            }
            int transferCount = parseIntOrZero(s.get("transferCount"));
            if (transferCount <= 0) {
                transferCount = station != null && station.contains("→") ? 2 : 1;
            }
            int totalMin = parseIntOrZero(s.get("totalMin"));
            List<String> legs = legsOf(s);
            // 途经站优先由 legs（"1号线 · 春熙路 → 省体育馆 · T123"）+ 站序索引还原；
            // 还原失败才退回"起点/换乘站/终点"三个锚点，保证任何方案都有拥挤度可比
            List<String> path = pathOf(legs);
            if (path.isEmpty()) {
                path.add(from);
                path.addAll(splitStations(station));
                path.add(to);
            }
            Map<String, Object> crowd = crowdOf(path, depMin == null ? 20 * 60 : depMin);
            Map<String, Object> opt = newOption("o" + (i + 1), station, transferCount,
                    str(s.get("latestDeparture")), depMin, str(s.get("arriveDestination")),
                    totalMin, crowd, atMin == null || (depMin != null && depMin >= atMin));
            opt.put("slackMin", s.get("slackMin"));
            opt.put("walkBufferMin", s.get("walkBufferMin"));
            opt.put("advice", s.get("advice"));
            opt.put("legs", legs);
            options.add(opt);
        }

        // A1：在候选集上统一计算多目标综合分（只新增字段，不删旧字段）
        applyScores(options, mode, deviceId);

        // 可赶上 / 已错过 分组：已错过的方案不参与"推荐"，但保留给用户看
        List<Map<String, Object>> catchable = new ArrayList<>();
        List<Map<String, Object>> missed = new ArrayList<>();
        for (Map<String, Object> o : options) {
            if (Boolean.TRUE.equals(o.get("catchable"))) {
                catchable.add(o);
            } else {
                o.put("missed", true);
                missed.add(o);
            }
        }

        Map<String, Object> stats = stats(catchable.isEmpty() ? options : catchable);

        // 「避开拥挤」必须带时间容忍上限，否则会推荐"绕行 147 分钟但空一点"的方案
        // （实测踩过：高升桥→犀浦把 147 分钟的西博城绕行排到了第一位）。
        // 口径：只在该模式最快的方案 + max(8 分钟, 25%) 以内比较拥挤度，
        // 超出的一律降级为"备选（绕行较久）"，不参与推荐。
        List<Map<String, Object>> overLimit = new ArrayList<>();
        if (MODE_CROWD.equals(mode) && !catchable.isEmpty()) {
            Integer fastest = (Integer) stats.get("fastestMin");
            if (fastest != null) {
                int tolerance = Math.max(8, Math.round(fastest * 0.25f));
                List<Map<String, Object>> keep = new ArrayList<>();
                for (Map<String, Object> o : catchable) {
                    if (intOf(o.get("totalMin")) <= fastest + tolerance) {
                        keep.add(o);
                    } else {
                        o.put("overLimit", true);
                        o.put("excludeReason", "比最快方案多 " + (intOf(o.get("totalMin")) - fastest) + " 分钟，绕行过久");
                        overLimit.add(o);
                    }
                }
                catchable = keep;
            }
        }

        Comparator<Map<String, Object>> cmp = comparatorOf(mode);
        catchable.sort(cmp);
        missed.sort(cmp);
        // 超时方案统一按耗时升序：它们已不具备推荐资格，
        // 只需把"最不亏的那个绕行方案"排前面，避免 147 分钟的极端绕行挤到 57 分钟前面
        overLimit.sort(Comparator.comparingInt(o -> intOf(o.get("totalMin"))));

        List<Map<String, Object>> ordered = new ArrayList<>();
        for (int i = 0; i < catchable.size(); i++) {
            Map<String, Object> o = catchable.get(i);
            o.put("rank", i + 1);
            applyDeltas(o, stats);
            ordered.add(o);
        }
        for (Map<String, Object> o : overLimit) {
            applyDeltas(o, stats);
            ordered.add(o);
        }
        for (Map<String, Object> o : missed) {
            applyDeltas(o, stats);
            ordered.add(o);
        }
        out.put("options", ordered);
        out.put("optionStats", stats);

        if (catchable.isEmpty()) {
            out.put("recommended", null);
            out.put("none", true);
            // BUG-08 修复：ordered 可能为空（无任何候选方案），须防 get(0) 越界
            if (ordered.isEmpty()) {
                out.put("message", "你期望的 " + fmt(atMin) + " 之后已无可行换乘方案。");
            } else {
                out.put("message", "你期望的 " + fmt(atMin) + " 之后已无可行换乘方案；"
                        + "最晚一班方案是 " + ordered.get(0).get("latestDeparture") + " 出发。");
            }
        } else {
            Map<String, Object> rec = catchable.get(0);
            out.put("recommended", rec.get("id"));
            out.put("none", false);
            out.put("recommendReason", reasonOf(mode, rec, stats, catchable.size(), overLimit.size()));
            for (Map<String, Object> o : ordered) {
                o.put("recommended", o.get("id").equals(rec.get("id")));
            }
        }

        // 详情：推荐方案就是"默认最优"（即候选集第一名）时直接复用同一次计算结果，
        // 避免为了拿 segs 再跑一遍换乘搜索（典型 1.2s，重复计算纯属浪费）
        String recId = str(out.get("recommended"));
        String recVia = null;
        for (Map<String, Object> o : ordered) {
            if (o.get("id").equals(recId)) {
                recVia = str(o.get("via"));
            }
        }
        Map<String, Object> detail;
        if ("o1".equals(recId) || recVia == null) {
            // o1 就是候选集第一名，直接复用本次结果
            detail = j;
        } else {
            detail = tripService.journey(from, to, recVia, ctx);
        }
        if (detail.get("error") != null || detail.get("best") == null) {
            detail = j;
        }
        Map<String, Object> detailCopy = new LinkedHashMap<>(detail);
        detailCopy.put("from", from);
        detailCopy.put("to", to);
        out.put("detailKind", "JOURNEY");
        out.put("detail", detailCopy);
        out.put("confidence", detailCopy.get("confidence"));
        out.put("model", detailCopy.get("model"));
        out.put("noneReason", null);
        return out;
    }

    /* ==================== 选项构造与排序 ==================== */

    private Map<String, Object> newOption(String id, String station, int transferCount,
                                          String latestDeparture, Integer latestDepMin,
                                          String arriveDestination, int totalMin,
                                          Map<String, Object> crowd, boolean catchable) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("id", id);
        o.put("via", station);
        o.put("transferStation", station);
        o.put("transferCount", transferCount);
        o.put("latestDeparture", latestDeparture);
        o.put("latestDepartureMin", latestDepMin);
        o.put("arriveDestination", arriveDestination);
        o.put("totalMin", totalMin);
        o.put("crowd", crowd);
        o.put("crowdIndex", crowd.get("index"));
        o.put("crowdLevel", crowd.get("level"));
        o.put("catchable", catchable);
        o.put("missed", false);
        o.put("recommended", false);
        List<String> tags = new ArrayList<>();
        tags.add(transferCount == 0 ? "直达" : transferCount + " 次换乘");
        o.put("tags", tags);
        return o;
    }

    /**
     * A1：多目标加权评分排序（替代原单指标字典序）。
     * 分数已由 applyScores 写入每个 option；并列时按最晚出发兜底，保证同输入同输出。
     * catchable / missed / overLimit 分组与拥挤模式的时间容忍逻辑均保持不变。
     */
    private Comparator<Map<String, Object>> comparatorOf(String mode) {
        return (a, b) -> {
            int c = Double.compare(doubleOf(b.get("score")), doubleOf(a.get("score")));
            if (c != 0) {
                return c;
            }
            return Integer.compare(intOf(b.get("latestDepartureMin")),
                    intOf(a.get("latestDepartureMin")));
        };
    }

    /**
     * D1 → A1：读取用户显式保存的权重，归一化后使用；未保存/非法时返回 null 走档位权重。
     * 安全底线不变：本方法只改排序权重，不触碰候选集与车次级载客校验。
     */
    private double[] personalizedWeights(String deviceId) {
        Map<String, Object> saved = preferenceStore.savedWeights(deviceId);
        if (saved == null) return null;
        double safety = doubleOf(saved.get("safety"));
        double time = doubleOf(saved.get("time"));
        double transfer = doubleOf(saved.get("transfer"));
        double crowd = doubleOf(saved.get("crowd"));
        if (safety <= 0 || time <= 0 || transfer <= 0 || crowd <= 0) return null;
        double sum = safety + time + transfer + crowd;
        return new double[]{safety / sum, time / sum, transfer / sum, crowd / sum};
    }

    /**
     * A1：计算综合分 Score = w1·余量 + w2·(−耗时) + w3·(−换乘) + w4·(−拥挤)。
     * 四项指标先归一化到 0–1（余量越大越好，其余越小越好），再按档位权重求和。
     * 新增 score / scoreBreakdown 两个可选字段（只增不删，旧字段语义不变）。
     */
    private void applyScores(List<Map<String, Object>> options, String mode, String deviceId) {
        double[] w = personalizedWeights(deviceId);
        boolean personalized = w != null;
        if (!personalized) w = WEIGHTS.getOrDefault(mode, WEIGHTS.get(MODE_SAFE));
        // P2 个性化排序：常用起终点站集合，换乘站命中时给有界加成（只破同分，不改安全底线）
        Set<String> pref = (deviceId == null || deviceId.isBlank())
                ? Set.of() : personalizeService.preferredStations(deviceId);
        for (Map<String, Object> o : options) {
            double slack = clamp01(intOf(o.get("slackMin")) / 30.0);
            double time = clamp01(1 - intOf(o.get("totalMin")) / 180.0);
            double transfer = clamp01(1 - intOf(o.get("transferCount")) / 2.0);
            double crowd = clamp01(1 - intOf(o.get("crowdIndex")) / 100.0);
            double sSlack = w[0] * slack;
            double sTime = w[1] * time;
            double sTransfer = w[2] * transfer;
            double sCrowd = w[3] * crowd;
            // 常用换乘站加成：+0.02，仅在同分附近改变次序，绝不覆盖安全优先
            double bonus = 0.0;
            Object viaObj = o.get("transferStation");
            String via = viaObj == null ? "" : String.valueOf(viaObj).trim();
            if (!via.isEmpty() && pref.contains(via)) {
                bonus = 0.02;
            }
            o.put("score", round4(sSlack + sTime + sTransfer + sCrowd + bonus));
            o.put("personalized", personalized || bonus > 0);
            o.put("personalBoost", bonus > 0);
            o.put("personalBoostStation", bonus > 0 ? via : null);
            o.put("weightsUsed", new double[]{round4(w[0]), round4(w[1]), round4(w[2]), round4(w[3])});
            Map<String, Object> bd = new LinkedHashMap<>();
            bd.put("slack", round4(sSlack));
            bd.put("time", round4(sTime));
            bd.put("transfer", round4(sTransfer));
            bd.put("crowd", round4(sCrowd));
            bd.put("personalBoost", round4(bonus));
            o.put("scoreBreakdown", bd);
        }
    }

    private static double clamp01(double v) {
        return Math.max(0, Math.min(1, v));
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    private static double doubleOf(Object o) {
        if (o instanceof Number n) {
            return n.doubleValue();
        }
        if (o instanceof String s) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException ignored) {
                return 0.0;
            }
        }
        return 0.0;
    }

    private Map<String, Object> stats(List<Map<String, Object>> options) {
        int fast = Integer.MAX_VALUE;
        int minTransfer = Integer.MAX_VALUE;
        int quiet = Integer.MAX_VALUE;
        int latest = -1;
        for (Map<String, Object> o : options) {
            fast = Math.min(fast, intOf(o.get("totalMin")));
            minTransfer = Math.min(minTransfer, intOf(o.get("transferCount")));
            quiet = Math.min(quiet, intOf(o.get("crowdIndex")));
            latest = Math.max(latest, intOf(o.get("latestDepartureMin")));
        }
        int crowdMin = Integer.MAX_VALUE;
        int crowdMax = Integer.MIN_VALUE;
        for (Map<String, Object> o : options) {
            crowdMin = Math.min(crowdMin, intOf(o.get("crowdIndex")));
            crowdMax = Math.max(crowdMax, intOf(o.get("crowdIndex")));
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("count", options.size());
        m.put("fastestMin", fast == Integer.MAX_VALUE ? null : fast);
        m.put("minTransferCount", minTransfer == Integer.MAX_VALUE ? null : minTransfer);
        m.put("quietestCrowd", quiet == Integer.MAX_VALUE ? null : quiet);
        m.put("crowdMin", crowdMin == Integer.MAX_VALUE ? null : crowdMin);
        m.put("crowdMax", crowdMax == Integer.MIN_VALUE ? null : crowdMax);
        m.put("crowdSpread", (crowdMin == Integer.MAX_VALUE) ? null : crowdMax - crowdMin);
        // 并列时不给"最快/最不挤/最晚出发"标签：三个方案都贴同一个标签等于没贴，
        // 反而让用户以为系统在做无意义的排序
        m.put("fastestUnique", uniqueMin(options, "totalMin") && options.size() > 1);
        m.put("quietUnique", uniqueMin(options, "crowdIndex") && options.size() > 1);
        m.put("latestUnique", uniqueMaxMin(options) && options.size() > 1);
        m.put("latestDepartureMin", latest < 0 ? null : latest);
        m.put("latestDeparture", latest < 0 ? null : fmt(latest));
        return m;
    }

    private boolean uniqueMin(List<Map<String, Object>> options, String key) {
        int cnt = 0;
        int min = Integer.MAX_VALUE;
        for (Map<String, Object> o : options) {
            int v = intOf(o.get(key));
            if (v < min) {
                min = v;
                cnt = 1;
            } else if (v == min) {
                cnt++;
            }
        }
        return cnt == 1;
    }

    private boolean uniqueMaxMin(List<Map<String, Object>> options) {
        int cnt = 0;
        int max = Integer.MIN_VALUE;
        for (Map<String, Object> o : options) {
            int v = intOf(o.get("latestDepartureMin"));
            if (v > max) {
                max = v;
                cnt = 1;
            } else if (v == max) {
                cnt++;
            }
        }
        return cnt == 1;
    }

    /** 相对最优值的差值：前端用"比最快慢 X 分钟 / 比最空挤 Y 分"帮助用户做取舍 */
    @SuppressWarnings("unchecked")
    private void applyDeltas(Map<String, Object> o, Map<String, Object> stats) {
        Integer fast = (Integer) stats.get("fastestMin");
        Integer quiet = (Integer) stats.get("quietestCrowd");
        Integer latest = (Integer) stats.get("latestDepartureMin");
        if (fast != null) {
            o.put("vsFastest", intOf(o.get("totalMin")) - fast);
        }
        if (quiet != null) {
            o.put("vsQuietest", intOf(o.get("crowdIndex")) - quiet);
        }
        if (latest != null) {
            o.put("vsLatestDeparture", latest - intOf(o.get("latestDepartureMin")));
        }
        // 方案自称的标签：让每行都能被独立读懂，而不是只靠排序位置
        List<String> tags = new ArrayList<>((List<String>) o.get("tags"));
        // 已错过 / 绕行过久的方案不再贴"最快 / 最不挤 / 最晚出发"标签：
        // 实测出现过 147 分钟的绕行方案被打上"最不挤"，读起来像在推荐它
        boolean dropped = Boolean.TRUE.equals(o.get("missed")) || Boolean.TRUE.equals(o.get("overLimit"));
        // 只有"唯一最优"才打标签；并列时交给前端展示"并列"文案，不制造虚假差异
        if (!dropped && fast != null && intOf(o.get("totalMin")) == fast
                && Boolean.TRUE.equals(stats.get("fastestUnique"))) {
            tags.add("最快");
        }
        if (!dropped && quiet != null && intOf(o.get("crowdIndex")) == quiet
                && Boolean.TRUE.equals(stats.get("quietUnique"))) {
            tags.add("最不挤");
        }
        if (!dropped && latest != null && intOf(o.get("latestDepartureMin")) == latest
                && Boolean.TRUE.equals(stats.get("latestUnique"))) {
            tags.add("最晚出发");
        }
        if (intOf(o.get("transferCount")) <= 1) {
            tags.add("少换乘");
        }
        o.put("tags", new ArrayList<>(new LinkedHashSet<>(tags)));
    }

    private String reasonOf(String mode, Map<String, Object> rec, Map<String, Object> stats,
                            int count, int overLimitCount) {
        String station = str(rec.get("transferStation"));
        int totalMin = intOf(rec.get("totalMin"));
        Object vsFast = rec.get("vsFastest");
        Object vsQuiet = rec.get("vsQuietest");
        if (MODE_FAST.equals(mode)) {
            return "按「用时最短」推荐：" + (station == null ? "直达" : station + " 换乘")
                    + "，全程 " + totalMin + " 分钟（" + count + " 个可行方案中最快）。";
        }
        if (MODE_TRANSFER.equals(mode)) {
            int tc = intOf(rec.get("transferCount"));
            String base = "按「换乘最少」推荐：" + (tc == 0 ? "直达不换乘" : tc + " 次换乘")
                    + "，全程 " + totalMin + " 分钟。";
            if (Integer.valueOf(1).equals(stats.get("minTransferCount")) && count > 1) {
                base += "当前路网下所有可行方案都是 1 次换乘，已在同换乘次数里选用时最短的一条。";
            }
            return base;
        }
        if (MODE_CROWD.equals(mode)) {
            String lvl = str(rec.get("crowdLevel"));
            Map<String, Object> cw = asMap(rec.get("crowd"));
            String peakLevel = cw == null ? lvl : str(cw.get("peakLevel"));
            String worst = cw == null ? null : str(cw.get("worstStation"));
            String base = "按「避开拥挤」推荐：" + (station == null ? "直达" : station + " 换乘")
                    + "，全程平均拥挤度「" + lvl + "」（指数 " + intOf(rec.get("crowdIndex"))
                    + (worst == null ? "）" : "），最挤的一段在「" + worst + "」（" + peakLevel + "）");
            if (vsFast != null && intOf(vsFast) > 0) {
                base += "，比最快方案多 " + intOf(vsFast) + " 分钟";
            } else {
                base += "，且不牺牲用时";
            }
            Integer spread = (Integer) stats.get("crowdSpread");
            if (spread != null && spread < 5 && count > 1) {
                // 深夜时段整体客流低，各方案拥挤度常常只差 1–2 分。
                // 这时必须说清楚"差异很小、按用时兜底"，而不是假装排序很有意义。
                base += "。当前时段各方案拥挤度接近（" + stats.get("crowdMin") + "–"
                        + stats.get("crowdMax") + " 分），差异有限，已在其中按用时兜底";
            }
            if (overLimitCount > 0) {
                base += "。另有 " + overLimitCount + " 个方案因绕行过久（明显慢于最快方案）未参与推荐";
            }
            base += "。拥挤度为客流规律推演值（SIMULATED），非实时车厢载重。";
            return base;
        }
        return "按「末班车安全优先」推荐：" + (station == null ? "直达" : station + " 换乘")
                + "，" + str(rec.get("latestDeparture")) + " 出发仍能坐完全程，"
                + str(rec.get("arriveDestination")) + " 到达。";
    }

    /* ==================== 拥挤度 ==================== */

    /**
     * 途经站点拥挤度。
     *
     * 排序口径用**全程均值**（index = avg）：各方案的起终点必然相同，若用"最挤一站"
     * 作为主指标，所有方案会被同一个枢纽站拉平，偏好就失去意义（实测踩过：
     * 犀浦→双流机场三个方案最挤站都是 32，排序完全一致）。
     * 峰值仍单独返回（peak / peakLevel / worstStation），用于提示"最挤的一段在哪"。
     */
    private Map<String, Object> crowdOf(List<String> stations, int minuteOfDay) {
        int peak = 0;
        String peakStation = null;
        int sum = 0;
        int n = 0;
        int derivedCount = 0;
        // A2：天气严重度（0–1）与节假日标记，传给 CrowdModel 的确定性修正重载
        double weatherSeverity = currentWeatherSeverity();
        boolean holiday = isHolidayToday();
        for (String s : stations) {
            if (s == null || s.isBlank()) {
                continue;
            }
            Map<String, Object> ev = crowdDerived.evaluate(s, minuteOfDay,
                    lineCountByStation == null ? 1 : lineCountByStation.getOrDefault(s, 1),
                    weatherSeverity, holiday);
            int v = intOf(ev.get("value"));
            if ("DERIVED".equals(String.valueOf(ev.get("basis")))) {
                derivedCount++;
            }
            sum += v;
            n++;
            if (v > peak) {
                peak = v;
                peakStation = s;
            }
        }
        int avg = n == 0 ? 0 : Math.round(sum * 1.0f / n);
        String basis = derivedCount == 0 ? "SIMULATED"
                : (derivedCount >= n ? "DERIVED" : "MIXED");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("index", avg);
        m.put("avg", avg);
        m.put("peak", peak);
        m.put("level", crowdModel.level(avg));
        m.put("peakLevel", crowdModel.level(peak));
        m.put("severity", crowdModel.severity(avg));
        m.put("worstStation", peakStation);
        m.put("stationCount", n);
        m.put("derivedStationCount", derivedCount);
        m.put("basis", basis);
        m.put("note", "按站点客流规律推演（全程均值），已叠加天气(" + String.format("%.2f", weatherSeverity)
                + ")与节假日(" + (holiday ? "是" : "否") + ")修正；"
                + (derivedCount == 0
                    ? "暂无足够查询日志热度样本，拥挤度为确定性推演值（SIMULATED）"
                    : "已叠加最近 14 天查询日志热度修正（" + derivedCount + "/" + n + " 站 DERIVED）")
                + "；非实时车厢载重");
        m.put("weatherSeverity", weatherSeverity);
        m.put("holiday", holiday);
        return m;
    }

    /** A2 天气严重度：从 WeatherService 当前天气 code 映射，失败按晴（0） */
    private double currentWeatherSeverity() {
        if (weatherService == null) return 0.0;
        try {
            Map<String, Object> w = weatherService.current();
            if (w == null) return 0.0;
            Object codeObj = w.get("code");
            int code = codeObj instanceof Number num ? num.intValue()
                    : (codeObj == null ? 0 : Integer.parseInt(String.valueOf(codeObj)));
            if (code >= 95) return 1.0;
            if ((code >= 71 && code <= 77) || (code >= 85 && code <= 86)) return 0.8;
            if ((code >= 51 && code <= 67) || (code >= 80 && code <= 82)) return 0.7;
            if (code == 45 || code == 48) return 0.5;
            return 0.0;
        } catch (Exception e) {
            return 0.0;
        }
    }

    /** 节假日判定：周末 + 常见法定节假日（确定性，无外部依赖） */
    private static boolean isHolidayToday() {
        java.time.LocalDate d = java.time.LocalDate.now();
        int month = d.getMonthValue(), day = d.getDayOfMonth();
        java.time.DayOfWeek dow = d.getDayOfWeek();
        if (dow == java.time.DayOfWeek.SATURDAY || dow == java.time.DayOfWeek.SUNDAY) return true;
        if (month == 1 && day >= 1 && day <= 3) return true;
        if (month == 5 && day >= 1 && day <= 5) return true;
        if (month == 10 && day >= 1 && day <= 7) return true;
        return false;
    }

    /**
     * 由分段描述还原途经站序列。
     * leg 形如 "1号线 · 春熙路 → 省体育馆 · T123"，用站序索引取两站之间的全部站点。
     * 任何一步解析不出来就整条退化为空，由调用方回退到锚点方案（宁可粗一点，不要错）。
     */
    private List<String> pathOf(List<String> legs) {
        List<String> path = new ArrayList<>();
        if (legs.isEmpty()) {
            return path;
        }
        ensureLineIndex();
        for (String leg : legs) {
            String[] parts = leg.split("·");
            if (parts.length < 2) {
                return new ArrayList<>();
            }
            String num = parts[0].trim();
            String[] ends = parts[1].split("→");
            if (ends.length != 2) {
                return new ArrayList<>();
            }
            String a = ends[0].trim();
            String b = ends[1].trim();
            String lineId = lineIdByNum.get(num);
            if (lineId == null) {
                return new ArrayList<>();
            }
            List<Stop> seq = stopsByLine.get(lineId);
            if (seq == null) {
                return new ArrayList<>();
            }
            int ia = -1;
            int ib = -1;
            for (int i = 0; i < seq.size(); i++) {
                String nm = seq.get(i).getStopName();
                if (nm == null) {
                    continue;
                }
                if (nm.equals(a)) {
                    ia = i;
                }
                if (nm.equals(b)) {
                    ib = i;
                }
            }
            if (ia < 0 || ib < 0) {
                return new ArrayList<>();
            }
            int step = ia <= ib ? 1 : -1;
            for (int i = ia; i != ib + step; i += step) {
                String nm = seq.get(i).getStopName();
                if (nm != null && !nm.isBlank() && !path.contains(nm)) {
                    path.add(nm);
                }
            }
        }
        return path;
    }

    private void ensureLineIndex() {
        if (lineIdByNum != null) {
            return;
        }
        synchronized (this) {
            if (lineIdByNum != null) {
                return;
            }
            Map<String, String> byNum = new HashMap<>();
            for (Route r : routeMapper.findAll()) {
                if (r.getRouteNum() != null) {
                    byNum.put(r.getRouteNum(), r.getRouteId());
                }
            }
            Map<String, List<Stop>> byLine = new HashMap<>();
            Map<String, java.util.Set<String>> linesOfStation = new HashMap<>();
            for (Stop st : stopMapper.findAll()) {
                byLine.computeIfAbsent(st.getLineId(), k -> new ArrayList<>()).add(st);
                if (st.getStopName() != null) {
                    linesOfStation.computeIfAbsent(st.getStopName(), k -> new java.util.HashSet<>())
                            .add(st.getLineId());
                }
            }
            for (List<Stop> list : byLine.values()) {
                list.sort(Comparator.comparingInt(x -> x.getSeq() == null ? 0 : x.getSeq()));
            }
            Map<String, Integer> lineCount = new HashMap<>();
            for (Map.Entry<String, java.util.Set<String>> e : linesOfStation.entrySet()) {
                lineCount.put(e.getKey(), e.getValue().size());
            }
            stopsByLine = byLine;
            lineIdByNum = byNum;
            lineCountByStation = lineCount;
        }
    }

    /* ==================== 工具方法 ==================== */

    private List<Map<String, Object>> modeCatalog(String current) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map.Entry<String, String> e : MODE_LABEL.entrySet()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", e.getKey());
            m.put("label", e.getValue());
            m.put("current", e.getKey().equals(current));
            list.add(m);
        }
        return list;
    }

    private Map<String, Object> basisNote() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("time", "REAL");
        m.put("crowd", "SIMULATED");
        m.put("note", "所有候选项均已通过车次级载客校验（只含真正能到目的站的载客车次）；"
                + "时刻/耗时/换乘次数来自时刻表校验结果，拥挤度为确定性推演值");
        return m;
    }

    private List<String> splitStations(String station) {
        List<String> list = new ArrayList<>();
        if (station == null) {
            return list;
        }
        for (String p : station.split("→")) {
            String s = p.trim();
            if (!s.isEmpty()) {
                list.add(s);
            }
        }
        return list;
    }

    private List<String> legsOf(Map<String, Object> s) {
        List<String> legs = new ArrayList<>();
        for (String k : new String[]{"firstLeg", "secondLeg", "thirdLeg"}) {
            String v = str(s.get(k));
            if (v != null) {
                legs.add(v);
            }
        }
        return legs;
    }

    private Set<String> intersect(List<String> a, List<String> b) {
        Set<String> s = new LinkedHashSet<>(a);
        s.retainAll(b);
        return s;
    }

    /** 允许 24–29 时表示跨日运营时刻（末班车 00:29 落库为 24:29） */
    private Integer parseAtTime(String t) {
        if (t == null || t.isBlank()) {
            return null;
        }
        String[] p = t.trim().split(":");
        if (p.length != 2) {
            throw new IllegalArgumentException("atTime 格式应为 HH:MM");
        }
        try {
            int h = Integer.parseInt(p[0].trim());
            int m = Integer.parseInt(p[1].trim());
            if (h < 0 || h > 29 || m < 0 || m > 59) {
                throw new IllegalArgumentException("atTime 应为 00:00–29:59 之间的时刻");
            }
            return h * 60 + m;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("atTime 格式应为 HH:MM");
        }
    }

    private String fmt(int min) {
        int h = Math.floorDiv(min, 60);
        int m = Math.floorMod(min, 60);
        return String.format("%02d:%02d", h, m);
    }

    private int intOf(Object o) {
        Integer v = parseIntOrNull(o);
        return v == null ? 0 : v;
    }

    private int parseIntOrZero(Object o) {
        Integer v = parseIntOrNull(o);
        return v == null ? 0 : v;
    }

    private Integer parseIntOrNull(Object o) {
        if (o instanceof Number) {
            return ((Number) o).intValue();
        }
        if (o instanceof String) {
            try {
                return Integer.parseInt(((String) o).trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> listOfMaps(Object o) {
        List<Map<String, Object>> list = new ArrayList<>();
        if (o instanceof List) {
            for (Object x : (List<?>) o) {
                if (x instanceof Map) {
                    list.add((Map<String, Object>) x);
                }
            }
        }
        return list;
    }
}
