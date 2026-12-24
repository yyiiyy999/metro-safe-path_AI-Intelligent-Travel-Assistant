package com.metrosafepath.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 规则知识库单元测试：无 LLM Key 时的检索兜底。
 */
@DisplayName("规则知识库检索兜底")
class KnowledgeBaseTest {

    @Test
    @DisplayName("知识库加载了常见条目")
    void loadsEntries() {
        KnowledgeBase kb = new KnowledgeBase();
        assertTrue(kb.size() >= 10, "内置知识库应不少于 10 条，实际 " + kb.size());
    }

    @Test
    @DisplayName("关键词命中返回对应条目")
    void searchesByKeyword() {
        KnowledgeBase kb = new KnowledgeBase();
        Map<String, Object> r = kb.search("我在车上丢了钱包怎么办");
        assertNotNull(r);
        assertEquals("失物招领", r.get("title"));
        assertEquals("KB", r.get("basis"));
    }

    @Test
    @DisplayName("无命中返回 null")
    void noMatchReturnsNull() {
        KnowledgeBase kb = new KnowledgeBase();
        assertNull(kb.search("zzz_无意义_zzz"));
    }
}
