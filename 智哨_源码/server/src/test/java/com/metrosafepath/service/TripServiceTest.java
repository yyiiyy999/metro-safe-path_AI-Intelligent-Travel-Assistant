package com.metrosafepath.service;

import com.metrosafepath.fixture.FakeNetwork;
import com.metrosafepath.mapper.TripMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;

/**
 * 列车级可达性校验算法单元测试（作品说明承诺的"1 号线、3 号线典型场景单元测试"）。
 *
 * 覆盖：
 *   1. 以单次列车为最小校验单元——区间车 / 跳停快车不被当作末班车推荐；
 *   2. 到发时刻取自真实时刻表，而非任何硬编码步长；
 *   3. 非载客车次经模型前置过滤，单独以风险等级输出；
 *   4. 日历（工作日 / 周末 / 节假日）真正参与车次过滤；
 *   5. "目标车次锁定反推"换乘决策算法，含步行缓冲时间的作用；
 *   6. 无一次换乘路径时给出可解释的错误。
 *
 * 测试夹具用两条线路模拟 1 号线与 3 号线（含换乘站），使断言不依赖
 * MySQL / MongoDB 是否在运行。
 */
@DisplayName("列车级可达性校验与换乘反推算法")
class TripServiceTest {

    private static final String L1 = FakeNetwork.L1;
    private static final String L3 = FakeNetwork.L3;
    private static final String L7 = FakeNetwork.L7;
    /** 换乘站（1 号线与 3 号线共用） */
    private static final String XFER = FakeNetwork.XFER;

    private TripService service(int transferBufferMin, String... serviceIds) {
        return new TripService(
                FakeNetwork.stopMapper(),
                FakeNetwork.routeMapper(),
                FakeNetwork.tripMapper(),
                FakeNetwork.stopTimeMapper(),
                FakeNetwork.transferMapper(transferBufferMin),
                FakeNetwork.tripFeatureMapper(),
                FakeNetwork.calendarService(serviceIds.length == 0
                        ? new String[]{"DAILY"} : serviceIds),
                FakeNetwork.classifyService(),
                new com.metrosafepath.service.TransferTimeService(
                        FakeNetwork.transferMapper(transferBufferMin), FakeNetwork.stopMapper()),
                FakeNetwork.directExecutor());
    }

    private TripService service() {
        return service(4);
    }

    private TripService.QueryContext ctx(TripService svc) {
        return svc.resolveContext(null, null);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object o) {
        return (Map<String, Object>) o;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Object o) {
        return o == null ? List.of() : (List<Map<String, Object>>) o;
    }

    // ================================================================
    //  1. 列车级校验：末班车必须是"真正到达目的站"的车次
    // ================================================================

    @Test
    @DisplayName("末班车取真正可达的最晚车次，区间车不计入可达候选")
    void lastTrain_picksLatestReachableTrip() {
        TripService svc = service();
        Map<String, Object> r = svc.lastTrainInLine("乙", "戊", L1, null, ctx(svc));

        Map<String, Object> last = map(r.get("last"));
        assertNotNull(last);
        assertEquals("L1007", last.get("tripId"), "可达候选中发车最晚的是跳停快车 L1007（23:30）");
        assertEquals("23:30", last.get("depTime"));
        assertEquals("23:39", last.get("arrTime"));
        assertEquals("大站快车", last.get("typeText"));
        assertEquals("LOW", last.get("riskLevel"));
        assertEquals(5, r.get("reachableCount"));
        assertEquals(Boolean.FALSE, r.get("none"));
    }

    @Test
    @DisplayName("区间车（经过起点但到不了目的站）被识别为坑人车次，并发告警")
    void lastTrain_flagsTrapTrips() {
        TripService svc = service();
        Map<String, Object> r = svc.lastTrainInLine("乙", "戊", L1, null, ctx(svc));

        assertEquals(2, r.get("trapCount"), "L1002 与 L1006 均为终点为换乘站的区间车");
        assertEquals(1, r.get("warnCount"), "只有比末班车更晚的坑人车次才构成告警");

        List<Map<String, Object>> traps = list(r.get("traps"));
        assertEquals(1, traps.size());
        assertEquals("L1006", traps.get(0).get("tripId"));
        assertEquals("23:43", traps.get(0).get("depTime"));
        assertTrue(String.valueOf(traps.get(0).get("reason")).contains("区间车"));
    }

    @Test
    @DisplayName("出发时刻晚于所有可达车次时返回 none，且不把更早的坑人车次当告警")
    void lastTrain_noneWhenDepartureTooLate() {
        TripService svc = service();
        Map<String, Object> r = svc.lastTrainInLine("乙", "戊", L1, 23 * 60 + 35, ctx(svc));

        assertNull(r.get("last"));
        assertEquals(Boolean.TRUE, r.get("none"));
        assertEquals(0, r.get("reachableCount"));
        assertEquals(1, r.get("trapCount"), "仅剩下比 23:35 更晚的 L1006");
        assertEquals(1, r.get("warnCount"));
        assertEquals(0, r.get("nonServiceCount"), "L1005 早于用户到站时刻，与本次查询无关");
    }

    // ================================================================
    //  2. 真实到发时刻，而非硬编码步长
    // ================================================================

    @Test
    @DisplayName("到发时刻取自停靠序列真实数据，不使用固定站间步长")
    void lastTrain_usesRealStopTimes() {
        TripService svc = service();
        Map<String, Object> r = svc.lastTrainInLine("甲", "戊", L1, null, ctx(svc));
        List<Map<String, Object>> stops = list(map(r.get("last")).get("stops"));

        assertEquals(4, stops.size(), "L1007 跳停换乘站，仅停靠 4 站");
        assertEquals("甲", stops.get(0).get("name"));
        assertEquals("23:27", stops.get(0).get("arrTime"));
        assertEquals("乙", stops.get(1).get("name"));
        assertEquals("丁", stops.get(2).get("name"));
        // 乙 → 丁 真实间隔 6 分钟；若按固定 2 分钟/站建模会得到 23:32，此处必须为 23:36
        assertEquals("23:36", stops.get(2).get("arrTime"));
        assertEquals("戊", stops.get(3).get("name"));
        assertEquals(Boolean.TRUE, stops.get(0).get("isTerminal"), "甲是 1 号线正规终点站");
        assertEquals(Boolean.FALSE, stops.get(1).get("isTransfer"), "乙不是换乘站");
    }

    @Test
    @DisplayName("行程时长来自真实时刻差，而非站数×常数")
    void lastTrain_travelMinutesFromRealTimes() {
        TripService svc = service();
        Map<String, Object> r = svc.lastTrainInLine("甲", "戊", L1, null, ctx(svc));
        Map<String, Object> last = map(r.get("last"));
        assertEquals(12, last.get("travelMin"), "23:27 → 23:39，共 12 分钟");
        assertEquals(4, last.get("stopCount"));
        assertEquals("DERIVED", last.get("dataSource"));
    }

    @Test
    @DisplayName("停靠序列中的换乘站标记来自路网拓扑")
    void lastTrain_marksTransferStation() {
        TripService svc = service();
        // 甲 → 丙（丙为 1/3 号线换乘站）：末班车是 L1006 区间车，站序完整为 甲、乙、丙
        Map<String, Object> r = svc.lastTrainInLine("甲", XFER, L1, null, ctx(svc));
        Map<String, Object> last = map(r.get("last"));
        assertEquals("L1006", last.get("tripId"));

        List<Map<String, Object>> stops = list(last.get("stops"));
        assertEquals(3, stops.size());
        assertEquals("甲", stops.get(0).get("name"));
        assertEquals("乙", stops.get(1).get("name"));
        assertEquals("丙", stops.get(2).get("name"));
        assertEquals(Boolean.TRUE, stops.get(2).get("isTransfer"), "丙由 stops 表同名站关系识别为换乘站");
        assertEquals(Boolean.FALSE, stops.get(2).get("isTerminal"), "丙不是 1 号线正规终点");
        assertEquals(Boolean.TRUE, stops.get(0).get("isTerminal"), "甲是 1 号线正规终点");

        // 停靠序列条（前端 routeStrip）所需的单一显示时刻：中途站取发车、终点站取到达
        assertEquals(stops.get(0).get("depTime"), stops.get(0).get("time"), "中途站 time 取发车时刻");
        assertEquals(stops.get(2).get("arrTime"), stops.get(2).get("time"), "终点站 time 取到达时刻");
        // 分叉标记恒存在（本夹具无支线站，故一律为 false；真实路网由 stops.seq>=100 判定）
        assertEquals(Boolean.FALSE, stops.get(1).get("isFork"));
        assertEquals(Boolean.FALSE, stops.get(1).get("afterFork"));

        // next 是「下一班」摘要（不含停靠序列），只回发车信息，避免响应体膨胀
        Map<String, Object> next = map(svc.lastTrainInLine("乙", "戊", L1, null, ctx(svc)).get("next"));
        assertEquals("L1001", next.get("tripId"), "可达候选中发车最早的一班");
        assertEquals("22:03", next.get("depTime"), "取出发站(乙)时刻，而非始发站(甲)时刻");
    }

    // ================================================================
    //  3. 非载客车次：模型前置过滤
    // ================================================================

    @Test
    @DisplayName("模型判定非载客的车次不进入可达候选，单独输出风险等级")
    void lastTrain_filtersNonServiceTrips() {
        TripService svc = service();
        Map<String, Object> r = svc.lastTrainInLine("乙", "戊", L1, null, ctx(svc));

        assertEquals(1, r.get("nonServiceCount"));
        List<Map<String, Object>> ns = list(r.get("nonService"));
        assertEquals("L1005", ns.get(0).get("tripId"));
        assertEquals("23:33", ns.get(0).get("depTime"));
        assertEquals("HIGH", ns.get(0).get("riskLevel"), "载客概率 0.05 < 0.10 应为 HIGH");
        assertEquals(0.05, (Double) ns.get(0).get("serviceProb"), 1e-6);
        assertTrue(String.valueOf(ns.get(0).get("reason")).contains("非载客"));

        // 关键：非载客车次不得出现在可达候选或坑人车次里
        assertFalse("L1005".equals(map(r.get("last")).get("tripId")));
        for (Map<String, Object> t : list(r.get("traps"))) {
            assertFalse("L1005".equals(t.get("tripId")));
        }
    }

    @Test
    @DisplayName("模型结论随响应返回，便于说明判定来源")
    void lastTrain_reportsModelBrief() {
        TripService svc = service();
        Map<String, Object> model = map(
                svc.lastTrainInLine("乙", "戊", L1, null, ctx(svc)).get("model"));
        assertEquals(Boolean.TRUE, model.get("available"));
        assertEquals("test-rf-v1", model.get("modelVersion"));
        assertEquals(0.30, (Double) model.get("threshold"), 1e-9);
    }

    // ================================================================
    //  4. 日历过滤
    // ================================================================

    @Test
    @DisplayName("日历参数经 service_id 集合真正参与车次过滤")
    void lastTrain_calendarFilterApplied() {
        TripService dailyOnly = service(4, "DAILY");
        int withoutPeak = (Integer) dailyOnly.lastTrainInLine("乙", "戊", L1, null, ctx(dailyOnly))
                .get("reachableCount");

        TripService withPeak = service(4, "DAILY", "WKD");
        int withPeakCount = (Integer) withPeak.lastTrainInLine("乙", "戊", L1, null, ctx(withPeak))
                .get("reachableCount");

        assertEquals(5, withoutPeak);
        assertEquals(6, withPeakCount, "工作日高峰加密车次 L2001 只在工作日图下参与");
        assertEquals(1, withPeakCount - withoutPeak);
    }

    @Test
    @DisplayName("服务层把解析出的 service_id 集合下推到数据访问层")
    void lastTrain_passesServiceIdsToMapper() {
        TripMapper mapper = FakeNetwork.tripMapper();
        TripService svc = new TripService(
                FakeNetwork.stopMapper(), FakeNetwork.routeMapper(), mapper,
                FakeNetwork.stopTimeMapper(), FakeNetwork.transferMapper(),
                FakeNetwork.tripFeatureMapper(), FakeNetwork.calendarService("DAILY", "WKD"),
                FakeNetwork.classifyService(),
                new com.metrosafepath.service.TransferTimeService(
                        FakeNetwork.transferMapper(), FakeNetwork.stopMapper()),
                FakeNetwork.directExecutor());
        svc.lastTrainInLine("乙", "戊", L1, null, ctx(svc));

        ArgumentCaptor<List<String>> captor = ArgumentCaptor.forClass(List.class);
        verify(mapper, atLeastOnce()).findByRoute(anyString(), captor.capture());
        boolean sawWkd = false;
        for (List<String> ids : captor.getAllValues()) {
            if (ids.contains("WKD")) {
                sawWkd = true;
            }
        }
        assertTrue(sawWkd, "查询必须把当日 service_id 下推到 SQL 过滤，而不是取回后在内存里丢弃");
    }

    // ================================================================
    //  5. 目标车次锁定反推
    // ================================================================

    @Test
    @DisplayName("锁定目标车次反推起点最晚可乘车次，并计入步行缓冲")
    void journey_reverseLocksTargetTrip() {
        TripService svc = service(4);
        Map<String, Object> r = svc.journey("乙", "庚", ctx(svc));

        Map<String, Object> transfer = map(r.get("transfer"));
        assertEquals("丙", transfer.get("station"));
        assertEquals(4, transfer.get("minTransferMin"));
        assertEquals(List.of("1号线", "3号线"), transfer.get("lines"));

        Map<String, Object> best = map(r.get("best"));
        assertEquals("23:23", best.get("latestDeparture"), "反推得到的起点最晚出发时刻");
        assertEquals("23:26", best.get("arriveTransfer"));
        assertEquals("23:30", best.get("departTransfer"), "锁定的目标车次在换乘站的发车时刻");
        assertEquals("23:38", best.get("arriveDestination"));
        assertEquals(4, best.get("walkBufferMin"));
        assertEquals(4, best.get("slackMin"));
        assertEquals(15, best.get("totalMin"));
        assertTrue(String.valueOf(best.get("advice")).contains("23:23"));

        List<Map<String, Object>> segs = list(r.get("segs"));
        assertEquals(2, segs.size());
        Map<String, Object> seg1 = map(segs.get(0).get("seg"));
        Map<String, Object> seg2 = map(segs.get(1).get("seg"));
        assertEquals("L1004", map(seg1.get("last")).get("tripId"), "第一段锁定 L1004（23:23 发车）");
        assertEquals("L3002", map(seg2.get("last")).get("tripId"), "第二段锁定目标车次 L3002");
        assertEquals(1, seg1.get("trapCount"));
        assertEquals("L1007", list(seg1.get("traps")).get(0).get("tripId"),
                "跳停换乘站的快车对该段乘客即为坑人车次");
        assertEquals(1, seg2.get("trapCount"));
        assertEquals("L3003", list(seg2.get("traps")).get(0).get("tripId"),
                "第二段中终点为中途站的区间车构成坑人车次");
        // error 键恒存在：可行段为 null，不可行段为文案——前端据此渲染 FR-C4-01 结论
        assertTrue(seg1.containsKey("error"), "契约要求 seg.error 恒定存在");
        assertNull(seg1.get("error"), "可行段 error 为 null");
        assertEquals(Boolean.FALSE, seg1.get("none"));
    }

    @Test
    @DisplayName("步行缓冲时间会改变反推结果，说明其确实参与计算")
    void journey_walkBufferChangesResult() {
        // 缓冲 4 分钟：23:28 才到换乘站的 L1008 接不上 23:30 的目标车次 → 只能选 L1004
        TripService tight = service(4);
        Map<String, Object> r4 = tight.journey("乙", "庚", ctx(tight));
        assertEquals("23:23", map(r4.get("best")).get("latestDeparture"));

        // 缓冲放宽到 2 分钟：L1008（23:25 发车、23:28 到达）即可接续 → 出发时刻整体后移
        TripService loose = service(2);
        Map<String, Object> r2 = loose.journey("乙", "庚", ctx(loose));
        Map<String, Object> best = map(r2.get("best"));
        assertEquals("23:25", best.get("latestDeparture"));
        assertEquals("23:28", best.get("arriveTransfer"));
        assertEquals(2, best.get("walkBufferMin"));
        assertEquals("L1008",
                map(map(list(r2.get("segs")).get(0).get("seg")).get("last")).get("tripId"));
    }

    @Test
    @DisplayName("候选换乘站唯一时无备选方案，且候选数随响应返回")
    void journey_reportsCandidateStations() {
        TripService svc = service();
        Map<String, Object> r = svc.journey("乙", "庚", ctx(svc));
        assertEquals(1, r.get("candidateTransferStations"));
        assertEquals(0, list(r.get("alternatives")).size());
    }

    @Test
    @DisplayName("同线两站提示改用单段校验接口")
    void journey_sameLineHint() {
        TripService svc = service();
        Map<String, Object> r = svc.journey("甲", "戊", ctx(svc));
        assertEquals(Boolean.TRUE, r.get("sameLine"));
        assertEquals(List.of(L1), r.get("lineIds"));
    }

    @Test
    @DisplayName("无一次换乘路径时给出可解释错误")
    void journey_noOneTransferPath() {
        TripService svc = service();
        Map<String, Object> r = svc.journey("乙", "壬", ctx(svc));
        assertNotNull(r.get("error"));
        assertTrue(String.valueOf(r.get("error")).contains("换乘"));
    }

    @Test
    @DisplayName("单段查询遇跨线时提示改用换乘接口")
    void lastTrain_crossLineHint() {
        TripService svc = service();
        Map<String, Object> r = svc.lastTrain("乙", "庚", null, ctx(svc));
        assertEquals(Boolean.TRUE, r.get("crossLine"));
        assertEquals(List.of(L1), r.get("fromLines"));
        assertEquals(List.of(L3), r.get("toLines"));
    }

    // ================================================================
    //  6. 目录与统计
    // ================================================================

    @Test
    @DisplayName("站点目录含换乘站与正规终点标记")
    void stops_exposesTopologyFlags() {
        TripService svc = service();
        Map<String, Object> r = svc.stops(ctx(svc));
        assertEquals(3, r.get("lineCount"));
        assertEquals(9, r.get("stationCount"));
        assertEquals(1, r.get("transferStationCount"), "丙是唯一换乘站");
    }

    @Test
    @DisplayName("线路目录给出正规终点站集合，用于判定坑人车次")
    void routes_exposesTerminals() {
        TripService svc = service();
        Map<String, Object> r = svc.routes();
        assertEquals(3, r.get("lineCount"));
        List<Map<String, Object>> lines = list(r.get("lines"));
        Map<String, Object> l1 = lines.stream()
                .filter(x -> L1.equals(x.get("id"))).findFirst().orElseThrow();
        assertEquals(List.of("甲", "戊"), l1.get("terminals"));
        assertEquals("real", l1.get("timetableSource"));
    }

    @Test
    @DisplayName("车次目录只列模型判定为载客的车次")
    void trips_excludesNonService() {
        TripService svc = service();
        Map<String, Object> r = svc.trips(ctx(svc));
        List<Map<String, Object>> items = list(r.get("trips"));
        assertTrue(items.size() > 0);
        for (Map<String, Object> t : items) {
            assertFalse("L1005".equals(t.get("id")), "非载客车次不得出现在车次目录");
            assertEquals("LOW", t.get("riskLevel"));
            // 前端下拉需要"起点 → 终点"，起点取该线路首站
            assertNotNull(t.get("start"), "车次目录需返回起点站名");
            assertNotNull(t.get("end"));
        }
    }

    @Test
    @DisplayName("车次明细给出模型结论与逐站真实时刻")
    void tripDetail_reportsModelVerdict() {
        TripService svc = service();
        Map<String, Object> r = svc.tripDetail("L1005");
        assertNotNull(r);
        assertEquals(Boolean.FALSE, r.get("isService"), "L1005 被模型判定为非载客");
        assertEquals("HIGH", r.get("riskLevel"));
        assertEquals(5, r.get("stopCount"));

        Map<String, Object> ok = svc.tripDetail("L1001");
        assertEquals(Boolean.TRUE, ok.get("isService"));
        // 展示层统一 HH:MM（与全站其它接口一致），原始 HH:MM:SS 不再外露
        assertEquals("22:00", list(ok.get("stops")).get(0).get("depTime"));
        assertEquals("22:00", list(ok.get("stops")).get(0).get("time"),
                "停靠序列条使用的单一时刻与 depTime 同源");
        assertEquals("下行", ok.get("dir"), "前端表头直接显示的运行方向");
        assertNotNull(ok.get("calendar"), "车次明细回填运营日历说明");
    }

    @Test
    @DisplayName("坑人车次统计按线路与折返终点聚合，非载客车次单列")
    void trapStats_aggregatesNetwork() {
        TripService svc = service();
        Map<String, Object> r = svc.trapStats(ctx(svc));

        assertEquals(3, r.get("total"), "L1002、L1006（终点为换乘站）与 L3003（终点为己）");
        assertEquals(1, r.get("nonServiceTrips"), "L1005 由模型识别为非载客");
        assertEquals(12, r.get("serviceTrips"), "13 个车次中 L1005 为非载客，其余 12 个载客");
        assertEquals(13, r.get("classifiedTrips"));
        assertEquals(3, r.get("lineCount"));

        Map<String, Object> byLine = new LinkedHashMap<>();
        for (Map<String, Object> x : list(r.get("byLine"))) {
            byLine.put(String.valueOf(x.get("lineId")), x);
        }
        assertEquals(2, map(byLine.get(L1)).get("count"));
        assertEquals(8, map(byLine.get(L1)).get("serviceTrips"));
        assertEquals(1, map(byLine.get(L3)).get("count"));
        assertEquals(3, map(byLine.get(L3)).get("serviceTrips"));
        assertEquals("1号线", list(r.get("byLine")).get(0).get("line"), "按坑人车次数倒序");
    }

    @Test
    @DisplayName("线路时刻表来源随响应返回，避免把推演数据当作真实结论")
    void lineInfo_carriesTimetableSource() {
        TripService svc = service();
        Map<String, Object> r = svc.lastTrainInLine("乙", "戊", L1, null, ctx(svc));
        assertEquals("real", map(r.get("line")).get("timetableSource"));
        assertEquals("REAL", map(r.get("line")).get("dataCoverage"));

        List<Map<String, Object>> lines = list(svc.stops(ctx(svc)).get("lines"));
        Map<String, Object> est = lines.stream()
                .filter(x -> L7.equals(x.get("id"))).findFirst().orElseThrow();
        assertEquals("estimated", est.get("timetableSource"));
    }

    @Test
    @DisplayName("未知线路给出可解释错误")
    void lastTrainInLine_unknownLine() {
        TripService svc = service();
        Map<String, Object> r = svc.lastTrainInLine("乙", "戊", "lX", null, ctx(svc));
        assertNotNull(r.get("error"));
    }

    @Test
    @DisplayName("同站出发到达被拒绝")
    void lastTrain_sameStationRejected() {
        TripService svc = service();
        Map<String, Object> r = svc.lastTrain("乙", "乙", null, ctx(svc));
        assertNotNull(r.get("error"));
        assertTrue(String.valueOf(r.get("error")).contains("不能相同"));
    }

    @Test
    @DisplayName("日期解析支持 yyyy-MM-dd 与 yyyyMMdd；非法日期显式报错而不是静默回退")
    void resolveContext_parsesDates() {
        TripService svc = service();
        assertEquals("2026-10-01", svc.resolveContext("2026-10-01", "auto").getDate().toString());
        assertEquals("2026-10-01", svc.resolveContext("20261001", "auto").getDate().toString());
        // v1.1 起非法日期不再静默回退到今天：回退会让用户以为查的是节假日方案，
        // 实际拿到的是工作图结果，属于"看起来成功、其实答错"的隐性错误
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> svc.resolveContext("bad-date", "weekend"));
        assertTrue(String.valueOf(e.getMessage()).contains("日期格式不合法"));
        TripService.QueryContext c3 = svc.resolveContext(null, "weekend");
        assertNotNull(c3.getDate());
        assertEquals("weekend", c3.getCalendarPref());
        assertNotNull(c3.describe().get("note"));
    }

    @Test
    @DisplayName("响应结构稳定：关键字段始终存在")
    void responseKeysStable() {
        TripService svc = service();
        Map<String, Object> r = svc.lastTrainInLine("乙", "戊", L1, null, ctx(svc));
        for (String k : new String[]{"line", "last", "next", "traps", "trapCount", "warnCount",
                "nonService", "nonServiceCount", "reachableCount", "none", "calendar",
                "calendarInfo", "model"}) {
            assertTrue(r.containsKey(k), "缺少字段 " + k);
        }
        // calendar 必须是可直接拼进文案的字符串；结构化信息另走 calendarInfo
        assertTrue(r.get("calendar") instanceof String, "calendar 应为字符串（前端直接拼接展示）");
        assertTrue(r.get("calendarInfo") instanceof Map, "calendarInfo 应为结构化对象");
        assertEquals(r.get("calendar"), map(r.get("calendarInfo")).get("note"),
                "calendar 与 calendarInfo.note 同源");
        assertEquals(new ArrayList<>(list(r.get("traps"))), list(r.get("traps")));
    }
}
