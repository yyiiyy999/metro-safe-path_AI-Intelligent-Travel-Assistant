package com.metrosafepath.ai;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 问答意图与槽位。
 *
 * 设计边界（与作品说明一致）：语言模型只负责"把口语化提问解析为意图 + 起终点 + 时间约束"，
 * 可达性结论一律由列车级算法给出。因此本对象只承载解析结果，不承载任何业务判断。
 */
public class AiIntent {

    /** 意图枚举 */
    public enum Kind {
        LAST_TRAIN,     // 末班车查询（OD）
        STATION_TIME,   // 单站首末班查询（只给站名，问"末班车几点"）
        JOURNEY,        // 换乘路径
        TRAP,           // 坑人车次 / 虚假末班车风险
        TRIP_DETAIL,    // 单趟车次明细
        RISK_REPORT,    // 运营风险周报
        MODEL_INFO,     // 模型/算法信息
        KNOWLEDGE,      // 规则知识库检索（失物/购票/安检/运营时间等常识指引）
        HELP,           // 能力说明
        UNKNOWN         // 无法解析
    }

    public Kind kind = Kind.UNKNOWN;
    public String from;
    public String to;
    public String date;
    public String calendar;
    public Integer timeMin;         // 不早于该时刻（分钟）
    public String tripId;
    public String raw;
    /**
     * 时间语境消歧说明（可空）。
     * "十点半"这类无上午/晚上标记的时刻，在末班车语境里默认指当晚；
     * 实际采用的值写在 timeMin，这里写"为什么这么理解"，让用户看得见系统的解释。
     */
    public String timeNote;

    /** 解析置信度：规则命中越充分越高；低于 0.5 时服务端给出澄清提示 */
    public double confidence = 0.0;
    /** 解析来源：rule / llm */
    public String source = "rule";
    /** 已识别的槽位名 */
    public final List<String> slots = new ArrayList<>();
    /** 缺失的关键槽位 */
    public final List<String> missing = new ArrayList<>();
    /** 澄清提示（槽位缺失时的追问文案） */
    public String clarify;

    public boolean usable() {
        if (kind == Kind.LAST_TRAIN || kind == Kind.JOURNEY || kind == Kind.TRAP) {
            return from != null && to != null;
        }
        // 单站首末班只需站名，不要求目的站
        if (kind == Kind.STATION_TIME) {
            return from != null && !from.isBlank();
        }
        return kind != Kind.UNKNOWN;
    }

    public Map<String, Object> describe() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", kind.name());
        m.put("from", from);
        m.put("to", to);
        m.put("date", date);
        m.put("calendar", calendar);
        m.put("time", timeMin == null ? null : (timeMin / 60) + String.format(":%02d", timeMin % 60));
        m.put("timeNote", timeNote);
        m.put("tripId", tripId);
        m.put("confidence", confidence);
        m.put("source", source);
        m.put("slots", slots);
        m.put("missing", missing);
        m.put("clarify", clarify);
        return m;
    }
}
