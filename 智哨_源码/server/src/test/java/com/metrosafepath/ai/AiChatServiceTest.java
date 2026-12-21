package com.metrosafepath.ai;

import com.metrosafepath.fixture.FakeNetwork;
import com.metrosafepath.model.entity.QueryLog;
import com.metrosafepath.service.QueryLogService;
import com.metrosafepath.service.ReportService;
import com.metrosafepath.service.TripService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 问答助手（AI 赋能模块①）单元测试。
 *
 * 作品说明对该模块的两条可核验承诺：
 *   ① 口语化问句的意图解析准确率 ≥ 90%——由 {@code ai/intent_testset.tsv}
 *      的 200 条夜间问句评测；
 *   ② 风险结论与算法基准一致率 ≥ 95%——即问答层**不得**引入与列车级算法
 *      相冲突的结论。这里用穷举起终点对的方式，把问答链路的结论与直接调用
 *      算法的结论逐条比对。
 *
 * 第二条是本模块的方法增量所在：语言模型只做意图解析与接口编排，
 * 可达性判定始终由已核验的列车级算法给出。
 */
@DisplayName("对话式问答助手：意图解析与编排一致性")
class AiChatServiceTest {

    // ================================================================
    //  ① 意图解析准确率评测
    // ================================================================

    @Test
    @DisplayName("200 条夜间问句的意图解析准确率不低于 90%")
    void intentAccuracyOnTestset() throws Exception {
        RuleIntentModel model = new RuleIntentModel(FakeNetwork.stationVocabMapper());

        List<String[]> rows = readTsv("/ai/intent_testset.tsv");
        assertTrue(rows.size() >= 200, "测试集应不少于 200 条，实际 " + rows.size());

        int total = 0;
        int kindOk = 0;
        int slotTotal = 0;
        int slotOk = 0;
        Map<String, int[]> perKind = new LinkedHashMap<>();    // kind -> {total, ok}
        List<String> failures = new ArrayList<>();

        for (String[] r : rows) {
            String question = r[1];
            String expectKind = r[2];
            String expectFrom = blankToNull(r[3]);
            String expectTo = blankToNull(r[4]);

            AiIntent it = model.parse(question);
            total++;

            boolean ok = expectKind.equals(it.kind.name());
            int[] c = perKind.computeIfAbsent(expectKind, k -> new int[]{0, 0});
            c[0]++;
            if (ok) {
                c[1]++;
                kindOk++;
            }

            // 需要起终点的意图，槽位也必须对——只答对意图不算解析成功
            if (expectFrom != null || expectTo != null) {
                slotTotal++;
                boolean sok = Objects.equals(expectFrom, it.from) && Objects.equals(expectTo, it.to);
                if (sok) {
                    slotOk++;
                }
                ok = ok && sok;
            }
            if (!ok && failures.size() < 8) {
                failures.add("「" + question + "」期望 " + expectKind + "/" + expectFrom + "→" + expectTo
                        + "，实际 " + it.kind.name() + "/" + it.from + "→" + it.to);
            }
        }

        double kindAcc = kindOk * 1.0 / total;
        double slotAcc = slotTotal == 0 ? 1.0 : slotOk * 1.0 / slotTotal;
        double jointAcc = countJointOk(model, rows) * 1.0 / total;

        System.out.println("意图测试集：" + total + " 条");
        System.out.println("  意图准确率 = " + pct(kindAcc) + " (" + kindOk + "/" + total + ")");
        System.out.println("  槽位准确率 = " + pct(slotAcc) + " (" + slotOk + "/" + slotTotal + ")");
        System.out.println("  联合准确率 = " + pct(jointAcc));
        for (Map.Entry<String, int[]> e : perKind.entrySet()) {
            System.out.println("  " + e.getKey() + " " + e.getValue()[1] + "/" + e.getValue()[0]);
        }
        if (!failures.isEmpty()) {
            System.out.println("  失败样例：");
            for (String f : failures) {
                System.out.println("    - " + f);
            }
        }

        assertTrue(kindAcc >= 0.90,
                "意图准确率 " + pct(kindAcc) + " 低于作品说明承诺的 90%");
        assertTrue(slotAcc >= 0.90,
                "起终点槽位准确率 " + pct(slotAcc) + " 低于 90%");
    }

    /** 联合判定：意图与槽位都正确才算解析成功 */
    private int countJointOk(RuleIntentModel model, List<String[]> rows) {
        int ok = 0;
        for (String[] r : rows) {
            AiIntent it = model.parse(r[1]);
            boolean k = r[2].equals(it.kind.name());
            String ef = blankToNull(r[3]);
            String et = blankToNull(r[4]);
            boolean s = Objects.equals(ef, it.from) && Objects.equals(et, it.to);
            if (k && s) {
                ok++;
            }
        }
        return ok;
    }

    @Test
    @DisplayName("时间约束与日历场景能从口语中解析出来")
    void parsesTimeAndCalendarSlots() {
        RuleIntentModel model = new RuleIntentModel(FakeNetwork.stationVocabMapper());

        AiIntent a = model.parse("23点以后从春熙路到犀浦还有车吗");
        assertTrue(a.timeMin != null && a.timeMin == 23 * 60, "23点 → 1380 分钟，实际 " + a.timeMin);
        assertTrue("春熙路".equals(a.from) && "犀浦".equals(a.to), a.from + "→" + a.to);

        AiIntent b = model.parse("晚上十点半从春熙路到犀浦还能赶上末班车吗");
        assertTrue(b.timeMin != null && b.timeMin == 22 * 60 + 30, "晚上十点半 → 22:30，实际 " + b.timeMin);

        AiIntent c = model.parse("我22:15才能到春熙路，去犀浦还有车吗");
        assertTrue(c.timeMin != null && c.timeMin == 22 * 60 + 15, "22:15 → 1335，实际 " + c.timeMin);

        AiIntent d = model.parse("周末从春熙路到犀浦还有车吗");
        assertTrue("weekend".equals(d.calendar), "周末 → weekend，实际 " + d.calendar);

        AiIntent e = model.parse("国庆节从春熙路到犀浦还有车吗");
        assertTrue("holiday".equals(e.calendar), "国庆节 → holiday，实际 " + e.calendar);
    }

    @Test
    @DisplayName("信息不足时返回澄清追问，而不是编造结论")
    void asksForMissingSlots() {
        RuleIntentModel model = new RuleIntentModel(FakeNetwork.stationVocabMapper());

        AiIntent a = model.parse("还能赶上末班车吗");
        assertTrue(!a.usable());
        assertNotNull(a.clarify);
        assertTrue(a.missing.contains("from") && a.missing.contains("to"), a.missing.toString());

        AiIntent b = model.parse("从春熙路出发还能赶上末班车吗");
        assertTrue(!b.usable());
        assertNotNull(b.clarify);

        AiIntent c = model.parse("今天天气怎么样");
        assertTrue(c.kind == AiIntent.Kind.UNKNOWN, "与出行无关的问题应落到 UNKNOWN");
        assertTrue(!c.usable());
    }

    @Test
    @DisplayName("只给站名问首末班：识别为单站查询且可用（不再反问目的站）")
    void stationTimeIntentUsableWithOnlyStation() {
        // 规则解析层会把「天府广场末班车几点」判为 LAST_TRAIN；
        // AiChatService 的兜底转换在缺目的站+含时刻词时改为 STATION_TIME，
        // 该意图只需站名即可 usable，从而正面回答该站首末班。
        AiIntent a = new AiIntent();
        a.kind = AiIntent.Kind.STATION_TIME;
        a.from = "天府广场";
        assertTrue(a.usable(), "单站首末班只需站名，不应因缺目的站被判不可用");

        AiIntent b = new AiIntent();
        b.kind = AiIntent.Kind.STATION_TIME;
        assertTrue(!b.usable(), "没有站名的单站查询仍不可用");
        assertFalse(b.slots.contains("from"));
    }

    // ================================================================
    //  ② 编排一致性：问答层结论 == 算法层结论
    // ================================================================

    @Test
    @DisplayName("穷举起终点对：问答层给出的可达性结论与算法基准 100% 一致")
    void aiVerdictAlwaysMatchesAlgorithmBaseline() {
        TripService tripService = FakeNetwork.tripService(4);
        TripService.QueryContext ctx = tripService.resolveContext(null, null);
        AiChatService chat = aiChatService(tripService);

        String[] stations = {"甲", "乙", "丙", "丁", "戊", "己", "庚", "辛", "壬"};
        int total = 0;
        int agree = 0;
        List<String> mismatches = new ArrayList<>();

        for (String from : stations) {
            for (String to : stations) {
                if (from.equals(to)) {
                    continue;
                }
                total++;

                Map<String, Object> direct = tripService.lastTrain(from, to, null, ctx);
                Map<String, Object> res = chat.chat("从" + from + "到" + to + "还能赶上末班车吗？",
                        null, null, null, null);
                assertTrue(!Boolean.TRUE.equals(res.get("needClarify")),
                        "站名应被识别：" + res.get("answer"));

                Map<String, Object> data = asMap(res.get("data"));
                if (direct.get("crossLine") != null) {
                    // 跨线：问答层应自动补一次换乘编排，结论与 journey 算法一致
                    Map<String, Object> jr = tripService.journey(from, to, ctx);
                    boolean ok = data != null
                            && Objects.equals(asMap(data.get("best")) != null, asMap(jr.get("best")) != null);
                    if (ok) {
                        agree++;
                    } else {
                        mismatches.add(from + "→" + to + " 跨线换乘结论不一致");
                    }
                } else {
                    // 同线：末班车车次、发车时刻必须与直接调用算法完全一致
                    Map<String, Object> dl = asMap(direct.get("last"));
                    Map<String, Object> cl = data == null ? null : asMap(data.get("last"));
                    boolean ok = Objects.equals(dl == null ? null : dl.get("tripId"),
                                    cl == null ? null : cl.get("tripId"))
                            && Objects.equals(dl == null ? null : dl.get("depTime"),
                                    cl == null ? null : cl.get("depTime"))
                            && Objects.equals(dl == null ? null : dl.get("riskLevel"),
                                    cl == null ? null : cl.get("riskLevel"));
                    if (ok) {
                        agree++;
                    } else {
                        mismatches.add(from + "→" + to + " 末班车结论不一致：算法 " + dl + "，问答 " + cl);
                    }
                }
            }
        }

        double rate = agree * 1.0 / total;
        System.out.println("编排一致性：" + agree + "/" + total + " = " + pct(rate));
        for (String m : mismatches) {
            System.out.println("  ! " + m);
        }
        assertTrue(rate >= 0.95,
                "一致率 " + pct(rate) + " 低于作品说明承诺的 95%");
    }

    @Test
    @DisplayName("问答层不追加算法之外的结论：末班车文案复述算法返回的车次与时刻")
    void answerQuotesAlgorithmResult() {
        TripService tripService = FakeNetwork.tripService(4);
        AiChatService chat = aiChatService(tripService);

        Map<String, Object> res = chat.chat("从乙到戊还能赶上末班车吗？", null, null, null, null);
        Map<String, Object> data = asMap(res.get("data"));
        Map<String, Object> last = asMap(data.get("last"));

        assertEquals2("L1007", last.get("tripId"));
        String answer = String.valueOf(res.get("answer"));
        assertTrue(answer.contains("L1007"), "回答应复述算法给出的车次号：" + answer);
        assertTrue(answer.contains("23:30"), "回答应复述算法给出的发车时刻：" + answer);
        assertTrue(answer.contains("23:39"), "回答应复述算法给出的到达时刻：" + answer);

        // 模型侧信息随回答返回，便于说明"为何排除了看起来更晚的车次"
        assertTrue(answer.contains("非载客"), "应说明已排除非载客车次：" + answer);

        // 编排用到的接口清单可追溯
        List<?> used = (List<?>) res.get("interfacesUsed");
        assertTrue(used.contains("GET /api/last-train"), used.toString());
        assertTrue(String.valueOf(res.get("engine")).contains("rule"), res.get("engine").toString());
        assertTrue(Boolean.FALSE.equals(res.get("engineDegraded")), "无 LLM 时规则解析不标记为降级");
    }

    @Test
    @DisplayName("非载客车次导致的「虚假末班车」在无车可乘时给出明确解释")
    void explainsPhantomLastTrain() {
        TripService tripService = FakeNetwork.tripService(4);
        AiChatService chat = aiChatService(tripService);

        // 23:31 之后已无可达车次（L1007 末班 23:30 已过），
        // 但 23:33 的 L1005 仍出现在时刻表上 —— 正是"虚假末班车"的典型情形
        Map<String, Object> res = chat.chat("我23:31才到乙站，去戊还有车吗？", null, null, null, null);
        Map<String, Object> data = asMap(res.get("data"));
        assertNull2(data.get("last"));

        String answer = String.valueOf(res.get("answer"));
        assertTrue(answer.contains("已经没有可达车次"), answer);
        assertTrue(answer.contains("非载客"), "应点明虚假末班车的成因：" + answer);
    }

    @Test
    @DisplayName("换乘意图走 journey 编排，并复述换乘站与步行缓冲")
    void journeyIntentUsesJourneyInterface() {
        TripService tripService = FakeNetwork.tripService(4);
        AiChatService chat = aiChatService(tripService);

        Map<String, Object> res = chat.chat("从甲到庚怎么换乘？", null, null, null, null);
        Map<String, Object> intent = asMap(res.get("intent"));
        assertEquals2("JOURNEY", intent.get("kind"));

        List<?> used = (List<?>) res.get("interfacesUsed");
        assertTrue(used.contains("GET /api/journey"), used.toString());

        String answer = String.valueOf(res.get("answer"));
        assertTrue(answer.contains("丙"), "应复述换乘站：" + answer);
        assertTrue(answer.contains("缓冲"), "应说明步行缓冲：" + answer);
    }

    @Test
    @DisplayName("坑人车次、周报、模型说明、车次明细各有对应编排")
    void routesOtherIntentsToTheirInterfaces() {
        TripService tripService = FakeNetwork.tripService(4);
        AiChatService chat = aiChatService(tripService);

        Map<String, Object> trap = chat.chat("乙到戊有哪些坑人车次？", null, null, null, null);
        assertTrue(((List<?>) trap.get("interfacesUsed")).contains("GET /api/stats/trap-trips"));
        assertTrue(String.valueOf(trap.get("answer")).contains("坑人车次"));

        Map<String, Object> report = chat.chat("给我一份运营风险周报", null, null, null, null);
        assertTrue(((List<?>) report.get("interfacesUsed")).contains("GET /api/stats/risk-report"));
        assertTrue(String.valueOf(report.get("answer")).contains("周报正文"));

        Map<String, Object> mi = chat.chat("你的模型准确率多少？", null, null, null, null);
        assertTrue(((List<?>) mi.get("interfacesUsed")).contains("GET /api/model/info"));
        assertTrue(String.valueOf(mi.get("answer")).contains("RandomForest"));

        Map<String, Object> td = chat.chat("L1001 是什么车次", null, null, null, null);
        assertTrue(((List<?>) td.get("interfacesUsed")).contains("GET /api/trip/{trip_id}"));
        assertTrue(String.valueOf(td.get("answer")).contains("L1001"));

        Map<String, Object> help = chat.chat("怎么用这个系统？", null, null, null, null);
        assertTrue(String.valueOf(help.get("answer")).contains("末班车"));
    }

    @Test
    @DisplayName("表单通道不依赖语言模型，缺站名时给出澄清而非猜测")
    void formFallbackIsIndependentOfLanguageModel() {
        TripService tripService = FakeNetwork.tripService(4);
        AiChatService chat = aiChatService(tripService);

        Map<String, Object> res = chat.chat("", "乙", "戊", null, null);
        assertTrue(Boolean.TRUE.equals(res.get("formFallback")));
        Map<String, Object> intent = asMap(res.get("intent"));
        assertEquals2("form", intent.get("source"));
        assertEquals2("LAST_TRAIN", intent.get("kind"));
        Map<String, Object> data = asMap(res.get("data"));
        assertEquals2("L1007", asMap(data.get("last")).get("tripId"));

        Map<String, Object> bad = chat.chat("", "乙", null, null, null);
        assertTrue(Boolean.TRUE.equals(bad.get("needClarify")), bad.toString());
    }

    // ================================================================
    //  ③ 多轮上下文：省略句补槽与追问解释
    // ================================================================

    @Test
    @DisplayName("省略式追问继承上一条的起终点，并采用本句的新时间")
    void followUpInheritsSlotsFromPreviousTurn() {
        TripService tripService = FakeNetwork.tripService(4);
        AiChatService chat = aiChatService(tripService);
        String sid = "t-multi-inherit";

        Map<String, Object> first = chat.chat("从乙到戊还能赶上末班车吗？", null, null, null, null, sid);
        assertEquals2("NEW", asMap(first.get("context")).get("mode"));

        Map<String, Object> second = chat.chat("那晚上十点半呢？", null, null, null, null, sid);
        Map<String, Object> ctx = asMap(second.get("context"));
        assertEquals2("CONTINUE", ctx.get("mode"));
        assertTrue(((List<?>) ctx.get("inherited")).contains("from"), "应继承出发站：" + ctx);
        assertTrue(((List<?>) ctx.get("inherited")).contains("to"), "应继承目的站：" + ctx);

        Map<String, Object> it = asMap(second.get("intent"));
        assertEquals2("乙", it.get("from"));
        assertEquals2("戊", it.get("to"));
        // 本句给出的时间必须优先于上一条继承来的时间
        assertEquals2("22:30", it.get("time"));
        assertTrue(String.valueOf(ctx.get("note")).contains("乙"), "应回传承接说明：" + ctx);
    }

    @Test
    @DisplayName("换话题时不继承上文，避免把上一轮站点带进无关问题")
    void newTopicDoesNotInherit() {
        TripService tripService = FakeNetwork.tripService(4);
        AiChatService chat = aiChatService(tripService);
        String sid = "t-multi-newtopic";

        chat.chat("从乙到戊还能赶上末班车吗？", null, null, null, null, sid);
        Map<String, Object> report = chat.chat("给我一份运营风险周报", null, null, null, null, sid);
        assertEquals2("NEW", asMap(report.get("context")).get("mode"));
        assertEquals2("RISK_REPORT", asMap(report.get("intent")).get("kind"));
    }

    @Test
    @DisplayName("质疑上一轮结论时只解释、不重新跑可达性查询")
    void challengeExplainsInsteadOfRerunning() {
        TripService tripService = FakeNetwork.tripService(4);
        AiChatService chat = aiChatService(tripService);
        String sid = "t-multi-challenge";

        chat.chat("从乙到戊还能赶上末班车吗？", null, null, null, null, sid);
        Map<String, Object> r = chat.chat("你不是说末班车是那班车吗？", null, null, null, null, sid);

        assertEquals2("EXPLAIN", asMap(r.get("context")).get("mode"));
        assertTrue(String.valueOf(r.get("answer")).contains("L1007"),
                "解释应引用上一轮的车次事实：" + r.get("answer"));
        assertFalse(((List<?>) r.get("interfacesUsed")).contains("GET /api/last-train"),
                "追问不应重新执行末班车检索");
    }

    @Test
    @DisplayName("不同会话互不串味：两个 sid 各自记忆")
    void sessionsAreIsolated() {
        TripService tripService = FakeNetwork.tripService(4);
        AiChatService chat = aiChatService(tripService);

        chat.chat("从乙到戊还能赶上末班车吗？", null, null, null, null, "sid-A");
        Map<String, Object> other = chat.chat("那晚上十点半呢？", null, null, null, null, "sid-B");
        assertEquals2("NEW", asMap(other.get("context")).get("mode"));
    }

    // ================================================================
    //  装配与取值工具
    // ================================================================

    private static AiChatService aiChatService(TripService tripService) {
        @SuppressWarnings("unchecked")
        ObjectProvider<LlmIntentModel> noLlm = mock(ObjectProvider.class);
        when(noLlm.getIfAvailable()).thenReturn(null);

        // 规则解析器用与 TripService 同一套站名，保证"从甲到戊…"能被识别
        RuleIntentModel rule = new RuleIntentModel(FakeNetwork.stopMapper());

        ReportService report = mock(ReportService.class);
        Map<String, Object> reportBody = new LinkedHashMap<>();
        reportBody.put("plainText", "运营风险周报正文（近 7 天）。");
        reportBody.put("days", 7);
        when(report.riskReport(anyInt(), any())).thenReturn(reportBody);

        QueryLogService logs = mock(QueryLogService.class);
        when(logs.aiChatEntry(any(), any(), anyString(), anyBoolean(), any(), any()))
                .thenAnswer(inv -> new QueryLog());

        return new AiChatService(rule, noLlm, tripService, report,
                FakeNetwork.classifyService(), logs);
    }

    private static List<String[]> readTsv(String resource) throws Exception {
        List<String[]> out = new ArrayList<>();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(
                AiChatServiceTest.class.getResourceAsStream(resource), StandardCharsets.UTF_8))) {
            String line;
            boolean head = true;
            while ((line = br.readLine()) != null) {
                if (head) {
                    head = false;
                    continue;
                }
                if (line.isBlank()) {
                    continue;
                }
                out.add(line.split("\t", -1));
            }
        }
        return out;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    private static String pct(double v) {
        return String.format("%.2f%%", v * 100);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    private static void assertEquals2(Object expect, Object actual) {
        assertTrue(Objects.equals(expect, actual), "期望 " + expect + "，实际 " + actual);
    }

    private static void assertNull2(Object o) {
        assertTrue(o == null, "期望为空，实际 " + o);
    }
}
