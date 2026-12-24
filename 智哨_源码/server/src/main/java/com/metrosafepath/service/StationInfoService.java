package com.metrosafepath.service;

import com.metrosafepath.mapper.RouteMapper;
import com.metrosafepath.mapper.StationInfoMapper;
import com.metrosafepath.mapper.StopMapper;
import com.metrosafepath.mapper.TransferMapper;
import com.metrosafepath.model.entity.Route;
import com.metrosafepath.model.entity.Stop;
import com.metrosafepath.model.entity.Transfer;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 车站增值信息服务（车站详情 / 首末班速查 / 票价估算 / 公告 / 失物招领）
 *
 * 数据分级与全系统口径一致：
 * - REAL      ：首末班时刻（stop_times×trips，仅载客车次+当日日历）、线路归属、换乘接续——来自数据库
 * - ESTIMATED ：票价里程估算（无线路里程数据，按站序×平均站距折算）
 * - SIMULATED ：出口/设施/拥挤度/夜间接驳/周边 POI——确定性模拟推演，供前端联调与演示，
 *               字段内均标注 basis，接入真实数据源后可无感替换
 *
 * 本服务为纯增量：不修改既有判定链路（TripService/FallbackService）的任何行为，
 * 只复用其公开的 resolveContext 与 Mapper 查询。
 */
@Service
public class StationInfoService {

    private final StopMapper stopMapper;
    private final RouteMapper routeMapper;
    private final TransferMapper transferMapper;
    private final StationInfoMapper stationInfoMapper;
    private final TripService tripService;
    /** 拥挤度模型：与路线偏好引擎共用同一份推演，保证两处口径一致 */
    private final CrowdModel crowdModel;
    /** P1 拥挤度 DERIVED 层：在 SIMULATED 底座上叠加查询日志热度修正 */
    private final CrowdDerivedService crowdDerived;
    /** 高德真实票价（可选）：配置了 Key 且调用成功时优先，否则降级估算 */
    private final AmapFareService amapFareService;
    /** 官网公告实时抓取（保守低频）：失败时降级到固化 JSON */
    private final OfficialAnnouncementService officialAnnouncementService;

    /** 线路基础信息只读缓存（routes 表体量小且静态） */
    private final Map<String, Route> routeCache = new ConcurrentHashMap<>();
    /** 首末班查询缓存：原 SQL 需扫描 11.8 万 stop_times 行并在 Java 层聚合，并发下 P95 达 4s。
     *  key = 站名 + 当日日历 serviceIds 签名；TTL 5 分钟，随时刻表日更自然失效。 */
    private final Map<String, List<Map<String, Object>>> firstLastCache = new ConcurrentHashMap<>();
    private final Map<String, Long> firstLastCacheAt = new ConcurrentHashMap<>();
    private static final long FIRSTLAST_TTL_MS = 5L * 60L * 1000L;

    public StationInfoService(StopMapper stopMapper, RouteMapper routeMapper,
                              TransferMapper transferMapper, StationInfoMapper stationInfoMapper,
                              TripService tripService, CrowdModel crowdModel,
                              CrowdDerivedService crowdDerived, AmapFareService amapFareService,
                              OfficialAnnouncementService officialAnnouncementService) {
        this.stopMapper = stopMapper;
        this.routeMapper = routeMapper;
        this.transferMapper = transferMapper;
        this.stationInfoMapper = stationInfoMapper;
        this.tripService = tripService;
        this.crowdModel = crowdModel;
        this.crowdDerived = crowdDerived;
        this.amapFareService = amapFareService;
        this.officialAnnouncementService = officialAnnouncementService;
    }

    /* ==================== 车站详情 ==================== */

    public Map<String, Object> stationInfo(String rawName, String date, String calendarPref) {
        String name = TripService.normalizeStation(rawName);
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("缺少必填参数: name");
        }
        List<Stop> rows = stopMapper.findByStopName(name);
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("站点不在当前线网数据中：「" + name + "」");
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", name);
        boolean transfer = rows.get(0).getIsTransfer() == 1;
        out.put("isTransfer", transfer);

        // 真实数据：线路归属（换乘站在多线各占一行）
        List<Map<String, Object>> lines = new ArrayList<>();
        for (Stop s : rows) {
            Route r = routeOf(s.getLineId());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("lineId", s.getLineId());
            m.put("lineNum", r == null ? s.getLineId() : r.getRouteNum());
            m.put("color", r == null ? null : r.getColor());
            m.put("seq", s.getSeq());
            m.put("isTerminal", s.getIsTerminal() == 1);
            m.put("timetableSource", r == null ? null : r.getTimetableSource());
            lines.add(m);
        }
        out.put("lines", lines);

        // 真实数据：换乘接续时间（transfers 表）
        if (transfer) {
            List<Transfer> trs = transferMapper.findByStationName(name);
            Integer minMin = null;
            Set<String> bases = new TreeSet<>();
            for (Transfer t : trs) {
                if (t.getMinTransferMin() != null
                        && (minMin == null || t.getMinTransferMin() < minMin)) {
                    minMin = t.getMinTransferMin();
                }
                if (t.getBasis() != null) {
                    bases.add(t.getBasis());
                }
            }
            Map<String, Object> tm = new LinkedHashMap<>();
            tm.put("minTransferMin", minMin);
            tm.put("basis", String.join("/", bases));
            out.put("transfer", tm);
        } else {
            out.put("transfer", null);
        }

        // 真实数据：首末班（按线路×方向聚合）
        out.put("firstLast", firstLast(name, tripService.resolveContext(date, calendarPref)));

        // 模拟数据：确定性生成，basis 均为 SIMULATED
        out.put("exits", simulatedExits(name));
        out.put("facilities", simulatedFacilities(name, transfer));
        // rows 是该站在 stops 表里的行数 = 本站服务线路数，作为拥挤度的结构性输入
        out.put("crowd", simulatedCrowd(name, rows.size()));
        out.put("nightLinks", simulatedNightLinks(name, rows.get(0).getIsTerminal() == 1));
        out.put("poi", simulatedPoi(name));

        out.put("basisNote", "lines / firstLast / transfer 来自官方时刻数据（REAL）；"
                + "exits / facilities / crowd / nightLinks / poi 为演示用模拟推演（SIMULATED），"
                + "接入真实运营数据后自动替换");
        return out;
    }

    /**
     * 首末班速查：同一站按 线路×方向 聚合，取最早到达 / 最晚出发。
     * 口径与末班车判定一致：仅载客车次（is_service=1）+ 当日实际日历。
     */
    /** 供管理接口/重建时刻表时主动失效首末班缓存 */
    public void clearFirstLastCache() {
        firstLastCache.clear();
        firstLastCacheAt.clear();
    }

    private List<Map<String, Object>> firstLast(String name, TripService.QueryContext ctx) {
        String cacheKey = name + "|" + String.join(",", ctx.getServiceIds());
        long now = System.currentTimeMillis();
        Long cachedAt = firstLastCacheAt.get(cacheKey);
        List<Map<String, Object>> cached = firstLastCache.get(cacheKey);
        if (cached != null && cachedAt != null && now - cachedAt < FIRSTLAST_TTL_MS) {
            // 返回副本，避免调用方修改污染缓存
            List<Map<String, Object>> copy = new ArrayList<>();
            for (Map<String, Object> one : cached) copy.add(new LinkedHashMap<>(one));
            return copy;
        }

        List<Map<String, Object>> times =
                stationInfoMapper.findServiceTimesByStopName(name, ctx.getServiceIds());

        Map<String, Map<String, Object>> grouped = new LinkedHashMap<>();
        for (Map<String, Object> t : times) {
            String key = t.get("routeId") + "|" + t.get("headsign") + "|" + t.get("directionId");
            int depMin = ((Number) t.get("depMin")).intValue();
            Map<String, Object> e = grouped.get(key);
            if (e == null) {
                Route r = routeOf((String) t.get("routeId"));
                e = new LinkedHashMap<>();
                e.put("lineId", t.get("routeId"));
                e.put("lineNum", r == null ? t.get("routeId") : r.getRouteNum());
                e.put("color", r == null ? null : r.getColor());
                e.put("headsign", t.get("headsign"));
                e.put("firstDep", t.get("depTime"));
                e.put("lastDep", t.get("depTime"));
                e.put("firstDepMin", depMin);
                e.put("lastDepMin", depMin);
                grouped.put(key, e);
            } else {
                if (depMin < (int) e.get("firstDepMin")) {
                    e.put("firstDepMin", depMin);
                    e.put("firstDep", t.get("depTime"));
                }
                if (depMin > (int) e.get("lastDepMin")) {
                    e.put("lastDepMin", depMin);
                    e.put("lastDep", t.get("depTime"));
                }
            }
        }

        List<Map<String, Object>> list = new ArrayList<>();
        for (Map<String, Object> e : grouped.values()) {
            e.remove("firstDepMin");
            e.remove("lastDepMin");
            e.put("basis", "REAL");
            list.add(e);
        }
        list.sort((a, b) -> String.valueOf(a.get("lineId"))
                .compareToIgnoreCase(String.valueOf(b.get("lineId"))));

        List<Map<String, Object>> snapshot = new ArrayList<>();
        for (Map<String, Object> one : list) snapshot.add(new LinkedHashMap<>(one));
        firstLastCache.put(cacheKey, snapshot);
        firstLastCacheAt.put(cacheKey, System.currentTimeMillis());
        return list;
    }

    /* ==================== 票价估算 ==================== */

    /**
     * 票价估算（ESTIMATED）：库中无线路里程，用站序区间 × 平均站距 1.55km 折算。
     * 同线：站序差即区间数；跨线：取两条线共同站（transfers 候选）中总区间数最少的路径。
     * 计价按成都地铁里程规则：2 元 4km 内；4–12km 每 4km 加 1 元；12–24km 每 6km 加 1 元；24km 以上每 8km 加 1 元。
     */
    public Map<String, Object> fare(String rawFrom, String rawTo) {
        String from = TripService.normalizeStation(rawFrom);
        String to = TripService.normalizeStation(rawTo);
        if (from == null || from.isBlank() || to == null || to.isBlank()) {
            throw new IllegalArgumentException("缺少必填参数: from / to");
        }
        if (from.equals(to)) {
            throw new IllegalArgumentException("出发站与目的站不能相同");
        }
        List<Stop> fr = stopMapper.findByStopName(from);
        List<Stop> tr = stopMapper.findByStopName(to);
        if (fr.isEmpty() || tr.isEmpty()) {
            throw new IllegalArgumentException("站名不在当前线网数据中");
        }

        int bestSpan = -1;
        String viaLine = null;
        String viaStation = null;
        boolean sameLine = false;

        // 同线直达：任一公共线路即可
        for (Stop a : fr) {
            for (Stop b : tr) {
                if (a.getLineId().equals(b.getLineId())) {
                    int span = Math.abs(a.getSeq() - b.getSeq());
                    if (bestSpan < 0 || span < bestSpan) {
                        bestSpan = span;
                        viaLine = a.getLineId();
                        viaStation = null;
                        sameLine = true;
                    }
                }
            }
        }

        // 跨线：经两条线的共同站中转，取总区间数最少
        if (bestSpan < 0) {
            Set<String> fromLines = lineIds(fr);
            Set<String> toLines = lineIds(tr);
            for (String la : fromLines) {
                for (String lb : toLines) {
                    for (String cand : stopMapper.findCommonStations(la, lb)) {
                        Integer seqOnA = seqOnLine(cand, la);
                        Integer seqOnB = seqOnLine(cand, lb);
                        if (seqOnA == null || seqOnB == null) {
                            continue;
                        }
                        Integer seqFrom = seqOnLine(from, la);
                        Integer seqTo = seqOnLine(to, lb);
                        if (seqFrom == null || seqTo == null) {
                            continue;
                        }
                        int span = Math.abs(seqFrom - seqOnA) + Math.abs(seqOnB - seqTo) + 1;
                        if (bestSpan < 0 || span < bestSpan) {
                            bestSpan = span;
                            viaLine = la + "→" + lb;
                            viaStation = cand;
                            sameLine = false;
                        }
                    }
                }
            }
        }

        if (bestSpan < 0) {
            throw new IllegalArgumentException("两条线路之间未找到可达路径");
        }

        double km = Math.max(1.5, Math.round(bestSpan * 1.55 * 10) / 10.0);
        int fee = fareOfKm(km);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", from);
        out.put("to", to);
        out.put("sameLine", sameLine);
        out.put("viaStation", viaStation);
        out.put("viaLine", viaLine);
        out.put("stations", bestSpan);
        out.put("km", km);
        out.put("fee", fee);
        out.put("basis", "ESTIMATED");
        out.put("note", "里程按站序×平均站距 1.55km 估算，计价按成都地铁里程规则"
                + "（2 元起步、按里程递增），实际以闸机扣费为准。");

        // 真实票价优先：配置了高德 Key 且调用成功时，用真实票价/里程覆盖估算值。
        // 换乘站仍保留本系统基于真实站点数据算出的结果（viaStation），高德若无则以高德的为准。
        if (amapFareService != null && amapFareService.isEnabled()) {
            Optional<Map<String, Object>> amap = amapFareService.query(from, to);
            if (amap.isPresent()) {
                Map<String, Object> real = amap.get();
                out.put("fee", real.get("fee"));
                if (real.get("km") != null) out.put("km", real.get("km"));
                if (real.get("durationMin") != null) out.put("durationMin", real.get("durationMin"));
                if (real.get("viaStation") != null) out.put("viaStation", real.get("viaStation"));
                out.put("basis", "REAL");
                out.put("source", "AMAP");
                out.put("note", String.valueOf(real.get("note")));
                out.put("estimatedFallback", Map.of(
                        "fee", fee, "km", km,
                        "note", "同一 OD 的站序估算值，供对照"));
            }
        }
        return out;
    }

    private int fareOfKm(double km) {
        int fee = 2;
        if (km > 24) {
            fee = 2 + 2 + 2;                 // 4–12 段最多 +2，12–24 段最多 +2
            fee += (int) Math.ceil((km - 24) / 8.0);
        } else if (km > 12) {
            fee = 2 + 2;                     // 4–12 段最多 +2
            fee += (int) Math.ceil((km - 12) / 6.0);
        } else if (km > 4) {
            fee += (int) Math.ceil((km - 4) / 4.0);
        }
        return fee;
    }

    private Set<String> lineIds(List<Stop> rows) {
        Set<String> s = new HashSet<>();
        for (Stop r : rows) {
            s.add(r.getLineId());
        }
        return s;
    }

    private Integer seqOnLine(String station, String lineId) {
        for (Stop s : stopMapper.findByStopName(station)) {
            if (s.getLineId().equals(lineId)) {
                return s.getSeq();
            }
        }
        return null;
    }

    /* ==================== 运营公告（成都轨道集团官网真实公告） ==================== */

    private static volatile List<Map<String, Object>> OFFICIAL_ANN_CACHE = null;

    /**
     * 运营公告：优先返回官网实时抓取的最新公告（basis=REAL_LIVE），
     * 抓取失败降级到固化 JSON（basis=REAL），再失败才用示例数据。
     */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> announcements() {
        // 1) 官网实时抓取（保守低频 + 30 分钟缓存）
        try {
            List<Map<String, Object>> live = officialAnnouncementService.current();
            if (live != null && !live.isEmpty()) {
                String note = "来源：成都轨道集团官网实时抓取 · 更新于 " + officialAnnouncementService.cacheTime()
                        + " · 以官网原文为准";
                for (Map<String, Object> m : live) m.put("sourceNote", note);
                return live;
            }
        } catch (Exception ignored) { /* 降级到固化数据 */ }

        // 2) 固化 JSON
        if (OFFICIAL_ANN_CACHE != null) return OFFICIAL_ANN_CACHE;
        try {
            ClassPathResource res = new ClassPathResource("data/official_announcements.json");
            Map<String, Object> doc = new ObjectMapper().readValue(res.getInputStream(), Map.class);
            List<Map<String, Object>> items = (List<Map<String, Object>>) doc.get("announcements");
            if (items == null || items.isEmpty()) throw new IllegalStateException("empty announcements");
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> it : items) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("type", it.get("type"));
                m.put("title", it.get("title"));
                m.put("date", it.get("date"));
                m.put("summary", it.get("summary"));
                m.put("url", it.get("url"));
                m.put("basis", "REAL");
                m.put("sourceNote", "来源：成都轨道集团官网固化快照 · 点击「查看官网原文」核对最新内容");
                out.add(m);
            }
            OFFICIAL_ANN_CACHE = out;
            return out;
        } catch (Exception e) {
            List<Map<String, Object>> fb = new ArrayList<>();
            fb.add(ann("安全提示", "末班车时段请提前确认列车终点方向，避免误乘区间折返车次"));
            return fb;
        }
    }

    private Map<String, Object> ann(String type, String title) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        m.put("title", title);
        m.put("basis", "SIMULATED");
        return m;
    }

    /* ==================== 真实室内设施点位（可选，basis=REAL） ==================== */

    private static volatile Map<String, List<Map<String, Object>>> FACILITY_POINTS_CACHE = null;

    /** 读取 data/station_facility_points.json，按站名返回真实室内设施坐标；无数据时返回空 Map */
    @SuppressWarnings("unchecked")
    public Map<String, List<Map<String, Object>>> facilityPoints() {
        if (FACILITY_POINTS_CACHE != null) return FACILITY_POINTS_CACHE;
        try {
            ClassPathResource res = new ClassPathResource("data/station_facility_points.json");
            Map<String, Object> doc = new ObjectMapper().readValue(res.getInputStream(), Map.class);
            Object raw = doc.get("points");
            Map<String, List<Map<String, Object>>> out = new LinkedHashMap<>();
            if (raw instanceof Map) {
                for (Map.Entry<String, Object> e : ((Map<String, Object>) raw).entrySet()) {
                    if (e.getValue() instanceof List) {
                        out.put(e.getKey(), (List<Map<String, Object>>) e.getValue());
                    }
                }
            }
            FACILITY_POINTS_CACHE = out;
            return out;
        } catch (Exception e) {
            FACILITY_POINTS_CACHE = new LinkedHashMap<>();
            return FACILITY_POINTS_CACHE;
        }
    }

    /* ==================== 失物招领（通用指引） ==================== */

    public Map<String, Object> lostfound() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("steps", List.of(
                "回忆并记录丢失位置：线路、车站、车厢编号或列车方向",
                "就近前往车站客服中心现场登记寻物信息",
                "通过地铁官方 App / 官方渠道提交线上寻物申请，与各站登记信息比对",
                "贵重物品（证件、大额财物）建议同步向警方报案"
        ));
        m.put("note", "流程为通用指引，受理渠道与保管期限以所在城市地铁官方公布为准。");
        m.put("basis", "SIMULATED");
        return m;
    }

    /* ==================== 确定性模拟生成器 ==================== */

    private static int hash(String s) {
        int h = 7;
        for (char c : s.toCharArray()) {
            h = h * 31 + c;
        }
        return Math.abs(h);
    }

    private List<Map<String, Object>> simulatedExits(String name) {
        int h = hash(name);
        String[] dirs = {"东", "南", "西", "北", "东北", "西南"};
        String[] spots = {"主干道口", "商业街区", "公交港湾", "住宅片区", "写字楼群", "公园绿地"};
        int n = 3 + h % 3;
        List<Map<String, Object>> list = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", String.valueOf((char) ('A' + i)));
            m.put("text", dirs[(h + i) % dirs.length] + spots[(h + i * 3) % spots.length]);
            m.put("basis", "SIMULATED");
            list.add(m);
        }
        return list;
    }

    private List<String> simulatedFacilities(String name, boolean transfer) {
        int h = hash(name);
        String[] pool = {"无障碍电梯", "无障碍卫生间", "卫生间", "AED 急救设备",
                "母婴室", "便利店", "自助充电桩", "共享雨伞"};
        int n = Math.min(pool.length, (transfer ? 5 : 3) + h % 2);
        // 步长 3 与池长度 8 互质，保证前 n 项不重复
        java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>();
        for (int i = 0; i < n; i++) {
            set.add(pool[(h + i * 3) % pool.length]);
        }
        // 手机充电宝充电桩：每个站都展示，并写明站厅内的示意位置（SIMULATED）
        set.remove("自助充电桩");
        String[] spots = {"站厅 A 口侧", "站厅 B 口侧", "站厅 C 口侧", "站台中部"};
        set.add("手机充电宝充电桩（" + spots[(h & 0x7fffffff) % spots.length] + "）");
        return new ArrayList<>(set);
    }

    private Map<String, Object> simulatedCrowd(String name, int lineCount) {
        int[] profile = new int[18];       // 6:00–23:00
        for (int i = 0; i < profile.length; i++) {
            profile[i] = crowdModel.value(name, (6 + i) * 60, lineCount);
        }
        int now = -1;
        String basis = "SIMULATED";
        int heatCount = 0;
        LocalTime t = LocalTime.now();
        int hourNow = t.getHour();
        if (hourNow >= 6 && hourNow <= 23) {
            // P1：当前时刻的拥挤度走 DERIVED 层（有足够查询日志热度才生效，否则回退 SIMULATED）
            Map<String, Object> ev = crowdDerived.evaluate(name, hourNow * 60 + t.getMinute(),
                    lineCount, 0.0, false);
            now = intOf(ev.get("value"));
            basis = String.valueOf(ev.get("basis"));
            if (ev.get("heatCount") instanceof Number hc) {
                heatCount = hc.intValue();
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("hours", profile);
        m.put("current", now);
        m.put("currentLevel", now < 0 ? null : crowdModel.level(now));
        m.put("basis", basis);
        m.put("heatCount", heatCount);
        return m;
    }

    private static int intOf(Object o) {
        return o instanceof Number n ? n.intValue() : 0;
    }

    private List<Map<String, Object>> simulatedNightLinks(String name, boolean terminal) {
        int h = hash(name);
        List<Map<String, Object>> list = new ArrayList<>();
        if (!terminal && h % 4 != 0) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", "夜班公交");
            m.put("title", "夜间公交 N" + (1 + h % 9) + " 路");
            m.put("text", "经停本站，覆盖周边主干道方向，约 25 分钟一班");
            m.put("basis", "SIMULATED");
            list.add(m);
        }
        Map<String, Object> bike = new LinkedHashMap<>();
        bike.put("type", "共享单车");
        bike.put("text", "各出口单车骑行 5–10 分钟，覆盖周边约 2 公里");
        bike.put("basis", "SIMULATED");
        list.add(bike);
        if (h % 2 == 0) {
            Map<String, Object> taxi = new LinkedHashMap<>();
            taxi.put("type", "出租车");
            taxi.put("text", "出租车候客点位于 A 口外侧，末班车后仍有车辆候客");
            taxi.put("basis", "SIMULATED");
            list.add(taxi);
        }
        return list;
    }

    private List<Map<String, Object>> simulatedPoi(String name) {
        int h = hash(name);
        String[] cats = {"购物中心", "美食广场", "连锁酒店", "综合医院", "城市公园", "写字楼", "电影院"};
        List<Map<String, Object>> list = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("cat", cats[(h + i * 2) % cats.length]);
            m.put("distM", 200 + (h + i * 137) % 900);
            m.put("basis", "SIMULATED");
            list.add(m);
        }
        return list;
    }

    private Route routeOf(String lineId) {
        return routeCache.computeIfAbsent(lineId, routeMapper::findById);
    }
}
