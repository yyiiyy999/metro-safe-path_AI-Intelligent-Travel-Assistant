package com.metrosafepath.service;

import com.metrosafepath.mapper.StopMapper;
import com.metrosafepath.model.entity.Stop;
import com.metrosafepath.model.entity.StopTime;
import com.metrosafepath.model.entity.Trip;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 车次特征复算（Java 侧）
 *
 * 与 Python 侧 ml/features.py 的 FEATURE_NAMES 顺序、计算公式严格一致，
 * 使模型能够脱离 Python 环境在服务端直接做在线推理。
 * 两侧是否一致由 TripClassifyService#selfTest 与 Python 产物逐条比对来验证。
 *
 * 全部特征均可由时刻表本身观测得到，不含终点站文案等标签泄漏字段。
 */
@Service
public class FeatureExtractor {

    /** 模型输入特征顺序，必须与 ml/features.py 的 FEATURE_NAMES 完全一致 */
    public static final List<String> FEATURE_NAMES = List.of(
            "stop_count", "path_coverage", "terminus_pos_ratio", "reaches_terminus",
            "dep_min", "span_min", "avg_interval", "interval_std", "max_interval",
            "irregular_count", "is_overnight", "direction_id", "is_branch");

    public static final String FEATURE_VERSION = "v1";

    /** 与 ml/features.py 的 IRREGULAR_THRESHOLD 一致 */
    private static final double IRREGULAR_THRESHOLD = 12.0;
    /** 与 ml/features.py 的 OVERNIGHT_FROM 一致 */
    private static final int OVERNIGHT_FROM = 23 * 60;

    /** 线路元信息：站名到站序索引、站点总数、正规终点站集合、主线站集合 */
    public static final class LineMeta {
        final Map<String, Integer> index = new LinkedHashMap<>();
        final Set<String> terminals = new HashSet<>();
        final Set<String> mainStations = new HashSet<>();
        int stationCount;
    }

    private final StopMapper stopMapper;
    private volatile Map<String, LineMeta> lineCache = new HashMap<>();

    public FeatureExtractor(StopMapper stopMapper) {
        this.stopMapper = stopMapper;
    }

    /** 线路元信息（按线路缓存，站点拓扑变更后调用 invalidate 重建） */
    public LineMeta metaOf(String routeId) {
        LineMeta m = lineCache.get(routeId);
        if (m != null) {
            return m;
        }
        synchronized (this) {
            m = lineCache.get(routeId);
            if (m != null) {
                return m;
            }
            m = buildMeta(routeId);
            Map<String, LineMeta> copy = new HashMap<>(lineCache);
            copy.put(routeId, m);
            lineCache = copy;
            return m;
        }
    }

    public void invalidate() {
        lineCache = new HashMap<>();
    }

    private LineMeta buildMeta(String routeId) {
        LineMeta m = new LineMeta();
        List<Stop> stops = stopMapper.findByLine(routeId);
        int maxMainSeq = 0;
        List<Stop> branchStops = new ArrayList<>();
        for (Stop s : stops) {
            if (s.getSeq() != null && s.getSeq() >= 100) {
                branchStops.add(s);
            } else {
                maxMainSeq = Math.max(maxMainSeq, s.getSeq() == null ? 0 : s.getSeq());
                m.mainStations.add(s.getStopName());
            }
        }
        // 索引：主线按其站序从 0 起，支线专有站接在主线之后
        for (Stop s : stops) {
            int idx;
            if (s.getSeq() != null && s.getSeq() >= 100) {
                idx = maxMainSeq + (s.getSeq() - 100);
            } else {
                idx = s.getSeq() == null ? 0 : s.getSeq() - 1;
            }
            m.index.put(s.getStopName(), idx);
            if (s.getIsTerminal() != null && s.getIsTerminal() == 1) {
                m.terminals.add(s.getStopName());
            }
        }
        m.stationCount = Math.max(1, stops.size());
        return m;
    }

    /**
     * 复算一个车次的 13 维特征。
     *
     * @param routeId 线路 ID
     * @param trip    车次
     * @param sts     该车次按站序排列的停靠时刻
     */
    public double[] extract(String routeId, Trip trip, List<StopTime> sts) {
        LineMeta meta = metaOf(routeId);
        int n = sts.size();

        List<Double> intervals = new ArrayList<>();
        for (int i = 0; i + 1 < n; i++) {
            Integer a = sts.get(i).getArrMin();
            Integer b = sts.get(i + 1).getArrMin();
            if (a == null || b == null) {
                continue;
            }
            intervals.add((double) (b - a));
        }

        double sum = 0, max = 0;
        for (double v : intervals) {
            sum += v;
            max = Math.max(max, v);
        }
        double avg = intervals.isEmpty() ? 0.0 : sum / intervals.size();
        double std = 0.0;
        if (intervals.size() > 1) {
            double acc = 0;
            for (double v : intervals) {
                acc += (v - avg) * (v - avg);
            }
            std = Math.sqrt(acc / intervals.size());     // 总体标准差，与 numpy/pstdev 一致
        }
        int irregular = 0;
        for (double v : intervals) {
            if (v > IRREGULAR_THRESHOLD) {
                irregular++;
            }
        }

        String lastStop = n == 0 ? "" : sts.get(n - 1).getStopName();
        Integer lastPosObj = meta.index.get(lastStop);
        int lastPos = lastPosObj == null ? 0 : lastPosObj;
        double terminusRatio = lastPos / (double) Math.max(1, meta.index.size() - 1);

        int dep = trip.getDepMin() == null ? 0 : trip.getDepMin();
        int end = n == 0 ? dep : (sts.get(n - 1).getArrMin() == null ? dep : sts.get(n - 1).getArrMin());
        int directionId = trip.getDirectionId() == null ? 0 : trip.getDirectionId();

        return new double[]{
                n,
                round(n / (double) meta.stationCount, 4),
                round(terminusRatio, 4),
                meta.terminals.contains(lastStop) ? 1 : 0,
                dep,
                end - dep,
                round(avg, 3),
                round(std, 3),
                max,
                irregular,
                dep >= OVERNIGHT_FROM ? 1 : 0,
                directionId,
                meta.mainStations.contains(lastStop) ? 0 : 1,
        };
    }

    private static double round(double v, int scale) {
        double f = Math.pow(10, scale);
        return Math.round(v * f) / f;
    }
}
