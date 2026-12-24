package com.metrosafepath.service;

import com.metrosafepath.mapper.RideFeedbackMapper;
import com.metrosafepath.mapper.UserDataMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P2 个性化深化单元测试：常用路线聚合与常用站点信号。
 */
@DisplayName("P2 个性化深化")
class PersonalizeServiceTest {

    private PersonalizeService svc(List<Map<String, Object>> favs,
                                   List<Map<String, Object>> feedback,
                                   List<Map<String, Object>> reminders) {
        UserDataMapper um = mock(UserDataMapper.class);
        when(um.listFavorites(anyString())).thenReturn(favs);
        when(um.listReminders(anyString())).thenReturn(reminders);
        RideFeedbackMapper fm = mock(RideFeedbackMapper.class);
        when(fm.listByDevice(anyString(), anyInt())).thenReturn(feedback);
        return new PersonalizeService(um, fm);
    }

    private Map<String, Object> od(String f, String t) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("from", f);
        m.put("to", t);
        return m;
    }

    @Test
    @DisplayName("收藏/反馈/提醒三源聚合，按频次排名")
    void aggregatesAndRanks() {
        List<Map<String, Object>> favs = List.of(od("春熙路", "犀浦"), od("天府广场", "熊猫大道"));
        List<Map<String, Object>> fb = List.of(od("春熙路", "犀浦"));
        List<Map<String, Object>> rems = List.of(od("春熙路", "犀浦"));
        @SuppressWarnings("unchecked")
        Map<String, Object> r = svc(favs, fb, rems).frequentOds("d1", 6);
        assertEquals("DERIVED", r.get("basis"));
        assertEquals(2, r.get("total"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) r.get("items");
        assertEquals("春熙路", items.get(0).get("from"));
        assertEquals("犀浦", items.get(0).get("to"));
        assertEquals(3, items.get(0).get("count"));
    }

    @Test
    @DisplayName("无个人数据时如实标注 NONE")
    void empty_returnsNone() {
        @SuppressWarnings("unchecked")
        Map<String, Object> r = svc(List.of(), List.of(), List.of()).frequentOds("d1", 6);
        assertEquals("NONE", r.get("basis"));
        assertEquals(0, r.get("total"));
    }

    @Test
    @DisplayName("常用站点集合用作个性化排序信号")
    void preferredStations() {
        PersonalizeService s = svc(List.of(od("春熙路", "犀浦")), List.of(), List.of());
        Set<String> p = s.preferredStations("d1");
        assertTrue(p.contains("春熙路"));
        assertTrue(p.contains("犀浦"));
    }
}
