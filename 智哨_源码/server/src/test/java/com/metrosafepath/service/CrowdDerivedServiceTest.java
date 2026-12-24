package com.metrosafepath.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P1 拥挤度 DERIVED 层单元测试：带门控降级——样本不足时原样回退 SIMULATED，
 * 样本足够时才叠加查询日志热度修正。
 */
@DisplayName("P1 拥挤度 DERIVED 层")
class CrowdDerivedServiceTest {

    private CrowdDerivedService svc(Map<String, Integer> heat) {
        QueryLogService qls = mock(QueryLogService.class);
        when(qls.stationHeat(anyInt())).thenReturn(heat == null ? new LinkedHashMap<>() : heat);
        return new CrowdDerivedService(new CrowdModel(), qls);
    }

    private int base(String station) {
        return new CrowdModel().value(station, 8 * 60, 2, 0.0, false);
    }

    @Test
    @DisplayName("无热度数据时原样回退 SIMULATED")
    void noHeat_returnsSimulated() {
        Map<String, Object> r = svc(null).evaluate("春熙路", 8 * 60, 2, 0.0, false);
        assertEquals("SIMULATED", r.get("basis"));
        assertEquals(base("春熙路"), r.get("value"));
    }

    @Test
    @DisplayName("热度样本足够时升级为 DERIVED 并做有界偏移")
    void enoughHeat_returnsDerived() {
        Map<String, Integer> heat = new LinkedHashMap<>();
        heat.put("春熙路", 10);
        heat.put("犀浦", 5);
        heat.put("冷门站", 2);
        Map<String, Object> r = svc(heat).evaluate("春熙路", 8 * 60, 2, 0.0, false);
        assertEquals("DERIVED", r.get("basis"));
        assertEquals(10, r.get("heatCount"));
        // ratio=10/10=1.0 → adjust=+6
        assertEquals(clamp(base("春熙路") + 6), r.get("value"));
    }

    @Test
    @DisplayName("热度低于门控阈值时不修正")
    void belowMinHeat_staysSimulated() {
        Map<String, Integer> heat = new LinkedHashMap<>();
        heat.put("冷门站", 2);
        Map<String, Object> r = svc(heat).evaluate("冷门站", 8 * 60, 1, 0.0, false);
        assertEquals("SIMULATED", r.get("basis"));
    }

    private static int clamp(int v) {
        return Math.max(5, Math.min(95, v));
    }
}
