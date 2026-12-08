package com.metrosafepath.ai;

/**
 * 一轮对话的结构化快照。
 *
 * 只保留"解析出来的槽位 + 结论摘要"，不保存原始请求体，也不保存完整答案：
 * 记忆是为了让下一句能接上，不是为了做用户画像。答案正文另有截断上限，
 * 避免会话表随长答案膨胀（一个 8 轮会话最多几百字节）。
 */
public final class ChatTurn {

    /** 原始提问（截断到 120 字，仅用于让大模型看回话脉络） */
    public final String question;
    /** 本轮识别出的意图名（AiIntent.Kind） */
    public final String kind;
    public final String from;
    public final String to;
    public final String date;
    public final String calendar;
    public final Integer timeMin;
    /** 本轮结论里出现的车次号：用户下一句常说"那班车" */
    public final String tripId;
    /** 该车次在出发站的发车时刻 / 到目的站的到达时刻（HH:MM） */
    public final String depTime;
    public final String arrTime;
    /** 答案摘要，用于"你不是说……吗"这类反问的回溯 */
    public final String answer;
    public final long at;

    public ChatTurn(String question, String kind, String from, String to,
                    String date, String calendar, Integer timeMin,
                    String tripId, String depTime, String arrTime, String answer) {
        this.question = clip(question, 120);
        this.kind = kind;
        this.from = from;
        this.to = to;
        this.date = date;
        this.calendar = calendar;
        this.timeMin = timeMin;
        this.tripId = tripId;
        this.depTime = depTime;
        this.arrTime = arrTime;
        this.answer = clip(answer, 260);
        this.at = System.currentTimeMillis();
    }

    /** 是否是一轮"有站点语义"的问答：只有这类轮次才允许被后续省略句继承 */
    public boolean routeLike() {
        if (kind == null) {
            return false;
        }
        switch (kind) {
            case "LAST_TRAIN":
            case "JOURNEY":
            case "TRAP":
            case "TRIP_DETAIL":
                return true;
            default:
                return false;
        }
    }

    public boolean complete() {
        return from != null && to != null;
    }

    private static String clip(String s, int max) {
        if (s == null) {
            return null;
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }
}
