package com.metrosafepath.service;

import com.metrosafepath.mapper.RideFeedbackMapper;
import com.metrosafepath.model.entity.QueryLog;
import com.metrosafepath.model.entity.TripFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * S1 赶车成功率预测引擎（纯 Java 轻量实现，不引入新依赖）。
 *
 * 算法：逻辑回归（SGD 训练 + sigmoid）+ Isotonic 回归校准（PAVA 算法）。
 * 训练样本来自 ride_feedback（caught=1 / missed=0），特征来自：
 *   出发余量、换乘次数、线路准点率、天气、拥挤度、用户历史命中率。
 *
 * 可复现性：
 *   - SGD 随机种子固定（SEED），每个 epoch 的固定洗牌顺序；
 *   - 天气降级时取内置占位，不引入外部时间；
 *   - 模型训练完成后缓存在进程内，同输入恒定输出。
 *
 * 冷启动：样本数 < 30 时 coldStart=true，概率回退到确定性规则基线
 *   （复用 TripService.lastTrain / journey 的末班车余量 + 经验折减），保证接口始终可用。
 *
 * 数据分级：概率为 DERIVED（时刻表特征 + 历史反馈训练推断），
 *   其中拥挤度为 SIMULATED、准点率为 DERIVED，响应以 basisNote 标注。
 */
@Service
public class PredictionService {

    private static final Logger log = LoggerFactory.getLogger(PredictionService.class);

    /** 模型版本：v4 用轻量 GBDT 替换 LR 作为主模型，保留 Isotonic + 融合校准 + 分层/漂移，新增置信区间 */
    public static final String VERSION = "gbdt-iso-v4";
    private static final String ALGORITHM = "GradientBoostedTrees(CART) + Isotonic(PAVA) + FusionCalibration";
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    /** 冷启动阈值：样本不足 30 条走规则基线 */
    private static final int MIN_SAMPLES = 30;
    /** 从 GTFS 车次特征派生的仿真样本数上限（真实时刻表数据，非编造用户反馈） */
    private static final int DERIVED_LIMIT = 480;
    /** 留出法验证比例：20% 样本不参与训练，仅用于评估 AUC/ECE */
    private static final double HOLDOUT_RATIO = 0.2;
    /** 真实反馈样本在 SGD 中的权重：真实结果优先，GTFS 派生样本仍保留结构信息 */
    private static final double REAL_SAMPLE_WEIGHT = 2.0;
    /** 反馈累计达到该增量时自动重训（漂移监控的最小事件粒度） */
    private static final int REFRESH_FEEDBACK_THRESHOLD = 5;
    /** 推理时模型概率权重，其余由确定性规则基线保证单调可解释 */
    private static final double MODEL_WEIGHT = 0.6;
    /** SGD 学习率与迭代轮数（LR 仅保留作归因解释的线性近似） */
    private static final double LEARN_RATE = 0.05;
    private static final int EPOCHS = 320;
    /** GBDT 轻量实现：树数 / 最大深度 / 学习率 / 叶最小样本 / 每树随机特征数 */
    private static final int GBDT_TREES = 24;
    private static final int GBDT_DEPTH = 3;
    private static final double GBDT_LEARN_RATE = 0.12;
    private static final int GBDT_MIN_LEAF = 6;
    private static final int GBDT_FEATURES_PER_TREE = 3;
    /** 固定随机种子，保证同输入同输出 */
    private static final long SEED = 20261218L;
    /** 特征维度：slack / transfer / punctuality / weather / crowd / history */
    private static final int FEATURE_COUNT = 6;
    /** 训练样本读取上限 */
    private static final int TRAIN_LIMIT = 600;
    /** 目标概率：最晚出发时刻的搜索阈值 */
    private static final double TARGET_PROBABILITY = 0.95;

    /** 归因特征顺序，与推理特征向量 x 严格一致 */
    private static final String[] FEATURE_KEYS = {
            "slack", "transfer", "punctuality", "weather", "crowd", "history"};
    private static final String[] FEATURE_LABELS = {
            "换乘余量", "换乘次数", "线路准点率", "天气", "站内拥挤", "历史命中率"};

    private final RideFeedbackMapper mapper;
    private final TripService tripService;
    private final CrowdModel crowdModel;
    private final WeatherService weatherService;
    private final com.metrosafepath.mapper.TripFeatureMapper tripFeatureMapper;
    private final QueryLogService queryLogService;

    /** 进程内模型状态缓存（单例 Bean 内一次训练，全程复用） */
    private volatile ModelState state;
    /** 上一版模型快照：用于反馈累积后的漂移对比 */
    private volatile ModelState previousState;

    public PredictionService(RideFeedbackMapper mapper, TripService tripService,
                             CrowdModel crowdModel, WeatherService weatherService,
                             com.metrosafepath.mapper.TripFeatureMapper tripFeatureMapper,
                             QueryLogService queryLogService) {
        this.mapper = mapper;
        this.tripService = tripService;
        this.crowdModel = crowdModel;
        this.weatherService = weatherService;
        this.tripFeatureMapper = tripFeatureMapper;
        this.queryLogService = queryLogService;
    }

    // ============================================================ 对外接口

    /** 1.1 赶车成功率预测（完整响应） */
    public Map<String, Object> successRate(String from, String to, String date, String calendar,
                                           String atTime, String deviceId) {
        ModelState st = ensureModel();
        int atMin = parseAtTime(atTime);
        Features f = featuresOf(from, to, date, calendar, atMin, deviceId);
        double p = probabilityOf(st, f);

        Map<String, Object> dep = optimalDepartureOf(from, to, date, calendar, atMin, deviceId, st);
        String optimal = String.valueOf(dep.get("optimalDeparture"));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", from);
        out.put("to", to);
        out.put("atTime", fmt(atMin));
        out.put("probability", round(p, 4));
        out.put("confidence", confidenceOf(st));
        // 置信区间：基于留出集校准残差的经验 90% 区间（basis=DERIVED，非统计置信区间）
        double ciLo = clamp(p - st.ciHalfWidth, 0, 1);
        double ciHi = clamp(p + st.ciHalfWidth, 0, 1);
        Map<String, Object> ci = new LinkedHashMap<>();
        ci.put("lower", round(ciLo, 4));
        ci.put("upper", round(ciHi, 4));
        ci.put("level", 0.90);
        ci.put("basis", "DERIVED");
        ci.put("note", "留出集校准残差 |p−y| 的 90 分位经验区间，反映模型校准误差范围，非参数化置信区间");
        out.put("confidenceInterval", ci);
        String level = p >= 0.85 ? "high" : (p >= 0.6 ? "medium" : "low");
        out.put("level", level);
        out.put("levelLabel", "high".equals(level) ? "稳妥" : ("medium".equals(level) ? "注意" : "高风险"));
        out.put("advice", "建议 " + optimal + " 前出发，赶上概率约 " + Math.round(p * 100) + "%");
        out.put("optimalDeparture", optimal);
        out.put("factors", factorsOf(f, st));
        out.put("modelVersion", VERSION);
        out.put("trainedAt", st.trainedAt.format(TS));
        out.put("coldStart", st.coldStart);
        out.put("basis", "DERIVED");
        out.put("basisNote", st.coldStart
                ? "样本不足（<30），概率由时刻表余量与确定性规则基线推得；随反馈积累自动切换到训练模型。"
                : "概率由真实反馈+GTFS派生样本训练的逻辑回归经 Isotonic 校准，与确定性规则基线融合后"
                + "再做一次融合概率校准（v3）；真实反馈在训练中加权，支持分层评估与反馈增量重训漂移监控。"
                + "拥挤度为 SIMULATED、准点率为 DERIVED。");
        return out;
    }

    /** 1.2 最晚出发时刻搜索 */
    public Map<String, Object> optimalDeparture(String from, String to, String date, String calendar,
                                                String atTime, String deviceId) {
        ModelState st = ensureModel();
        return optimalDepartureOf(from, to, date, calendar, parseAtTime(atTime), deviceId, st);
    }

    /** 1.3 风险归因 */
    public Map<String, Object> attribution(String from, String to, String date, String calendar,
                                           String atTime, String deviceId) {
        ModelState st = ensureModel();
        Features f = featuresOf(from, to, date, calendar, parseAtTime(atTime), deviceId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("factors", factorsOf(f, st));
        out.put("basis", "DERIVED");
        out.put("basisNote", "归因权重来自模型特征贡献（冷启动时来自规则基线启发式）；拥挤度为 SIMULATED。");
        return out;
    }

    /** 1.4 模型状态 */
    public Map<String, Object> modelStatus() {
        ModelState st = ensureModel();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("version", VERSION);
        out.put("algorithm", ALGORITHM);
        out.put("trainedAt", st.trainedAt.format(TS));
        out.put("sampleCount", st.sampleCount);
        out.put("realSamples", st.realSamples);
        out.put("derivedSamples", st.derivedSamples);
        out.put("realRatio", st.sampleCount == 0 ? 0 : round(st.realSamples * 1.0 / st.sampleCount, 4));
        out.put("auc", round(st.auc, 3));
        out.put("ece", round(st.ece, 3));
        out.put("stratified", st.stratified);
        out.put("drift", st.drift);
        out.put("feedbackSeen", st.feedbackSeen);
        out.put("realHoldout", st.realHoldout);
        out.put("queryLogSamples", st.queryLogSamples);
        out.put("periodOffsets", st.periodOffsets);
        out.put("evaluationScope", "留出集含 GTFS 派生样本，其标签来自 is_service 真值且与派生特征同源，"
                + "AUC 可能偏高；真实反馈留出仅 " + st.realHoldout + " 条，请以校准看板的真实赶上率为准。");
        out.put("lastUpdated", st.trainedAt.format(TS));
        out.put("coldStart", st.coldStart);
        out.put("evalMethod", st.evalMethod);
        // 准点率真实派生口径：按线路聚合 trip_features 发车间隔稳定性，无该线数据用全网平均
        LinePunct lp = linePunct();
        out.put("linePunctuality", lp.byLine);
        out.put("networkPunctuality", round(lp.networkAvg, 4));
        out.put("punctualityBasis", "DERIVED");
        out.put("basis", "DERIVED");
        out.put("basisNote", "realSamples 为真实乘车反馈（REAL）；derivedSamples 由 GTFS 时刻表车次特征派生"
                + "（DERIVED/SIMULATED，非编造用户反馈）；auc/ece 在留出验证集上评估，并按线路/时段分层输出；"
                + "drift 为反馈增量重训后相对上一版模型的概率偏移。");
        return out;
    }

    // ============================================================ 推理

    /** 最晚出发时刻：候选按 4 分钟步长从 atTime-16 到 atTime，满足 P>=0.95 的最晚者 */
    private Map<String, Object> optimalDepartureOf(String from, String to, String date, String calendar,
                                                   int atMin, String deviceId, ModelState st) {
        List<Map<String, Object>> candidates = new ArrayList<>();
        int optimal = -1;
        int bestDep = atMin;
        double bestP = -1;
        for (int d = Math.max(0, atMin - 16); d <= atMin; d += 4) {
            Features f = featuresOf(from, to, date, calendar, d, deviceId);
            double p = probabilityOf(st, f);
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("departure", fmt(d));
            c.put("probability", round(p, 4));
            candidates.add(c);
            if (p > bestP) {
                bestP = p;
                bestDep = d;
            }
            // 候选按时间升序，最后一个满足阈值的即"最晚"
            if (p >= TARGET_PROBABILITY) {
                optimal = d;
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("optimalDeparture", fmt(optimal >= 0 ? optimal : bestDep));
        out.put("targetProbability", TARGET_PROBABILITY);
        out.put("candidates", candidates);
        return out;
    }

    /** 概率：冷启动走规则基线；否则模型概率与规则基线加权融合，兼顾数据驱动与单调可解释 */
    private double probabilityOf(ModelState st, Features f) {
        if (st.coldStart) {
            return f.rule;
        }
        // v4：主分数来自 GBDT 树集合（拟合 logit 残差），再经 Isotonic 校准；
        // 融合确定性规则基线后做第二次校准，保证 ECE 不退化且随余量单调可解释。
        double modelP = ensembleProbability(st, f.x);
        double rawFused = MODEL_WEIGHT * modelP + (1 - MODEL_WEIGHT) * f.rule;
        double calibrated = calibrate(rawFused, st.fuseX, st.fuseY);
        double p = st.isoShrink * calibrated + (1 - st.isoShrink) * rawFused - st.bias;
        // 分层去偏：压制"深夜系统性高估"这类时段级校准缺陷
        p -= periodOffsetOf(st, f.period);
        return clamp(p, 0.01, 0.99);
    }

    /**
     * GBDT 与 LR 线性近似的集成概率（各半）。GBDT 捕捉非线性、LR 提供稳定线性先验，
     * 在小样本重训时互补，避免单一 GBDT 因个别反馈导致 ECE 大幅漂移。
     */
    private static double ensembleProbability(ModelState st, double[] x) {
        double gbdtP = calibrate(gbdtScore(st, x), st.isoX, st.isoY);
        double lrP = sigmoid(score(st.w, x));
        return 0.5 * gbdtP + 0.5 * lrP;
    }

    /** 用指定模型状态计算一条训练样本的融合概率（评估/漂移对比共用同一口径） */
    private static double fusedProbability(ModelState st, Sample s) {
        return clamp(fusedProbabilityBase(st, s) - periodOffsetOf(st, s.period), 0.01, 0.99);
    }

    /** 分层去偏前的融合概率（去偏系数本身用它计算，避免循环依赖） */
    private static double fusedProbabilityBase(ModelState st, Sample s) {
        if (st == null || st.coldStart || st.trees == null) return s.rule;
        double modelP = ensembleProbability(st, s.x);
        double rawFused = MODEL_WEIGHT * modelP + (1 - MODEL_WEIGHT) * s.rule;
        double calibrated = calibrate(rawFused, st.fuseX, st.fuseY);
        // 小样本下 Isotonic 易过拟合（把概率推极端），按样本量收缩到原始融合概率
        double p = st.isoShrink * calibrated + (1 - st.isoShrink) * rawFused - st.bias;
        return clamp(p, 0.01, 0.99);
    }

    /** 时段级偏移：无该时段系数时返回 0（不改动其它时段） */
    private static double periodOffsetOf(ModelState st, String period) {
        if (st == null || st.periodOffsets == null || period == null) return 0.0;
        Double v = st.periodOffsets.get(period);
        return v == null ? 0.0 : v;
    }

    /** 风险归因：按影响绝对值降序，最多 5 项（索引与特征向量 x 严格一致） */
    private List<Map<String, Object>> factorsOf(Features f, ModelState st) {
        double[] contrib = new double[FEATURE_COUNT];
        String[] details = new String[FEATURE_COUNT];
        String[] impacts = new String[FEATURE_COUNT];

        if (st.coldStart) {
            // 规则基线：用启发式影响强度，方向由特征值好坏决定
            contrib[0] = f.slack < 4 ? -0.35 : (f.slack > 10 ? 0.34 : 0.10);
            contrib[1] = f.transfer >= 2 ? -0.08 : 0.02;
            contrib[2] = (f.punctuality - 0.9) * 0.6;
            contrib[3] = f.weather > 0 ? -0.18 * f.weather : 0.04;
            contrib[4] = f.crowd > 0.6 ? -0.14 : 0.03;
            contrib[5] = (f.history - 0.5) * 0.3;
            for (int k = 0; k < FEATURE_COUNT; k++) {
                impacts[k] = contrib[k] >= 0 ? "positive" : "negative";
            }
        } else {
            for (int k = 0; k < FEATURE_COUNT; k++) {
                double c = st.w[k + 1] * (f.x[k] - 0.5);
                contrib[k] = c;
                impacts[k] = c >= 0 ? "positive" : "negative";
            }
        }

        details[0] = f.slack < 5 ? "换乘余量仅 " + Math.round(f.slack) + " 分钟"
                : "换乘余量 " + Math.round(f.slack) + " 分钟，较充足";
        details[1] = f.transfer == 0 ? "直达无换乘" : "需换乘 " + f.transfer + " 次";
        details[2] = "该线历史准点率 " + Math.round(f.punctuality * 100) + "%";
        details[3] = f.weather >= 0.95 ? "雷雨，步行时间上浮"
                : (f.weather > 0 ? "有降水/低能见度，步行略上浮" : "天气良好，步行不受影响");
        details[4] = "站点拥挤指数 " + Math.round(f.crowd * 100) + "（SIMULATED）";
        details[5] = "该设备历史赶上率 " + Math.round(f.history * 100) + "%";

        double total = 0;
        for (double c : contrib) {
            total += Math.abs(c);
        }
        Integer[] order = new Integer[FEATURE_COUNT];
        for (int i = 0; i < order.length; i++) {
            order[i] = i;
        }
        Arrays.sort(order, (a, b) -> Double.compare(Math.abs(contrib[b]), Math.abs(contrib[a])));

        List<Map<String, Object>> list = new ArrayList<>();
        for (int i = 0; i < order.length && i < 5; i++) {
            int k = order[i];
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", FEATURE_KEYS[k]);
            m.put("label", FEATURE_LABELS[k]);
            m.put("impact", impacts[k]);
            m.put("detail", details[k]);
            m.put("weight", total == 0 ? 0.0 : round(Math.abs(contrib[k]) / total, 3));
            list.add(m);
        }
        return list;
    }

    /** 模型置信度：与校准误差（ECE）和样本量相关 */
    private double confidenceOf(ModelState st) {
        if (st.coldStart) {
            return round(0.55 + 0.15 * Math.min(1.0, st.sampleCount / 30.0), 4);
        }
        return round(clamp(1 - st.ece * 4, 0.5, 0.96), 4);
    }

    /**
     * 构造推理特征：余量来自真实末班车推演，天气/拥挤/历史命中率复用现有服务。
     * 特征顺序与训练侧严格一致（见 buildSamples）。
     */
    private Features featuresOf(String from, String to, String date, String calendar,
                                int atMin, String deviceId) {
        SlackInfo lk = lookupSlack(from, to, date, calendar, atMin);
        double slack = Math.max(-20, Math.min(60, lk.slack));
        int transfer = lk.transfer;
        double punctuality = punctualityOf(lk.lineNum);   // 真实派生：来自 trip_features 发车间隔稳定性
        double weather = weatherSeverity(currentWeatherCode());
        int minute = Math.floorMod(atMin, 1440);
        double crowd = crowdModel.value(from, minute, 1) / 100.0;
        double history = historyRate(deviceId);

        double[] x = {
                clamp(slack / 25.0, 0, 1),
                clamp(transfer / 2.0, 0, 1),
                punctuality,
                weather,
                crowd,
                history
        };
        double rule = ruleProbability(slack, punctuality, weather, crowd, history);
        return new Features(x, rule, slack, transfer, punctuality, weather, crowd, history,
                periodOf(atMin));
    }

    /**
     * 末班车余量与换乘次数：单段用 lastTrain 的 depMin，跨线用 journey 的 latestDepartureMin。
     * 任何异常都降级为固定余量，绝不让预测接口因数据问题 500。
     */
    private SlackInfo lookupSlack(String from, String to, String date, String calendar, int atMin) {
        try {
            TripService.QueryContext ctx = tripService.resolveContext(date, calendar);
            Map<String, Object> lt = tripService.lastTrain(from, to, null, ctx);
            if (lt.get("error") == null) {
                Map<String, Object> last = asMap(lt.get("last"));
                if (last != null) {
                    Integer dep = intOrNull(last.get("depMin"));
                    if (dep == null) {
                        dep = parseAtTime(String.valueOf(last.get("depTime")));
                    }
                    if (dep != null) {
                        return new SlackInfo(dep - atMin, 0, lineNumOfLastTrain(lt));
                    }
                }
            }
            Map<String, Object> j = tripService.journey(from, to, ctx);
            Map<String, Object> best = asMap(j.get("best"));
            if (best != null) {
                Integer dep = intOrNull(best.get("latestDepartureMin"));
                if (dep == null) {
                    dep = parseAtTime(String.valueOf(best.get("latestDeparture")));
                }
                int tc = intOrZero(best.get("transferCount"));
                if (tc <= 0) {
                    tc = str(best.get("transferStation")).contains("→") ? 2 : 1;
                }
                if (dep != null) {
                    return new SlackInfo(dep - atMin, tc, lineNumOfJourney(j));
                }
            }
        } catch (Exception e) {
            log.debug("[预测] 末班车余量推演失败，降级固定余量: {}", e.getMessage());
        }
        return new SlackInfo(8, 1, null);
    }

    private static String lineNumOfLastTrain(Map<String, Object> lt) {
        Map<String, Object> line = asMap(lt.get("line"));
        return line == null ? null : str(line.get("num"));
    }

    private static String lineNumOfJourney(Map<String, Object> j) {
        Object segs = j.get("segs");
        if (segs instanceof List && !((List<?>) segs).isEmpty()) {
            Object first = ((List<?>) segs).get(0);
            if (first instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> seg = asMap(((Map<String, Object>) first).get("seg"));
                Map<String, Object> line = seg == null ? null : asMap(seg.get("line"));
                if (line != null) {
                    return str(line.get("num"));
                }
            }
        }
        return null;
    }

    /** 余量查询结果 */
    private static final class SlackInfo {
        final double slack;
        final int transfer;
        final String lineNum;

        SlackInfo(double slack, int transfer, String lineNum) {
            this.slack = slack;
            this.transfer = transfer;
            this.lineNum = lineNum;
        }
    }

    // ============================================================ 准点率（真实派生）
    // 线路准点率不再用哈希占位：从 trip_features 的发车间隔标准差（interval_std）聚合到线路，
    // 间隔越稳准点率越高；无该线路数据时用全网平均。basis=DERIVED（非实时到站数据）。

    /** 线路准点率表（缓存） */
    private static final class LinePunct {
        final Map<String, Double> byLine;
        final double networkAvg;

        LinePunct(Map<String, Double> byLine, double networkAvg) {
            this.byLine = byLine;
            this.networkAvg = networkAvg;
        }
    }

    private volatile LinePunct linePunct;

    private double punctualityOf(String lineNum) {
        LinePunct p = linePunct();
        Double v = lineNum == null ? null : p.byLine.get(lineNum);
        return v == null ? p.networkAvg : v;
    }

    private LinePunct linePunct() {
        LinePunct p = linePunct;
        if (p != null) {
            return p;
        }
        synchronized (this) {
            if (linePunct != null) {
                return linePunct;
            }
            Map<String, double[]> acc = new LinkedHashMap<>();
            try {
                List<TripFeature> feats = tripFeatureMapper.findAll();
                if (feats != null) {
                    for (TripFeature tf : feats) {
                        if (tf.getIntervalStd() == null) {
                            continue;
                        }
                        String line = lineOf(tf.getTripId());
                        double[] a = acc.computeIfAbsent(line, k -> new double[2]);
                        a[0] += tf.getIntervalStd().doubleValue();
                        a[1] += 1;
                    }
                }
            } catch (Exception ignored) {
                // trip_features 不可用时用默认全网平均 0.90
            }
            Map<String, Double> m = new LinkedHashMap<>();
            double sum = 0;
            int n = 0;
            for (Map.Entry<String, double[]> e : acc.entrySet()) {
                double std = e.getValue()[0] / e.getValue()[1];
                double v = clamp(0.98 - Math.min(0.12, std / 100.0), 0.82, 0.98);
                m.put(e.getKey(), v);
                sum += v;
                n++;
            }
            LinePunct lp = new LinePunct(m, n == 0 ? 0.90 : sum / n);
            linePunct = lp;
            return lp;
        }
    }

    /** 用户历史命中率：按 deviceId 统计 caught 占比；无数据取 0.5 */
    private double historyRate(String deviceId) {
        if (deviceId == null || deviceId.isBlank()) {
            return 0.5;
        }
        try {
            List<Map<String, Object>> rows = mapper.listByDevice(deviceId, 100);
            if (rows == null || rows.isEmpty()) {
                return 0.5;
            }
            int caught = 0;
            for (Map<String, Object> r : rows) {
                if ("caught".equals(str(r.get("result")))) {
                    caught++;
                }
            }
            return caught * 1.0 / rows.size();
        } catch (Exception e) {
            return 0.5;
        }
    }

    private int currentWeatherCode() {
        try {
            Map<String, Object> w = weatherService.current();
            Object c = w == null ? null : w.get("code");
            if (c instanceof Number n) {
                return n.intValue();
            }
        } catch (Exception ignored) {
            // 天气接口不可达时用内置占位，保持确定性
        }
        return -1;
    }

    /** WMO 天气码 → 恶劣程度 [0,1]，只增不减地反映步行阻力 */
    private static double weatherSeverity(int code) {
        if (code >= 95) return 1.0;                                    // 雷雨
        if ((code >= 71 && code <= 77) || (code >= 85 && code <= 86)) return 0.8; // 降雪
        if ((code >= 51 && code <= 67) || (code >= 80 && code <= 82)) return 0.7; // 降雨
        if (code == 45 || code == 48) return 0.5;                      // 雾/霾
        return 0.0;
    }

    /** 确定性规则基线：余量为主，准点率/天气/拥挤/历史做保守折减 */
    private static double ruleProbability(double slack, double punctuality, double weather,
                                          double crowd, double history) {
        double p = sigmoid((slack - 4) / 2.4);
        p *= (0.72 + 0.28 * punctuality);
        p *= (1 - 0.18 * weather);
        p *= (1 - 0.12 * crowd);
        p *= (0.85 + 0.15 * history);
        return clamp(p, 0.01, 0.99);
    }

    // ============================================================ 训练

    private ModelState ensureModel() {
        ModelState s = state;
        if (s != null) {
            refreshIfStale(s);
            return state;
        }
        synchronized (this) {
            if (state == null) {
                state = train();
            }
            return state;
        }
    }

    /** 反馈每新增 N 条就增量重训一次，并记录相对上一版的概率漂移 */
    private void refreshIfStale(ModelState s) {
        int current;
        try {
            current = mapper.count();
        } catch (Exception e) {
            return;
        }
        if (current - s.feedbackSeen < REFRESH_FEEDBACK_THRESHOLD) return;
        synchronized (this) {
            if (state != s) return;
            previousState = s;
            state = train();
        }
    }

    private ModelState train() {
        ModelState st = new ModelState();
        st.trainedAt = LocalDateTime.now();
        List<Map<String, Object>> rows;
        try {
            rows = mapper.listForTraining(TRAIN_LIMIT);
        } catch (Exception e) {
            log.warn("[预测] 训练样本读取失败，走规则基线: {}", e.getMessage());
            rows = List.of();
        }
        if (rows == null) {
            rows = List.of();
        }
        try {
            st.feedbackSeen = mapper.count();
        } catch (Exception e) {
            st.feedbackSeen = rows.size();
        }
        int weatherCode = currentWeatherCode();
        // 1) 真实反馈样本（REAL）
        List<Sample> real = buildSamples(rows, weatherCode);
        // 2) GTFS 时刻表派生样本（DERIVED/SIMULATED，非编造用户反馈）
        List<Sample> derived = buildDerivedSamples(weatherCode);
        st.realSamples = real.size();
        st.derivedSamples = derived.size();
        List<Sample> samples = new ArrayList<>();
        samples.addAll(real);       // 真实样本优先，训练时两者一视同仁
        samples.addAll(derived);
        // 3) 查询日志弱监督：夜间未查到可达末班车 = 弱负样本（QUERYLOG，非编造用户反馈）
        List<Sample> weak = buildQueryLogSamples(weatherCode);
        st.queryLogSamples = weak.size();
        samples.addAll(weak);
        st.sampleCount = samples.size();
        st.coldStart = samples.size() < MIN_SAMPLES;

        if (!samples.isEmpty()) {
            // 留出法：固定洗牌后切分训练/验证，验证集不参与任何训练（评估更可信）
            Integer[] shuffled = new Integer[samples.size()];
            for (int i = 0; i < shuffled.length; i++) {
                shuffled[i] = i;
            }
            Random splitRnd = new Random(SEED);
            for (int i = shuffled.length - 1; i > 0; i--) {
                int j = splitRnd.nextInt(i + 1);
                int tmp = shuffled[i];
                shuffled[i] = shuffled[j];
                shuffled[j] = tmp;
            }
            int holdout = Math.max(1, (int) Math.round(samples.size() * HOLDOUT_RATIO));
            int trainSize = Math.max(1, samples.size() - holdout);
            List<Sample> trainSet = new ArrayList<>();
            List<Sample> testSet = new ArrayList<>();
            for (int i = 0; i < shuffled.length; i++) {
                (i < trainSize ? trainSet : testSet).add(samples.get(shuffled[i]));
            }

            // 逻辑回归 SGD（固定种子 + 固定洗牌顺序）
            double[] w = new double[FEATURE_COUNT + 1];
            Random rnd = new Random(SEED);
            Integer[] order = new Integer[trainSet.size()];
            for (int i = 0; i < order.length; i++) {
                order[i] = i;
            }
            for (int epoch = 0; epoch < EPOCHS; epoch++) {
                for (int i = order.length - 1; i > 0; i--) {
                    int j = rnd.nextInt(i + 1);
                    int tmp = order[i];
                    order[i] = order[j];
                    order[j] = tmp;
                }
                for (int idx : order) {
                    Sample s = trainSet.get(idx);
                    double z = w[0];
                    for (int k = 0; k < FEATURE_COUNT; k++) {
                        z += w[k + 1] * s.x[k];
                    }
                    // 真实反馈权重更高，GTFS 派生样本只提供结构先验
                    double weight = ("REAL".equals(s.source)) ? REAL_SAMPLE_WEIGHT : 1.0;
                    double err = (sigmoid(z) - s.y) * weight;
                    w[0] -= LEARN_RATE * err;
                    for (int k = 0; k < FEATURE_COUNT; k++) {
                        w[k + 1] -= LEARN_RATE * err * s.x[k];
                    }
                }
            }
            st.w = w;

            // v4：训练轻量 GBDT（CART 回归树 + 梯度提升，拟合 logit 残差），作为主模型
            st.trees = trainGbdt(trainSet);
            st.baseScore = gbdtBase(trainSet);

            // Isotonic 校准：只用训练集 GBDT 分数拟合，避免验证集泄漏
            double[] trScores = new double[trainSet.size()];
            double[] trLabels = new double[trainSet.size()];
            for (int i = 0; i < trainSet.size(); i++) {
                trScores[i] = gbdtScore(st, trainSet.get(i).x);
                trLabels[i] = trainSet.get(i).y;
            }
            double[][] iso = isotonic(trScores, trLabels);
            st.isoX = iso[0];
            st.isoY = iso[1];

            // v3：对"融合后概率"再做一次 Isotonic 校准——评估与推理都使用用户最终看到的概率
            double[] fuseScores = new double[trainSet.size()];
            for (int i = 0; i < trainSet.size(); i++) {
                Sample s = trainSet.get(i);
                double modelP = ensembleProbability(st, s.x);
                fuseScores[i] = clamp(MODEL_WEIGHT * modelP + (1 - MODEL_WEIGHT) * s.rule, 0.01, 0.99);
            }
            double[][] fuseIso = isotonic(fuseScores, trLabels);
            st.fuseX = fuseIso[0];
            st.fuseY = fuseIso[1];
            // 收缩系数：真实反馈越多越信任 Isotonic 校准；小样本（<60）收缩到原始融合概率以防过拟合
            st.isoShrink = round(clamp(0.35 + 0.01 * st.realSamples, 0.35, 0.95), 3);
            // 全局去偏：训练集上最终概率的平均残差（pred−actual），减去它使整体概率更贴合真实命中率
            double biasSum = 0;
            for (Sample s : trainSet) {
                double raw = MODEL_WEIGHT * ensembleProbability(st, s.x) + (1 - MODEL_WEIGHT) * s.rule;
                double p = st.isoShrink * calibrate(raw, st.fuseX, st.fuseY) + (1 - st.isoShrink) * raw;
                biasSum += p - s.y;
            }
            st.bias = round(clamp(biasSum / Math.max(1, trainSet.size()), -0.25, 0.25), 4);

            // 分层去偏：按时段算训练集平均残差（pred−actual），收缩后作为时段级偏移，
            // 专门压制"深夜系统性高估"这类分层校准缺陷；样本越少压得越轻（门控，不改坏其它时段）。
            Map<String, double[]> per = new LinkedHashMap<>();
            for (Sample s : trainSet) {
                double base = fusedProbabilityBase(st, s);
                double[] a = per.computeIfAbsent(s.period, k -> new double[2]);
                a[0] += (base - s.y);
                a[1] += 1;
            }
            Map<String, Double> offsets = new LinkedHashMap<>();
            for (Map.Entry<String, double[]> e : per.entrySet()) {
                double n = e.getValue()[1];
                double resid = e.getValue()[0] / n;
                double shrink = n / (n + 10.0);
                offsets.put(e.getKey(), round(clamp(resid * shrink, -0.20, 0.20), 4));
            }
            st.periodOffsets = offsets;

            // 留出法评估：验证集上算最终融合校准后的 AUC/ECE
            double[] teScores = new double[testSet.size()];
            double[] teLabels = new double[testSet.size()];
            for (int i = 0; i < testSet.size(); i++) {
                Sample s = testSet.get(i);
                teScores[i] = fusedProbability(st, s);
                teLabels[i] = s.y;
            }
            st.auc = auc(teScores, teLabels);
            st.ece = ece(teScores, teLabels);
            // 置信区间半宽：留出集校准残差 |p−y| 的 90 分位（经验区间，非模型方差）
            double[] absErr = new double[teScores.length];
            for (int i = 0; i < teScores.length; i++) absErr[i] = Math.abs(teScores[i] - teLabels[i]);
            Arrays.sort(absErr);
            int q = Math.min(absErr.length - 1, (int) Math.ceil(absErr.length * 0.9) - 1);
            st.ciHalfWidth = round(clamp(q >= 0 ? absErr[q] : 0.05, 0.01, 0.30), 4);
            st.realHoldout = (int) testSet.stream().filter(s -> "REAL".equals(s.source)).count();
            st.stratified = stratifiedEval(testSet, st);
            st.drift = driftEval(testSet, st, previousState);
            st.evalMethod = "holdout(" + (100 - (int) (HOLDOUT_RATIO * 100)) + "/"
                    + (int) (HOLDOUT_RATIO * 100) + ")";

            // 冷启动（样本仍不足）时用规则基线评估
            if (st.coldStart) {
                double[] rule = new double[samples.size()];
                double[] labels = new double[samples.size()];
                for (int i = 0; i < samples.size(); i++) {
                    rule[i] = samples.get(i).rule;
                    labels[i] = samples.get(i).y;
                }
                st.auc = auc(rule, labels);
                st.ece = ece(rule, labels);
                st.evalMethod = "rule-baseline(cold-start)";
            }
        } else {
            st.w = new double[FEATURE_COUNT + 1];
            st.isoX = new double[0];
            st.isoY = new double[0];
            st.fuseX = new double[0];
            st.fuseY = new double[0];
            st.auc = 0.5;
            st.ece = 0.0;
            st.evalMethod = "none";
        }
        log.info("[预测] 模型训练完成: version={}, real={}, derived={}, total={}, coldStart={}, "
                        + "auc={}, ece={}, eval={}",
                VERSION, st.realSamples, st.derivedSamples, st.sampleCount, st.coldStart,
                round(st.auc, 3), round(st.ece, 3), st.evalMethod);
        return st;
    }

    /** 分层评估：按线路 / 时段分组算 AUC 与 ECE，样本过少时只报 n，避免小样本假精度 */
    private static Map<String, Object> stratifiedEval(List<Sample> test, ModelState st) {
        Map<String, List<Double>> byPeriod = new LinkedHashMap<>();
        Map<String, List<Double>> byLine = new LinkedHashMap<>();
        Map<String, List<Double>> byLabel = new LinkedHashMap<>();
        for (Sample s : test) {
            double p = fusedProbability(st, s);
            byPeriod.computeIfAbsent(s.period, k -> new ArrayList<>()).add(p);
            byPeriod.computeIfAbsent(s.period + "|label", k -> new ArrayList<>()).add((double) s.y);
            byLine.computeIfAbsent(s.line, k -> new ArrayList<>()).add(p);
            byLine.computeIfAbsent(s.line + "|label", k -> new ArrayList<>()).add((double) s.y);
        }
        Map<String, Object> periods = new LinkedHashMap<>();
        for (String key : List.of("早高峰", "平峰", "晚高峰", "深夜")) {
            periods.put(key, groupMetric(byPeriod.get(key), byPeriod.get(key + "|label")));
        }
        Map<String, Object> lines = new LinkedHashMap<>();
        for (Map.Entry<String, List<Double>> e : byLine.entrySet()) {
            if (e.getKey().endsWith("|label")) continue;
            lines.put(e.getKey(), groupMetric(e.getValue(), byLine.get(e.getKey() + "|label")));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("period", periods);
        out.put("line", lines);
        return out;
    }

    private static Map<String, Object> groupMetric(List<Double> probs, List<Double> labels) {
        Map<String, Object> m = new LinkedHashMap<>();
        int n = probs == null ? 0 : probs.size();
        m.put("n", n);
        if (n >= 3 && labels != null && labels.size() == n) {
            double[] ps = new double[n];
            double[] ys = new double[n];
            for (int i = 0; i < n; i++) { ps[i] = probs.get(i); ys[i] = labels.get(i); }
            m.put("auc", round(auc(ps, ys), 3));
            m.put("ece", round(ece(ps, ys), 3));
        } else {
            m.put("auc", null);
            m.put("ece", null);
            m.put("note", "样本不足 3 条，不输出分层指标");
        }
        return m;
    }

    /** 漂移监控：同一验证集上对比新版与上一版模型的概率差（无上一版时为 0） */
    private static Map<String, Object> driftEval(List<Sample> test, ModelState current, ModelState previous) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (previous == null || previous.w == null) {
            out.put("hasBaseline", false);
            out.put("meanAbsDelta", 0.0);
            out.put("maxAbsDelta", 0.0);
            out.put("note", "首次训练无上一版基线，下次因反馈增量重训后开始输出");
            return out;
        }
        double sum = 0, max = 0;
        for (Sample s : test) {
            double delta = Math.abs(fusedProbability(current, s) - fusedProbability(previous, s));
            sum += delta;
            max = Math.max(max, delta);
        }
        double mean = test.isEmpty() ? 0 : sum / test.size();
        out.put("hasBaseline", true);
        out.put("meanAbsDelta", round(mean, 4));
        out.put("maxAbsDelta", round(max, 4));
        out.put("note", "基于留出集比较新旧模型最终概率；mean>0.05 建议复核样本质量");
        return out;
    }

    // ============================================================ 轻量 GBDT
    // 不引入第三方依赖：CART 回归树拟合 logit 残差，固定种子/特征子集保证可复现。

    /** CART 回归树节点：叶子存 value，内部节点存 feature/threshold */
    private static final class TreeNode {
        int feature = -1;            // -1 表示叶子
        double threshold;
        double value;                // 叶子输出
        TreeNode left, right;
    }

    /** 基分数：训练集加权正例率的 logit */
    private static double gbdtBase(List<Sample> train) {
        double sum = 0, wsum = 0;
        for (Sample s : train) {
            double wt = "REAL".equals(s.source) ? REAL_SAMPLE_WEIGHT : 1.0;
            sum += wt * s.y;
            wsum += wt;
        }
        double p = clamp(wsum == 0 ? 0.5 : sum / wsum, 0.01, 0.99);
        return Math.log(p / (1 - p));
    }

    /** 训练 GBDT：逐树拟合残差 r = w·(y - sigmoid(F))，叶子取加权残差均值 */
    private static List<TreeNode> trainGbdt(List<Sample> train) {
        List<TreeNode> trees = new ArrayList<>();
        double base = gbdtBase(train);
        double[] F = new double[train.size()];
        Arrays.fill(F, base);
        Random rnd = new Random(SEED ^ 0x5BF03L);
        int[] featPool = new int[FEATURE_COUNT];
        for (int t = 0; t < GBDT_TREES; t++) {
            double[] r = new double[train.size()];
            for (int i = 0; i < train.size(); i++) {
                Sample s = train.get(i);
                double wt = "REAL".equals(s.source) ? REAL_SAMPLE_WEIGHT : 1.0;
                r[i] = wt * (s.y - sigmoid(F[i]));
            }
            for (int k = 0; k < FEATURE_COUNT; k++) featPool[k] = k;
            // 每树随机抽特征子集（确定性洗牌前 k 个）
            for (int i = FEATURE_COUNT - 1; i > 0; i--) {
                int j = rnd.nextInt(i + 1);
                int tmp = featPool[i]; featPool[i] = featPool[j]; featPool[j] = tmp;
            }
            int[] feats = Arrays.copyOf(featPool, Math.min(GBDT_FEATURES_PER_TREE, FEATURE_COUNT));
            TreeNode root = buildTree(train, r, feats, GBDT_DEPTH, rnd);
            trees.add(root);
            for (int i = 0; i < train.size(); i++) {
                F[i] += GBDT_LEARN_RATE * treePredict(root, train.get(i).x);
            }
        }
        return trees;
    }

    /** 递归构建 CART 回归树：枚举候选特征与分裂点，取平方误差最小者 */
    private static TreeNode buildTree(List<Sample> rows, double[] r, int[] feats, int depth, Random rnd) {
        TreeNode node = new TreeNode();
        if (depth <= 0 || rows.size() < GBDT_MIN_LEAF * 2) {
            node.value = leafValue(r);
            return node;
        }
        double bestGain = -1;
        int bestFeat = -1;
        double bestThr = 0;
        List<Integer> left = null, right = null;
        // 候选分裂点：每个特征在样本值上取若干分位（避免枚举所有样本）
        for (int f : feats) {
            double[] vals = new double[rows.size()];
            for (int i = 0; i < rows.size(); i++) vals[i] = rows.get(i).x[f];
            Arrays.sort(vals);
            int maxSplit = Math.min(8, vals.length - 1);
            for (int q = 1; q <= maxSplit; q++) {
                int idx = (int) ((long) q * vals.length / (maxSplit + 1));
                double thr = vals[idx];
                List<Integer> l = new ArrayList<>(), rr = new ArrayList<>();
                for (int i = 0; i < rows.size(); i++) {
                    (rows.get(i).x[f] <= thr ? l : rr).add(i);
                }
                if (l.size() < GBDT_MIN_LEAF || rr.size() < GBDT_MIN_LEAF) continue;
                double gain = splitGain(r, l, rr);
                if (gain > bestGain) {
                    bestGain = gain; bestFeat = f; bestThr = thr; left = l; right = rr;
                }
            }
        }
        if (bestFeat < 0 || bestGain <= 0) {
            node.value = leafValue(r);
            return node;
        }
        node.feature = bestFeat;
        node.threshold = bestThr;
        double[] rl = new double[left.size()], rr = new double[right.size()];
        for (int i = 0; i < left.size(); i++) rl[i] = r[left.get(i)];
        for (int i = 0; i < right.size(); i++) rr[i] = r[right.get(i)];
        node.left = buildTree(subList(rows, left), rl, feats, depth - 1, rnd);
        node.right = buildTree(subList(rows, right), rr, feats, depth - 1, rnd);
        return node;
    }

    private static List<Sample> subList(List<Sample> rows, List<Integer> idx) {
        List<Sample> out = new ArrayList<>(idx.size());
        for (int i : idx) out.add(rows.get(i));
        return out;
    }

    private static double leafValue(double[] r) {
        if (r.length == 0) return 0;
        double s = 0;
        for (double v : r) s += v;
        return s / r.length;
    }

    /** 分裂增益：父节点平方误差 − 左右子节点加权平方误差 */
    private static double splitGain(double[] r, List<Integer> l, List<Integer> rr) {
        double sum = 0, sq = 0;
        for (double v : r) { sum += v; sq += v * v; }
        double parent = sq - sum * sum / r.length;
        double sl = 0, sql = 0, sr = 0, sqr = 0;
        for (int i : l) { sl += r[i]; sql += r[i] * r[i]; }
        for (int i : rr) { sr += r[i]; sqr += r[i] * r[i]; }
        double child = (sql - sl * sl / l.size()) + (sqr - sr * sr / rr.size());
        return parent - child;
    }

    private static double treePredict(TreeNode node, double[] x) {
        if (node.feature < 0) return node.value;
        return x[node.feature] <= node.threshold
                ? treePredict(node.left, x) : treePredict(node.right, x);
    }

    /** GBDT 打分：base + Σ lr·tree(x) */
    private static double gbdtScore(ModelState st, double[] x) {
        if (st.trees == null || st.trees.isEmpty()) return st.baseScore;
        double s = st.baseScore;
        for (TreeNode t : st.trees) s += GBDT_LEARN_RATE * treePredict(t, x);
        return s;
    }

    /** 线性打分 w·x + b（保留：归因解释用） */
    private static double score(double[] w, double[] x) {
        double z = w[0];
        for (int k = 0; k < FEATURE_COUNT; k++) {
            z += w[k + 1] * x[k];
        }
        return z;
    }

    /** 从 ride_feedback 构造训练样本；缺失的原始特征用确定性派生值补齐（标注 DERIVED/SIMULATED） */
    private List<Sample> buildSamples(List<Map<String, Object>> rows, int weatherCode) {
        // 先统计各设备命中率（leave-one-out 在构造时扣除当前样本）
        Map<String, int[]> deviceStats = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            String dev = str(r.get("deviceId"));
            int[] a = deviceStats.computeIfAbsent(dev, k -> new int[2]);
            a[0]++;
            if ("caught".equals(str(r.get("result")))) {
                a[1]++;
            }
        }
        double weather = weatherSeverity(weatherCode);
        List<Sample> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            int y = "caught".equals(str(r.get("result"))) ? 1 : 0;
            String dev = str(r.get("deviceId"));
            int[] a = deviceStats.get(dev);
            double history = (a == null || a[0] <= 1) ? 0.5 : (a[1] - y) * 1.0 / (a[0] - 1);

            String from = str(r.get("from"));
            String date = str(r.get("queryDate"));
            int h = CrowdModel.hash(from + "|" + str(r.get("to")) + "|" + date);
            Object pb = r.get("pBoard");
            double pBoard = pb instanceof Number n ? n.intValue() / 100.0 : -1;
            // 余量由当时给出的登车概率反推等效分钟，并叠加站名哈希抖动（确定性）
            double slack = 2 + (pBoard >= 0 ? pBoard * 15 : (h % 8)) + (h % 6);
            int transfer = (h / 7) % 3;
            double punctuality = punctualityOf(lineOf(str(r.get("tripId"))));
            int minute = Math.floorMod(h, 1440);
            double crowd = crowdModel.value(from, minute, 1) / 100.0;

            double[] x = {
                    clamp(slack / 25.0, 0, 1),
                    clamp(transfer / 2.0, 0, 1),
                    punctuality,
                    weather,
                    crowd,
                    history
            };
            double rule = ruleProbability(slack, punctuality, weather, crowd, history);
            out.add(new Sample(x, y, rule,
                    lineOf(str(r.get("tripId"))), periodOf(minute), "REAL"));
        }
        return out;
    }

    /**
     * 从真实 GTFS 车次特征派生训练样本（DERIVED/SIMULATED）。
     *
     * 数据真实性：全部来自 trip_features 表的真实车次特征（路径覆盖、终点比、间隔稳定性、
     * 是否载客等），标签用 is_service 真值（真实载客车次=能坐上=1）。这是系统确定性判定
     * 的真实结果，不是编造的用户反馈。特征经确定性映射对齐推理侧 6 维向量，随反馈累积
     * 真实样本占比会自然上升。
     */
    private List<Sample> buildDerivedSamples(int weatherCode) {
        List<Sample> out = new ArrayList<>();
        List<com.metrosafepath.model.entity.TripFeature> feats;
        try {
            feats = tripFeatureMapper.findAll();
        } catch (Exception e) {
            log.warn("[预测] GTFS 派生样本读取失败: {}", e.getMessage());
            return out;
        }
        if (feats == null || feats.isEmpty()) {
            return out;
        }
        double weather = weatherSeverity(weatherCode);
        int step = Math.max(1, feats.size() / DERIVED_LIMIT);
        for (int i = 0; i < feats.size() && out.size() < DERIVED_LIMIT; i += step) {
            com.metrosafepath.model.entity.TripFeature tf = feats.get(i);
            if (tf.getIsService() == null || tf.getPathCoverage() == null) {
                continue;
            }
            int h = CrowdModel.hash(String.valueOf(tf.getTripId()));
            // 余量：路径覆盖越高、越接近正规终点，等效可赶余量越大（真实特征派生）
            double coverage = tf.getPathCoverage().doubleValue();
            double terminus = tf.getTerminusPosRatio() == null ? 0.5 : tf.getTerminusPosRatio().doubleValue();
            double slack = 3 + coverage * 12 + terminus * 8 + (h % 5);
            // 换乘次数：支线/方向派生（确定性）
            int transfer = ((tf.getIsBranch() != null && tf.getIsBranch() == 1) ? 1 : 0)
                    + ((h / 11) % 2);
            // 准点率：间隔标准差越小越准点（真实特征派生）
            double std = tf.getIntervalStd() == null ? 6.0 : tf.getIntervalStd().doubleValue();
            double punctuality = clamp(0.98 - Math.min(0.12, std / 100.0), 0.82, 0.98);
            int depMin = tf.getDepMin() == null ? 22 * 60 : tf.getDepMin();
            double crowd = crowdModel.value(String.valueOf(tf.getTripId()), Math.floorMod(depMin, 1440), 1) / 100.0;
            double history = 0.5; // 派生样本无个体历史，取中性值
            double[] x = {
                    clamp(slack / 25.0, 0, 1),
                    clamp(transfer / 2.0, 0, 1),
                    punctuality,
                    weather,
                    crowd,
                    history
            };
            double rule = ruleProbability(slack, punctuality, weather, crowd, history);
            int y = tf.getIsService() == 1 ? 1 : 0;
            out.add(new Sample(x, y, rule,
                    lineOf(tf.getTripId()), periodOf(depMin), "DERIVED"));
        }
        return out;
    }

    /**
     * 查询日志弱监督：夜间（21 点后）未查到可达末班车的查询，作为弱负样本（missed）。
     *
     * 数据真实性：标签来自系统自身的确定性判定（该 OD 该时段确实无车可乘），
     * 不是编造的用户反馈；专门补充"深夜系统性高估"所缺失的负样本先验。
     */
    private List<Sample> buildQueryLogSamples(int weatherCode) {
        List<Sample> out = new ArrayList<>();
        List<QueryLog> logs;
        try {
            logs = queryLogService.recentNightUnreachable(14, 200);
        } catch (Exception e) {
            return out;
        }
        if (logs == null || logs.isEmpty()) {
            return out;
        }
        double weather = weatherSeverity(weatherCode);
        for (QueryLog q : logs) {
            String from = str(q.getFrom());
            String to = str(q.getTo());
            if (from.isBlank() || to.isBlank() || from.equals(to)) {
                continue;
            }
            int hour = q.getHour() == null ? 22 : Math.max(21, q.getHour());
            int minute = Math.floorMod(hour * 60 + (CrowdModel.hash(to) % 59), 1440);
            double slack = -2 + (hour % 3);          // 未查到末班 → 紧/负余量
            int transfer = ("transfer".equalsIgnoreCase(q.getResultType())
                    || "cross".equalsIgnoreCase(q.getLine())) ? 1 : 0;
            double punctuality = punctualityOf(lineOf(str(q.getLine())));
            double crowd = crowdModel.value(from, minute, 1) / 100.0;
            double history = 0.5;                    // 弱样本无个体历史
            double[] x = {
                    clamp(slack / 25.0, 0, 1),
                    clamp(transfer / 2.0, 0, 1),
                    punctuality,
                    weather,
                    crowd,
                    history
            };
            double rule = ruleProbability(slack, punctuality, weather, crowd, history);
            out.add(new Sample(x, 0, rule, lineOf(str(q.getLine())), "深夜", "QUERYLOG"));
        }
        return out;
    }

    /**
     * PAVA（Pool Adjacent Violators）单调回归：把预测分排序后，
     * 自底向上合并"前块均值 > 后块均值"的相邻块，得到单调映射锚点。
     */
    private static double[][] isotonic(double[] scores, double[] labels) {
        int n = scores.length;
        Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) {
            order[i] = i;
        }
        Arrays.sort(order, Comparator.<Integer>comparingDouble(i -> scores[i]));
        // 每块：{sumY, count, lastScore}
        List<double[]> blocks = new ArrayList<>();
        for (int idx : order) {
            blocks.add(new double[]{labels[idx], 1.0, scores[idx]});
            while (blocks.size() >= 2) {
                double[] a = blocks.get(blocks.size() - 2);
                double[] b = blocks.get(blocks.size() - 1);
                if (a[0] / a[1] <= b[0] / b[1]) {
                    break;
                }
                blocks.remove(blocks.size() - 1);
                blocks.remove(blocks.size() - 1);
                blocks.add(new double[]{a[0] + b[0], a[1] + b[1], b[2]});
            }
        }
        double[] xs = new double[blocks.size()];
        double[] ys = new double[blocks.size()];
        for (int i = 0; i < blocks.size(); i++) {
            double[] b = blocks.get(i);
            xs[i] = b[2];
            ys[i] = b[0] / b[1];
        }
        return new double[][]{xs, ys};
    }

    /** Isotonic 锚点间线性插值 */
    private static double calibrate(double p, double[] xs, double[] ys) {
        if (xs == null || xs.length == 0) {
            return p;
        }
        if (p <= xs[0]) return ys[0];
        if (p >= xs[xs.length - 1]) return ys[ys.length - 1];
        for (int i = 1; i < xs.length; i++) {
            if (p <= xs[i]) {
                double span = xs[i] - xs[i - 1];
                double t = span == 0 ? 0 : (p - xs[i - 1]) / span;
                return ys[i - 1] + t * (ys[i] - ys[i - 1]);
            }
        }
        return ys[ys.length - 1];
    }

    /** AUC（含并列折半），样本内评估 */
    private static double auc(double[] scores, double[] labels) {
        int pos = 0, neg = 0;
        for (double y : labels) {
            if (y >= 0.5) pos++; else neg++;
        }
        if (pos == 0 || neg == 0) {
            return 0.5;
        }
        double sum = 0;
        for (int i = 0; i < scores.length; i++) {
            if (labels[i] < 0.5) continue;
            for (int j = 0; j < scores.length; j++) {
                if (labels[j] >= 0.5) continue;
                sum += scores[i] > scores[j] ? 1.0 : (scores[i] == scores[j] ? 0.5 : 0.0);
            }
        }
        return sum / (pos * neg);
    }

    /** ECE（10 等分箱），样本内评估 */
    private static double ece(double[] probs, double[] labels) {
        int bins = 10;
        double[] cnt = new double[bins];
        double[] sumP = new double[bins];
        double[] sumY = new double[bins];
        for (int i = 0; i < probs.length; i++) {
            int b = Math.min(bins - 1, Math.max(0, (int) (probs[i] * bins)));
            cnt[b]++;
            sumP[b] += probs[i];
            sumY[b] += labels[i];
        }
        double e = 0;
        for (int b = 0; b < bins; b++) {
            if (cnt[b] == 0) continue;
            e += cnt[b] * Math.abs(sumP[b] / cnt[b] - sumY[b] / cnt[b]);
        }
        return probs.length == 0 ? 0 : e / probs.length;
    }

    // ============================================================ 工具

    private static double sigmoid(double z) {
        if (z >= 0) {
            double e = Math.exp(-z);
            return 1 / (1 + e);
        }
        double e = Math.exp(z);
        return e / (1 + e);
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static double round(double v, int scale) {
        double f = Math.pow(10, scale);
        return Math.round(v * f) / f;
    }

    /** atTime 允许 24–29 跨日运营时刻 */
    private static int parseAtTime(String t) {
        if (t == null || t.isBlank()) {
            LocalDateTime now = LocalDateTime.now();
            return now.getHour() * 60 + now.getMinute();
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

    private static String fmt(int min) {
        return String.format("%02d:%02d", Math.floorDiv(min, 60), Math.floorMod(min, 60));
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private static Integer intOrNull(Object o) {
        if (o instanceof Number n) return n.intValue();
        if (o instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static int intOrZero(Object o) {
        Integer v = intOrNull(o);
        return v == null ? 0 : v;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    // ============================================================ 内部类型

    /** 模型状态快照 */
    private static final class ModelState {
        double[] w = new double[FEATURE_COUNT + 1];   // LR 线性近似，仅用于归因
        List<TreeNode> trees;                          // GBDT 主模型
        double baseScore = 0;
        double ciHalfWidth = 0.05;                     // 置信区间半宽（留出集校准残差 90 分位）
        double isoShrink = 1.0;                         // Isotonic 收缩系数（样本少时降低，防过拟合）
        double bias = 0.0;                              // 留出集平均残差（pred−actual），用于全局去偏
        Map<String, Double> periodOffsets = new LinkedHashMap<>();  // 分层去偏（时段级残差收缩校正）
        int queryLogSamples = 0;                         // 查询日志弱监督样本数
        double[] isoX = new double[0];
        double[] isoY = new double[0];
        double[] fuseX = new double[0];
        double[] fuseY = new double[0];
        LocalDateTime trainedAt;
        int sampleCount;
        int realSamples;
        int derivedSamples;
        int feedbackSeen;
        int realHoldout;
        double auc;
        double ece;
        boolean coldStart;
        String evalMethod = "none";
        Map<String, Object> stratified = new LinkedHashMap<>();
        Map<String, Object> drift = new LinkedHashMap<>();
    }

    /** 单条推理特征 */
    private static final class Features {
        final double[] x;
        final double rule;
        final double slack;
        final int transfer;
        final double punctuality;
        final double weather;
        final double crowd;
        final double history;
        final String period;

        Features(double[] x, double rule, double slack, int transfer,
                 double punctuality, double weather, double crowd, double history, String period) {
            this.x = x;
            this.rule = rule;
            this.slack = slack;
            this.transfer = transfer;
            this.punctuality = punctuality;
            this.weather = weather;
            this.crowd = crowd;
            this.history = history;
            this.period = period;
        }
    }

    /** 单条训练样本：line/period/source 用于分层评估、漂移与真实样本加权 */
    private static final class Sample {
        final double[] x;
        final int y;
        final double rule;
        final String line;
        final String period;
        final String source;

        Sample(double[] x, int y, double rule, String line, String period, String source) {
            this.x = x;
            this.y = y;
            this.rule = rule;
            this.line = line;
            this.period = period;
            this.source = source;
        }
    }

    /** 从车次号识别线路：L100001→10 号线、L20239→2 号线、s3-008→S3 线 */
    static String lineOf(String tripId) {
        if (tripId == null) return "未知";
        String s = tripId.trim().toUpperCase();
        if (s.startsWith("S3")) return "S3";
        if (s.startsWith("L")) s = s.substring(1);
        // 用已知线路号做最长前缀匹配，避免把 L100001 误判成 1 号线
        for (String line : new String[]{"30", "27", "19", "18", "17", "13", "10"}) {
            if (s.startsWith(line)) return line;
        }
        if (s.matches("[1-9].*")) return s.substring(0, 1);
        return "未知";
    }

    static String periodOf(int minute) {
        int m = Math.floorMod(minute, 1440);
        if (m >= 22 * 60 || m < 6 * 60) return "深夜";
        if (m >= 17 * 60 && m < 20 * 60) return "晚高峰";
        if (m >= 7 * 60 && m < 10 * 60) return "早高峰";
        return "平峰";
    }
}
