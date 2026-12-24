package com.metrosafepath.service;

import com.metrosafepath.mapper.StopMapper;
import com.metrosafepath.model.entity.Stop;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * O17 换乘失败联程退路单元测试：
 * 跨线换乘在末班时段接续失败时，给出"地铁坐到最近换乘站 + 打车"的分段方案，
 * 并把直打车方案的里程依据从"缺少信息"升级为"换乘路线里程"。
 */
@DisplayName("O17 换乘失败联程退路")
class FallbackServiceTest {

    private Stop stop(String name) {
        Stop s = new Stop();
        s.setStopName(name);
        return s;
    }

    private TripService.QueryContext ctx() {
        return new TripService.QueryContext(LocalDate.now(), "auto", Set.of("DAILY"), "工作日");
    }

    private FallbackService service() {
        LatestDepartureService lds = mock(LatestDepartureService.class);
        TripService trip = mock(TripService.class);
        StopMapper stopMapper = mock(StopMapper.class);

        Map<String, Object> infeasible = new LinkedHashMap<>();
        infeasible.put("feasibleNow", false);
        infeasible.put("reason", "TRANSFER_INFEASIBLE");
        infeasible.put("lastTrip", null);
        infeasible.put("slackMinutes", -30);
        infeasible.put("effectiveBuffer", 2);
        infeasible.put("calendar", "工作日");
        infeasible.put("calendarInfo", Map.of());
        infeasible.put("queriedAt", "22:00");
        infeasible.put("nextServiceDate", "2026-12-25");
        when(lds.compute(any(), any(), any(), any(), any(), any(), any())).thenReturn(infeasible);

        when(trip.resolveContext(any(), any())).thenReturn(ctx());

        Map<String, Object> last = new LinkedHashMap<>();
        last.put("depMin", 1380);
        last.put("depTime", "23:00");
        last.put("arrMin", 1390);
        last.put("arrTime", "23:10");
        last.put("tripId", "T1");
        last.put("dataSource", "REAL");
        Map<String, Object> firstLeg = new LinkedHashMap<>();
        firstLeg.put("line", Map.of("num", "1号线"));
        firstLeg.put("last", last);
        when(trip.lastTrainInLine(eq("甲"), eq("换乘站"), eq("l1"), isNull(), any()))
                .thenReturn(firstLeg);

        when(stopMapper.findLineIdsByStopName("甲")).thenReturn(List.of("l1"));
        when(stopMapper.findLineIdsByStopName("己")).thenReturn(List.of("l3"));
        when(stopMapper.findCommonStations("l1", "l3")).thenReturn(List.of("换乘站"));
        when(stopMapper.findByLine("l1")).thenReturn(List.of(stop("甲"), stop("换乘站")));
        when(stopMapper.findByLine("l3")).thenReturn(List.of(stop("换乘站"), stop("己")));

        return new FallbackService(lds, trip, stopMapper);
    }

    @Test
    @DisplayName("跨线换乘失败时给出地铁+打车联程退路，直打车改为换乘路线里程")
    void crossLineInfeasible_producesPartialTaxi() {
        @SuppressWarnings("unchecked")
        Map<String, Object> r = service().compute("甲", "己", null, "22:00", 8, 2, null);
        assertEquals("NO_SERVICE", r.get("status"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> options = (List<Map<String, Object>>) r.get("options");
        Map<String, Object> partial = options.stream()
                .filter(o -> "PARTIAL_TAXI".equals(o.get("type"))).findFirst().orElse(null);
        assertNotNull(partial, "应存在 PARTIAL_TAXI 联程退路选项");
        assertTrue(Boolean.TRUE.equals(partial.get("feasible")), "第一段末班 23:00 仍可赶上，应可行");

        @SuppressWarnings("unchecked")
        Map<String, Object> d = (Map<String, Object>) partial.get("detail");
        assertEquals("换乘站", d.get("railTo"));
        assertEquals(1.2, d.get("taxiDistanceKm"), "换乘站到目的站 1 站 × 1.2km");

        Map<String, Object> taxi = options.stream()
                .filter(o -> "TAXI_ESTIMATE".equals(o.get("type"))).findFirst().orElse(null);
        assertNotNull(taxi, "直打车方案应存在");

        @SuppressWarnings("unchecked")
        Map<String, Object> td = (Map<String, Object>) taxi.get("detail");
        assertEquals("TRANSFER_ROUTE", td.get("hopsBasis"));
        assertEquals(2, td.get("hops"), "起点到换乘站 1 站 + 换乘站到目的站 1 站");
    }
}
