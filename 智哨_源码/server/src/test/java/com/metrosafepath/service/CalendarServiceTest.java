package com.metrosafepath.service;

import com.metrosafepath.mapper.CalendarMapper;
import com.metrosafepath.model.entity.CalendarDate;
import com.metrosafepath.model.entity.CalendarEntry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 运营日历解析单元测试（作品说明"支持工作日、周末、节假日交路适配"）。
 *
 * 采用 GTFS 标准做法：两套基础图 +
 *   DAILY 每日基础图；WKD 仅周一至周五开行的工作日高峰加密车次；
 * 节假日不新增服务，而是用 calendar_dates 的 exception_type=2 撤销当日 WKD，
 * 使节假日自动回落为周末图——与成都地铁实际运营做法一致。
 *
 * 关键点是验证 calendar 参数**真正生效**（决定当日 service_id 集合），
 * 而不是把参数收下后丢弃。
 */
@DisplayName("运营日历解析")
class CalendarServiceTest {

    private CalendarService service;
    private CalendarMapper mapper;

    @BeforeEach
    void setUp() {
        mapper = mock(CalendarMapper.class);
        when(mapper.findAll()).thenReturn(List.of(
                entry("DAILY", 1, 1, 1, 1, 1, 1, 1, "2026-01-01", "2027-12-31"),
                entry("WKD", 1, 1, 1, 1, 1, 0, 0, "2026-01-01", "2027-12-31")));
        // 国庆假期首日撤销工作日高峰加密
        CalendarDate hol = new CalendarDate();
        hol.setServiceId("WKD");
        hol.setDate("2026-10-01");
        hol.setExceptionType(2);
        when(mapper.findAllDates()).thenReturn(List.of(hol));

        service = new CalendarService(mapper);
        service.reload();
    }

    private static CalendarEntry entry(String id, int mon, int tue, int wed, int thu,
                                       int fri, int sat, int sun, String start, String end) {
        CalendarEntry e = new CalendarEntry();
        e.setServiceId(id);
        e.setMonday(mon);
        e.setTuesday(tue);
        e.setWednesday(wed);
        e.setThursday(thu);
        e.setFriday(fri);
        e.setSaturday(sat);
        e.setSunday(sun);
        e.setStartDate(start);
        e.setEndDate(end);
        return e;
    }

    /** 2026-09-28 是周一；2026-09-26 是周六；2026-10-01 是周四 */
    private static final LocalDate MONDAY = LocalDate.of(2026, 9, 28);
    private static final LocalDate SATURDAY = LocalDate.of(2026, 9, 26);
    private static final LocalDate NATIONAL_DAY = LocalDate.of(2026, 10, 1);

    @Test
    @DisplayName("自动判定：周一含工作日高峰加密服务")
    void autoOnWeekday_hasPeakService() {
        assertEquals(Set.of("DAILY", "WKD"), service.resolveServiceIds(MONDAY, "auto"));
        assertEquals(Set.of("DAILY", "WKD"), service.resolveServiceIds(MONDAY, null));
    }

    @Test
    @DisplayName("自动判定：周六无高峰加密服务")
    void autoOnWeekend_hasNoPeakService() {
        assertEquals(Set.of("DAILY"), service.resolveServiceIds(SATURDAY, "auto"));
    }

    @Test
    @DisplayName("节假日撤销当日工作日高峰加密，回落为周末图")
    void holidayRemovesPeakService() {
        // 2026-10-01 是周四，WKD 本应开行，但被例外日撤销
        assertEquals(Set.of("DAILY"), service.resolveServiceIds(NATIONAL_DAY, "auto"));
        assertEquals(Set.of("DAILY"), service.resolveServiceIds(NATIONAL_DAY, "holiday"));
        assertTrue(service.describe(NATIONAL_DAY, "auto").contains("节假日"));
    }

    @Test
    @DisplayName("强制偏好覆盖日期自动判定")
    void explicitPreferenceOverridesAuto() {
        assertEquals(Set.of("DAILY", "WKD"), service.resolveServiceIds(SATURDAY, "weekday"));
        assertEquals(Set.of("DAILY"), service.resolveServiceIds(MONDAY, "weekend"));
        assertEquals(Set.of("DAILY"), service.resolveServiceIds(MONDAY, "holiday"));
    }

    @Test
    @DisplayName("日历有效期之外不返回任何服务")
    void outsideValidityRange() {
        assertTrue(service.resolveServiceIds(LocalDate.of(2028, 1, 3), "auto").isEmpty());
        assertTrue(service.resolveServiceIds(LocalDate.of(2025, 12, 29), "auto").isEmpty());
    }

    @Test
    @DisplayName("日期写法兼容 yyyy-MM-dd 与 yyyyMMdd")
    void dateFormatTolerant() {
        CalendarMapper m2 = mock(CalendarMapper.class);
        when(m2.findAll()).thenReturn(List.of(
                entry("DAILY", 1, 1, 1, 1, 1, 1, 1, "20260101", "20271231")));
        when(m2.findAllDates()).thenReturn(List.of());
        CalendarService s2 = new CalendarService(m2);
        s2.reload();
        assertEquals(Set.of("DAILY"), s2.resolveServiceIds(MONDAY, "auto"));
    }

    @Test
    @DisplayName("说明文案可解释，便于随响应返回")
    void describeIsExplanatory() {
        assertTrue(service.describe(MONDAY, "auto").contains("工作日"));
        assertTrue(service.describe(SATURDAY, "auto").contains("周末"));
        assertTrue(service.describe(MONDAY, "weekday").contains("高峰加密"));
        assertTrue(service.describe(MONDAY, "weekend").contains("无高峰加密"));
        assertFalse(service.describe(MONDAY, "auto").isEmpty());
        assertEquals(List.of("DAILY", "WKD"), service.allServiceIds());
        assertEquals(1, service.holidayExceptionCount());
    }
}
