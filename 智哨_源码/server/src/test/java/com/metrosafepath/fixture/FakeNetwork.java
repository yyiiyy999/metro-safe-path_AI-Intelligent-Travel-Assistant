package com.metrosafepath.fixture;

import com.metrosafepath.mapper.RouteMapper;
import com.metrosafepath.mapper.StopMapper;
import com.metrosafepath.mapper.StopTimeMapper;
import com.metrosafepath.mapper.TransferMapper;
import com.metrosafepath.mapper.TripFeatureMapper;
import com.metrosafepath.mapper.TripMapper;
import com.metrosafepath.model.entity.Route;
import com.metrosafepath.model.entity.Stop;
import com.metrosafepath.model.entity.StopTime;
import com.metrosafepath.model.entity.Transfer;
import com.metrosafepath.model.entity.Trip;
import com.metrosafepath.model.entity.TripFeature;
import com.metrosafepath.service.CalendarService;
import com.metrosafepath.service.FeatureExtractor;
import com.metrosafepath.service.TripClassifyService;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 列车级算法的内存测试夹具。
 *
 * 用两条线路构造作品说明点名的典型场景（含换乘站、区间车、跳停大站快车、
 * 非载客车次、工作日高峰加密车次），使算法行为可在无 MySQL/MongoDB 的环境下被断言。
 * 站名刻意使用单字（甲乙丙丁戊…），避免任何站名子串歧义。
 */
public final class FakeNetwork {

    public static final String L1 = "l1";
    public static final String L3 = "l3";
    public static final String L7 = "l7";
    /** 换乘站：L1 与 L3 共用 */
    public static final String XFER = "丙";

    public static final int MIN = 60;

    private FakeNetwork() {
    }

    // ---------------------------------------------------------------- 造数工具

    public static int t(int h, int m) {
        return h * MIN + m;
    }

    private static Stop stop(String line, String name, int seq, boolean transfer, boolean terminal) {
        Stop s = new Stop();
        s.setStopId(line.toUpperCase() + "_" + seq);
        s.setStopName(name);
        s.setLineId(line);
        s.setSeq(seq);
        s.setIsTransfer(transfer ? 1 : 0);
        s.setIsTerminal(terminal ? 1 : 0);
        s.setParentStation(name);
        return s;
    }

    private static Route route(String id, String num) {
        Route r = new Route();
        r.setRouteId(id);
        r.setRouteNum(num);
        r.setRouteName("成都地铁" + num);
        r.setColor("#1E6FC4");
        r.setNote("测试线路");
        r.setTimetableSource(id.equals(L7) ? "estimated" : "real");
        return r;
    }

    private static Trip trip(String tripId, String line, String serviceId, String type,
                             String headsign, int depMin, int endMin, boolean service,
                             int directionId) {
        Trip t = new Trip();
        t.setTripId(tripId);
        t.setRouteId(line);
        t.setServiceId(serviceId);
        t.setDirection(headsign);
        t.setDirectionId(directionId);
        t.setTripType(type);
        t.setHeadsign(headsign);
        t.setDepMin(depMin);
        t.setEndMin(endMin);
        t.setIsService(service ? 1 : 0);
        t.setDataSource("DERIVED");
        t.setSortSeq(1);
        return t;
    }

    private static List<StopTime> stops(String tripId, String[] names, int[] times) {
        List<StopTime> out = new ArrayList<>();
        for (int i = 0; i < names.length; i++) {
            StopTime st = new StopTime();
            st.setTripId(tripId);
            st.setStopSeq(i + 1);
            st.setStopId("S" + i);
            st.setStopName(names[i]);
            st.setArrMin(times[i]);
            st.setDepMin(times[i]);
            st.setArrTime(fmt(times[i]));
            st.setDepTime(fmt(times[i]));
            out.add(st);
        }
        return out;
    }

    private static String fmt(int min) {
        return String.format("%02d:%02d:00", min / 60, min % 60);
    }

    // ---------------------------------------------------------------- 网络定义

    public static final String[] L1_STATIONS = {"甲", "乙", XFER, "丁", "戊"};
    public static final String[] L3_STATIONS = {XFER, "己", "庚"};
    public static final String[] L7_STATIONS = {"辛", "壬"};

    /** 车次定义：id, line, serviceId, type, headsign, 站名序列, 时刻序列, isService(model 概率) */
    private static final Object[][] TRIPS = {
            // ---- 1 号线：全程 / 区间 / 跳停快车 / 非载客 / 工作日加密
            {"L1001", L1, "DAILY", "full", "戊", L1_STATIONS,
                    new int[]{t(22, 0), t(22, 3), t(22, 6), t(22, 9), t(22, 12)}, 0.95},
            {"L1002", L1, "DAILY", "short", XFER, new String[]{"甲", "乙", XFER},
                    new int[]{t(22, 30), t(22, 33), t(22, 36)}, 0.95},
            {"L1003", L1, "DAILY", "full", "戊", L1_STATIONS,
                    new int[]{t(23, 0), t(23, 3), t(23, 6), t(23, 9), t(23, 12)}, 0.95},
            {"L1004", L1, "DAILY", "full", "戊", L1_STATIONS,
                    new int[]{t(23, 20), t(23, 23), t(23, 26), t(23, 29), t(23, 32)}, 0.95},
            {"L1005", L1, "DAILY", "full", "戊", L1_STATIONS,
                    new int[]{t(23, 30), t(23, 33), t(23, 36), t(23, 39), t(23, 42)}, 0.05},
            {"L1006", L1, "DAILY", "short", XFER, new String[]{"甲", "乙", XFER},
                    new int[]{t(23, 40), t(23, 43), t(23, 46)}, 0.95},
            {"L1007", L1, "DAILY", "express", "戊", new String[]{"甲", "乙", "丁", "戊"},
                    new int[]{t(23, 27), t(23, 30), t(23, 36), t(23, 39)}, 0.95},
            // L1008 用于验证"换乘步行缓冲时间"确实参与反推：它在 23:28 才到换乘站，
            // 缓冲 4 分钟时接不上 23:30 的目标车次（只能坐 23:23 的 L1004），
            // 缓冲放宽到 2 分钟时才可以坐它（23:25 发车）——答案随之改变。
            {"L1008", L1, "DAILY", "full", "戊", L1_STATIONS,
                    new int[]{t(23, 22), t(23, 25), t(23, 28), t(23, 31), t(23, 34)}, 0.95},
            {"L2001", L1, "WKD", "full", "戊", L1_STATIONS,
                    new int[]{t(21, 45), t(21, 48), t(21, 51), t(21, 54), t(21, 57)}, 0.95},
            // ---- 3 号线：用于换乘接续（目标车次锁定反推）
            {"L3001", L3, "DAILY", "full", "庚", L3_STATIONS,
                    new int[]{t(23, 10), t(23, 14), t(23, 18)}, 0.95},
            {"L3002", L3, "DAILY", "full", "庚", L3_STATIONS,
                    new int[]{t(23, 30), t(23, 34), t(23, 38)}, 0.95},
            {"L3003", L3, "DAILY", "short", "己", new String[]{XFER, "己"},
                    new int[]{t(23, 45), t(23, 49)}, 0.95},
            // ---- 7 号线：与 1/3 号线无共用站，用于验证"无 1 次换乘路径"
            {"L7001", L7, "DAILY", "full", "壬", L7_STATIONS,
                    new int[]{t(22, 0), t(22, 5)}, 0.95},
    };

    // ---------------------------------------------------------------- 装配

    public static StopMapper stopMapper() {
        List<Stop> all = new ArrayList<>();
        for (int i = 0; i < L1_STATIONS.length; i++) {
            all.add(stop(L1, L1_STATIONS[i], i + 1, XFER.equals(L1_STATIONS[i]),
                    i == 0 || i == L1_STATIONS.length - 1));
        }
        for (int i = 0; i < L3_STATIONS.length; i++) {
            all.add(stop(L3, L3_STATIONS[i], i + 1, XFER.equals(L3_STATIONS[i]),
                    i == 0 || i == L3_STATIONS.length - 1));
        }
        for (int i = 0; i < L7_STATIONS.length; i++) {
            all.add(stop(L7, L7_STATIONS[i], i + 1, false, i == 0 || i == L7_STATIONS.length - 1));
        }
        Map<String, List<Stop>> byLine = new HashMap<>();
        for (Stop s : all) {
            byLine.computeIfAbsent(s.getLineId(), k -> new ArrayList<>()).add(s);
        }
        StopMapper m = mock(StopMapper.class);
        when(m.findAll()).thenReturn(all);
        when(m.findByLine(anyString())).thenAnswer(inv ->
                byLine.getOrDefault(inv.getArgument(0), List.of()));
        when(m.findLineByStopName(anyString())).thenAnswer(inv -> {
            String name = inv.getArgument(0);
            for (Stop s : all) {
                if (name.equals(s.getStopName())) {
                    return s.getLineId();
                }
            }
            return null;
        });
        when(m.findLineIdsByStopName(anyString())).thenAnswer(inv -> {
            String name = inv.getArgument(0);
            Set<String> ids = new HashSet<>();
            for (Stop s : all) {
                if (name.equals(s.getStopName())) {
                    ids.add(s.getLineId());
                }
            }
            return new ArrayList<>(ids);
        });
        when(m.findByStopName(anyString())).thenAnswer(inv -> {
            String name = inv.getArgument(0);
            List<Stop> out = new ArrayList<>();
            for (Stop s : all) {
                if (name.equals(s.getStopName())) {
                    out.add(s);
                }
            }
            return out;
        });
        when(m.findCommonStations(anyString(), anyString())).thenAnswer(inv -> {
            String a = inv.getArgument(0);
            String b = inv.getArgument(1);
            List<String> out = new ArrayList<>();
            for (Stop s : all) {
                if (a.equals(s.getLineId())) {
                    for (Stop o : all) {
                        if (b.equals(o.getLineId()) && o.getStopName().equals(s.getStopName())
                                && !out.contains(s.getStopName())) {
                            out.add(s.getStopName());
                        }
                    }
                }
            }
            return out;
        });
        when(m.findTransferStationNames()).thenAnswer(inv -> {
            Map<String, Set<String>> byName = new LinkedHashMap<>();
            for (Stop s : all) {
                byName.computeIfAbsent(s.getStopName(), k -> new HashSet<>()).add(s.getLineId());
            }
            List<String> out = new ArrayList<>();
            for (Map.Entry<String, Set<String>> e : byName.entrySet()) {
                if (e.getValue().size() > 1) {
                    out.add(e.getKey());
                }
            }
            return out;
        });
        when(m.countUniqueStations()).thenReturn(byNameCount(all));
        return m;
    }

    private static int byNameCount(List<Stop> all) {
        Set<String> set = new HashSet<>();
        for (Stop s : all) {
            set.add(s.getStopName());
        }
        return set.size();
    }

    public static RouteMapper routeMapper() {
        Map<String, Route> routes = new LinkedHashMap<>();
        routes.put(L1, route(L1, "1号线"));
        routes.put(L3, route(L3, "3号线"));
        routes.put(L7, route(L7, "7号线"));
        RouteMapper m = mock(RouteMapper.class);
        when(m.findAll()).thenReturn(new ArrayList<>(routes.values()));
        when(m.findById(anyString())).thenAnswer(inv -> routes.get(inv.getArgument(0)));
        when(m.countRealTimetable()).thenReturn(2);
        return m;
    }

    public static TripMapper tripMapper() {
        List<Trip> all = new ArrayList<>();
        Map<String, List<StopTime>> stopsByTrip = new HashMap<>();
        for (Object[] row : TRIPS) {
            String id = (String) row[0];
            String line = (String) row[1];
            String[] names = (String[]) row[5];
            int[] times = (int[]) row[6];
            Trip tr = trip(id, line, (String) row[2], (String) row[3], (String) row[4],
                    times[0], times[times.length - 1], true, 0);
            all.add(tr);
            stopsByTrip.put(id, stops(id, names, times));
        }
        TripMapper m = mock(TripMapper.class);
        when(m.findByRoute(anyString(), any())).thenAnswer(inv -> {
            String line = inv.getArgument(0);
            List<String> serviceIds = inv.getArgument(1);
            List<Trip> out = new ArrayList<>();
            for (Trip tr : all) {
                if (!line.equals(tr.getRouteId())) {
                    continue;
                }
                if (serviceIds != null && !serviceIds.isEmpty()
                        && !serviceIds.contains(tr.getServiceId())) {
                    continue;   // 模拟 SQL 的 service_id IN (...) 过滤
                }
                out.add(tr);
            }
            out.sort((a, b) -> Integer.compare(a.getDepMin(), b.getDepMin()));
            return out;
        });
        when(m.findById(anyString())).thenAnswer(inv -> {
            String id = inv.getArgument(0);
            for (Trip tr : all) {
                if (tr.getTripId().equals(id)) {
                    return tr;
                }
            }
            return null;
        });
        when(m.findAll()).thenReturn(all);
        when(m.findAllWithNonService()).thenReturn(all);
        when(m.findLastDepMin(anyString(), any())).thenReturn(t(23, 30));
        return m;
    }

    public static StopTimeMapper stopTimeMapper() {
        Map<String, List<StopTime>> byTrip = new HashMap<>();
        for (Object[] row : TRIPS) {
            String id = (String) row[0];
            byTrip.put(id, stops(id, (String[]) row[5], (int[]) row[6]));
        }
        StopTimeMapper m = mock(StopTimeMapper.class);
        when(m.findByTripId(anyString())).thenAnswer(inv -> byTrip.getOrDefault(
                inv.getArgument(0), List.of()));
        when(m.findByTripIds(any())).thenAnswer(inv -> {
            List<String> ids = inv.getArgument(0);
            List<StopTime> out = new ArrayList<>();
            for (String id : ids) {
                out.addAll(byTrip.getOrDefault(id, List.of()));
            }
            return out;
        });
        return m;
    }

    public static TransferMapper transferMapper() {
        return transferMapper(4);
    }

    /** 指定换乘站最小接续时间（分钟），用于验证步行缓冲确实参与"目标车次锁定反推" */
    public static TransferMapper transferMapper(int bufferMin) {
        TransferMapper m = mock(TransferMapper.class);
        Transfer t = new Transfer();
        t.setFromStopId("L1_3");
        t.setToStopId("L3_1");
        t.setStationName(XFER);
        t.setMinTransferMin(bufferMin);
        t.setTransferType(2);
        when(m.findMinTransferMin(anyString())).thenAnswer(inv ->
                XFER.equals(inv.getArgument(0)) ? bufferMin : null);
        // TripService 换乘反推改用 findTransferMin（同站多路径取 MAX，安全侧保守），
        // 桩必须同时覆盖两个方法，否则会静默落到 DEFAULT_TRANSFER_MIN=4
        when(m.findTransferMin(anyString())).thenAnswer(inv ->
                XFER.equals(inv.getArgument(0)) ? bufferMin : null);
        when(m.findByStationName(anyString())).thenAnswer(inv ->
                XFER.equals(inv.getArgument(0)) ? List.of(t) : List.of());
        when(m.findAll()).thenReturn(List.of(t));
        when(m.findStationNames()).thenReturn(List.of(XFER));
        when(m.count()).thenReturn(1);
        return m;
    }

    /** 特征表：reaches_terminus 由站名序列的末站是否为该线正规终点判定 */
    public static TripFeatureMapper tripFeatureMapper() {
        Map<String, TripFeature> feats = new HashMap<>();
        for (Object[] row : TRIPS) {
            String id = (String) row[0];
            String line = (String) row[1];
            String[] names = (String[]) row[5];
            int[] times = (int[]) row[6];
            String last = names[names.length - 1];
            Set<String> terminals = new HashSet<>();
            if (L1.equals(line)) {
                terminals.add("甲");
                terminals.add("戊");
            } else if (L3.equals(line)) {
                terminals.add(XFER);
                terminals.add("庚");
            } else {
                terminals.add("辛");
                terminals.add("壬");
            }
            TripFeature f = new TripFeature();
            f.setTripId(id);
            f.setStopCount(names.length);
            f.setReachesTerminus(terminals.contains(last) ? 1 : 0);
            f.setDepMin(times[0]);
            f.setSpanMin(times[times.length - 1] - times[0]);
            f.setDirectionId(0);
            f.setIsBranch(0);
            f.setIsService(1);
            f.setFeatureVersion(FeatureExtractor.FEATURE_VERSION);
            feats.put(id, f);
        }
        TripFeatureMapper m = mock(TripFeatureMapper.class);
        when(m.findAll()).thenReturn(new ArrayList<>(feats.values()));
        when(m.findByTripId(anyString())).thenAnswer(inv -> feats.get(inv.getArgument(0)));
        when(m.count()).thenReturn(feats.size());
        return m;
    }

    /**
     * 模型判定：按内置概率表返回载客概率。
     * 刻意**不读** trips.is_service 标签——服务层只应消费模型输出，
     * 否则即为"用答案做题"，测试也就失去意义。
     */
    public static TripClassifyService classifyService() {
        Map<String, Double> prob = new HashMap<>();
        for (Object[] row : TRIPS) {
            prob.put((String) row[0], (Double) row[7]);
        }
        return new TripClassifyService(null, null, null, null, null, null) {
            @Override
            public double threshold() {
                return 0.30;
            }

            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public double serviceProbability(String routeId, Trip trip, List<StopTime> sts) {
                Double p = prob.get(trip.getTripId());
                return p == null ? -1 : p;
            }

            @Override
            public Double probabilityByBatch(String tripId) {
                return prob.get(tripId);
            }

            @Override
            public int classifyByBatch(String tripId) {
                Double p = prob.get(tripId);
                return p == null ? -1 : (p >= 0.30 ? 1 : 0);
            }

            @Override
            public String riskLevelByBatch(String tripId) {
                Double p = prob.get(tripId);
                return p == null ? "UNKNOWN" : risk(p);
            }

            @Override
            public String riskLevel(double p) {
                return p < 0 ? "UNKNOWN" : risk(p);
            }

            @Override
            public ForestModel model() {
                ForestModel m = new ForestModel();
                m.modelVersion = "test-rf-v1";
                m.threshold = 0.30;
                m.algorithm = "RandomForestClassifier";
                m.nEstimators = 200;
                return m;
            }

            @Override
            public Map<String, com.metrosafepath.model.entity.TripPrediction> predictionMap() {
                return new HashMap<>();
            }

            @Override
            public Map<String, Object> info() {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("available", true);
                r.put("modelVersion", "test-rf-v1");
                r.put("algorithm", "RandomForestClassifier");
                r.put("featureVersion", FeatureExtractor.FEATURE_VERSION);
                r.put("nEstimators", 200);
                r.put("maxDepth", 8);
                r.put("threshold", 0.30);
                r.put("featureNames", FeatureExtractor.FEATURE_NAMES);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("accuracy", 0.9837);
                m.put("precision", 0.9992);
                m.put("recall", 0.9833);
                m.put("f1", 0.9912);
                m.put("roc_auc", 0.9988);
                r.put("testMetrics", m);
                r.put("batchPredictionCount", TRIPS.length);
                r.put("predictedNonServiceCount", 1);
                return r;
            }
        };
    }

    private static String risk(double p) {
        if (p < 0.10) {
            return "HIGH";
        }
        return p < 0.30 ? "MEDIUM" : "LOW";
    }

    /** 日历服务：直接返回固定 service_id 集合（日历解析本身由 CalendarServiceTest 覆盖） */
    public static CalendarService calendarService(String... serviceIds) {
        CalendarService m = mock(CalendarService.class);
        Set<String> ids = new java.util.LinkedHashSet<>(List.of(serviceIds));
        when(m.resolveServiceIds(any(), any())).thenReturn(ids);
        when(m.describe(any(), any())).thenReturn("测试日历：" + ids);
        when(m.allServiceIds()).thenReturn(new ArrayList<>(ids));
        when(m.holidayExceptionCount()).thenReturn(0);
        return m;
    }

    /** 同步执行器，使并行加载在测试中可预测 */
    public static Executor directExecutor() {
        return Runnable::run;
    }

    // ---------------------------------------------------------------- 装配 TripService

    /** 组装一个可用的 TripService（全部依赖均为内存夹具） */
    public static com.metrosafepath.service.TripService tripService(int transferBufferMin,
                                                                   String... serviceIds) {
        return new com.metrosafepath.service.TripService(
                stopMapper(),
                routeMapper(),
                tripMapper(),
                stopTimeMapper(),
                transferMapper(transferBufferMin),
                tripFeatureMapper(),
                calendarService(serviceIds.length == 0 ? new String[]{"DAILY"} : serviceIds),
                classifyService(),
                new com.metrosafepath.service.TransferTimeService(transferMapper(transferBufferMin),
                        stopMapper()),
                directExecutor());
    }

    // ---------------------------------------------------------------- 真实站名表（AI 意图解析用）

    /**
     * 以 {@code test/resources/ai/stations.txt} 的真实路网站名（366 个去重站名）构造 StopMapper。
     *
     * 意图解析的难点在于站名识别，只有喂真实站名才能暴露"站名互相包含""站名被普通词截断"
     * 一类的匹配缺陷；因此 AI 层的评测不使用上面那 9 个单字假站名。
     */
    public static StopMapper stationVocabMapper() {
        List<Stop> all = new ArrayList<>();
        try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(
                FakeNetwork.class.getResourceAsStream("/ai/stations.txt"),
                java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            int i = 0;
            while ((line = br.readLine()) != null) {
                String name = line.trim();
                if (name.isEmpty()) {
                    continue;
                }
                Stop s = new Stop();
                s.setStopId("V" + (i++));
                s.setStopName(name);
                s.setLineId("vocab");
                s.setParentStation(name);
                all.add(s);
            }
        } catch (Exception e) {
            throw new IllegalStateException("无法读取测试站名表 /ai/stations.txt", e);
        }
        StopMapper m = mock(StopMapper.class);
        when(m.findAll()).thenReturn(all);
        when(m.findByStopName(anyString())).thenAnswer(inv -> {
            String name = inv.getArgument(0);
            List<Stop> out = new ArrayList<>();
            for (Stop s : all) {
                if (s.getStopName().equals(name)) {
                    out.add(s);
                }
            }
            return out;
        });
        when(m.countUniqueStations()).thenReturn(all.size());
        return m;
    }
}
