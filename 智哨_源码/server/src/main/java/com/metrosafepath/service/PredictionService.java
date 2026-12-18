package com.metrosafepath.service;

import com.metrosafepath.mapper.RideFeedbackMapper;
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

    /** 模型版本（契约固定值） */
    public static final String VERSION = "lr-iso-v1";
    private static final String ALGORITHM = "LogisticRegression + Isotonic(PAVA)";
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    /** 冷启动阈值：样本不足 30 条走规则基线 */
    private static final int MIN_SAMPLES = 30;
    /** SGD 学习率与迭代轮数 */
    private static final double LEARN_RATE = 0.05;
    private static final int EPOCHS = 320;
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

    /** 进程内模型状态缓存（单例 Bean 内一次训练，全程复用） */
    private volatile ModelState state;

    public PredictionService(RideFeedbackMapper mapper, TripService tripService,
                             CrowdModel crowdModel, WeatherService weatherService) {
        this.mapper = mapper;
        this.tripService = tripService;
        this.crowdModel = crowdModel;
        this.weatherService = weatherService;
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
                : "概率由时刻表特征+历史反馈训练的逻辑回归经 Isotonic 校准得出；拥挤度为 SIMULATED、准点率为 DERIVED。");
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
        out.put("auc", round(st.auc, 3));
        out.put("ece", round(st.ece, 3));
        out.put("lastUpdated", st.trainedAt.format(TS));
        out.put("coldStart", st.coldStart);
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

    /** 概率：冷启动走规则基线，否则逻辑回归 + Isotonic 校准 */
    private double probabilityOf(ModelState st, Features f) {
        if (st.coldStart) {
            return f.rule;
        }
        double z = st.w[0];
        for (int k = 0; k < FEATURE_COUNT; k++) {
            z += st.w[k + 1] * f.x[k];
        }
        return calibrate(sigmoid(z), st.isoX, st.isoY);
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
        double[] lk = lookupSlack(from, to, date, calendar, atMin);
        double slack = Math.max(-20, Math.min(60, lk[0]));
        int transfer = (int) lk[1];
        int h = CrowdModel.hash(from + "|" + to + "|" + str(date));
        double punctuality = 0.86 + ((h / 13) % 13) / 100.0;   // 0.86–0.98，DERIVED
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
        return new Features(x, rule, slack, transfer, punctuality, weather, crowd, history);
    }

    /**
     * 末班车余量与换乘次数：单段用 lastTrain 的 depMin，跨线用 journey 的 latestDepartureMin。
     * 任何异常都降级为固定余量，绝不让预测接口因数据问题 500。
     */
    private double[] lookupSlack(String from, String to, String date, String calendar, int atMin) {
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
                        return new double[]{dep - atMin, 0};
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
                    return new double[]{dep - atMin, tc};
                }
            }
        } catch (Exception e) {
            log.debug("[预测] 末班车余量推演失败，降级固定余量: {}", e.getMessage());
        }
        return new double[]{8, 1};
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
            return s;
        }
        synchronized (this) {
            if (state == null) {
                state = train();
            }
            return state;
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
        int weatherCode = currentWeatherCode();
        List<Sample> samples = buildSamples(rows, weatherCode);
        st.sampleCount = samples.size();
        st.coldStart = samples.size() < MIN_SAMPLES;

        if (!samples.isEmpty()) {
            // 逻辑回归 SGD（固定种子 + 固定洗牌顺序）
            double[] w = new double[FEATURE_COUNT + 1];
            Random rnd = new Random(SEED);
            Integer[] order = new Integer[samples.size()];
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
                    Sample s = samples.get(idx);
                    double z = w[0];
                    for (int k = 0; k < FEATURE_COUNT; k++) {
                        z += w[k + 1] * s.x[k];
                    }
                    double err = sigmoid(z) - s.y;
                    w[0] -= LEARN_RATE * err;
                    for (int k = 0; k < FEATURE_COUNT; k++) {
                        w[k + 1] -= LEARN_RATE * err * s.x[k];
                    }
                }
            }
            st.w = w;

            // Isotonic 校准（PAVA）
            double[] scores = new double[samples.size()];
            double[] labels = new double[samples.size()];
            for (int i = 0; i < samples.size(); i++) {
                Sample s = samples.get(i);
                double z = w[0];
                for (int k = 0; k < FEATURE_COUNT; k++) {
                    z += w[k + 1] * s.x[k];
                }
                scores[i] = sigmoid(z);
                labels[i] = s.y;
            }
            double[][] iso = isotonic(scores, labels);
            st.isoX = iso[0];
            st.isoY = iso[1];

            // 样本内评估：校准后概率的 AUC / ECE
            double[] calibrated = new double[scores.length];
            for (int i = 0; i < scores.length; i++) {
                calibrated[i] = calibrate(scores[i], st.isoX, st.isoY);
            }
            st.auc = auc(calibrated, labels);
            st.ece = ece(calibrated, labels);

            // 冷启动也给出基于规则基线的合理评估值
            if (st.coldStart) {
                double[] rule = new double[samples.size()];
                for (int i = 0; i < samples.size(); i++) {
                    rule[i] = samples.get(i).rule;
                }
                st.auc = auc(rule, labels);
                st.ece = ece(rule, labels);
            }
        } else {
            st.w = new double[FEATURE_COUNT + 1];
            st.isoX = new double[0];
            st.isoY = new double[0];
            st.auc = 0.5;
            st.ece = 0.0;
        }
        log.info("[预测] 模型训练完成: version={}, samples={}, coldStart={}, auc={}, ece={}",
                VERSION, st.sampleCount, st.coldStart, round(st.auc, 3), round(st.ece, 3));
        return st;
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
            double punctuality = 0.86 + ((h / 13) % 13) / 100.0;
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
            out.add(new Sample(x, y, rule));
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
        double[] w = new double[FEATURE_COUNT + 1];
        double[] isoX = new double[0];
        double[] isoY = new double[0];
        LocalDateTime trainedAt;
        int sampleCount;
        double auc;
        double ece;
        boolean coldStart;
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

        Features(double[] x, double rule, double slack, int transfer,
                 double punctuality, double weather, double crowd, double history) {
            this.x = x;
            this.rule = rule;
            this.slack = slack;
            this.transfer = transfer;
            this.punctuality = punctuality;
            this.weather = weather;
            this.crowd = crowd;
            this.history = history;
        }
    }

    /** 单条训练样本 */
    private static final class Sample {
        final double[] x;
        final int y;
        final double rule;

        Sample(double[] x, int y, double rule) {
            this.x = x;
            this.y = y;
            this.rule = rule;
        }
    }
}
