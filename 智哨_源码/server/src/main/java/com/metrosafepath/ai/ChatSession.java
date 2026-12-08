package com.metrosafepath.ai;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 一个会话窗口（浏览器标签页级别，不跨设备、不落库）。
 *
 * 只保留最近 {@link ChatMemory#MAX_TURNS} 轮：足够消解"那……呢/刚才那班"这类
 * 指代，又不至于让上下文无限膨胀、把早期无关问题带进解析。
 */
public final class ChatSession {

    public final String id;
    private final List<ChatTurn> turns = new ArrayList<>();
    volatile long touchedAt = System.currentTimeMillis();

    ChatSession(String id) {
        this.id = id;
    }

    static ChatSession create() {
        return new ChatSession(UUID.randomUUID().toString().replace("-", "").substring(0, 16));
    }

    public synchronized List<ChatTurn> turns() {
        return new ArrayList<>(turns);
    }

    public synchronized int size() {
        return turns.size();
    }

    synchronized void append(ChatTurn t) {
        turns.add(t);
        while (turns.size() > ChatMemory.MAX_TURNS) {
            turns.remove(0);
        }
        touchedAt = System.currentTimeMillis();
    }

    synchronized void clear() {
        turns.clear();
        touchedAt = System.currentTimeMillis();
    }

    /** 最近一轮"有站点语义"的问答：省略句的槽位就从它继承 */
    synchronized ChatTurn lastRouteTurn() {
        for (int i = turns.size() - 1; i >= 0; i--) {
            ChatTurn t = turns.get(i);
            if (t.routeLike() && (t.from != null || t.to != null)) {
                return t;
            }
        }
        return null;
    }

    /** 最近一轮完整（起终点齐全）的问答：追问结论时用它回溯 */
    synchronized ChatTurn lastCompleteTurn() {
        for (int i = turns.size() - 1; i >= 0; i--) {
            ChatTurn t = turns.get(i);
            if (t.routeLike() && t.complete()) {
                return t;
            }
        }
        return null;
    }

    synchronized int indexOf(ChatTurn t) {
        int i = turns.indexOf(t);
        return i < 0 ? -1 : i + 1;
    }
}
