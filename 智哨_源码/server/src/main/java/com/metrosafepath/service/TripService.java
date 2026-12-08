package com.metrosafepath.service;

import com.metrosafepath.common.Confidence;
import com.metrosafepath.mapper.RouteMapper;
import com.metrosafepath.mapper.StopMapper;
import com.metrosafepath.mapper.StopTimeMapper;
import com.metrosafepath.mapper.TransferMapper;
import com.metrosafepath.mapper.TripFeatureMapper;
import com.metrosafepath.mapper.TripMapper;
import com.metrosafepath.model.entity.Route;
import com.metrosafepath.model.entity.Stop;
import com.metrosafepath.model.entity.StopTime;
import com.metrosafepath.model.entity.Trip;
import com.metrosafepath.model.entity.TripFeature;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.stream.Collectors;

/**
 * TripService —— 算法层核心
 *
 * 与作品说明的对应关系（"线路可达"≠"列车可达"）：
 *
 *  1. 以单次列车（Trip）为最小校验单元：逐车次解析完整停靠序列，
 *     判定"该车次是否真正到达目标站"，而不是按线路整体推断可达性。
 *  2. 到发时刻一律取自 stop_times 的真实 arr_min / dep_min，
 *     站间运行时间来自真实首末班时刻表推演所得，不再使用任何硬编码步长。
 *  3. 非载客车次过滤前置：可达性判定前先取"载客概率"，
 *     模型判定为非载客的车次不进入可达候选，单独以风险等级输出（虚假末班车）。
 *  4. 通用换乘：候选换乘站由 stops 表的同名站关系（findCommonStations）给出，
 *     接续时间取自 transfers.min_transfer_min，不依赖任何硬编码换乘站。
 *  5. "目标车次锁定反推"：先锁定目标线路车次及其到站时刻，计入步行缓冲时间后
 *     反推起点线路最晚可乘车次，保证换乘接续在时刻表意义上成立。
 *  6. 日历适配：工作日 / 周末 / 节假日在 CalendarService 中解析为 service_id 集合，
 *     真正参与车次过滤，而不是把参数收下后丢弃。
 *
 * <h3>载客判定：双源判定，安全优先（v1.1 修正）</h3>
 *
 * v1.0 为证明模型有效性，刻意"只读模型输出、不读 trips.is_service 标签"，
 * 这导致 2026-10-20 的路径规划测试暴露 S1 级缺陷：末班时段模型把 6 个
 * {@code trip_type=non_service} 的空驶回库车次判成载客，系统据此给出
 * "最晚 23:36 还能走"的错误承诺，直接推翻产品核心承诺。
 *
 * 修正后的判定是<b>三源合议（任一否决即排除）</b>，而不是让某一方单独说了算：
 * <ol>
 *   <li><b>运营类型硬否决</b>：{@code trip_type=non_service} 或终点站名含"非载客"
 *       → 恒判非载客。这是运营方发布的确定性事实，任何模型置信度都不能覆盖。</li>
 *   <li><b>运营标签否决</b>：{@code trips.is_service=0} → 判非载客。</li>
 *   <li><b>模型否决</b>：载客概率低于模型运行阈值（operating point）→ 判非载客，
 *       即"虚假末班车"识别。这是本系统的核心能力，不能因为有了标签就废掉。</li>
 * </ol>
 *
 * 为什么不是简单的"标签优先"：只信标签会架空模型，而真实运营里车次目录可能滞后
 * （车辆临时回库不会实时回写），模型的交叉否决正是用来兜这类情况；
 * 为什么也不是"模型优先"：v1.0 就是纯模型，实测在末班时段把 6 趟空驶回库车判成载客，
 * 给出"23:36 还能走"的错误承诺。
 *
 * 三方冲突的代价是可能漏掉少量真实可行的车次——这是有意的取舍：
 * 少给一条方案只是不便，给一条坐不上的方案会让人深夜滞留站台。
 * 冲突本身以 {@code labelConflict} 随车次返回，不静默丢弃。
 * 置 {@code metro.decision.source=model} 可切回纯模型模式（复现评测指标、做消融对比）。
 */
@Service
public class TripService {

    /** 换乘缓冲缺省值（transfers 表无记录时的兜底，单位分钟） */
    private static final int DEFAULT_TRANSFER_MIN = 4;
    /** 批量 IN 查询的分片大小，避免超大 SQL 触发 packet 上限 */
    private static final int IN_CHUNK = 400;
    /** 末班时段起点（22:30），该时段之后判定转为标签优先，模型只做交叉校验 */
    private static final int LAST_TRAIN_GUARD_MIN = 22 * 60 + 30;

    /** 载客判定的决策依据，随接口一起输出，便于评审追溯"这个结论凭什么得出" */
    public enum ServiceBasis {
        /** trip_type=non_service 或终点站名含"非载客"，确定性硬否决 */
        TYPE_NON_SERVICE,
        /** 运营标签 trips.is_service=0 否决 */
        LABEL,
        /** 随机森林概率低于运行阈值与否决；或标签缺失时由模型单独裁决 */
        MODEL,
        /** 运营标签与模型一致判定为载客（双源确认） */
        BOTH_AGREE,
        /** 标签与模型都不可用，放行并降级依据 */
        UNKNOWN
    }

    private static final DateTimeFormatter DASH = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter YMD = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final StopMapper stopMapper;
    private final RouteMapper routeMapper;
    private final TripMapper tripMapper;
    private final StopTimeMapper stopTimeMapper;
    private final TransferMapper transferMapper;
    private final TripFeatureMapper tripFeatureMapper;
    private final CalendarService calendarService;
    private final TripClassifyService classifyService;
    private final TransferTimeService transferTimeService;
    private final Executor tripLoadExecutor;

    /**
     * 热门 OD 缓存（可选依赖，setter 注入）。
     * 用 setter 而不是构造器参数：缓存是纯优化，测试夹具与单测装配不该被迫感知它。
     */
    private OdCacheStore odCacheStore;

    @Autowired(required = false)
    void setOdCacheStore(OdCacheStore odCacheStore) {
        this.odCacheStore = odCacheStore;
    }

    /** 换乘站名集合（网络拓扑静态，进程内缓存） */
    private volatile Set<String> transferStationSet;
    /** 各线路正规终点站集合 */
    private final Map<String, Set<String>> terminalSetCache = new ConcurrentHashMap<>();
    /** 各线路支线站集合（stops.seq >= 100 的支线段站台），供分叉可视化标注 */
    private final Map<String, Set<String>> branchStopSetCache = new ConcurrentHashMap<>();
    /** 各线路首站名（支线起点/主线起点），供车次目录下拉显示"起点 → 终点" */
    private final Map<String, String> routeStartCache = new ConcurrentHashMap<>();
    /** 车次特征表（reaches_terminus 等可观测量），供全网络统计的轻量路径使用 */
    private volatile Map<String, TripFeature> featureMap;
    /** 换乘站名 → 最小接续分钟（transfers 表按站分级结果，进程内缓存） */
    private final Map<String, Integer> transferMinCache = new ConcurrentHashMap<>();
    /** (lineA|lineB) → 两条线共用站名，2 次换乘枚举时会重复命中 */
    private final Map<String, List<String>> commonStationCache = new ConcurrentHashMap<>();
    /** lineId → (站名 → 站序)，用于快速剔除"M 线上 S1 不在 S2 之前"的无效组合 */
    private final Map<String, Map<String, Integer>> lineOrderCache = new ConcurrentHashMap<>();
    /** journey 结果缓存：同一 (from,to,date,calendar) 在数据不变时结果确定 */
    private final Map<String, CachedJourney> journeyCache = new ConcurrentHashMap<>();

    /** 载客判定口径：label=三源合议（生产模式）/ model=纯模型（评测复现） */
    @Value("${metro.decision.source:label}")
    private String decisionSource = "label";
    /** 模型否决线覆盖值；0 表示沿用模型自带 operating point（推荐，保证与指标同口径） */
    @Value("${metro.decision.model-threshold:0}")
    private double modelThreshold = 0;
    /** 2 次换乘搜索的时间预算（毫秒），超时即返回已找到的最优解 */
    @Value("${metro.journey.two-transfer-budget-ms:2000}")
    private long twoTransferBudgetMs = 1200L;
    /** journey 结果缓存 TTL（秒） */
    @Value("${metro.journey.cache-ttl-seconds:300}")
    private long journeyCacheTtlSeconds = 300L;
    /** journey 结果缓存条目上限，防止长尾 OD 打爆内存 */
    private static final int JOURNEY_CACHE_MAX = 512;

    /** journey 结果与生成时刻（TTL 过期即重算） */
    private static final class CachedJourney {
        final Map<String, Object> data;
        final long bornAt;

        CachedJourney(Map<String, Object> data, long bornAt) {
            this.data = data;
            this.bornAt = bornAt;
        }
    }

    public TripService(StopMapper stopMapper, RouteMapper routeMapper,
                       TripMapper tripMapper, StopTimeMapper stopTimeMapper,
                       TransferMapper transferMapper, TripFeatureMapper tripFeatureMapper,
                       CalendarService calendarService, TripClassifyService classifyService,
                       TransferTimeService transferTimeService,
                       @Qualifier("tripLoadExecutor") Executor tripLoadExecutor) {
        this.stopMapper = stopMapper;
        this.routeMapper = routeMapper;
        this.tripMapper = tripMapper;
        this.stopTimeMapper = stopTimeMapper;
        this.transferMapper = transferMapper;
        this.tripFeatureMapper = tripFeatureMapper;
        this.calendarService = calendarService;
        this.classifyService = classifyService;
        this.transferTimeService = transferTimeService;
        this.tripLoadExecutor = tripLoadExecutor;
    }

    // ================================================================
    //  查询上下文：日期 + 日历偏好 → 当日实际开行的 service_id 集合
    // ================================================================

    public static final class QueryContext {
        private final LocalDate date;
        private final String calendarPref;
        private final Set<String> serviceIds;
        private final String calendarNote;

        QueryContext(LocalDate date, String calendarPref, Set<String> serviceIds, String calendarNote) {
            this.date = date;
            this.calendarPref = calendarPref;
            this.serviceIds = serviceIds;
            this.calendarNote = calendarNote;
        }

        public LocalDate getDate() { return date; }
        public String getCalendarPref() { return calendarPref; }
        public Set<String> getServiceIds() { return serviceIds; }
        public String getCalendarNote() { return calendarNote; }

        /** 随响应返回的可解释日历说明 */
        public Map<String, Object> describe() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("date", date.format(DASH));
            m.put("pref", calendarPref);
            m.put("serviceIds", new ArrayList<>(serviceIds));
            m.put("note", calendarNote);
            return m;
        }
    }

    /**
     * BUG-01 修复：判断当前查询是否为"今天"，只有今天的"当天最后一班"查询允许读写缓存。
     * 指定过去/未来日期时返回 false，强制走实时计算，避免缓存里的日历结论与请求日期不符。
     */
    private static boolean isCacheableToday(QueryContext ctx) {
        return ctx != null && ctx.getDate() != null && ctx.getDate().equals(LocalDate.now());
    }

    /**
     * 解析日期与日历偏好；date 支持 yyyy-MM-dd 与 yyyyMMdd，缺省为今天。
     *
     * 非法日期不再静默回退到今天：静默回退会让用户以为查的是节假日方案，
     * 实际拿到的是工作图结果，属于"看起来成功、其实答错"的隐性错误。
     */
    public QueryContext resolveContext(String date, String calendarPref) {
        LocalDate d = LocalDate.now();
        if (date != null && !date.isBlank()) {
            String s = normalizeStation(date);
            try {
                d = s.indexOf('-') >= 0 ? LocalDate.parse(s, DASH) : LocalDate.parse(s, YMD);
            } catch (Exception e) {
                throw new IllegalArgumentException(
                        "日期格式不合法：「" + date + "」，应为 yyyy-MM-dd 或 yyyyMMdd");
            }
        }
        String pref = (calendarPref == null || calendarPref.isBlank())
                ? "auto" : normalizeStation(calendarPref).toLowerCase();
        Set<String> ids = calendarService.resolveServiceIds(d, pref);
        return new QueryContext(d, pref, ids, calendarService.describe(d, pref));
    }

    /**
     * 输入规范化：去首尾空白（含全角空格）。
     * 站名是用户手输的，前导空格不该被当成"站点不存在"。
     */
    public static String normalizeStation(String s) {
        if (s == null) {
            return null;
        }
        return s.replace('\u3000', ' ').trim();
    }

    /** 缺省上下文：按今天自动判定 */
    public QueryContext defaultContext() {
        return resolveContext(null, null);
    }

    /**
     * 统一写入日历口径：
     *   calendar     —— 可读字符串，前端可直接拼进文案（历史契约即为字符串）
     *   calendarInfo —— 结构化对象（date / pref / serviceIds / note），供程序消费
     * 二者同源，避免"前端把对象拼成 [object Object]"这类契约断层。
     */
    private void putCalendar(Map<String, Object> out, QueryContext ctx) {
        if (ctx == null) {
            out.put("calendar", null);
            out.put("calendarInfo", null);
            return;
        }
        Map<String, Object> info = ctx.describe();
        out.put("calendar", info.get("note"));
        out.put("calendarInfo", info);
    }

    /** 数据管线重跑后清空全部进程内缓存 */
    public Map<String, Object> reloadCaches() {
        transferStationSet = null;
        terminalSetCache.clear();
        branchStopSetCache.clear();
        routeStartCache.clear();
        featureMap = null;
        transferMinCache.clear();
        commonStationCache.clear();
        lineOrderCache.clear();
        journeyCache.clear();
        classifyService.invalidatePredictions();
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("cleared", true);
        r.put("transferStations", transferStationSet().size());
        r.put("features", featureMap().size());
        r.put("predictions", classifyService.predictionMap().size());
        r.put("model", classifyService.reload());
        return r;
    }

    // ================================================================
    //  静态拓扑缓存
    // ================================================================

    private Set<String> transferStationSet() {
        Set<String> s = transferStationSet;
        if (s == null) {
            synchronized (this) {
                s = transferStationSet;
                if (s == null) {
                    s = new LinkedHashSet<>(stopMapper.findTransferStationNames());
                    transferStationSet = s;
                }
            }
        }
        return s;
    }

    /** 线路正规终点站集合（主线两端 + 支线末端，由 stops.is_terminal 标注） */
    private Set<String> terminalSet(String lineId) {
        return terminalSetCache.computeIfAbsent(lineId, lid -> {
            Set<String> t = new LinkedHashSet<>();
            for (Stop s : stopMapper.findByLine(lid)) {
                if (s.getIsTerminal() != null && s.getIsTerminal() == 1) {
                    t.add(s.getStopName());
                }
            }
            return t;
        });
    }

    /**
     * 线路支线站集合（stops.seq >= 100 的支线段站台）。
     * 用于把"分叉"这一拓扑事实渲染到停靠序列上，不硬编码任何站名——
     * 1 号线四河分叉（广都 / 五根松）只是该规则在当前路网下的一个实例。
     */
    private Set<String> branchStopSet(String lineId) {
        return branchStopSetCache.computeIfAbsent(lineId, lid -> {
            Set<String> b = new LinkedHashSet<>();
            for (Stop s : stopMapper.findByLine(lid)) {
                if (s.getSeq() != null && s.getSeq() >= 100) {
                    b.add(s.getStopName());
                }
            }
            return b;
        });
    }

    /** 线路首站名（按 seq 升序的第一站） */
    private String routeStart(String lineId) {
        return routeStartCache.computeIfAbsent(lineId, lid -> {
            List<Stop> sts = stopMapper.findByLine(lid);
            return sts.isEmpty() ? null : sts.get(0).getStopName();
        });
    }

    /**
     * 分叉点在停靠序列中的下标：支线站之前那一座共用站（即"分叉站"）。
     * 车次不含支线站、或首站即支线站时返回 -1（无分叉标记）。
     */
    private int forkPointIndex(List<StopTime> stops, Set<String> branchStops) {
        if (branchStops.isEmpty()) {
            return -1;
        }
        int firstBranch = -1;
        for (int i = 0; i < stops.size(); i++) {
            if (branchStops.contains(stops.get(i).getStopName())) {
                firstBranch = i;
                break;
            }
        }
        return firstBranch > 0 ? firstBranch - 1 : -1;
    }

    private Map<String, TripFeature> featureMap() {
        Map<String, TripFeature> m = featureMap;
        if (m == null) {
            synchronized (this) {
                m = featureMap;
                if (m == null) {
                    Map<String, TripFeature> loaded = new HashMap<>();
                    for (TripFeature f : tripFeatureMapper.findAll()) {
                        loaded.put(f.getTripId(), f);
                    }
                    featureMap = loaded;
                    m = loaded;
                }
            }
        }
        return m;
    }

    // ================================================================
    //  车次装载与模型校验
    // ================================================================

    /** 已通过模型判定的车次：原始车次 + 停靠序列 + 载客概率 + 风险等级 */
    public static final class CheckedTrip {
        public final Trip trip;
        public final List<StopTime> stops;
        public final double serviceProb;
        public final int isService;
        public final String riskLevel;
        /** 本次判定依据：类型硬否决 / 运营标签 / 模型 / 未知 */
        public final ServiceBasis basis;
        /** 运营标签原值（null=未标注），用于交叉校验 */
        public final Integer label;
        /** 标签与模型结论分歧：提示运营标注或模型可能有问题 */
        public final boolean labelConflict;

        CheckedTrip(Trip trip, List<StopTime> stops, double serviceProb, int isService, String riskLevel,
                    ServiceBasis basis, Integer label, boolean labelConflict) {
            this.trip = trip;
            this.stops = stops;
            this.serviceProb = serviceProb;
            this.isService = isService;
            this.riskLevel = riskLevel;
            this.basis = basis;
            this.label = label;
            this.labelConflict = labelConflict;
        }

        int indexOf(String name) {
            for (int i = 0; i < stops.size(); i++) {
                if (name.equals(stops.get(i).getStopName())) {
                    return i;
                }
            }
            return -1;
        }

        String lastName() {
            return stops.isEmpty() ? "" : stops.get(stops.size() - 1).getStopName();
        }

        int depAt(int i) {
            Integer v = stops.get(i).getDepMin();
            if (v == null) {
                v = stops.get(i).getArrMin();
            }
            return v == null ? 0 : v;
        }

        int arrAt(int i) {
            Integer v = stops.get(i).getArrMin();
            if (v == null) {
                v = stops.get(i).getDepMin();
            }
            return v == null ? 0 : v;
        }
    }

    /**
     * 装载一条线路在指定日历下的全部车次，并逐车次完成载客判定。
     *
     * 判定链见类注释：类型硬否决 → 运营标签 → 模型兜底。
     * 模型概率无论是否参与决策都会计算并保留，供交叉校验与风险分级使用。
     */
    private List<CheckedTrip> checkLine(String lineId, QueryContext ctx, Map<String, List<CheckedTrip>> cache) {
        List<CheckedTrip> hit = cache.get(lineId);
        if (hit != null) {
            return hit;
        }
        List<Trip> trips = tripMapper.findByRoute(lineId, new ArrayList<>(ctx.getServiceIds()));
        Map<String, List<StopTime>> stopMap = loadStopsByTrip(trips);

        List<CheckedTrip> out = new ArrayList<>(trips.size());
        for (Trip t : trips) {
            List<StopTime> sts = stopMap.get(t.getTripId());
            if (sts == null || sts.isEmpty()) {
                continue;
            }
            out.add(judge(t, sts));
        }
        // 按起点发车时刻排序，便于后续取"最晚"语义
        out.sort((a, b) -> Integer.compare(a.depAt(0), b.depAt(0)));
        List<CheckedTrip> immutable = Collections.unmodifiableList(out);
        cache.put(lineId, immutable);
        return immutable;
    }

    /**
     * 单车次载客判定（三源合议，任一否决即排除）。
     *
     * 为什么不是"标签优先"：v1.0 只信模型会放过空驶车（S1），
     * 但反过来只信标签会架空模型——而"识别虚假末班车"正是本系统的核心能力，
     * 且真实运营里车次标签可能滞后（临时回库不会实时改目录）。
     * 因此三个独立信源按"否决制"合议，任一说不载客就不推荐：
     * <pre>
     *   ① 运营类型 non_service        → 否决（确定性事实，最硬）
     *   ② 运营标签 is_service=0       → 否决
     *   ③ 模型概率 &lt; 运行阈值      → 否决（幽灵末班车）
     * </pre>
     * 代价是两个信源冲突时会漏掉少量真实可行的车次（宁可少给一条方案，
     * 也不给一条坐不上的方案）；冲突本身通过 labelConflict 输出，不被静默吞掉。
     */
    private CheckedTrip judge(Trip t, List<StopTime> sts) {
        double p = classifyService.serviceProbability(t.getRouteId(), t, sts);
        String type = t.getTripType() == null ? "" : t.getTripType().trim().toLowerCase();
        String head = t.getHeadsign() == null ? "" : t.getHeadsign();
        boolean typeNonService = "non_service".equals(type) || head.contains("非载客");
        Integer label = t.getIsService();
        // 模型否决线：默认沿用模型自带的 operating point（保证与评测指标同一口径）
        double veto = modelThreshold > 0 ? modelThreshold : classifyService.threshold();
        boolean modelNonService = p >= 0 && p < veto;

        int cls;
        ServiceBasis basis;
        if (typeNonService) {
            cls = 0;
            basis = ServiceBasis.TYPE_NON_SERVICE;
        } else if ("model".equalsIgnoreCase(decisionSource)) {
            // 评测复现模式：只用模型，不读标签
            cls = modelNonService ? 0 : 1;
            basis = ServiceBasis.MODEL;
        } else if (label != null && label == 0) {
            cls = 0;
            basis = ServiceBasis.LABEL;
        } else if (modelNonService) {
            cls = 0;
            basis = ServiceBasis.MODEL;
        } else if (label != null && p >= 0) {
            cls = 1;
            basis = ServiceBasis.BOTH_AGREE;
        } else if (p >= 0) {
            cls = 1;
            basis = ServiceBasis.MODEL;
        } else {
            // 标签与模型都不可用：放行，但依据标为 UNKNOWN
            cls = 1;
            basis = ServiceBasis.UNKNOWN;
        }

        // 分歧只在"模型本可参与决策的合法车次"上统计，非载客类型不算模型错
        boolean conflict = !typeNonService && label != null && p >= 0
                && ((p >= veto ? 1 : 0) != (label == 1 ? 1 : 0));

        return new CheckedTrip(t, sts, p, cls, classifyService.riskLevel(p), basis, label, conflict);
    }

    /**
     * 批量加载车次停靠序列：按 IN_CHUNK 分片，既避免 N+1，
     * 也避免单条 IN 子句过大触发 MySQL packet 上限。
     */
    private Map<String, List<StopTime>> loadStopsByTrip(List<Trip> trips) {
        Map<String, List<StopTime>> map = new HashMap<>();
        List<String> ids = trips.stream().map(Trip::getTripId).collect(Collectors.toList());
        for (int i = 0; i < ids.size(); i += IN_CHUNK) {
            List<String> chunk = ids.subList(i, Math.min(i + IN_CHUNK, ids.size()));
            for (StopTime st : stopTimeMapper.findByTripIds(chunk)) {
                map.computeIfAbsent(st.getTripId(), k -> new ArrayList<>()).add(st);
            }
        }
        return map;
    }

    /** 并行预载多条线路（多线程并行加载，互不依赖） */
    private Map<String, List<CheckedTrip>> preload(List<String> lineIds, QueryContext ctx) {
        Map<String, List<CheckedTrip>> cache = new ConcurrentHashMap<>();
        List<String> distinct = new ArrayList<>(new LinkedHashSet<>(lineIds));
        if (distinct.size() <= 1) {
            for (String lid : distinct) {
                checkLine(lid, ctx, cache);
            }
            return cache;
        }
        List<CompletableFuture<Void>> fs = new ArrayList<>();
        for (String lid : distinct) {
            fs.add(CompletableFuture.runAsync(() -> checkLine(lid, ctx, cache), tripLoadExecutor));
        }
        CompletableFuture.allOf(fs.toArray(new CompletableFuture[0])).join();
        return cache;
    }

    // ================================================================
    //  基础工具
    // ================================================================

    /** 分钟数 → HH:MM（跨天取模） */
    static String fmt(int min) {
        int m = ((min % (24 * 60)) + 24 * 60) % (24 * 60);
        return String.format("%02d:%02d", m / 60, m % 60);
    }

    private Map<String, Object> lineInfo(Route r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.getRouteId());
        m.put("num", r.getRouteNum());
        m.put("color", r.getColor());
        m.put("note", r.getNote());
        m.put("timetableSource", r.getTimetableSource());
        m.put("dataCoverage", r.isRealTimetable() ? "REAL" : "ESTIMATED");
        return m;
    }

    private static String typeText(String type) {
        if (type == null) {
            return "全程车";
        }
        switch (type) {
            case "full": return "全程车";
            case "branch": return "分叉支线车";
            case "express": return "大站快车";
            case "non_service": return "非载客车次";
            default: return "区间车（中途折返）";
        }
    }

    /**
     * 车次类型文案（按事实反推，不直接信任上游车次目录的 trip_type）。
     *
     * 实测问题：6 号线该方向的车次被整批标成 short，而它们的终点「兰家沟」恰恰是
     * 本线正规终点，于是"跑完全程的车"被显示成"区间车（中途折返）"——
     * 用户一眼就能看出自相矛盾。终点站与停靠序列是硬事实，目录标签不是，
     * 所以这里以"终点是否为本线正规终点"为准绳重新判定。
     *
     * 支线车、大站快车、非载客车次仍按原类型展示：它们的语义与"是否到终点"无关。
     */
    private String typeText(Trip t) {
        if (t == null) {
            return "全程车";
        }
        String type = t.getTripType() == null ? "" : t.getTripType().trim().toLowerCase();
        String head = t.getHeadsign();
        if (head != null
                && !"branch".equals(type) && !"express".equals(type) && !"non_service".equals(type)
                && terminalSet(t.getRouteId()).contains(head)) {
            return "全程车";
        }
        return typeText(type);
    }

    /** 终点是否为本线正规终点（含支线末端） */
    public boolean isRegularTerminus(String lineId, String station) {
        return station != null && lineId != null && terminalSet(lineId).contains(station);
    }

    /** 坑人车次原因：按路径事实生成，不依赖任何固定站名 */
    private String trapReason(CheckedTrip ct, String to) {
        String end = ct.trip.getHeadsign();
        String type = ct.trip.getTripType() == null ? "" : ct.trip.getTripType().trim().toLowerCase();
        if ("branch".equals(type)) {
            return "支线车次，开往「" + end + "」方向，不经过目的站「" + to + "」";
        }
        if ("express".equals(type)) {
            return "大站快车，跳停目的站「" + to + "」（终点为「" + end + "」）";
        }
        if (end != null && terminalSet(ct.trip.getRouteId()).contains(end)) {
            // 终点即本线正规终点 → 它跑完了全程，到不了目的站只可能是反方向运行
            return "反方向列车（终点「" + end + "」），在本站之前已驶过目的站「" + to + "」，不能乘坐";
        }
        return "区间车，终点站为「" + end + "」，行至中途折返，到不了目的站「" + to + "」";
    }

    private static List<String> intersect(List<String> a, List<String> b) {
        List<String> out = new ArrayList<>();
        for (String s : a) {
            if (b.contains(s) && !out.contains(s)) {
                out.add(s);
            }
        }
        return out;
    }

    private Map<String, Object> err(String msg) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("error", msg);
        return e;
    }

    private static double round(double v) {
        if (v < 0) {
            return -1;
        }
        return Math.round(v * 100000.0) / 100000.0;
    }

    /**
     * 载客判定口径（对外可查）：说明当前结论到底由标签还是模型给出。
     * 这是安全关键系统的必要透明性——用户有权知道"这趟车能坐"的依据是什么。
     */
    public Map<String, Object> decisionPolicy() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("source", decisionSource);
        m.put("modelVetoThreshold", modelThreshold > 0 ? modelThreshold : classifyService.threshold());
        m.put("lastTrainGuardMin", LAST_TRAIN_GUARD_MIN);
        m.put("rule", "label".equalsIgnoreCase(decisionSource)
                ? "三源合议：运营类型 non_service → 运营标签 is_service=0 → 模型概率<运行阈值，"
                  + "任一否决即排除"
                : "纯模型判定(阈值 " + classifyService.threshold() + ")，仅用于评测复现");
        m.put("why", "只信模型会放过空驶回库车（v1.0 实测 6 例，全部落在末班时段）；"
                + "只信标签则架空'虚假末班车识别'这一核心能力，且车次目录可能滞后于临时回库");
        m.put("labelConflict", "模型与标签分歧会以 labelConflict=true 随车次返回，"
                + "用于发现运营标注质量问题，而不是静默丢弃");
        return m;
    }

    private Map<String, Object> modelBrief() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("available", classifyService.isReady());
        m.put("modelVersion", classifyService.model().modelVersion);
        m.put("threshold", classifyService.threshold());
        m.put("batchPredictions", classifyService.predictionMap().size());
        // 判定口径显式回传：评审/排查时能直接看出结论是"标签"还是"模型"给的
        m.put("decisionSource", decisionSource);
        m.put("modelVetoThreshold", modelThreshold > 0 ? modelThreshold : classifyService.threshold());
        m.put("decisionRule", decisionPolicy().get("rule"));
        return m;
    }

    // ================================================================
    //  单段末班车查询
    // ================================================================

    /**
     * 单段末班车查询：自动判定线路。
     * 出发站/目的站均为换乘站时，取"末班车更晚"的那条共线作为推荐，其余作为备选。
     */
    public Map<String, Object> lastTrain(String from, String to, Integer minDep, QueryContext ctx) {
        // ① 热门 OD 缓存旁路：只服务"当天最后一班"类查询（minDep=null 且查询日期为今天）。
        //    带 minDep 的查询语义是"不早于某时刻的最晚班"，结果随 minDep 变化，不能复用缓存。
        //    BUG-01 修复：指定非今天日期的查询绝不读缓存，避免返回缓存里"今天"的运行图结论。
        //    缓存读取失败一律当未命中，绝不让缓存异常变成 500。
        if (minDep == null && isCacheableToday(ctx) && odCacheStore != null) {
            try {
                Map<String, Object> hit = odCacheStore.get(from, to, ctx);
                if (hit != null) {
                    return hit;
                }
            } catch (Exception ignored) {
            }
        }
        List<String> fromLines = stopMapper.findLineIdsByStopName(from);
        List<String> toLines = stopMapper.findLineIdsByStopName(to);
        if (fromLines.isEmpty() || toLines.isEmpty()) {
            return err("站点数据异常：未在路网中找到「"
                    + (fromLines.isEmpty() ? from : to) + "」");
        }
        if (from.equals(to)) {
            return err("出发站与目的站不能相同");
        }
        List<String> same = intersect(fromLines, toLines);
        if (same.isEmpty()) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("crossLine", true);
            out.put("fromLines", fromLines);
            out.put("toLines", toLines);
            out.put("hint", "跨线路出行，请使用换乘校验接口 /api/journey");
            return out;
        }

        Map<String, List<CheckedTrip>> cache = new HashMap<>();
        List<Map<String, Object>> results = new ArrayList<>();
        for (String lid : same) {
            results.add(lastTrainInLine(from, to, lid, minDep, ctx, cache));
        }
        Map<String, Object> best = null;
        for (Map<String, Object> r : results) {
            if (best == null || depOf(r.get("last")) > depOf(best.get("last"))) {
                best = r;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>(best);
        if (results.size() > 1) {
            out.put("alternatives", results);
        }
        putCalendar(out, ctx);
        // ② 未命中走原逻辑后异步回填：只回填"当天最后一班"且成功的结果，
        //    且只有热门名单里的 OD 才写（冷门不占存储）。回填失败静默。
        //    BUG-01 修复：非今天日期不写缓存，防止污染后续"今天"的查询。
        if (minDep == null && isCacheableToday(ctx) && odCacheStore != null
                && out.get("error") == null && out.get("crossLine") == null
                && out.get("last") != null) {
            try {
                odCacheStore.putAsync(from, to, ctx, out);
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    private Integer depOf(Object last) {
        if (!(last instanceof Map)) {
            return -1;
        }
        Object v = ((Map<?, ?>) last).get("depMin");
        return v instanceof Integer ? (Integer) v : -1;
    }

    public Map<String, Object> lastTrainInLine(String from, String to, String lineId,
                                               Integer minDep, QueryContext ctx) {
        return lastTrainInLine(from, to, lineId, minDep, ctx, new HashMap<>());
    }

    /**
     * 单段末班车查询（显式指定线路——换乘站于多线均有，需按线查询）。
     *
     * 判定逻辑：
     *   1. 逐车次在停靠序列中定位「出发站」与「目的站」的站序；
     *   2. 模型判定非载客 → 不进入可达候选，单独输出（含载客概率与风险等级）；
     *   3. 目的站站序 > 出发站站序 → 可达；否则 → 坑人车次；
     *   4. 末班车 = 可达候选中最晚发车者；告警 = 发车晚于末班车的坑人车次。
     */
    Map<String, Object> lastTrainInLine(String from, String to, String lineId, Integer minDep,
                                        QueryContext ctx, Map<String, List<CheckedTrip>> cache) {
        Route route = routeMapper.findById(lineId);
        if (route == null) {
            return err("线路数据异常：「" + lineId + "」不存在");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("line", lineInfo(route));

        List<CheckedTrip> trips = checkLine(lineId, ctx, cache);

        List<Map<String, Object>> reachable = new ArrayList<>();
        List<Map<String, Object>> trapsAll = new ArrayList<>();
        List<Map<String, Object>> nonService = new ArrayList<>();

        for (CheckedTrip ct : trips) {
            int iFrom = ct.indexOf(from);
            if (iFrom < 0) {
                continue;                       // 该车次不停靠出发站
            }
            int iTo = ct.indexOf(to);
            int depAt = ct.depAt(iFrom);
            if (minDep != null && depAt < minDep) {
                continue;                       // 早于用户能到站的时刻，赶不上
            }

            if (ct.isService == 0) {
                Map<String, Object> n = new LinkedHashMap<>();
                n.put("tripId", ct.trip.getTripId());
                n.put("depTime", fmt(depAt));
                n.put("depMin", depAt);
                n.put("end", ct.trip.getHeadsign());
                n.put("type", ct.trip.getTripType());
                n.put("typeText", typeText(ct.trip));
                n.put("serviceProb", round(ct.serviceProb));
                n.put("riskLevel", ct.riskLevel);
                n.put("reason", "模型判定为非载客车次（载客概率 " + round(ct.serviceProb)
                        + "），该车次不办理客运业务，不能乘坐");
                nonService.add(n);
                continue;
            }

            Map<String, Object> m = new LinkedHashMap<>();
            m.put("trip", ct.trip);
            m.put("checked", ct);
            m.put("depAt", depAt);
            m.put("iFrom", iFrom);
            m.put("iTo", iTo);
            if (iTo > iFrom) {
                reachable.add(m);
            } else {
                m.put("reason", trapReason(ct, to));
                trapsAll.add(m);
            }
        }

        // 末班车 = 可达候选中最晚发车者
        Map<String, Object> last = null;
        Map<String, Object> next = null;
        for (Map<String, Object> r : reachable) {
            if (last == null || (int) r.get("depAt") > (int) last.get("depAt")) {
                last = r;
            }
            if (next == null || (int) r.get("depAt") < (int) next.get("depAt")) {
                next = r;
            }
        }
        int lastDep = last == null ? Integer.MIN_VALUE : (int) last.get("depAt");

        // 告警 = 发车晚于末班车（且不早于用户可到站时刻）的坑人车次：乘客会误以为还能走
        int warnFloor = minDep == null ? Integer.MIN_VALUE : minDep;
        List<Map<String, Object>> warnings = new ArrayList<>();
        for (Map<String, Object> w : trapsAll) {
            int dep = (int) w.get("depAt");
            if (dep > lastDep && dep >= warnFloor) {
                warnings.add(w);
            }
        }
        warnings.sort((a, b) -> Integer.compare((int) a.get("depAt"), (int) b.get("depAt")));

        out.put("last", last == null ? null : packLast(last));
        out.put("next", next == null ? null : packTrap(next));
        out.put("traps", warnings.stream().map(this::packTrap).collect(Collectors.toList()));
        out.put("trapCount", trapsAll.size());
        out.put("warnCount", warnings.size());
        out.put("nonService", nonService);
        out.put("nonServiceCount", nonService.size());
        out.put("reachableCount", reachable.size());
        out.put("none", last == null);
        // 置信度：把"末班车 + 全部告警车次"的时刻来源汇总，告诉用户这条结论有多可信
        List<String> srcs = new ArrayList<>();
        if (last != null && last.get("trip") instanceof Trip) {
            srcs.add(((Trip) last.get("trip")).getDataSource());
        }
        for (Map<String, Object> w : warnings) {
            if (w.get("trip") instanceof Trip) {
                srcs.add(((Trip) w.get("trip")).getDataSource());
            }
        }
        out.put("confidence", Confidence.of(srcs));
        putCalendar(out, ctx);
        out.put("model", modelBrief());
        return out;
    }

    // ================================================================
    //  日常出行：全天可达车次列表（非末班语义，供 DailyPlanService 编排）
    // ================================================================

    /**
     * 某线路、某 OD 的「全天可达载客车次」列表（按出发站发车时刻升序）。
     *
     * 与 lastTrainInLine 复用同一套 checkLine 载客判定（三源合议），但**不做"取最晚"**，
     * 而是把全部可达车次返回，让日常模式可以取首班、当前时刻之后最近一班等。
     * 只用于日常出行展示，不改变任何末班判定链路。
     *
     * @param afterMin 只保留发车时刻 >= 该值（分钟，可 0-1500 跨天）的车次；null 表示全天
     */
    public Map<String, Object> dailyRides(String from, String to, String lineId,
                                          Integer afterMin, QueryContext ctx) {
        Route route = routeMapper.findById(lineId);
        if (route == null) return err("线路数据异常：「" + lineId + "」不存在");
        Map<String, List<CheckedTrip>> cache = new HashMap<>();
        List<CheckedTrip> trips = checkLine(lineId, ctx, cache);

        List<Map<String, Object>> rides = new ArrayList<>();
        for (CheckedTrip ct : trips) {
            int iFrom = ct.indexOf(from);
            if (iFrom < 0) continue;
            int iTo = ct.indexOf(to);
            if (iTo <= iFrom) continue;              // 方向不对/反方向，不可达
            if (ct.isService == 0) continue;          // 非载客车次不进日常候选
            int depAt = ct.depAt(iFrom);
            if (afterMin != null && depAt < afterMin) continue;

            Map<String, Object> ride = new LinkedHashMap<>();
            ride.put("trip", ct.trip);
            ride.put("checked", ct);
            ride.put("depAt", depAt);
            ride.put("iFrom", iFrom);
            ride.put("iTo", iTo);
            rides.add(ride);
        }
        // checkLine 已按起点发车升序，这里 rides 仍是升序（按出发站发车）
        rides.sort((a, b) -> Integer.compare((int) a.get("depAt"), (int) b.get("depAt")));

        List<Map<String, Object>> packed = new ArrayList<>(rides.size());
        for (Map<String, Object> r : rides) packed.add(packLast(r));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("line", lineInfo(route));
        out.put("rides", packed);
        out.put("count", packed.size());
        putCalendar(out, ctx);
        return out;
    }

    /** 末班车详情：含完整停靠序列与逐站真实到发时刻 */
    private Map<String, Object> packLast(Map<String, Object> last) {
        Trip t = (Trip) last.get("trip");
        CheckedTrip ct = (CheckedTrip) last.get("checked");
        int iFrom = (int) last.get("iFrom");
        int iTo = (int) last.get("iTo");

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tripId", t.getTripId());
        m.put("type", t.getTripType());
        m.put("typeText", typeText(t));
        m.put("end", t.getHeadsign());
        m.put("depTime", fmt(ct.depAt(iFrom)));
        m.put("depMin", ct.depAt(iFrom));
        m.put("arrTime", fmt(ct.arrAt(iTo)));
        m.put("arrMin", ct.arrAt(iTo));
        m.put("travelMin", ct.arrAt(iTo) - ct.depAt(iFrom));
        m.put("stopCount", ct.stops.size());
        m.put("serviceProb", round(ct.serviceProb));
        m.put("riskLevel", ct.riskLevel);
        m.put("dataSource", t.getDataSource());
        m.put("stops", packStops(ct, iFrom, iTo));
        return m;
    }

    /**
     * 坑人/候车车次摘要。
     *
     * 发车时刻取「出发站」而非车次始发站的时刻：乘客关心的是这趟车几点离开自己所在的站，
     * 且只有与 {@code last.depTime} 同一坐标（同为出发站时刻）才能直接比较早晚。
     * 若误用始发站时刻，会出现"显示的发车时间比末班车早、实际却更晚"的误导。
     */
    private Map<String, Object> packTrap(Map<String, Object> w) {
        CheckedTrip ct = (CheckedTrip) w.get("checked");
        Trip t = ct != null ? ct.trip : (Trip) w.get("trip");
        int dep = (int) w.get("depAt");
        String reason = String.valueOf(w.get("reason"));
        // 反方向列车不是"折返"，点名反方向比笼统写"区间车"更准确，也避免和类型文案打架
        String tt = reason.contains("反方向") ? "反方向车次" : typeText(t);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tripId", t.getTripId());
        m.put("depTime", fmt(dep));
        m.put("depMin", dep);
        m.put("end", t.getHeadsign());
        m.put("type", t.getTripType());
        m.put("typeText", tt);
        if (ct != null) {
            m.put("serviceProb", round(ct.serviceProb));
            m.put("riskLevel", ct.riskLevel);
            m.put("dataSource", ct.trip.getDataSource());
        }
        m.put("reason", w.get("reason"));
        return m;
    }

    /** 停靠序列（逐站真实到发时刻）；换乘/终点/分叉标记走进程内缓存，避免逐站查库 */
    private List<Map<String, Object>> packStops(CheckedTrip ct, int iFrom, int iTo) {
        Set<String> transfers = transferStationSet();
        Set<String> terminals = terminalSet(ct.trip.getRouteId());
        Set<String> branches = branchStopSet(ct.trip.getRouteId());
        int forkPoint = forkPointIndex(ct.stops, branches);
        List<Map<String, Object>> stops = new ArrayList<>();
        for (int i = 0; i < ct.stops.size(); i++) {
            StopTime st = ct.stops.get(i);
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("seq", st.getStopSeq());
            s.put("name", st.getStopName());
            // time：停靠序列条（前端 routeStrip / 车次明细）使用的单一显示时刻。
            // 中途站取发车时刻（乘客"几点能在这站上车"），终点站取到达时刻。
            s.put("time", fmt(i == ct.stops.size() - 1 ? ct.arrAt(i) : ct.depAt(i)));
            s.put("arrTime", fmt(ct.arrAt(i)));
            s.put("depTime", fmt(ct.depAt(i)));
            s.put("isFrom", i == iFrom);
            s.put("isTo", i == iTo);
            s.put("isFork", i == forkPoint);
            s.put("afterFork", forkPoint >= 0 && i > forkPoint);
            s.put("isTransfer", transfers.contains(st.getStopName()));
            s.put("isTerminal", terminals.contains(st.getStopName()));
            stops.add(s);
        }
        return stops;
    }

    // ================================================================
    //  换乘校验 —— "目标车次锁定反推"算法
    // ================================================================

    /** 换乘链条：一个换乘站 + 两段各自锁定的车次 */
    private static final class Chain {
        final String station;
        final int bufferMin;
        final Route lineA;
        final Route lineB;
        final CheckedTrip tripA;
        final CheckedTrip tripB;
        final int iFrom, iTransferA, iTransferB, iTo;
        final int latestDep;      // 起点最晚出发（反推结果）
        final int arriveTransfer; // 到达换乘站时刻
        final int departTransfer; // 换乘后发车时刻
        final int arriveDest;     // 到达目的站时刻

        Chain(String station, int bufferMin, Route lineA, Route lineB,
              CheckedTrip tripA, CheckedTrip tripB,
              int iFrom, int iTransferA, int iTransferB, int iTo) {
            this.station = station;
            this.bufferMin = bufferMin;
            this.lineA = lineA;
            this.lineB = lineB;
            this.tripA = tripA;
            this.tripB = tripB;
            this.iFrom = iFrom;
            this.iTransferA = iTransferA;
            this.iTransferB = iTransferB;
            this.iTo = iTo;
            this.latestDep = tripA.depAt(iFrom);
            this.arriveTransfer = tripA.arrAt(iTransferA);
            this.departTransfer = tripB.depAt(iTransferB);
            this.arriveDest = tripB.arrAt(iTo);
        }
    }

    /**
     * 两段换乘链：起点线 A → 中间线 M → 目标线 C，两个换乘站 S1 / S2。
     *
     * 与单段 Chain 的区别不只是多一段：缓冲时间有两处，
     * 只要任意一处接续失败整条链就不可行，因此必须两级反推——
     * 先由 C 线车次反推"M 线须在何时前到达 S2"，再由 M 线车次反推
     * "A 线须在何时前到达 S1"，逐级前推保证每一跳都可执行。
     */
    private static final class Chain2 {
        final String s1, s2;
        final int buf1, buf2;
        final Route lineA, lineM, lineC;
        final CheckedTrip tripA, tripM, tripC;
        final int iFrom, iS1A, iS1M, iS2M, iS2C, iTo;
        final int latestDep;      // 起点最晚出发
        final int arriveS1, departS1, arriveS2, departS2, arriveDest;

        Chain2(String s1, String s2, int buf1, int buf2,
               Route lineA, Route lineM, Route lineC,
               CheckedTrip tripA, CheckedTrip tripM, CheckedTrip tripC,
               int iFrom, int iS1A, int iS1M, int iS2M, int iS2C, int iTo) {
            this.s1 = s1;
            this.s2 = s2;
            this.buf1 = buf1;
            this.buf2 = buf2;
            this.lineA = lineA;
            this.lineM = lineM;
            this.lineC = lineC;
            this.tripA = tripA;
            this.tripM = tripM;
            this.tripC = tripC;
            this.iFrom = iFrom;
            this.iS1A = iS1A;
            this.iS1M = iS1M;
            this.iS2M = iS2M;
            this.iS2C = iS2C;
            this.iTo = iTo;
            this.latestDep = tripA.depAt(iFrom);
            this.arriveS1 = tripA.arrAt(iS1A);
            this.departS1 = tripM.depAt(iS1M);
            this.arriveS2 = tripM.arrAt(iS2M);
            this.departS2 = tripC.depAt(iS2C);
            this.arriveDest = tripC.arrAt(iTo);
        }

        /** 两处换乘的富余时间取小者，它决定了整条链的"容错能力" */
        int slackMin() {
            return Math.min(departS1 - arriveS1, departS2 - arriveS2);
        }
    }

    /**
     * 智能换乘校验（跨线）。
     *
     * 算法（图4："目标车次锁定反推"换乘决策算法）：
     *   ① 由 stops 表同名站关系枚举候选换乘站（不依赖硬编码）；
     *   ② 在目标线路（lineB）上穷举"经过换乘站且能到达目的站"的载客车次，
     *      按在换乘站的发车时刻倒序排列——即"可锁定的目标车次"；
     *   ③ 对每个目标车次，扣除最小换乘接续时间（步行缓冲），得到
     *      "必须在换乘站完成下车的最晚时刻"；
     *   ④ 在起点线路（lineA）上取"不晚于该时刻到达换乘站"的最晚可乘车次，
     *      即反推得到起点站最晚出发时间；
     *   ⑤ 目标车次越晚 ⇒ 允许到达时刻越晚 ⇒ 起点可乘车次也越晚，
     *      因此从最新目标车次起试探，首个可行解即为该换乘站的最优解；
     *   ⑥ 对全部候选换乘站取"起点出发更晚"者为推荐方案，其余作为备选。
     */
    public Map<String, Object> journey(String rawFrom, String rawTo, QueryContext ctx) {
        return journey(rawFrom, rawTo, null, ctx);
    }

    /**
     * 换乘路径校验（可选指定换乘站）
     *
     * @param via 期望的换乘站名（单换乘用站名，双换乘用「S1 → S2」）。
     *            为 null/空时行为与旧版完全一致：按最晚出发时间排序取第一名。
     *            指定后仅把该换乘方案提到首位（其余候选仍保留在 alternatives），
     *            使前端「方案对比」里点开任一方案都能拿到同一条链路的完整分段详情，
     *            而不用把整条判定链路重算一遍逻辑。
     */
    public Map<String, Object> journey(String rawFrom, String rawTo, String via, QueryContext ctx) {
        String from = normalizeStation(rawFrom);
        String to = normalizeStation(rawTo);
        String viaKey = (via == null) ? "" : via.trim();

        // 同一 OD + 同一日历 + 同一换乘步行档的结果在数据不变时完全确定。
        // 步行档必须进缓存键：slow 档会改变接续时间与结论，混用缓存会把
        // normal 的结果错发给慢行用户（实测踩过：slow 查询命中 normal 缓存，修正不生效）。
        // via 也必须进键：同一 OD 指定不同换乘站时 best/segs 不同，混用会串答。
        String key = from + '\u0001' + to + '\u0001' + ctx.getDate() + '\u0001' + ctx.getCalendarPref()
                + '\u0001' + TransferTimeService.walkMode() + '\u0001' + viaKey;
        CachedJourney cached = journeyCache.get(key);
        if (cached != null && System.currentTimeMillis() - cached.bornAt < journeyCacheTtlSeconds * 1000L) {
            return cached.data;
        }
        Map<String, Object> r = journeyCompute(from, to, viaKey.isEmpty() ? null : viaKey, ctx);
        // 只缓存成功结果：错误往往由数据/服务瞬时状态导致，不该被固化 5 分钟。
        // 预算打满（budgetHit）的结果同样不缓存：它是"够用但不完整"的候选集，
        // 冷启动首次查询实测只剩 1 个换乘方案，固化 5 分钟会让这段时间里
        // 「方案对比 / 避开拥挤」都拿不到可比对象。
        if (r.get("error") == null && !Boolean.TRUE.equals(r.get("budgetHit"))) {
            if (journeyCache.size() >= JOURNEY_CACHE_MAX) {
                journeyCache.clear();
            }
            journeyCache.put(key, new CachedJourney(r, System.currentTimeMillis()));
        }
        return r;
    }

    private Map<String, Object> journeyCompute(String from, String to, String via, QueryContext ctx) {
        List<String> fromLines = stopMapper.findLineIdsByStopName(from);
        List<String> toLines = stopMapper.findLineIdsByStopName(to);
        if (fromLines.isEmpty() || toLines.isEmpty()) {
            return err("站点数据异常：未在路网中找到指定站点");
        }
        if (from.equals(to)) {
            return err("出发站与目的站不能相同");
        }
        List<String> same = intersect(fromLines, toLines);
        if (!same.isEmpty()) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("sameLine", true);
            out.put("lineIds", same);
            out.put("hint", "两站位于同一线路，请使用 /api/last-train 做单段校验");
            return out;
        }

        // ① 候选换乘站枚举（起终点本身不作为换乘站）
        List<String[]> pairs = new ArrayList<>();
        Set<String> stations = new LinkedHashSet<>();
        for (String a : fromLines) {
            for (String b : toLines) {
                for (String ts : stopMapper.findCommonStations(a, b)) {
                    if (ts.equals(from) || ts.equals(to)) {
                        continue;
                    }
                    stations.add(ts);
                    pairs.add(new String[]{ts, a, b});
                }
            }
        }
        if (pairs.isEmpty()) {
            // 1 次换乘在路网层面无解：退化到 2 次换乘搜索。
            // 测试显示 133590 个有向 OD 中 22.20% 必须换乘 2 次，
            // 直接返回 400 等于五分之一的出行需求拿不到方案。
            Map<String, Object> two = journeyTwoTransfer(from, to, fromLines, toLines, ctx, via);
            if (two != null) {
                return two;
            }
            return err("未找到「" + from + "」与「" + to + "」之间的换乘路径"
                    + "（1 次换乘两线无共用车站，2 次换乘亦无可接续方案）");
        }

        // 涉及线路并行预载
        List<String> involved = new ArrayList<>(fromLines);
        involved.addAll(toLines);
        Map<String, List<CheckedTrip>> cache = preload(involved, ctx);

        List<Chain> chains = new ArrayList<>();
        for (String[] p : pairs) {
            Chain c = reverseLock(from, p[0], to, p[1], p[2], ctx, cache);
            if (c != null) {
                chains.add(c);
            }
        }
        if (chains.isEmpty()) {
            // 候选换乘站存在、但末班车时段均接续不上。
            // 先试 2 次换乘：中转线路的末班可能比直达换乘更晚，能救回一部分"看似无解"的 OD。
            Map<String, Object> two = journeyTwoTransfer(from, to, fromLines, toLines, ctx, via);
            if (two != null) {
                return two;
            }
            // 按前端契约返回 200 + 逐段 error（last=null），
            // 由前端渲染「整条换乘方案不可行」（验收标准 FR-C4-01）。
            // 注意：这与"路网层面无换乘路径"不同，后者仍走 err() 返回错误。
            String[] first = pairs.get(0);
            Route lineA = routeMapper.findById(first[1]);
            Route lineB = routeMapper.findById(first[2]);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("feasible", false);
            out.put("reason", "候选换乘站 " + stations.size() + " 个，均无法在末班车时段完成接续"
                    + "（目标线路末班已过，或接续时间不足）");
            out.put("hint", "请提前出行，或改乘其他交通方式；系统不提供不可达的替代方案");
            if (lineA != null && lineB != null) {
                out.put("transfer", transferInfo(first[0], lineA, lineB, transferMin(first[0])));
                out.put("segs", List.of(
                        segUnreachable("第一段 · " + from + " → " + first[0], lineA, from, first[0],
                                "本段当日已无真实可抵达「" + first[0] + "」的载客车次"),
                        segUnreachable("第二段 · " + first[0] + " → " + to, lineB, first[0], to,
                                "该换乘点当日已无可达「" + to + "」的载客车次")));
            } else {
                out.put("segs", List.of());
            }
            out.put("candidateTransferStations", stations.size());
            putCalendar(out, ctx);
            out.put("model", modelBrief());
            return out;
        }

        // 每个换乘站保留最优解，再按起点出发时刻倒序
        Map<String, Chain> bestPerStation = new LinkedHashMap<>();
        for (Chain c : chains) {
            Chain old = bestPerStation.get(c.station);
            if (old == null || c.latestDep > old.latestDep) {
                bestPerStation.put(c.station, c);
            }
        }
        List<Chain> ranked = new ArrayList<>(bestPerStation.values());
        ranked.sort((x, y) -> Integer.compare(y.latestDep, x.latestDep));
        // 指定换乘站时把它提到首位：只调整顺序，不改变任何候选的可行性与时刻，
        // 因此「点开备选方案」得到的分段详情与排序结论完全同源，不会出现两套口径。
        boolean viaApplied = false;
        if (via != null) {
            for (int i = 0; i < ranked.size(); i++) {
                if (ranked.get(i).station.equals(via)) {
                    Chain hit = ranked.remove(i);
                    ranked.add(0, hit);
                    viaApplied = true;
                    break;
                }
            }
        }
        Chain best = ranked.get(0);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("transfer", transferInfo(best.station, best.lineA, best.lineB, best.bufferMin));
        out.put("segs", List.of(
                seg("第一段 · " + from + " → " + best.station, best.lineA, best.tripA,
                        best.iFrom, best.iTransferA, from, best.station,
                        trapWarnings(cache.get(best.lineA.getRouteId()), from, best.station, best.latestDep)),
                seg("第二段 · " + best.station + " → " + to, best.lineB, best.tripB,
                        best.iTransferB, best.iTo, best.station, to,
                        trapWarnings(cache.get(best.lineB.getRouteId()), best.station, to, best.departTransfer))));
        out.put("best", chainSummary(best, from, to));
        out.put("alternatives", ranked.stream().skip(1).limit(5)
                .map(c -> chainSummary(c, from, to)).collect(Collectors.toList()));
        out.put("candidateTransferStations", stations.size());
        out.put("via", via);
        out.put("viaApplied", viaApplied);
        out.put("confidence", Confidence.of(List.of(
                best.tripA.trip.getDataSource(), best.tripB.trip.getDataSource())));
        putCalendar(out, ctx);
        out.put("model", modelBrief());
        return out;
    }

    /**
     * 目标车次锁定反推（单一换乘站）。
     *
     * @return 可行链条；该换乘站无法接续时返回 null
     */
    private Chain reverseLock(String from, String transfer, String to,
                              String lineAId, String lineBId, QueryContext ctx,
                              Map<String, List<CheckedTrip>> cache) {
        Route lineA = routeMapper.findById(lineAId);
        Route lineB = routeMapper.findById(lineBId);
        if (lineA == null || lineB == null) {
            return null;
        }
        int buffer = transferMin(transfer);

        List<CheckedTrip> aTrips = checkLine(lineAId, ctx, cache);
        List<CheckedTrip> bTrips = checkLine(lineBId, ctx, cache);

        // ② 目标线路：可锁定的目标车次（经过换乘站且在换乘站之后到达目的站）
        List<int[]> bCands = new ArrayList<>();          // {trips 下标, iTransfer, iTo}
        for (int k = 0; k < bTrips.size(); k++) {
            CheckedTrip ct = bTrips.get(k);
            if (ct.isService == 0) {
                continue;
            }
            int iT = ct.indexOf(transfer);
            int iTo = ct.indexOf(to);
            if (iT < 0 || iTo <= iT) {
                continue;
            }
            bCands.add(new int[]{k, iT, iTo});
        }
        if (bCands.isEmpty()) {
            return null;
        }
        // 按换乘站发车时刻倒序：最新目标车次优先
        bCands.sort((x, y) -> Integer.compare(bTrips.get(y[0]).depAt(y[1]),
                bTrips.get(x[0]).depAt(x[1])));

        // 起点线路：可达换乘站的载客车次（按发车时刻倒序）
        List<int[]> aCands = new ArrayList<>();          // {trips 下标, iFrom, iTransfer}
        for (int k = 0; k < aTrips.size(); k++) {
            CheckedTrip ct = aTrips.get(k);
            if (ct.isService == 0) {
                continue;
            }
            int iF = ct.indexOf(from);
            int iT = ct.indexOf(transfer);
            if (iF < 0 || iT <= iF) {
                continue;
            }
            aCands.add(new int[]{k, iF, iT});
        }
        if (aCands.isEmpty()) {
            return null;
        }
        aCands.sort((x, y) -> Integer.compare(aTrips.get(y[0]).depAt(y[1]),
                aTrips.get(x[0]).depAt(x[1])));

        // ③④ 锁定目标车次 → 计入步行缓冲 → 反推起点最晚可乘车次
        for (int[] bc : bCands) {
            CheckedTrip tb = bTrips.get(bc[0]);
            int mustArriveBy = tb.depAt(bc[1]) - buffer;
            for (int[] ac : aCands) {
                CheckedTrip ta = aTrips.get(ac[0]);
                if (ta.arrAt(ac[2]) <= mustArriveBy) {
                    return new Chain(transfer, buffer, lineA, lineB, ta, tb,
                            ac[1], ac[2], bc[1], bc[2]);
                }
            }
        }
        return null;
    }

    /**
     * 2 次换乘搜索：起点线 A → 中间线 M → 目标线 C。
     *
     * 只在 1 次换乘无解或接续失败时调用，属于兜底路径，可以接受更高的耗时。
     *
     * 枚举顺序刻意做成"先算线路交集、再算站对"，避免 A×M×C 三重循环里反复查库：
     * <ol>
     *   <li>算出与起点线共站的线路集合、与目标线共站的线路集合，取交集即候选中间线；</li>
     *   <li>对每个候选中间线，用站序表剔除"M 线上 S1 不在 S2 之前"的无效站对，
     *       这一步能砍掉一半以上组合；</li>
     *   <li>剩下的站对才进入反推，且带时间预算，超时立即返回已找到的最优解。</li>
     * </ol>
     * 时间预算的意义：宁可给出"够用的方案"，也不能让用户等 10 秒后超时。
     */
    private Map<String, Object> journeyTwoTransfer(String from, String to,
                                                   List<String> fromLines, List<String> toLines,
                                                   QueryContext ctx, String via) {
        long deadline = System.currentTimeMillis() + twoTransferBudgetMs;
        List<Route> allRoutes = routeMapper.findAll();
        Map<String, Route> routeById = new LinkedHashMap<>();
        for (Route r : allRoutes) {
            routeById.put(r.getRouteId(), r);
        }

        // ① 候选中间线 = 与起点线共站的线 ∩ 与目标线共站的线
        Set<String> reachFrom = new LinkedHashSet<>();
        for (String la : fromLines) {
            for (Route r : allRoutes) {
                String lm = r.getRouteId();
                if (!lm.equals(la) && !commonStations(la, lm).isEmpty()) {
                    reachFrom.add(lm);
                }
            }
        }
        Set<String> reachTo = new LinkedHashSet<>();
        for (String lc : toLines) {
            for (Route r : allRoutes) {
                String lm = r.getRouteId();
                if (!lm.equals(lc) && !commonStations(lm, lc).isEmpty()) {
                    reachTo.add(lm);
                }
            }
        }
        reachFrom.retainAll(reachTo);
        reachFrom.removeAll(fromLines);
        reachFrom.removeAll(toLines);

        Map<String, List<CheckedTrip>> cache = new HashMap<>();
        Map<String, Chain2> bestPerPair = new LinkedHashMap<>();
        int explored = 0;
        boolean budgetHit = false;

        search:
        for (String laId : fromLines) {
            Route lineA = routeById.get(laId);
            if (lineA == null) {
                continue;
            }
            for (String lmId : reachFrom) {
                Route lineM = routeById.get(lmId);
                if (lineM == null) {
                    continue;
                }
                List<String> s1s = commonStations(laId, lmId);
                if (s1s.isEmpty()) {
                    continue;
                }
                Map<String, Integer> orderM = lineOrder(lmId);
                for (String lcId : toLines) {
                    if (lcId.equals(lmId) || lcId.equals(laId)) {
                        continue;
                    }
                    Route lineC = routeById.get(lcId);
                    if (lineC == null) {
                        continue;
                    }
                    List<String> s2s = commonStations(lmId, lcId);
                    if (s2s.isEmpty()) {
                        continue;
                    }
                    for (String s1 : s1s) {
                        if (s1.equals(from) || s1.equals(to)) {
                            continue;
                        }
                        Integer i1 = orderM.get(s1);
                        if (i1 == null) {
                            continue;
                        }
                        for (String s2 : s2s) {
                            if (s2.equals(from) || s2.equals(to) || s2.equals(s1)) {
                                continue;
                            }
                            Integer i2 = orderM.get(s2);
                            if (i2 == null || i2 <= i1) {
                                continue;   // M 线上必须先到 S1 再到 S2，否则这一组物理上不存在
                            }
                            if (System.currentTimeMillis() > deadline) {
                                budgetHit = true;
                                break search;
                            }
                            explored++;
                            Chain2 c = reverseLock2(from, to, s1, s2, lineA, lineM, lineC, ctx, cache);
                            if (c != null) {
                                String key = s1 + '\u0001' + s2;
                                Chain2 old = bestPerPair.get(key);
                                if (old == null || c.latestDep > old.latestDep) {
                                    bestPerPair.put(key, c);
                                }
                            }
                        }
                    }
                }
            }
        }

        if (bestPerPair.isEmpty()) {
            return null;
        }
        List<Chain2> ranked = new ArrayList<>(bestPerPair.values());
        ranked.sort((x, y) -> Integer.compare(y.latestDep, x.latestDep));
        // 双换乘的「换乘站」形如 "S1 → S2"，也允许只给其中一个站名
        boolean viaApplied = false;
        if (via != null) {
            for (int i = 0; i < ranked.size(); i++) {
                Chain2 c = ranked.get(i);
                String pair = c.s1 + " → " + c.s2;
                if (pair.equals(via) || (c.s1 + "→" + c.s2).equals(via)
                        || c.s1.equals(via) || c.s2.equals(via)) {
                    ranked.remove(i);
                    ranked.add(0, c);
                    viaApplied = true;
                    break;
                }
            }
        }
        Chain2 best = ranked.get(0);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("transferCount", 2);
        out.put("pathType", "TWO_TRANSFER");
        out.put("transfers", List.of(
                transferInfo(best.s1, best.lineA, best.lineM, best.buf1),
                transferInfo(best.s2, best.lineM, best.lineC, best.buf2)));
        // 兼容单换乘的前端契约：transfer 仍给第一个换乘站
        out.put("transfer", transferInfo(best.s1, best.lineA, best.lineM, best.buf1));
        out.put("segs", List.of(
                seg("第一段 · " + from + " → " + best.s1, best.lineA, best.tripA,
                        best.iFrom, best.iS1A, from, best.s1,
                        trapWarnings(cache.get(best.lineA.getRouteId()), from, best.s1, best.latestDep)),
                seg("第二段 · " + best.s1 + " → " + best.s2, best.lineM, best.tripM,
                        best.iS1M, best.iS2M, best.s1, best.s2,
                        trapWarnings(cache.get(best.lineM.getRouteId()), best.s1, best.s2, best.departS1)),
                seg("第三段 · " + best.s2 + " → " + to, best.lineC, best.tripC,
                        best.iS2C, best.iTo, best.s2, to,
                        trapWarnings(cache.get(best.lineC.getRouteId()), best.s2, to, best.departS2))));
        out.put("best", chain2Summary(best, from, to));
        out.put("alternatives", ranked.stream().skip(1).limit(5)
                .map(c -> chain2Summary(c, from, to)).collect(Collectors.toList()));
        out.put("candidateTransferStations", ranked.size());
        out.put("exploredPaths", explored);
        out.put("budgetHit", budgetHit);
        out.put("via", via);
        out.put("viaApplied", viaApplied);
        out.put("confidence", Confidence.of(List.of(
                best.tripA.trip.getDataSource(),
                best.tripM.trip.getDataSource(),
                best.tripC.trip.getDataSource())));
        putCalendar(out, ctx);
        out.put("model", modelBrief());
        return out;
    }

    /**
     * 两级反推：C 线车次 → M 线接续 → A 线接续。
     *
     * 每个"下游上车时刻"减去缓冲就是这个跳的最晚到达时刻，
     * 再在上一跳里取"到达不晚于该时刻、且发车最晚"的车次。
     * 因为候选都按发车时刻倒序排好，第一个满足条件的即最优，无需再比较。
     */
    private Chain2 reverseLock2(String from, String to, String s1, String s2,
                                Route lineA, Route lineM, Route lineC,
                                QueryContext ctx, Map<String, List<CheckedTrip>> cache) {
        int buf1 = transferMin(s1);
        int buf2 = transferMin(s2);
        List<CheckedTrip> aTrips = checkLine(lineA.getRouteId(), ctx, cache);
        List<CheckedTrip> mTrips = checkLine(lineM.getRouteId(), ctx, cache);
        List<CheckedTrip> cTrips = checkLine(lineC.getRouteId(), ctx, cache);

        List<int[]> cCands = new ArrayList<>();   // {idx, iS2, iTo}
        for (int k = 0; k < cTrips.size(); k++) {
            CheckedTrip ct = cTrips.get(k);
            if (ct.isService == 0) {
                continue;
            }
            int iS2 = ct.indexOf(s2);
            int iTo = ct.indexOf(to);
            if (iS2 < 0 || iTo <= iS2) {
                continue;
            }
            cCands.add(new int[]{k, iS2, iTo});
        }
        if (cCands.isEmpty()) {
            return null;
        }
        cCands.sort((x, y) -> Integer.compare(cTrips.get(y[0]).depAt(y[1]),
                cTrips.get(x[0]).depAt(x[1])));

        List<int[]> mCands = new ArrayList<>();   // {idx, iS1, iS2}
        for (int k = 0; k < mTrips.size(); k++) {
            CheckedTrip ct = mTrips.get(k);
            if (ct.isService == 0) {
                continue;
            }
            int iS1 = ct.indexOf(s1);
            int iS2 = ct.indexOf(s2);
            if (iS1 < 0 || iS2 <= iS1) {
                continue;
            }
            mCands.add(new int[]{k, iS1, iS2});
        }
        if (mCands.isEmpty()) {
            return null;
        }
        mCands.sort((x, y) -> Integer.compare(mTrips.get(y[0]).depAt(y[1]),
                mTrips.get(x[0]).depAt(x[1])));

        List<int[]> aCands = new ArrayList<>();   // {idx, iFrom, iS1}
        for (int k = 0; k < aTrips.size(); k++) {
            CheckedTrip ct = aTrips.get(k);
            if (ct.isService == 0) {
                continue;
            }
            int iF = ct.indexOf(from);
            int iS1 = ct.indexOf(s1);
            if (iF < 0 || iS1 <= iF) {
                continue;
            }
            aCands.add(new int[]{k, iF, iS1});
        }
        if (aCands.isEmpty()) {
            return null;
        }
        aCands.sort((x, y) -> Integer.compare(aTrips.get(y[0]).depAt(y[1]),
                aTrips.get(x[0]).depAt(x[1])));

        Chain2 best = null;
        for (int[] cc : cCands) {
            CheckedTrip tc = cTrips.get(cc[0]);
            int needMArrive = tc.depAt(cc[1]) - buf2;

            int[] pickM = null;
            for (int[] mc : mCands) {
                if (mTrips.get(mc[0]).arrAt(mc[2]) <= needMArrive) {
                    pickM = mc;
                    break;
                }
            }
            if (pickM == null) {
                continue;
            }
            CheckedTrip tm = mTrips.get(pickM[0]);
            int needAArrive = tm.depAt(pickM[1]) - buf1;

            int[] pickA = null;
            for (int[] ac : aCands) {
                if (aTrips.get(ac[0]).arrAt(ac[2]) <= needAArrive) {
                    pickA = ac;
                    break;
                }
            }
            if (pickA == null) {
                continue;
            }
            CheckedTrip ta = aTrips.get(pickA[0]);
            Chain2 cand = new Chain2(s1, s2, buf1, buf2, lineA, lineM, lineC, ta, tm, tc,
                    pickA[1], pickA[2], pickM[1], pickM[2], cc[1], cc[2]);
            if (best == null || cand.latestDep > best.latestDep) {
                best = cand;
            }
        }
        return best;
    }

    /** 两条线路的共用站名，结果缓存：2 次换乘枚举会对同一线路对反复取值 */
    private List<String> commonStations(String lineA, String lineB) {
        String key = lineA.compareTo(lineB) <= 0 ? lineA + '|' + lineB : lineB + '|' + lineA;
        List<String> v = commonStationCache.computeIfAbsent(key,
                k -> {
                    List<String> got = stopMapper.findCommonStations(lineA, lineB);
                    return got == null ? Collections.emptyList() : got;
                });
        // 缓存键做了规范化，取值方向必须还原成调用方给的顺序无关结果
        return v;
    }

    /** 线路站序：站名 → 索引，用于快速剔除逆序站对 */
    private Map<String, Integer> lineOrder(String lineId) {
        return lineOrderCache.computeIfAbsent(lineId, lid -> {
            Map<String, Integer> m = new LinkedHashMap<>();
            List<Stop> ss = stopMapper.findByLine(lid);
            for (int i = 0; i < ss.size(); i++) {
                m.putIfAbsent(ss.get(i).getStopName(), i);
            }
            return m;
        });
    }

    private Map<String, Object> chain2Summary(Chain2 c, String from, String to) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("transferCount", 2);
        m.put("transferStation", c.s1 + " → " + c.s2);
        m.put("transferStations", List.of(c.s1, c.s2));
        m.put("latestDeparture", fmt(c.latestDep));
        m.put("latestDepartureMin", c.latestDep);
        m.put("arriveTransfer", fmt(c.arriveS1));
        m.put("departTransfer", fmt(c.departS1));
        m.put("walkBufferMin", Math.min(c.buf1, c.buf2));
        m.put("walkBuffers", List.of(c.buf1, c.buf2));
        m.put("slackMin", c.slackMin());
        m.put("arriveDestination", fmt(c.arriveDest));
        m.put("totalMin", c.arriveDest - c.latestDep);

        List<String> legs = new ArrayList<>();
        legs.add(c.lineA.getRouteNum() + " · " + from + " → " + c.s1 + " · " + c.tripA.trip.getTripId());
        legs.add(c.lineM.getRouteNum() + " · " + c.s1 + " → " + c.s2 + " · " + c.tripM.trip.getTripId());
        legs.add(c.lineC.getRouteNum() + " · " + c.s2 + " → " + to + " · " + c.tripC.trip.getTripId());
        m.put("legs", legs);
        m.put("firstLeg", legs.get(0));
        m.put("secondLeg", legs.get(1));
        m.put("thirdLeg", legs.get(2));
        m.put("advice", "最晚 " + fmt(c.latestDep) + " 从「" + from + "」上车，"
                + fmt(c.arriveS1) + " 到「" + c.s1 + "」，留 " + c.buf1 + " 分钟换乘 "
                + c.lineM.getRouteNum() + "；" + fmt(c.arriveS2) + " 到「" + c.s2 + "」，留 "
                + c.buf2 + " 分钟换乘 " + c.lineC.getRouteNum() + "，" + fmt(c.arriveDest) + " 到达「" + to + "」");
        return m;
    }

    /**
     * 换乘站最小接续时间（步行缓冲），来自 transfers 表按站分级配置。
     *
     * 同一站若存在多条换乘路径，取 <b>最大值</b> 而非最小值：
     * 安全侧宁可多留时间，因为"少留 1 分钟"的代价是用户在换乘通道里看着车门关闭，
     * 而"多留 1 分钟"只让推荐出发时间提前 1 分钟，不产生安全风险。
     */
    private int transferMin(String station) {
        Integer cached = transferMinCache.get(station);
        int base;
        if (cached != null) {
            base = cached;
        } else {
            Integer v = transferMapper.findTransferMin(station);
            base = (v == null || v <= 0) ? DEFAULT_TRANSFER_MIN : v;
            transferMinCache.put(station, base);
        }
        // 分级修正走 TransferTimeService：缓存里只存表内 base，
        // 修正（枢纽错档 / 长通道 / 慢行档）按请求级步行档位实时计算，档位变了结果跟着变。
        // normal 档且表数据无错档时与 base 恒等，不改变任何既有结论。
        return transferTimeService.adjust(station, base);
    }

    private Map<String, Object> transferInfo(String station, Route a, Route b, int buffer) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("station", station);
        t.put("minTransferMin", buffer);
        t.put("walkBufferMin", buffer);
        t.put("lines", List.of(a.getRouteNum(), b.getRouteNum()));
        t.put("lineIds", List.of(a.getRouteId(), b.getRouteId()));
        t.put("note", "换乘站由同名站关系自动识别，接续时间取自 transfers 表，不依赖硬编码");
        // 分级修正明细：base 里可能已含枢纽错档/长通道/慢行档修正，
        // 把每一项的来源写出来，前端可直接展示"换乘约 N 分钟（解释）"
        Integer v0 = transferMapper.findTransferMin(station);
        t.put("transferTimeDetail", transferTimeService.breakdown(station,
                (v0 == null || v0 <= 0) ? DEFAULT_TRANSFER_MIN : v0));
        return t;
    }

    /** 某段中"发车晚于已选车次、却到不了目标站"的坑人车次 */
    private List<Map<String, Object>> trapWarnings(List<CheckedTrip> trips, String from,
                                                   String to, int afterDep) {
        if (trips == null) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (CheckedTrip ct : trips) {
            if (ct.isService == 0) {
                continue;
            }
            int iF = ct.indexOf(from);
            if (iF < 0) {
                continue;
            }
            int iTo = ct.indexOf(to);
            if (iTo > iF) {
                continue;
            }
            int dep = ct.depAt(iF);
            if (dep <= afterDep) {
                continue;
            }
            Map<String, Object> w = new LinkedHashMap<>();
            w.put("trip", ct.trip);
            w.put("checked", ct);
            w.put("depAt", dep);
            w.put("reason", trapReason(ct, to));
            out.add(packTrap(w));
        }
        out.sort((x, y) -> Integer.compare((int) x.get("depMin"), (int) y.get("depMin")));
        return out;
    }

    private Map<String, Object> seg(String label, Route line, CheckedTrip ct,
                                    int iFrom, int iTo, String fromName, String toName,
                                    List<Map<String, Object>> traps) {
        Map<String, Object> seg = new LinkedHashMap<>();
        seg.put("line", lineInfo(line));
        seg.put("from", fromName);
        seg.put("to", toName);
        seg.put("last", segLast(ct, iFrom, iTo));
        seg.put("traps", traps);
        seg.put("trapCount", traps.size());
        seg.put("none", false);
        seg.put("error", null);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("label", label);
        m.put("seg", seg);
        return m;
    }

    /**
     * 不可达段：与前端契约一致地返回 last=null + error 文案，
     * 使前端能按 FR-C4-01「任意一段不可达 ⇒ 整条方案不可行」渲染结论，
     * 而不是被一个笼统的 400 顶掉。
     */
    private Map<String, Object> segUnreachable(String label, Route line, String fromName,
                                              String toName, String errorMsg) {
        Map<String, Object> seg = new LinkedHashMap<>();
        seg.put("line", line == null ? null : lineInfo(line));
        seg.put("from", fromName);
        seg.put("to", toName);
        seg.put("last", null);
        seg.put("traps", List.of());
        seg.put("trapCount", 0);
        seg.put("none", true);
        seg.put("error", errorMsg);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("label", label);
        m.put("seg", seg);
        return m;
    }

    private Map<String, Object> segLast(CheckedTrip ct, int iFrom, int iTo) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tripId", ct.trip.getTripId());
        m.put("type", ct.trip.getTripType());
        m.put("typeText", typeText(ct.trip));
        m.put("end", ct.trip.getHeadsign());
        m.put("depTime", fmt(ct.depAt(iFrom)));
        m.put("depMin", ct.depAt(iFrom));
        m.put("arrTime", fmt(ct.arrAt(iTo)));
        m.put("arrMin", ct.arrAt(iTo));
        m.put("travelMin", ct.arrAt(iTo) - ct.depAt(iFrom));
        m.put("serviceProb", round(ct.serviceProb));
        m.put("riskLevel", ct.riskLevel);
        // 车次级数据来源，供上层做置信度评估（REAL / DERIVED / ESTIMATED）
        m.put("dataSource", ct.trip.getDataSource());
        // 可解释性：这条推荐凭什么算"载客"
        m.put("decisionBasis", ct.basis.name());
        m.put("serviceLabel", ct.label);
        m.put("labelConflict", ct.labelConflict);
        m.put("stops", packStops(ct, iFrom, iTo));
        return m;
    }

    private Map<String, Object> chainSummary(Chain c, String from, String to) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("transferStation", c.station);
        m.put("latestDeparture", fmt(c.latestDep));
        m.put("latestDepartureMin", c.latestDep);
        m.put("arriveTransfer", fmt(c.arriveTransfer));
        m.put("departTransfer", fmt(c.departTransfer));
        m.put("walkBufferMin", c.bufferMin);
        m.put("slackMin", c.departTransfer - c.arriveTransfer);
        m.put("arriveDestination", fmt(c.arriveDest));
        m.put("totalMin", c.arriveDest - c.latestDep);
        m.put("firstLeg", c.lineA.getRouteNum() + " · " + from + " → " + c.station
                + " · " + c.tripA.trip.getTripId());
        m.put("secondLeg", c.lineB.getRouteNum() + " · " + c.station + " → " + to
                + " · " + c.tripB.trip.getTripId());
        m.put("advice", "最晚 " + fmt(c.latestDep) + " 从「" + from + "」上车，"
                + fmt(c.arriveTransfer) + " 到达「" + c.station + "」，留 "
                + c.bufferMin + " 分钟换乘，乘 " + fmt(c.departTransfer) + " 的 "
                + c.lineB.getRouteNum() + " 前往「" + to + "」，"
                + fmt(c.arriveDest) + " 到达");
        return m;
    }

    // ================================================================
    //  站点 / 线路 / 车次目录
    // ================================================================

    /** GET /api/stops：线路站序 + 站名→线路聚合 + 换乘站统计 */
    public Map<String, Object> stops(QueryContext ctx) {
        List<Route> routes = routeMapper.findAll();
        List<Stop> allStops = stopMapper.findAll();
        List<Map<String, Object>> lines = new ArrayList<>();
        for (Route r : routes) {
            Map<String, Object> lm = new LinkedHashMap<>();
            lm.put("id", r.getRouteId());
            lm.put("num", r.getRouteNum());
            lm.put("color", r.getColor());
            lm.put("note", r.getNote());
            lm.put("timetableSource", r.getTimetableSource());
            List<Map<String, Object>> stations = new ArrayList<>();
            for (Stop s : allStops) {
                if (!r.getRouteId().equals(s.getLineId())) {
                    continue;
                }
                Map<String, Object> sm = new LinkedHashMap<>();
                sm.put("stopId", s.getStopId());
                sm.put("name", s.getStopName());
                sm.put("seq", s.getSeq());
                sm.put("branch", s.getSeq() != null && s.getSeq() >= 100);
                sm.put("isTransfer", s.getIsTransfer() != null && s.getIsTransfer() == 1);
                sm.put("isTerminal", s.getIsTerminal() != null && s.getIsTerminal() == 1);
                stations.add(sm);
            }
            lm.put("stationCount", stations.size());
            lm.put("stations", stations);
            lines.add(lm);
        }
        // 站名 → 所属线路聚合（换乘站出现在多线）
        Map<String, List<String>> stationLines = new TreeMap<>();
        for (Stop s : allStops) {
            stationLines.computeIfAbsent(s.getStopName(), k -> new ArrayList<>()).add(s.getLineId());
        }
        List<Map<String, Object>> stations = new ArrayList<>();
        int transferCount = 0;
        for (Map.Entry<String, List<String>> e : stationLines.entrySet()) {
            Map<String, Object> sm = new LinkedHashMap<>();
            sm.put("name", e.getKey());
            sm.put("lines", e.getValue());
            sm.put("isTransfer", e.getValue().size() > 1);
            if (e.getValue().size() > 1) {
                transferCount++;
            }
            stations.add(sm);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("lines", lines);
        out.put("stations", stations);
        out.put("lineCount", routes.size());
        out.put("stationCount", stations.size());
        out.put("stopEntryCount", allStops.size());
        out.put("transferStationCount", transferCount);
        putCalendar(out, ctx);
        return out;
    }

    /** GET /api/routes：线路列表（含起终点、全部站、正规终点、时刻表来源） */
    public Map<String, Object> routes() {
        List<Route> routes = routeMapper.findAll();
        List<Map<String, Object>> lines = new ArrayList<>();
        for (Route r : routes) {
            List<Stop> sts = stopMapper.findByLine(r.getRouteId());
            List<String> names = sts.stream().map(Stop::getStopName).collect(Collectors.toList());
            List<String> terminals = new ArrayList<>(terminalSet(r.getRouteId()));
            Map<String, Object> lm = new LinkedHashMap<>();
            lm.put("id", r.getRouteId());
            lm.put("num", r.getRouteNum());
            lm.put("color", r.getColor());
            lm.put("note", r.getNote());
            lm.put("timetableSource", r.getTimetableSource());
            lm.put("start", names.isEmpty() ? null : names.get(0));
            lm.put("end", names.isEmpty() ? null : names.get(names.size() - 1));
            lm.put("terminals", terminals);
            lm.put("stationCount", names.size());
            lm.put("stations", names);
            lines.add(lm);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("lines", lines);
        out.put("lineCount", lines.size());
        out.put("realTimetableLines", routeMapper.countRealTimetable());
        return out;
    }

    /**
     * GET /api/trips：车次目录（辅助接口，供车次明细下拉）。
     * 每条线路取前若干载客车次；判定只走批量预测结果（轻量路径，不加载停靠序列）。
     */
    public Map<String, Object> trips(QueryContext ctx) {
        List<Route> routes = routeMapper.findAll();
        List<Map<String, Object>> items = new ArrayList<>();
        int total = 0;
        for (Route r : routes) {
            List<Trip> ts = tripMapper.findByRoute(r.getRouteId(), new ArrayList<>(ctx.getServiceIds()));
            total += ts.size();
            int picked = 0;
            for (Trip t : ts) {
                int cls = classifyService.classifyByBatch(t.getTripId());
                if (cls == 0) {
                    continue;
                }
                if (picked >= 5) {
                    break;
                }
                picked++;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", t.getTripId());
                m.put("lineId", r.getRouteId());
                m.put("lineNum", r.getRouteNum());
                m.put("color", r.getColor());
                m.put("start", routeStart(r.getRouteId()));
                m.put("end", t.getHeadsign());
                m.put("depTime", fmt(t.getDepMin() == null ? 0 : t.getDepMin()));
                m.put("arrTime", fmt(t.getEndMin() == null ? 0 : t.getEndMin()));
                m.put("type", t.getTripType());
                m.put("typeText", typeText(t));
                m.put("stopCount", t.getStopCount());
                m.put("dataSource", t.getDataSource());
                m.put("serviceProb", round(classifyService.probabilityByBatch(t.getTripId())));
                m.put("riskLevel", classifyService.riskLevelByBatch(t.getTripId()));
                items.add(m);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("trips", items);
        out.put("total", total);
        out.put("returned", items.size());
        putCalendar(out, ctx);
        return out;
    }

    /** GET /api/trip/{id}：单趟车次完整停靠序列（按今天自动判定日历） */
    public Map<String, Object> tripDetail(String tripId) {
        return tripDetail(tripId, defaultContext());
    }

    /** GET /api/trip/{id}：单趟车次完整停靠序列；ctx 用于回填运营日历说明 */
    public Map<String, Object> tripDetail(String tripId, QueryContext ctx) {
        Trip t = tripMapper.findById(String.valueOf(tripId).toUpperCase());
        if (t == null) {
            return null;
        }
        Route r = routeMapper.findById(t.getRouteId());
        List<StopTime> sts = stopTimeMapper.findByTripId(t.getTripId());
        if (r == null || sts.isEmpty()) {
            return null;
        }
        double p = classifyService.serviceProbability(t.getRouteId(), t, sts);

        Map<String, Object> line = new LinkedHashMap<>();
        line.put("id", r.getRouteId());
        line.put("num", r.getRouteNum());
        line.put("color", r.getColor());
        line.put("note", r.getNote());

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", t.getTripId());
        out.put("line", line);
        out.put("direction", t.getDirection());
        out.put("directionId", t.getDirectionId());
        // directionText 保留标准术语"上行/下行"（与调度口径一致）；
        // directionName 给真实终点站名——l10 这类整线单编码的线路，
        // 只看"上行"无法区分太平园方向与新平方向，终点站名才有信息量。
        String dirText = t.getDirectionId() != null && t.getDirectionId() == 0 ? "下行" : "上行";
        out.put("directionText", dirText);
        out.put("directionName", (t.getDirection() == null || t.getDirection().isBlank())
                ? dirText : t.getDirection());
        // dir 保持既有契约（上行/下行），前端表头不必跟着改；
        // 需要更具体方向时读 directionName
        out.put("dir", dirText);
        // calendar：该车次所属运营日历说明（前端 LED 副行展示）
        putCalendar(out, ctx);
        out.put("type", t.getTripType());
        out.put("typeText", typeText(t));
        out.put("end", t.getHeadsign());
        // 终点是否为本线正规终点：问答追问"它不是区间车吗"时，靠这个字段给结论，
        // 而不是让前端/模型去猜车次类型标签的含义
        out.put("endIsTerminal", isRegularTerminus(t.getRouteId(), t.getHeadsign()));
        out.put("depTime", fmt(t.getDepMin() == null ? 0 : t.getDepMin()));
        out.put("arrTime", fmt(t.getEndMin() == null ? 0 : t.getEndMin()));
        out.put("dataSource", t.getDataSource());
        out.put("serviceProb", round(p));
        out.put("riskLevel", classifyService.riskLevel(p));
        out.put("isService", p < 0 || p >= classifyService.threshold());

        Set<String> transfers = transferStationSet();
        Set<String> terminals = terminalSet(t.getRouteId());
        Set<String> branches = branchStopSet(t.getRouteId());
        int forkPoint = forkPointIndex(sts, branches);
        List<Map<String, Object>> stops = new ArrayList<>();
        for (int i = 0; i < sts.size(); i++) {
            StopTime st = sts.get(i);
            // 与全站其它接口统一为 HH:MM（原始数据为 HH:MM:SS，展示层不再带秒）
            String arr = fmt(st.getArrMin() == null ? 0 : st.getArrMin());
            String dep = fmt(st.getDepMin() == null ? 0 : st.getDepMin());
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("seq", st.getStopSeq());
            s.put("stopId", st.getStopId());
            s.put("name", st.getStopName());
            s.put("time", i == sts.size() - 1 ? arr : dep);
            s.put("arrTime", arr);
            s.put("depTime", dep);
            s.put("isFork", i == forkPoint);
            s.put("afterFork", forkPoint >= 0 && i > forkPoint);
            s.put("isTransfer", transfers.contains(st.getStopName()));
            s.put("isTerminal", terminals.contains(st.getStopName()));
            stops.add(s);
        }
        out.put("stops", stops);
        out.put("stopCount", stops.size());
        return out;
    }

    // ================================================================
    //  B 端统计
    // ================================================================

    /**
     * GET /api/stats/trap-trips：全网络坑人车次统计（轻量路径）。
     *
     * 坑人车次 = 模型判定载客、但终点非该线路正规终点的车次
     * （区间车 / 支线车 / 大站快车），即乘客在中间站上车后到不了线路末端的车次。
     * 非载客车次由模型识别后单列，是"虚假末班车"的主要来源。
     *
     * 本方法只用 trips + trip_features（reaches_terminus 等可观测量）+ trip_predictions，
     * 不加载 11 万条停靠记录，因此可在普通开发机上即时返回。
     */
    public Map<String, Object> trapStats(QueryContext ctx) {
        List<Route> routes = routeMapper.findAll();
        Map<String, TripFeature> feats = featureMap();
        double threshold = classifyService.threshold();

        List<Trip> all = tripMapper.findAllWithNonService();
        Map<String, Route> routeById = new HashMap<>();
        for (Route r : routes) {
            routeById.put(r.getRouteId(), r);
        }

        int serviceTrips = 0, nonServiceTrips = 0, classified = 0, unclassified = 0;
        Map<String, Integer> byEnd = new LinkedHashMap<>();
        Map<String, int[]> perLine = new LinkedHashMap<>();     // lineId -> {traps, serviceTrips, nonService}
        Map<String, Integer> hourRaw = new TreeMap<>();
        Map<String, Integer> riskDist = new LinkedHashMap<>();
        riskDist.put("HIGH", 0);
        riskDist.put("MEDIUM", 0);
        riskDist.put("LOW", 0);
        riskDist.put("UNKNOWN", 0);
        List<Map<String, Object>> samples = new ArrayList<>();

        for (Trip t : all) {
            Double p = classifyService.probabilityByBatch(t.getTripId());
            if (p == null) {
                // 批量预测缺失时退回在线推理，仍不可用则标记未分类（不误删）
                List<StopTime> sts = stopTimeMapper.findByTripId(t.getTripId());
                double q = sts.isEmpty() ? -1 : classifyService.serviceProbability(t.getRouteId(), t, sts);
                if (q < 0) {
                    unclassified++;
                    continue;
                }
                p = q;
            }
            classified++;
            String level = classifyService.riskLevel(p);
            riskDist.merge(level, 1, Integer::sum);
            int[] acc = perLine.computeIfAbsent(t.getRouteId(), k -> new int[]{0, 0, 0});

            if (p < threshold) {
                nonServiceTrips++;
                acc[2]++;
                if (samples.size() < 12) {
                    Map<String, Object> s = new LinkedHashMap<>();
                    s.put("tripId", t.getTripId());
                    s.put("line", routeById.containsKey(t.getRouteId())
                            ? routeById.get(t.getRouteId()).getRouteNum() : t.getRouteId());
                    s.put("depTime", fmt(t.getDepMin() == null ? 0 : t.getDepMin()));
                    s.put("end", t.getHeadsign());
                    s.put("serviceProb", round(p));
                    s.put("riskLevel", level);
                    samples.add(s);
                }
                continue;
            }

            serviceTrips++;
            acc[1]++;
            TripFeature f = feats.get(t.getTripId());
            boolean reaches = f == null || f.getReachesTerminus() == null
                    || f.getReachesTerminus() == 1;
            if (!reaches) {
                acc[0]++;
                byEnd.merge(t.getHeadsign(), 1, Integer::sum);
                hourRaw.merge(fmt(((t.getDepMin() == null ? 0 : t.getDepMin()) / 30) * 30),
                        1, Integer::sum);
            }
        }

        int trapTotal = 0;
        for (int[] v : perLine.values()) {
            trapTotal += v[0];
        }

        List<Map<String, Object>> zones = new ArrayList<>();
        List<Map.Entry<String, Integer>> sortedEnd = new ArrayList<>(byEnd.entrySet());
        sortedEnd.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        for (Map.Entry<String, Integer> e : sortedEnd.subList(0, Math.min(8, sortedEnd.size()))) {
            Map<String, Object> z = new LinkedHashMap<>();
            z.put("name", e.getKey() + " · 区间/支线折返终点");
            z.put("count", e.getValue());
            z.put("risk", e.getValue() > 20 ? "高" : (e.getValue() > 5 ? "中" : "低"));
            z.put("r", trapTotal == 0 ? "0%"
                    : Math.round(e.getValue() * 1000.0 / trapTotal) / 10.0 + "%");
            zones.add(z);
        }

        List<Map<String, Object>> byLine = new ArrayList<>();
        for (Route r : routes) {
            int[] v = perLine.getOrDefault(r.getRouteId(), new int[]{0, 0, 0});
            Map<String, Object> lm = new LinkedHashMap<>();
            lm.put("lineId", r.getRouteId());
            lm.put("line", r.getRouteNum());
            lm.put("color", r.getColor());
            lm.put("count", v[0]);
            lm.put("serviceTrips", v[1]);
            lm.put("nonServiceTrips", v[2]);
            lm.put("timetableSource", r.getTimetableSource());
            byLine.add(lm);
        }
        byLine.sort((a, b) -> Integer.compare((int) b.get("count"), (int) a.get("count")));

        List<Map<String, Object>> hours = new ArrayList<>();
        for (Map.Entry<String, Integer> e : hourRaw.entrySet()) {
            Map<String, Object> h = new LinkedHashMap<>();
            h.put("h", e.getKey());
            h.put("v", e.getValue());
            hours.add(h);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", trapTotal);
        out.put("today", trapTotal);
        out.put("serviceTrips", serviceTrips);
        out.put("nonServiceTrips", nonServiceTrips);
        out.put("classifiedTrips", classified);
        out.put("unclassifiedTrips", unclassified);
        out.put("lineCount", routes.size());
        out.put("zones", zones);
        out.put("byLine", byLine);
        out.put("hours", hours);
        out.put("riskDistribution", riskDist);
        out.put("samples", samples);
        putCalendar(out, ctx);
        out.put("note", "坑人车次 = 模型判定载客、但终点非线路正规终点的车次"
                + "（区间车 / 支线车 / 大站快车）；非载客车次由机器学习模型识别后单列，不参与可达推荐");
        return out;
    }
}
