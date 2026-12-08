package com.metrosafepath.ai;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 多轮上下文解析：把"省略句"补回完整槽位。
 *
 * 问题背景：问答复用"意图 + 槽位"的单轮解析，用户第二句省略主语
 * （"那晚上十点半呢？""你不是说末班车是 22:49 那班吗？"）时槽位全空，
 * 系统只能回"没太理解"。真实对话里省略是常态，所以补一层**受控**的槽位继承：
 *
 *   ① 只从上一条"有站点语义"的问答继承，且只在当前句确实缺该槽位时继承；
 *   ② 当前句显式给出的槽位永远优先，绝不覆盖；
 *   ③ 继承了什么全部回传到响应的 context.inherited，用户看得见系统沿用了什么；
 *   ④ 追问（"你不是说……吗"）走 EXPLAIN 分支，只解释已有结论，不重新判定可达性。
 *
 * 边界与单轮一致：记忆只影响"这句话在问什么"，不影响"车能不能坐"。
 */
@Component
public class ChatContextResolver {

    public enum Mode {
        /** 全新话题，没有可承接的上下文 */
        NEW,
        /** 省略式追问：补全槽位后重新走同一条接口编排 */
        CONTINUE,
        /** 对上一轮结论的质疑 / 追问原因：只解释，不重算 */
        EXPLAIN
    }

    /** 承接结果，随响应返回，前端用来显示"承接上一条"标签 */
    public static final class Resolution {
        public Mode mode = Mode.NEW;
        public final List<String> inherited = new ArrayList<>();
        /** 被承接的那一轮（EXPLAIN 时是反驳对象） */
        public ChatTurn anchor;
        /** anchor 在会话中的序号（1 起） */
        public int anchorIndex;
        public String note;

        public boolean used() {
            return mode != Mode.NEW;
        }
    }

    /** 反指上文的说法：出现这些词，基本可以判定"这句话在说上一条" */
    private static final String[] REF_WORDS = {
            "你不是说", "不是说", "你刚才", "刚才", "上面说", "上面那", "你说", "前面说",
            "什么意思", "怎么回事", "凭什么", "哪来的", "这条", "这个结论", "那它", "它不"
    };

    /** 明确指向出发站的说法 */
    private static final String[] FROM_CUES = {"从", "出发", "起点", "由", "始发"};

    /** 明确指向目的站的说法 */
    private static final String[] TO_CUES = {"去", "到", "往", "回", "终点", "目的"};

    /**
     * 方向反转的说法："那从犀浦回来呢"「反方向呢」。
     * 这类句子在槽位解析器眼里只给了一个站（甚至零个站），
     * 按普通补槽逻辑会得到"从犀浦到犀浦"这种自相矛盾的结果，
     * 所以必须赶在补槽之前识别出来，把上一轮的起终点对调。
     */
    private static final String[] REVERSAL_CUES = {
            "回来", "回去", "返程", "回程", "反方向", "反过来", "逆向", "反向"
    };

    /** 省略式追问的典型开头 / 结尾 */
    private static final String[] ELLIPSIS = {
            "那", "哪", "这", "如果", "要是", "换", "改成", "再", "还", "然后", "呢", "同样", "一样"
    };

    public Resolution resolve(AiIntent it, ChatSession session, String question) {
        Resolution r = new Resolution();
        if (it == null || session == null) {
            return r;
        }
        String q = question == null ? "" : question.trim();
        ChatTurn full = session.lastCompleteTurn();
        ChatTurn any = session.lastRouteTurn();
        if (full == null && any == null) {
            return r;
        }

        // ---------------- ① 质疑上一轮结论：只解释，不重算 ----------------
        // 触发条件有两条门槛：
        //   a) 出现反指词，或没给起终点却在问"为什么"；
        //   b) 这句话自己没有把起终点说全——"你说晚上十点从犀浦去西博城"虽然带"你说"，
        //      但它明确给了新槽位，是一条新查询，不该被当成追问（实测踩过这个坑）。
        boolean refWord = containsAny(q, REF_WORDS);
        boolean bothGiven = it.from != null && it.to != null;
        boolean challenge = !bothGiven
                && (refWord || (q.contains("为什么") && it.from == null && it.to == null && full != null));
        if (challenge && isRouteKind(it.kind)) {
            ChatTurn anchor = full != null ? full : any;
            r.mode = Mode.EXPLAIN;
            r.anchor = anchor;
            r.anchorIndex = session.indexOf(anchor);
            it.from = it.from != null ? it.from : anchor.from;
            it.to = it.to != null ? it.to : anchor.to;
            if (it.timeMin == null) {
                it.timeMin = anchor.timeMin;
            }
            if (it.from != null) {
                r.inherited.add("from");
            }
            if (it.to != null) {
                r.inherited.add("to");
            }
            if (it.tripId == null) {
                it.tripId = anchor.tripId;
            }
            r.note = "对第 " + Math.max(r.anchorIndex, 1) + " 轮结论的追问";
            sync(it, r);
            return r;
        }

        // 非站点类意图（周报 / 模型指标 / 帮助）不参与继承
        if (!isRouteKind(it.kind)) {
            return r;
        }
        ChatTurn prev = any;
        if (prev == null) {
            return r;
        }

        boolean hasBoth = it.from != null && it.to != null;
        boolean hasOne = (it.from == null) != (it.to == null);
        boolean hasNone = it.from == null && it.to == null;

        Integer offset = timeOffsetMin(q);
        boolean reversal = containsAny(q, REVERSAL_CUES);

        // ---------------- ①-b 方向反转："那从犀浦回来呢" ----------------
        // 触发门槛：句中出现反转说法，且没有把新的起终点都说全（说全了就是一条
        // 显式的新查询，按 ④ 处理）。反转后未给出的那一端从上一轮对调取得。
        if (reversal && !hasBoth && isRouteKind(it.kind)) {
            String newFrom = null;
            String newTo = null;
            if (hasOne) {
                String given = it.from != null ? it.from : it.to;
                // 给出的站当出发站；目的站取上一轮线路上的另一端
                newFrom = given;
                newTo = given.equals(prev.to) ? prev.from
                        : (given.equals(prev.from) ? prev.to : null);
            } else {
                newFrom = prev.to;
                newTo = prev.from;
            }
            if (newFrom != null && newTo != null && !newFrom.equals(newTo)) {
                it.from = newFrom;
                it.to = newTo;
                if (!it.slots.contains("from")) {
                    it.slots.add("from");
                }
                if (!it.slots.contains("to")) {
                    it.slots.add("to");
                }
                if (it.timeMin == null && prev.timeMin != null && offset == null) {
                    it.timeMin = prev.timeMin;
                    r.inherited.add("time");
                }
                if (offset != null && prev.timeMin != null) {
                    it.timeMin = clampTime(prev.timeMin + offset);
                    r.inherited.add("time");
                }
                if (it.kind == AiIntent.Kind.UNKNOWN) {
                    it.kind = kindOf(prev);
                }
                r.mode = Mode.CONTINUE;
                r.anchor = prev;
                r.anchorIndex = session.indexOf(prev);
                r.inherited.add("from");
                r.inherited.add("to");
                r.note = "方向反转：承接第 " + Math.max(session.indexOf(prev), 1)
                        + " 轮，" + prev.from + " → " + prev.to + " 对调为 "
                        + it.from + " → " + it.to;
                sync(it, r);
                return r;
            }
            // 走到这里说明站名对不上上一轮线路，按普通补槽继续
        }

        // ---------------- ①-c 时间偏移："晚半小时呢" / "早一点呢" ----------------
        // 只在整句省略（站点全靠继承）时应用：站点都在句里显式给出的新查询
        // 有自己的时间语境，套用偏移反而容易错。
        if (offset != null && hasNone && prev.timeMin != null) {
            it.timeMin = clampTime(prev.timeMin + offset);
            if (!it.slots.contains("time")) {
                it.slots.add("time");
            }
        }

        // ---------------- ② 只给了一个站：判断它在替换哪一头 ----------------
        if (hasOne) {
            String st = it.from != null ? it.from : it.to;

            // 上一轮只识别出出发站、正在等目的站 —— 这句话里的站就是目的站
            if (prev.from != null && prev.to == null) {
                it.from = prev.from;
                it.to = st;
                r.inherited.add("from");
            } else {
                boolean asTo = hasCue(q, st, TO_CUES);
                boolean asFrom = hasCue(q, st, FROM_CUES);
                if (!asTo && !asFrom) {
                    asTo = st.equals(prev.to);      // 与上一条目的站同名 → 它在当目的站
                    asFrom = !asTo;
                }
                if (asTo) {
                    it.to = st;
                    if (it.from == null) {
                        it.from = prev.from;
                        r.inherited.add("from");
                    }
                } else {
                    it.from = st;
                    if (it.to == null) {
                        it.to = prev.to;
                        r.inherited.add("to");
                    }
                }
            }
            if (it.from != null && it.from.equals(it.to)) {
                // 补全后变成"从 A 到 A"，说明方向判断错了，退回不补
                it.to = null;
                r.inherited.clear();
                return new Resolution();
            }
            r.mode = Mode.CONTINUE;
            r.anchor = prev;
            r.anchorIndex = session.indexOf(prev);
            if (it.kind == AiIntent.Kind.UNKNOWN) {
                it.kind = kindOf(prev);
            }
            r.note = note("承接上一条", it, prev);
            sync(it, r);
            return r;
        }

        // ---------------- ③ 一个站都没给：整句省略 ----------------
        if (hasNone && (looksElliptical(q, it) || offset != null)) {
            if (prev.from != null) {
                it.from = prev.from;
                r.inherited.add("from");
            }
            if (prev.to != null) {
                it.to = prev.to;
                r.inherited.add("to");
            }
            if (it.timeMin == null && prev.timeMin != null && !hasOwnTime(q)) {
                it.timeMin = prev.timeMin;
                r.inherited.add("time");
            } else if (offset != null && prev.timeMin != null) {
                it.timeMin = clampTime(prev.timeMin + offset);
                if (!r.inherited.contains("time")) {
                    r.inherited.add("time");
                }
            }
            if (it.kind == AiIntent.Kind.UNKNOWN) {
                it.kind = kindOf(prev);
            }
            if (it.from == null || it.to == null) {
                return new Resolution();
            }
            r.mode = Mode.CONTINUE;
            r.anchor = prev;
            r.anchorIndex = session.indexOf(prev);
            r.note = note("承接上一条", it, prev);
            sync(it, r);
            return r;
        }

        // ---------------- ④ 起终点都说全了：按新话题处理 ----------------
        if (hasBoth) {
            r.mode = Mode.NEW;
            return r;
        }
        return r;
    }

    // ------------------------------------------------------------ 工具

    private static boolean isRouteKind(AiIntent.Kind k) {
        return k == AiIntent.Kind.LAST_TRAIN || k == AiIntent.Kind.JOURNEY
                || k == AiIntent.Kind.TRAP || k == AiIntent.Kind.TRIP_DETAIL
                || k == AiIntent.Kind.UNKNOWN;
    }

    private static AiIntent.Kind kindOf(ChatTurn t) {
        if (t == null || t.kind == null) {
            return AiIntent.Kind.LAST_TRAIN;
        }
        try {
            return AiIntent.Kind.valueOf(t.kind);
        } catch (Exception e) {
            return AiIntent.Kind.LAST_TRAIN;
        }
    }

    /** 省略式提问的判定：带"呢/那/再/换"等承接词，或短到不可能自带完整槽位 */
    private static boolean looksElliptical(String q, AiIntent it) {
        if (q.isEmpty()) {
            return false;
        }
        if (containsAny(q, ELLIPSIS)) {
            return true;
        }
        // 只给了时间（"22:30 呢"「晚上十点半」）也算省略
        return it.timeMin != null;
    }

    /** 这句话自己给了时间吗（用于避免把上一条的时间覆盖到新的时间询问上） */
    private static boolean hasOwnTime(String q) {
        return q.matches(".*\\d{1,2}\\s*[:：点时].*");
    }

    private static boolean hasCue(String q, String station, String[] cues) {
        for (String c : cues) {
            if (q.contains(c + station)) {
                return true;
            }
        }
        // "西博城怎么走" 这种站名在前的说法，交给默认规则处理
        return false;
    }

    /**
     * 时间偏移解析："晚半小时"→+30，"提前一刻"→-15，"早一点"→-15（模糊量默认一刻钟）。
     * 返回 null 表示这句不是时间偏移。两类误伤必须排除：
     *   ① "晚上十点半"的"晚"是时段标记不是偏移 —— 含时段标记的句子直接不参与；
     *   ② 算不出偏移量（没有半小时/一刻/N分钟这类量词）也不猜。
     */
    static Integer timeOffsetMin(String q) {
        if (containsAny(q, new String[]{"早上", "上午", "晚上", "凌晨", "中午", "下午", "傍晚"})) {
            return null;
        }
        boolean later = q.contains("晚") || q.contains("推迟") || q.contains("延后") || q.contains("推后");
        boolean earlier = q.contains("早") || q.contains("提前");
        if (later == earlier) {
            return null;            // 都没出现，或者都出现（互相矛盾），不猜
        }
        Integer d = durationMin(q);
        return d == null ? null : (later ? d : -d);
    }

    private static Integer durationMin(String q) {
        if (q.contains("半小时")) {
            return 30;
        }
        if (q.contains("一小时") || q.contains("一个小时") || q.contains("1小时")) {
            return 60;
        }
        if (q.contains("三刻")) {
            return 45;
        }
        if (q.contains("一刻")) {
            return 15;
        }
        java.util.regex.Matcher m =
                java.util.regex.Pattern.compile("(\\d{1,3})\\s*分钟").matcher(q);
        if (m.find()) {
            return Integer.parseInt(m.group(1));
        }
        java.util.regex.Matcher h =
                java.util.regex.Pattern.compile("([0-9零一二三四五六七八九十两]{1,3})\\s*小时").matcher(q);
        if (h.find()) {
            Integer v = cnMinutes(h.group(1));
            return v == null ? null : v * 60;
        }
        // 模糊量："早一点呢" / "再晚一些" —— 默认一刻钟，够用且不会误导
        if (q.contains("一点") || q.contains("一些") || q.contains("一会儿")) {
            return 15;
        }
        return null;
    }

    /** 中文数字（仅限小时量词用到的范围） */
    private static Integer cnMinutes(String s) {
        s = s.trim();
        if (s.matches("\\d{1,2}")) {
            return Integer.parseInt(s);
        }
        if (s.equals("十")) {
            return 10;
        }
        if (s.equals("两") || s.equals("二")) {
            return 2;
        }
        if (s.equals("一")) {
            return 1;
        }
        if (s.equals("三")) {
            return 3;
        }
        return null;
    }

    /** 跨日运营时段 04:00–29:59 之外的时刻收敛到边界，避免偏移把时间推出有意义区间 */
    private static int clampTime(int min) {
        return Math.max(4 * 60, Math.min(29 * 60 + 59, min));
    }

    private static boolean containsAny(String q, String[] kws) {
        for (String k : kws) {
            if (q.contains(k)) {
                return true;
            }
        }
        return false;
    }

    private static String note(String head, AiIntent it, ChatTurn prev) {
        StringBuilder sb = new StringBuilder(head).append("：").append(it.from).append(" → ").append(it.to);
        if (it.timeMin != null && (prev.timeMin == null || !it.timeMin.equals(prev.timeMin))) {
            sb.append("（").append(String.format("%02d:%02d", it.timeMin / 60, it.timeMin % 60)).append("）");
        }
        return sb.toString();
    }

    /** 继承之后同步 slots / 置信度 / 澄清字段，避免出现"槽位已补全但仍报缺槽"的自相矛盾 */
    private static void sync(AiIntent it, Resolution r) {
        for (String slot : r.inherited) {
            if (!it.slots.contains(slot)) {
                it.slots.add(slot);
            }
        }
        if (it.usable()) {
            it.missing.clear();
            it.clarify = null;
            it.confidence = Math.max(it.confidence, 0.86);
        }
    }
}
