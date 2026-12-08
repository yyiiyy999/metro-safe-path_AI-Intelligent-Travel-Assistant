package com.metrosafepath.ai;

import com.metrosafepath.mapper.StopMapper;
import com.metrosafepath.service.TripService;
import com.metrosafepath.model.entity.Stop;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 规则式意图解析（默认实现）。
 *
 * 只做一件事：把口语化提问解析为 {意图, 起终点, 时间约束}。
 * 不解析的（例如"还能赶上吗"）留给下游算法回答——语言理解与可达性判定严格分离。
 *
 * 站名识别采用"最长匹配 + 首现顺序"：路网站名集合一次载入后常驻内存，
 * 因此对 366 个站名的匹配是纯内存操作，单次解析耗时可忽略。
 */
@Component
public class RuleIntentModel implements IntentModel {

    private static final String[] DEFAULT_HINTS = {
            "帮我查末班车", "从XX到XX还能赶上吗", "XX到XX怎么换乘", "哪些是坑人车次"
    };

    /** 坑人车次 / 虚假末班车 */
    private static final String[] KW_TRAP = {
            "坑人", "虚假", "骗", "陷阱", "上不去", "到不了", "坐不上", "误", "区间车", "支线车"};
    /** 换乘 */
    private static final String[] KW_JOURNEY = {
            "换乘", "转线", "换线", "怎么走", "怎么去", "怎么坐", "路线", "路径", "中转"};
    /** 末班车 */
    private static final String[] KW_LAST = {
            "末班", "最后", "还能赶上", "赶得上", "赶不上", "最晚", "几点", "还有车吗", "收车"};
    /**
     * 周报 / 日志统计。
     *
     * 不用泛词"查询"——「帮我查询从 A 到 B 的末班车」会被误判为周报意图；
     * 只用"查询"必须与统计口径共现的词（查询最多 / 夜间查询 / 查询日志 / 热点）。
     */
    private static final String[] KW_REPORT = {
            "周报", "报告", "统计", "分析", "热点", "焦虑", "运营建议", "聚类",
            "日志", "查询最多", "查询排行", "夜间查询", "最多"};
    /** 模型 */
    private static final String[] KW_MODEL = {
            "模型", "准确率", "召回", "精确", "f1", "机器学习", "特征", "随机森林", "xgboost", "算法"};
    /** 帮助 / 寒暄。寒暄也归到这里：面板里用户第一句常是"你好"，不该回"没太理解" */
    private static final String[] KW_HELP = {
            "帮助", "怎么用", "能做什么", "你会什么", "使用说明", "help",
            "你好", "您好", "在吗", "hi", "hello"};

    private static final Pattern P_TIME = Pattern.compile("(\\d{1,2})[:：](\\d{2})");
    private static final Pattern P_HOUR = Pattern.compile("([0-9零一二三四五六七八九十两]{1,3})\\s*[点时]");
    private static final Pattern P_HALF = Pattern.compile("(半|一刻|三刻)");
    private static final Pattern P_TRIP = Pattern.compile("\\b([A-Za-z]{1,3}\\d{3,5})\\b");
    private static final Pattern P_DATE = Pattern.compile("(\\d{4})[-/年](\\d{1,2})[-/月](\\d{1,2})日?");
    private static final Pattern P_MD = Pattern.compile("(\\d{1,2})月(\\d{1,2})[日号]");

    private static final Map<Character, Integer> CN_NUM = new HashMap<>();

    static {
        String digits = "零一二三四五六七八九";
        for (int i = 0; i < digits.length(); i++) {
            CN_NUM.put(digits.charAt(i), i);
        }
        CN_NUM.put('两', 2);
    }

    private final StopMapper stopMapper;
    private volatile List<String> stationNames;

    public RuleIntentModel(StopMapper stopMapper) {
        this.stopMapper = stopMapper;
    }

    /**
     * 站名是否真实存在于路网。
     * 供 AiChatService 对 LLM 解析结果做规则校验：语言模型可能输出
     * 近似但不存在站名（"春熙路地铁站"），不合法就整体回退规则解析。
     */
    public boolean stationExists(String name) {
        String n = TripService.normalizeStation(name);
        if (n == null || n.isBlank()) {
            return false;
        }
        return stations().contains(n);
    }

    @Override
    public String name() {
        return "rule-based-intent-parser";
    }

    private List<String> stations() {
        List<String> s = stationNames;
        if (s == null) {
            synchronized (this) {
                s = stationNames;
                if (s == null) {
                    Set<String> set = new LinkedHashSet<>();
                    for (Stop st : stopMapper.findAll()) {
                        set.add(st.getStopName());
                    }
                    s = new ArrayList<>(set);
                    // 最长匹配优先，避免"天府广场"被"天府"截断
                    s.sort(Comparator.comparingInt(String::length).reversed());
                    stationNames = s;
                }
            }
        }
        return s;
    }

    @Override
    public AiIntent parse(String question) {
        AiIntent it = new AiIntent();
        if (question == null || question.isBlank()) {
            it.kind = AiIntent.Kind.UNKNOWN;
            it.clarify = "请说明出发站与目的站，例如：" + DEFAULT_HINTS[1];
            return it;
        }
        String q = question.trim();
        it.raw = q;

        // ---- 站名（含位置，按首现顺序取前两个）
        List<int[]> hits = new ArrayList<>();          // {pos, nameIndex}
        for (int i = 0; i < stations().size(); i++) {
            String name = stations().get(i);
            int p = q.indexOf(name);
            if (p >= 0) {
                boolean covered = false;
                for (int[] h : hits) {
                    int hs = h[0];
                    int he = hs + stations().get(h[1]).length();
                    if (p >= hs && p + name.length() <= he) {
                        covered = true;
                        break;                          // 已被更长的站名覆盖
                    }
                }
                if (!covered) {
                    hits.add(new int[]{p, i});
                }
            }
        }
        hits.sort(Comparator.comparingInt(h -> h[0]));
        if (!hits.isEmpty()) {
            it.from = stations().get(hits.get(0)[1]);
            it.slots.add("from");
        }
        if (hits.size() >= 2) {
            it.to = stations().get(hits.get(1)[1]);
            it.slots.add("to");
        }

        // ---- 意图
        // 关键词一律在**小写化**后的文本上匹配：模型指标常被写成 "F1""召回率""XGBoost"，
        // 大小写混用是真实提问中的常态，不应因为 "F1" ≠ "f1" 就落到 UNKNOWN。
        String ql = q.toLowerCase();
        AiIntent.Kind kind = AiIntent.Kind.UNKNOWN;
        if (containsAny(ql, KW_REPORT)) {
            kind = AiIntent.Kind.RISK_REPORT;
        } else if (containsAny(ql, KW_MODEL) && !containsAny(ql, KW_LAST)) {
            kind = AiIntent.Kind.MODEL_INFO;
        } else if (containsAny(ql, KW_JOURNEY)) {
            kind = AiIntent.Kind.JOURNEY;
        } else if (containsAny(ql, KW_TRAP)) {
            kind = AiIntent.Kind.TRAP;
        } else if (containsAny(ql, KW_LAST)) {
            kind = AiIntent.Kind.LAST_TRAIN;
        } else if (containsAny(ql, KW_HELP)) {
            kind = AiIntent.Kind.HELP;
        }

        Matcher mt = P_TRIP.matcher(q);
        String tripId = null;
        while (mt.find()) {
            tripId = mt.group(1).toUpperCase();
        }

        if (tripId != null && kind == AiIntent.Kind.UNKNOWN) {
            kind = AiIntent.Kind.TRIP_DETAIL;
            it.tripId = tripId;
            it.slots.add("tripId");
        } else if ((it.from != null && it.to != null) && kind == AiIntent.Kind.UNKNOWN) {
            kind = AiIntent.Kind.LAST_TRAIN;
        }

        // ---- 时间约束
        Integer minDep = parseTime(q);
        if (minDep != null) {
            it.timeMin = minDep;
            it.slots.add("time");
        }

        // ---- 日期 / 日历
        applyDate(q, it);

        it.kind = kind;
        // ---- 时间语境消歧（末班车场景）：
        // "我十点半从春熙路到犀浦还赶得上吗" 的"十点半"，末班车语境下几乎不可能指上午，
        // 但用户没说"晚上"，解析器不该装作没看见歧义。规则：
        //   仅对 06:00–11:59 且句中无任何时段标记的时刻做 +12h（当晚），
        //   00:00–05:59 可能是真实的跨日末班车时段，不动；
        //   出现 早上/上午/凌晨/中午/下午/晚上 等标记时交给 normalizeHour，不重复处理。
        // 实际采用的值与理由一并返回（timeNote），用户能看出系统怎么理解的。
        if (it.timeMin != null && it.timeMin >= 6 * 60 && it.timeMin < 12 * 60
                && (kind == AiIntent.Kind.LAST_TRAIN || kind == AiIntent.Kind.JOURNEY)
                && !hasDaypartMarker(q)) {
            it.timeMin += 12 * 60;
            it.timeNote = "「" + fmtTime(it.timeMin - 12 * 60) + "」在末班车语境下按当晚 "
                    + fmtTime(it.timeMin) + " 理解；如果你指的是白天，请带上「上午」或「下午」再问一次";
        }
        it.confidence = confidence(it);
        if (!it.usable()) {
            if (it.from == null) {
                it.missing.add("from");
            }
            if (it.to == null) {
                it.missing.add("to");
            }
            it.clarify = clarify(it);
        }
        return it;
    }

    private double confidence(AiIntent it) {
        double c = 0.35;
        if (it.from != null) {
            c += 0.15;
        }
        if (it.to != null) {
            c += 0.15;
        }
        if (it.kind != AiIntent.Kind.UNKNOWN) {
            c += 0.2;
        }
        if (it.from != null && it.to != null) {
            c += 0.1;
        }
        if (it.timeMin != null) {
            c += 0.05;
        }
        return Math.min(0.98, c);
    }

    private String clarify(AiIntent it) {
        if (it.kind == AiIntent.Kind.UNKNOWN) {
            return "没太理解你的问题。我可以：查末班车（例：" + DEFAULT_HINTS[1]
                    + "）、算换乘（例：" + DEFAULT_HINTS[2] + "）、"
                    + "盘点坑人车次、生成运营风险周报、说明识别模型的指标。";
        }
        if (it.from == null && it.to == null) {
            // 唯一允许反问的场景：关键槽位全缺时不猜，只问一句
            return "你要从哪个站出发？告诉我出发站和目的站即可，例如：从春熙路到犀浦还赶得上末班车吗？";
        }
        if (it.to == null) {
            return "已识别出发站「" + it.from + "」，请再说明目的站。";
        }
        return "已识别出发站「" + it.from + "」，请再说明目的站。";
    }

    private String suggest() {
        List<String> s = stations();
        return s.isEmpty() ? "天府广场" : s.get(s.size() - 1);
    }

    private String suggest2() {
        List<String> s = stations();
        return s.size() < 2 ? "春熙路" : s.get(s.size() - 2);
    }

    private static boolean hasDaypartMarker(String q) {
        return q.contains("早上") || q.contains("上午") || q.contains("凌晨")
                || q.contains("中午") || q.contains("下午") || q.contains("晚上")
                || q.contains("傍晚") || q.contains("清晨");
    }

    private static String fmtTime(int min) {
        return (min / 60) + String.format(":%02d", min % 60);
    }

    private static boolean containsAny(String q, String[] kws) {
        for (String k : kws) {
            if (q.contains(k)) {
                return true;
            }
        }
        return false;
    }

    /** 解析"不早于几点"的时间约束 */
    private Integer parseTime(String q) {
        Matcher m = P_TIME.matcher(q);
        if (m.find()) {
            int h = Integer.parseInt(m.group(1));
            int mi = Integer.parseInt(m.group(2));
            return normalizeHour(q, h) * 60 + mi;
        }
        Matcher h = P_HOUR.matcher(q);
        if (h.find()) {
            Integer hh = cnOrArabic(h.group(1));
            if (hh == null) {
                return null;
            }
            int hour = normalizeHour(q, hh);
            int minute = 0;
            Matcher half = P_HALF.matcher(q);
            if (half.find()) {
                if ("半".equals(half.group(1))) {
                    minute = 30;
                } else if ("一刻".equals(half.group(1))) {
                    minute = 15;
                } else {
                    minute = 45;
                }
            } else {
                // "22点30" 形式
                Matcher m2 = Pattern.compile("[点时]\\s*(\\d{1,2})").matcher(q);
                if (m2.find()) {
                    minute = Integer.parseInt(m2.group(1));
                }
            }
            return hour * 60 + minute;
        }
        // "23以后" / "10点以后" 已在上面覆盖；单独处理"X点前"
        return null;
    }

    private int normalizeHour(String q, int hour) {
        boolean pm = q.contains("下午") || q.contains("晚上") || q.contains("傍晚") || q.contains("夜");
        boolean am = q.contains("上午") || q.contains("早上") || q.contains("凌晨");
        if (pm && hour < 12) {
            return hour + 12;
        }
        if (am && hour == 12) {
            return 0;
        }
        return hour;
    }

    private Integer cnOrArabic(String s) {
        s = s.trim();
        if (s.matches("\\d{1,3}")) {
            return Integer.parseInt(s);
        }
        if (s.equals("十")) {
            return 10;
        }
        int val = 0;
        int idx = s.indexOf('十');
        if (idx >= 0) {
            Integer tens = idx == 0 ? 1 : CN_NUM.get(s.charAt(0));
            if (tens == null) {
                return null;
            }
            val = tens * 10;
            if (idx + 1 < s.length()) {
                Integer ones = CN_NUM.get(s.charAt(idx + 1));
                if (ones == null) {
                    return null;
                }
                val += ones;
            }
            return val;
        }
        if (s.length() == 1) {
            return CN_NUM.get(s.charAt(0));
        }
        return null;
    }

    private void applyDate(String q, AiIntent it) {
        LocalDate today = LocalDate.now();
        Matcher m = P_DATE.matcher(q);
        if (m.find()) {
            it.date = String.format("%04d-%02d-%02d",
                    Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
            it.slots.add("date");
            return;
        }
        Matcher md = P_MD.matcher(q);
        if (md.find()) {
            it.date = String.format("%04d-%02d-%02d", today.getYear(),
                    Integer.parseInt(md.group(1)), Integer.parseInt(md.group(2)));
            it.slots.add("date");
        } else if (q.contains("明天") || q.contains("明日")) {
            it.date = today.plusDays(1).toString();
            it.slots.add("date");
        } else if (q.contains("后天")) {
            it.date = today.plusDays(2).toString();
            it.slots.add("date");
        } else if (q.contains("昨天")) {
            it.date = today.minusDays(1).toString();
            it.slots.add("date");
        } else if (q.contains("今天") || q.contains("今日") || q.contains("今晚") || q.contains("现在")) {
            it.date = today.toString();
            it.slots.add("date");
        }

        if (q.contains("周末") || q.contains("周六") || q.contains("周日") || q.contains("星期日")) {
            it.calendar = "weekend";
            it.slots.add("calendar");
        } else if (q.contains("节假日") || q.contains("假期") || q.contains("放假") || q.contains("国庆") || q.contains("春节")) {
            it.calendar = "holiday";
            it.slots.add("calendar");
        } else if (q.contains("工作日") || q.contains("平时") || q.contains("上班日")) {
            it.calendar = "weekday";
            it.slots.add("calendar");
        }
    }
}
