package com.metrosafepath.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * P1 官方公告 → 运营事件 overlay 解析单元测试（纯函数，无网络）。
 */
@DisplayName("P1 官方公告运营事件解析")
class OfficialAnnouncementServiceTest {

    @Test
    @DisplayName("事件类型识别")
    void eventTypeOf() {
        assertEquals("SUSPEND", OfficialAnnouncementService.eventTypeOf("2号线部分站点暂停运营"));
        assertEquals("RESUME", OfficialAnnouncementService.eventTypeOf("关于2号线东段部分站点恢复运营服务的公告"));
        assertEquals("DELAY_EXTEND", OfficialAnnouncementService.eventTypeOf("19号线天府机场北站延时列车保障夜间出行"));
        assertEquals("TEMP_ADJUST", OfficialAnnouncementService.eventTypeOf("8月7日运营调整：涉及西博城等8站"));
        assertNull(OfficialAnnouncementService.eventTypeOf("成都地铁行李寄存再扩容"));
    }

    @Test
    @DisplayName("线路提取")
    void extractLine() {
        assertEquals("2号线", OfficialAnnouncementService.extractLine("成都地铁2号线东段恢复运营"));
        assertEquals("19号线", OfficialAnnouncementService.extractLine("19号线天府机场北站延时列车"));
        assertNull(OfficialAnnouncementService.extractLine("行李寄存扩容"));
    }

    @Test
    @DisplayName("延长时间提取")
    void extractMinutes() {
        assertEquals(30, OfficialAnnouncementService.extractMinutes("末班车延时30分钟"));
        assertEquals(15, OfficialAnnouncementService.extractMinutes("延时 15 分钟"));
        assertNull(OfficialAnnouncementService.extractMinutes("恢复运营"));
    }

    @Test
    @DisplayName("完整事件解析")
    void parseEvent() {
        Map<String, Object> e = OfficialAnnouncementService.parseEvent("2号线东段部分站点恢复运营服务的公告");
        assertNotNull(e);
        assertEquals("RESUME", e.get("eventType"));
        assertEquals("2号线", e.get("line"));
        assertNull(OfficialAnnouncementService.parseEvent("行李寄存再扩容"));
    }
}
