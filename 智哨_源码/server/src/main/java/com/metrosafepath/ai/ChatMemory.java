package com.metrosafepath.ai;

import org.springframework.stereotype.Component;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 会话级上下文记忆（进程内、有界、会过期）。
 *
 * 为什么放在内存而不是 Redis/Mongo：
 *   ① 记忆是"这一通对话的临时工作区"，服务重启丢掉是合理语义，不是缺陷；
 *   ② 参赛部署是单机单进程，进程内即可，少一个外部依赖就少一个现场故障点；
 *   ③ 有界 + 过期，避免"忘记清理"变成内存泄漏——这是无状态服务退化为有状态时
 *      最容易踩的坑，所以上限直接写死在常量里。
 *
 * 单次对话 8 轮 / 空闲 30 分钟过期 / 最多 512 个会话，超出按 LRU 淘汰。
 */
@Component
public class ChatMemory {

    static final int MAX_TURNS = 8;
    private static final long TTL_MS = 30L * 60 * 1000;
    private static final int MAX_SESSIONS = 512;
    /** 清理扫描节流：每 32 次访问才做一次全表过期扫描，避免每次请求都遍历 */
    private static final int SWEEP_EVERY = 32;

    private final Map<String, ChatSession> sessions = new LinkedHashMap<>(64, 0.75f, true);
    private long hits = 0;

    /** 取会话；sessionId 为空或不认识时新建一个（客户端不传 sid 也能用，只是没有记忆） */
    public synchronized ChatSession get(String sessionId) {
        sweepIfDue();
        if (sessionId != null && !sessionId.isBlank()) {
            // BUG-07 修复：存取统一走 normalizeKey，长 sid 截断后查询/存储用同一把键，
            // 否则查询用原键、存储用截断键，导致记忆永久 miss。
            String key = normalizeKey(sessionId);
            ChatSession s = sessions.get(key);
            if (s != null) {
                s.touchedAt = System.currentTimeMillis();
                return s;
            }
            // 客户端自带 sid 时沿用它作为键：否则下一句按同一个 sid 找不回来，
            // 记忆会变成"每句都是新会话"（这正是第一版实现踩过的坑）
            s = new ChatSession(key);
            sessions.put(s.id, s);
            trim();
            return s;
        }
        ChatSession s = ChatSession.create();
        sessions.put(s.id, s);
        trim();
        return s;
    }

    /** BUG-07 修复：会话键规范化——去空白并统一截断到 64 字符，存取共用 */
    private static String normalizeKey(String sessionId) {
        String k = sessionId.trim();
        return k.length() > 64 ? k.substring(0, 64) : k;
    }

    public synchronized void append(ChatSession s, ChatTurn t) {
        if (s == null || t == null) {
            return;
        }
        s.append(t);
        s.touchedAt = System.currentTimeMillis();
    }

    /** 用户点"新对话"：清空该会话的历史，但保留同一个 sessionId（前端不必换标签页状态） */
    public synchronized void reset(ChatSession s) {
        if (s != null) {
            s.clear();
        }
    }

    public synchronized int size() {
        return sessions.size();
    }

    private void sweepIfDue() {
        if (++hits % SWEEP_EVERY != 0) {
            return;
        }
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, ChatSession>> it = sessions.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue().touchedAt > TTL_MS) {
                it.remove();
            }
        }
    }

    private void trim() {
        while (sessions.size() > MAX_SESSIONS) {
            Iterator<Map.Entry<String, ChatSession>> it = sessions.entrySet().iterator();
            if (!it.hasNext()) {
                return;
            }
            it.next();
            it.remove();               // LinkedHashMap(accessOrder=true) 的头部即最久未用
        }
    }
}
