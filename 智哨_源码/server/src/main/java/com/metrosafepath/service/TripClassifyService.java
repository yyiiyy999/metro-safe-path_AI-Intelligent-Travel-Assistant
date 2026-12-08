package com.metrosafepath.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.metrosafepath.mapper.StopTimeMapper;
import com.metrosafepath.mapper.TripFeatureMapper;
import com.metrosafepath.mapper.TripMapper;
import com.metrosafepath.mapper.TripPredictionMapper;
import com.metrosafepath.model.entity.StopTime;
import com.metrosafepath.model.entity.Trip;
import com.metrosafepath.model.entity.TripFeature;
import com.metrosafepath.model.entity.TripPrediction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import java.io.InputStream;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 非载客车次识别服务（模型在线推理）
 *
 * 两级取用策略：
 *   1. 优先读 trip_predictions 表（由 ml/predict.py 批量推理后经数据管线入库），
 *      一次全表载入内存后按 trip_id 命中，避免逐车次查询造成 N+1；
 *   2. 表中无记录时，用常驻内存的随机森林做在线推理——
 *      模型以 JSON 树结构加载，Java 无需任何第三方推理依赖，逐树可审计。
 *
 * 模型不可用时**不做过滤**并显式标记，宁可少过滤也不误删有效末班车；
 * 此时仍由列车级停靠序列校验承担主要防护。
 *
 * 注意：本服务只消费"模型输出"（trip_predictions / 在线推理），
 * 绝不读取 trips.is_service 这一监督标签——否则即为用答案做题。
 */
@Service
public class TripClassifyService {

    private static final Logger log = LoggerFactory.getLogger(TripClassifyService.class);
    /** 决策树叶子节点标记，与 ml/train.py 导出的 JSON 约定一致 */
    private static final int LEAF = -2;

    /** 单棵决策树：扁平化节点数组，便于快速遍历 */
    private static final class Tree {
        final int[] feature;
        final double[] threshold;
        final int[] left;
        final int[] right;
        final double[] value;

        Tree(int[] feature, double[] threshold, int[] left, int[] right, double[] value) {
            this.feature = feature;
            this.threshold = threshold;
            this.left = left;
            this.right = right;
            this.value = value;
        }
    }

    /** 已加载的随机森林模型 */
    public static final class ForestModel {
        public String modelVersion = "unavailable";
        public String algorithm = "-";
        public String featureVersion = "-";
        public int nEstimators;
        public int maxDepth;
        public double threshold = 0.5;
        public List<String> featureNames = new ArrayList<>();
        public List<Tree> trees = new ArrayList<>();
        public JsonNode metrics;
        public JsonNode importance;

        public boolean isReady() {
            return !trees.isEmpty();
        }
    }

    private final FeatureExtractor featureExtractor;
    private final TripFeatureMapper tripFeatureMapper;
    private final TripPredictionMapper tripPredictionMapper;
    private final TripMapper tripMapper;
    private final StopTimeMapper stopTimeMapper;
    private final ResourceLoader resourceLoader;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${metro.model.path:classpath:model/model.json}")
    private String modelPath;

    /** 判定工作点：把评测报告推荐的阈值固化后随模型一起发布 */
    @Value("${metro.model.operating-point:classpath:model/operating_point.json}")
    private String operatingPointPath;

    private volatile ForestModel model = new ForestModel();
    /** 批量预测结果缓存：null 表示尚未加载 */
    private volatile Map<String, TripPrediction> predictionCache;
    /** 工作点说明（阈值来源、该阈值下的指标） */
    private volatile Map<String, Object> operatingPoint = new LinkedHashMap<>();

    public TripClassifyService(FeatureExtractor featureExtractor,
                               TripFeatureMapper tripFeatureMapper,
                               TripPredictionMapper tripPredictionMapper,
                               TripMapper tripMapper,
                               StopTimeMapper stopTimeMapper,
                               ResourceLoader resourceLoader) {
        this.featureExtractor = featureExtractor;
        this.tripFeatureMapper = tripFeatureMapper;
        this.tripPredictionMapper = tripPredictionMapper;
        this.tripMapper = tripMapper;
        this.stopTimeMapper = stopTimeMapper;
        this.resourceLoader = resourceLoader;
    }

    // ------------------------------------------------------------ 模型加载

    /** 加载模型；失败时保持不可用状态并记录原因，不影响服务启动 */
    @PostConstruct
    public Map<String, Object> reload() {
        Map<String, Object> r = new LinkedHashMap<>();
        try {
            Resource res = resourceLoader.getResource(modelPath);
            if (!res.exists()) {
                model = new ForestModel();
                r.put("loaded", false);
                r.put("reason", "模型文件不存在：" + modelPath
                        + "，请先运行 python ml/run_ml.py（其产物会同步到服务资源目录）");
                log.warn("模型文件不存在：{}", modelPath);
                return r;
            }
            try (InputStream in = res.getInputStream()) {
                JsonNode root = objectMapper.readTree(in);
                ForestModel m = new ForestModel();
                m.modelVersion = root.path("model_version").asText("unknown");
                m.algorithm = root.path("algorithm").asText("-");
                m.featureVersion = root.path("feature_version").asText("-");
                m.nEstimators = root.path("n_estimators").asInt(0);
                m.maxDepth = root.path("max_depth").asInt(0);
                m.threshold = root.path("threshold").asDouble(0.5);
                for (JsonNode n : root.path("feature_names")) {
                    m.featureNames.add(n.asText());
                }
                m.metrics = root.path("metrics");
                m.importance = root.path("feature_importance");

                for (JsonNode t : root.path("trees")) {
                    m.trees.add(new Tree(
                            toIntArray(t.path("feature")),
                            toDoubleArray(t.path("threshold")),
                            toIntArray(t.path("left")),
                            toIntArray(t.path("right")),
                            toDoubleArray(t.path("value"))));
                }
                // 特征顺序必须与 Java 侧一致，否则推理结果无意义——加载即校验
                if (!m.featureNames.isEmpty()
                        && !m.featureNames.equals(FeatureExtractor.FEATURE_NAMES)) {
                    throw new IllegalStateException(
                            "模型特征顺序与服务端不一致。模型：" + m.featureNames
                                    + "，服务端：" + FeatureExtractor.FEATURE_NAMES);
                }
                model = m;
                r.put("loaded", true);
                r.put("modelVersion", m.modelVersion);
                r.put("trees", m.trees.size());
                r.put("path", modelPath);
                log.info("模型加载成功：{}（{} 棵决策树）", m.modelVersion, m.trees.size());
            }
            r.put("operatingPoint", loadOperatingPoint());
        } catch (Exception e) {
            model = new ForestModel();
            r.put("loaded", false);
            r.put("reason", e.getMessage());
            log.error("模型加载失败：{}", e.getMessage());
        }
        return r;
    }

    /**
     * 载入判定工作点。
     *
     * 模型参数（树结构）由训练决定，判定阈值由业务代价决定（漏检代价高于误报），
     * 二者分离存放。此处把工作点叠加到模型上，确保"报告里写的阈值"就是"线上用的阈值"。
     */
    private Map<String, Object> loadOperatingPoint() {
        Map<String, Object> r = new LinkedHashMap<>();
        try {
            Resource res = resourceLoader.getResource(operatingPointPath);
            if (!res.exists()) {
                r.put("loaded", false);
                r.put("reason", "未找到工作点文件：" + operatingPointPath + "，沿用模型自带阈值");
                r.put("threshold", model.threshold);
                operatingPoint = r;
                return r;
            }
            try (InputStream in = res.getInputStream()) {
                JsonNode root = objectMapper.readTree(in);
                double th = root.path("recommended_threshold").asDouble(model.threshold);
                model.threshold = th;
                r.put("loaded", true);
                r.put("threshold", th);
                r.put("rationale", root.path("rationale").asText(""));
                r.put("metricsAtThreshold", objectMapper.convertValue(
                        root.path("metrics_at_threshold"), Map.class));
                r.put("riskLevelRule", objectMapper.convertValue(
                        root.path("risk_level_rule"), Map.class));
                operatingPoint = r;
                log.info("判定工作点已应用：阈值 {}", th);
            }
        } catch (Exception e) {
            r.put("loaded", false);
            r.put("reason", e.getMessage());
            r.put("threshold", model.threshold);
            operatingPoint = r;
            log.warn("工作点加载失败：{}", e.getMessage());
        }
        return r;
    }

    private static int[] toIntArray(JsonNode n) {
        int[] a = new int[n.size()];
        for (int i = 0; i < a.length; i++) {
            a[i] = n.get(i).asInt();
        }
        return a;
    }

    private static double[] toDoubleArray(JsonNode n) {
        double[] a = new double[n.size()];
        for (int i = 0; i < a.length; i++) {
            a[i] = n.get(i).asDouble();
        }
        return a;
    }

    // ------------------------------------------------------------ 推理

    public ForestModel model() {
        return model;
    }

    public boolean isReady() {
        return model.isReady();
    }

    public double threshold() {
        return model.threshold;
    }

    /** 遍历全部决策树取叶节点概率均值 */
    public double infer(double[] x) {
        ForestModel m = model;
        if (!m.isReady()) {
            return -1;
        }
        double sum = 0;
        for (Tree t : m.trees) {
            int node = 0;
            int guard = 0;
            while (t.feature[node] != LEAF && guard++ < 100000) {
                node = (x[t.feature[node]] <= t.threshold[node]) ? t.left[node] : t.right[node];
            }
            sum += t.value[node];
        }
        return sum / m.trees.size();
    }

    /** 批量预测结果（一次全表载入，按 trip_id 命中） */
    public Map<String, TripPrediction> predictionMap() {
        Map<String, TripPrediction> m = predictionCache;
        if (m == null) {
            synchronized (this) {
                m = predictionCache;
                if (m == null) {
                    Map<String, TripPrediction> loaded = new HashMap<>();
                    for (TripPrediction p : tripPredictionMapper.findAll()) {
                        loaded.put(p.getTripId(), p);
                    }
                    predictionCache = loaded;
                    m = loaded;
                }
            }
        }
        return m;
    }

    /** 数据管线重跑后调用，使批量预测缓存失效 */
    public void invalidatePredictions() {
        predictionCache = null;
    }

    /**
     * 取车次的载客概率：优先用批量预测结果，缺失时做在线推理。
     *
     * @return 载客概率；-1 表示模型不可用且无批量结果
     */
    public double serviceProbability(String routeId, Trip trip, List<StopTime> sts) {
        TripPrediction p = predictionMap().get(trip.getTripId());
        if (p != null && p.getServiceProb() != null) {
            return p.getServiceProb().doubleValue();
        }
        if (!model.isReady()) {
            return -1;
        }
        return infer(featureExtractor.extract(routeId, trip, sts));
    }

    // ---------------- 轻量路径：只读批量预测表，不做在线推理 ----------------

    /** 批量预测的载客概率；无记录返回 null */
    public Double probabilityByBatch(String tripId) {
        TripPrediction p = predictionMap().get(tripId);
        return (p == null || p.getServiceProb() == null) ? null : p.getServiceProb().doubleValue();
    }

    /** 批量预测的结论：1=载客 0=非载客；无记录返回 -1（表示未知，调用方决定是否放行） */
    public int classifyByBatch(String tripId) {
        TripPrediction p = predictionMap().get(tripId);
        if (p == null || p.getIsServicePred() == null) {
            return -1;
        }
        return p.getIsServicePred();
    }

    /** 批量预测的风险等级；无记录返回 UNKNOWN */
    public String riskLevelByBatch(String tripId) {
        TripPrediction p = predictionMap().get(tripId);
        if (p == null || p.getRiskLevel() == null) {
            return "UNKNOWN";
        }
        return p.getRiskLevel();
    }

    /** 模型判定：1=载客 0=非载客；模型不可用返回 1（不过滤，宁可少过滤也不误删） */
    public int classify(String routeId, Trip trip, List<StopTime> sts) {
        double p = serviceProbability(routeId, trip, sts);
        if (p < 0) {
            return 1;
        }
        return p >= model.threshold ? 1 : 0;
    }

    /** 风险等级：与 ml/predict.py 的约定保持一致 */
    public String riskLevel(double prob) {
        if (prob < 0) {
            return "UNKNOWN";
        }
        if (prob < 0.10) {
            return "HIGH";
        }
        if (prob < model.threshold) {
            return "MEDIUM";
        }
        return "LOW";
    }

    // ------------------------------------------------------------ 诊断接口

    /** 模型信息（供 /api/model/info） */
    public Map<String, Object> info() {
        ForestModel m = model;
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("available", m.isReady());
        r.put("modelVersion", m.modelVersion);
        r.put("algorithm", m.algorithm);
        r.put("featureVersion", m.featureVersion);
        r.put("nEstimators", m.nEstimators);
        r.put("maxDepth", m.maxDepth);
        r.put("threshold", m.threshold);
        r.put("featureNames", m.featureNames);
        r.put("modelPath", modelPath);
        r.put("operatingPoint", operatingPoint);
        if (m.metrics != null && !m.metrics.isMissingNode()) {
            r.put("testMetrics", objectMapper.convertValue(m.metrics, Map.class));
        }
        if (m.importance != null && !m.importance.isMissingNode()) {
            r.put("featureImportance", objectMapper.convertValue(m.importance, List.class));
        }
        r.put("batchPredictionCount", tripPredictionMapper.count());
        r.put("predictedNonServiceCount", tripPredictionMapper.countByPrediction(0));
        r.put("featureRowCount", tripFeatureMapper.count());
        return r;
    }

    /**
     * 一致性自检：把 Java 复算的 13 维特征与 Python 产出的 trip_features 表逐条比对。
     *
     * 两侧公式或顺序一旦不一致，在线推理结果即失真，因此这是模型可上线的先决条件。
     * 浮点字段按量级给容差（Python 侧 round 到 3-4 位小数），整数/布尔字段要求严格相等。
     */
    public Map<String, Object> selfTest(int limit) {
        List<TripFeature> rows = tripFeatureMapper.findAll();
        List<String> names = FeatureExtractor.FEATURE_NAMES;
        // 与 Python 侧 round 精度匹配的容差
        double[] tol = {0, 1e-4, 1e-4, 0, 0, 0, 1e-3, 1e-3, 0, 0, 0, 0, 0};

        int checked = 0, matched = 0;
        List<String> mismatches = new ArrayList<>();
        List<Map<String, Object>> worst = new ArrayList<>();

        for (TripFeature f : rows) {
            if (checked >= limit) {
                break;
            }
            Trip t = tripMapper.findById(f.getTripId());
            if (t == null) {
                continue;
            }
            List<StopTime> sts = stopTimeMapper.findByTripId(t.getTripId());
            if (sts.isEmpty()) {
                continue;
            }
            double[] actual = featureExtractor.extract(t.getRouteId(), t, sts);
            double[] expected = {
                    n(f.getStopCount()), d(f.getPathCoverage()), d(f.getTerminusPosRatio()),
                    n(f.getReachesTerminus()), n(f.getDepMin()), n(f.getSpanMin()),
                    d(f.getAvgInterval()), d(f.getIntervalStd()), n(f.getMaxInterval()),
                    n(f.getIrregularCount()), n(f.getIsOvernight()), n(f.getDirectionId()),
                    n(f.getIsBranch())};
            checked++;

            double maxDiff = 0;
            int badField = -1;
            for (int i = 0; i < expected.length; i++) {
                double diff = Math.abs(actual[i] - expected[i]);
                if (diff > tol[i] && diff > maxDiff) {
                    maxDiff = diff;
                    badField = i;
                }
            }
            if (badField < 0) {
                matched++;
            } else if (mismatches.size() < 20) {
                mismatches.add(String.format("%s.%s Java=%s Python=%s",
                        f.getTripId(), names.get(badField),
                        fmt(actual[badField]), fmt(expected[badField])));
                Map<String, Object> w = new LinkedHashMap<>();
                w.put("tripId", f.getTripId());
                w.put("field", names.get(badField));
                w.put("java", actual[badField]);
                w.put("python", expected[badField]);
                worst.add(w);
            }
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("checked", checked);
        r.put("matched", matched);
        r.put("mismatchCount", checked - matched);
        r.put("consistent", checked > 0 && matched == checked);
        r.put("featureNames", names);
        r.put("pythonRows", rows.size());
        r.put("note", "Java 侧 FeatureExtractor 与 Python 侧 ml/features.py 使用同一特征顺序与公式；"
                + "本接口逐条比对 trip_features 表，一致即说明在线推理与训练同源。");
        r.put("mismatches", mismatches);
        r.put("worstCases", worst);
        return r;
    }

    private static double n(Integer v) {
        return v == null ? 0.0 : v;
    }

    private static double d(BigDecimal b) {
        return b == null ? 0.0 : b.doubleValue();
    }

    private static String fmt(double v) {
        return String.format("%.5f", v);
    }
}
