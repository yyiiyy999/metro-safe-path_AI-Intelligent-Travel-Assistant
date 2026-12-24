package com.metrosafepath.service;

import com.metrosafepath.mapper.BoardingActionMapper;
import com.metrosafepath.mapper.RideFeedbackMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * O17 个性化缓冲单元测试：基于本人真实乘车反馈的"没赶上率"折算安全余量 + 冷启动步速代理。
 */
@DisplayName("O17 个性化缓冲折算")
class ProfileServiceTest {

    private ProfileService service(List<Map<String, Object>> rows) {
        return service(rows, "normal");
    }

    private ProfileService service(List<Map<String, Object>> rows, String pace) {
        RideFeedbackMapper fm = mock(RideFeedbackMapper.class);
        when(fm.listByDevice(anyString(), anyInt())).thenReturn(rows);
        PreferenceStore ps = mock(PreferenceStore.class);
        Map<String, Object> prefs = new LinkedHashMap<>();
        prefs.put("pace", pace);
        when(ps.get(anyString())).thenReturn(prefs);
        return new ProfileService(fm, mock(BoardingActionMapper.class), mock(MongoTemplate.class), ps);
    }

    private Map<String, Object> row(String result) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("result", result);
        return m;
    }

    @Test
    @DisplayName("无反馈且标准步速时不加缓冲")
    void noData_returnsZeroBuffer() {
        Map<String, Object> b = service(new ArrayList<>()).personalBuffer("d1");
        assertEquals(0, b.get("bufferMinutes"));
        assertEquals("PACE", b.get("basis"));
        assertEquals(0, b.get("sampleCount"));
    }

    @Test
    @DisplayName("无反馈但选择慢行步速时，冷启动代理预加 2 分钟")
    void slowPace_coldStart_addsBuffer() {
        Map<String, Object> b = service(new ArrayList<>(), "slow").personalBuffer("d1");
        assertEquals(2, b.get("bufferMinutes"));
        assertEquals("PACE", b.get("basis"));
        assertEquals("slow", b.get("pace"));
    }

    @Test
    @DisplayName("样本不足 3 条时回落步速代理，不按小样本误判")
    void smallSample_fallsBackToPace() {
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(row("caught"));
        rows.add(row("missed"));
        Map<String, Object> b = service(rows).personalBuffer("d1");
        assertEquals(0, b.get("bufferMinutes"));
        assertEquals("PACE", b.get("basis"));
    }

    @Test
    @DisplayName("经常赶不上会按没赶上率叠加缓冲（只增不减）")
    void frequentMiss_addsBuffer() {
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(row("caught"));
        rows.add(row("missed"));
        rows.add(row("missed"));
        rows.add(row("missed"));
        Map<String, Object> b = service(rows).personalBuffer("d1");
        assertEquals(4, b.get("bufferMinutes"), "round(0.75 × 5) = 4 分钟");
        assertEquals("REAL", b.get("basis"));
        assertEquals(4, b.get("sampleCount"));
        assertEquals(25.0, b.get("caughtRate"));
    }

    @Test
    @DisplayName("全部赶上时不加缓冲（不扣减默认余量）")
    void alwaysCaught_noBuffer() {
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(row("caught"));
        rows.add(row("caught"));
        rows.add(row("caught"));
        Map<String, Object> b = service(rows).personalBuffer("d1");
        assertEquals(0, b.get("bufferMinutes"));
        assertEquals(100.0, b.get("caughtRate"));
        assertEquals("REAL", b.get("basis"));
    }
}
