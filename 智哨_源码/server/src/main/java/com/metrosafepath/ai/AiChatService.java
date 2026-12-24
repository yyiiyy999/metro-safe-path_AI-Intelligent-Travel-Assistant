package com.metrosafepath.ai;

import com.metrosafepath.service.QueryLogService;
import com.metrosafepath.service.ReportService;
import com.metrosafepath.service.StationInfoService;
import com.metrosafepath.service.TripClassifyService;
import com.metrosafepath.service.TripService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 对话式出行问答助手（作品说明 AI 赋能模块①）。
 *
 * 严格的三段式边界：
 *   ① 语言理解：由 IntentModel 把口语化提问解析为 {意图, 起终点, 时间约束}，
 *      可替换为真 LLM，也可降级为规则解析；
 *   ② 接口编排：按意图回填既有 RESTful 接口（末班车 / 换乘 / 车次 / 统计 / 模型），
 *      **不做任何可达性推断**；
 *   ③ 结果转译：把算法返回的结构化结果转成口语化风险解释。
 *
 * 因此可达性判定始终来自已实地核验的列车级算法，问答层不产生新结论——
 * 这是与通用聊天机器人的方法增量所在。
 */
@Service
public class AiChatService {

    private static final String HELP_TEXT =
            "我可以回答这几类问题：\n"
            + "1. 末班车：「从春熙路到犀浦还能赶上末班车吗」「23点以后从XX到XX还有车吗」\n"
            + "2. 换乘：「从XX到XX怎么换乘」「XX到XX换乘来得及吗」\n"
            + "3. 坑人车次：「XX站有哪些坑人车次」「为什么推荐的末班车到不了」\n"
            + "4. 运营风险周报：「给我一份运营风险周报」「哪些线路夜间查询最多」\n"
            + "5. 模型说明：「你的模型准确率多少」「用了哪些特征」\n"
            + "所有可达性结论都由列车级算法给出；若外部语言模型不可用，会自动降级为表单查询。";

    private final RuleIntentModel ruleModel;
    private final ObjectProvider<LlmIntentModel> llmProvider;
    private final TripService tripService;
    private final ReportService reportService;
    private final TripClassifyService classifyService;
    private final QueryLogService queryLogService;
    private final ChatMemory chatMemory;
    private final ChatContextResolver contextResolver;
    /** 规则知识库：无 LLM Key 时的检索兜底 */
    private final KnowledgeBase knowledgeBase;
    /** 单站首末班查询（可选依赖：测试构造器不注入，运行时由 Spring 注入） */
    private StationInfoService stationInfoService;

    @Autowired(required = false)
    public void setStationInfoService(StationInfoService stationInfoService) {
        this.stationInfoService = stationInfoService;
    }

    /** 问句是否是在问某站的时刻（首班/末班/几点/收车），用于兜底转换意图。 */
    private static boolean asksStationTime(String q) {
        if (q == null) return false;
        String s = q.toLowerCase();
        return s.contains("末班") || s.contains("首班") || s.contains("几点")
                || s.contains("收车") || s.contains("发车时间") || s.contains("时刻表")
                || s.contains("最晚") || s.contains("最早");
    }

    @Autowired
    public AiChatService(RuleIntentModel ruleModel,
                         ObjectProvider<LlmIntentModel> llmProvider,
                         TripService tripService,
                         ReportService reportService,
                         TripClassifyService classifyService,
                         QueryLogService queryLogService,
                         ChatMemory chatMemory,
                         ChatContextResolver contextResolver,
                         KnowledgeBase knowledgeBase) {
        this.ruleModel = ruleModel;
        this.llmProvider = llmProvider;
        this.tripService = tripService;
        this.reportService = reportService;
        this.classifyService = classifyService;
        this.queryLogService = queryLogService;
        this.chatMemory = chatMemory;
        this.contextResolver = contextResolver;
        this.knowledgeBase = knowledgeBase;
    }

    /** 单测与脚本用的简化装配：自带一份内存会话表与内置知识库 */
    public AiChatService(RuleIntentModel ruleModel,
                         ObjectProvider<LlmIntentModel> llmProvider,
                         TripService tripService,
                         ReportService reportService,
                         TripClassifyService classifyService,
                         QueryLogService queryLogService) {
        this(ruleModel, llmProvider, tripService, reportService, classifyService, queryLogService,
                new ChatMemory(), new ChatContextResolver(), new KnowledgeBase());
    }

    /** 当前生效的意图解析实现：优先 LLM，缺失时用规则解析 */
    private IntentModel model() {
        LlmIntentModel llm = llmProvider.getIfAvailable();
        return llm != null ? llm : ruleModel;
    }

    /**
     * 单轮入口（无会话记忆）：保留给脚本、单测与老调用方。
     */
    public Map<String, Object> chat(String question, String from, String to,
                                    String date, String calendar) {
        return chat(question, from, to, date, calendar, null);
    }

    /**
     * 问答入口（带会话记忆）。
     *
     * @param question 口语化提问
     * @param from     表单兜底：出发站（传了就走表单通道，不依赖语言模型）
     * @param to       表单兜底：目的站
     * @param date     表单兜底：日期
     * @param calendar 表单兜底：日历场景
     * @param sessionId 会话标识；为空时服务端新建一个并在响应里回传，
     *                  前端下一句带上它就能接上上下文
     */
    public Map<String, Object> chat(String question, String from, String to,
                                    String date, String calendar, String sessionId) {
        ChatSession session = chatMemory.get(sessionId);
        IntentModel engine = model();
        // 历史只交给解析器：规则解析忽略它，大模型用它消解指代
        AiIntent intent = engine.parse(question, session.turns());

        boolean formMode = (from != null && !from.isBlank()) || (to != null && !to.isBlank());
        // LLM 解析结果的规则校验：语言模型可能输出近似但不存在的站名
        // （"春熙路地铁站"），不合法就整体回退规则解析 —— 宁可笨一点，不可错一点。
        if (!formMode && "llm".equals(intent.source)
                && (intent.from != null || intent.to != null)
                && !stationsValid(intent)) {
            intent = ruleModel.parse(question);
        }
        // 站名归一化复用 TripService 的口径（全角空格 / 首尾空白）
        intent.from = TripService.normalizeStation(intent.from);
        intent.to = TripService.normalizeStation(intent.to);
        // 「天府广场末班车几点」这类只给站名、问首末班时刻的问题，本意是查该站首末班，
        // 不是查 OD 路线。原先被判成 LAST_TRAIN 后因缺目的站而反问，用户觉得"不正面回答"。
        // 这里统一兜底（规则/LLM 解析都覆盖）：有站名、无目的站、问句含时刻词 → 转单站首末班意图。
        if (!formMode && intent.kind == AiIntent.Kind.LAST_TRAIN
                && intent.from != null && !intent.from.isBlank()
                && (intent.to == null || intent.to.isBlank())
                && asksStationTime(question)) {
            intent.kind = AiIntent.Kind.STATION_TIME;
            intent.clarify = null;
            intent.missing.clear();
        }
        if (formMode) {
            AiIntent.Kind k = (intent.kind == AiIntent.Kind.JOURNEY || intent.kind == AiIntent.Kind.TRAP)
                    ? intent.kind : AiIntent.Kind.LAST_TRAIN;
            AiIntent f = new AiIntent();
            f.kind = k;
            f.from = from != null && !from.isBlank() ? from : intent.from;
            f.to = to != null && !to.isBlank() ? to : intent.to;
            f.date = date != null && !date.isBlank() ? date : intent.date;
            f.calendar = calendar != null && !calendar.isBlank() ? calendar : intent.calendar;
            f.timeMin = intent.timeMin;
            f.raw = question;
            f.source = "form";
            f.confidence = 1.0;
            if (f.from != null) {
                f.slots.add("from");
            }
            if (f.to != null) {
                f.slots.add("to");
            }
            if (!f.usable()) {
                f.clarify = "表单查询需要同时提供出发站与目的站。";
                f.missing.add(f.from == null ? "from" : "to");
            }
            intent = f;
        }

        // ---- 多轮上下文：只在自由输入通道补槽；表单通道以表单填的为准
        ChatContextResolver.Resolution resolution = new ChatContextResolver.Resolution();
        if (!formMode) {
            resolution = contextResolver.resolve(intent, session, question);
        }
        if (resolution.mode == ChatContextResolver.Mode.EXPLAIN) {
            return explain(question, intent, resolution, engine, session);
        }

        TripService.QueryContext ctx = tripService.resolveContext(intent.date, intent.calendar);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("question", question);
        out.put("intent", intent.describe());
        out.put("engine", engine.name());
        out.put("engineDegraded", engine.degraded());
        out.put("formFallback", formMode);
        out.put("interfacesUsed", new ArrayList<String>());
        out.put("notice", "可达性结论由列车级算法给出；语言模型只做意图解析与接口编排。");
        putContext(out, session, resolution);
        putTopLevelContext(out, session, intent, resolution);

        // 规则知识库检索兜底：① 意图解析不出（UNKNOWN）；② 只命中"末班/几点"等词但没识别出站名
        // （如"地铁几点停运"）。这类常识问题从内置知识库检索，无 LLM Key 也能正面回答。
        if (intent.kind == AiIntent.Kind.UNKNOWN
                || (intent.kind == AiIntent.Kind.LAST_TRAIN
                    && (intent.from == null || intent.from.isBlank())
                    && (intent.to == null || intent.to.isBlank()))) {
            Map<String, Object> kb = knowledgeBase.search(question);
            if (kb != null) {
                intent.kind = AiIntent.Kind.KNOWLEDGE;
                out.put("interfacesUsed", List.of("knowledge-base"));
                String ans = renderKnowledge(kb);
                out.put("answer", ans);
                out.put("needClarify", false);
                out.put("data", kb);
                record(session, question, intent, kb, ans);
                return out;
            }
        }

        if (!intent.usable()) {
            out.put("answer", intent.clarify == null
                    ? "没太理解你的问题。输入「帮助」可以看我能做什么。" : intent.clarify);
            out.put("needClarify", true);
            out.put("data", null);
            record(session, question, intent, null, out.get("answer"));
            return out;
        }

        List<String> used = new ArrayList<>();
        Object data;
        String answer;
        switch (intent.kind) {
            case STATION_TIME: {
                used.add("GET /api/station/info");
                if (stationInfoService == null) {
                    answer = "站点首末班查询暂不可用，请到「周边服务」页按站名查询。";
                    data = null;
                    break;
                }
                Map<String, Object> r = stationInfoService.stationInfo(intent.from, intent.date, intent.calendar);
                answer = renderStationTime(intent, r);
                data = r;
                break;
            }
            case JOURNEY: {
                used.add("GET /api/journey");
                Map<String, Object> r = tripService.journey(intent.from, intent.to, ctx);
                if (r.get("sameLine") != null) {
                    used.add("GET /api/last-train");
                    r = tripService.lastTrain(intent.from, intent.to, intent.timeMin, ctx);
                    answer = renderLastTrain(intent, r);
                } else {
                    answer = renderJourney(intent, r);
                }
                data = r;
                break;
            }
            case TRAP: {
                used.add("GET /api/stats/trap-trips");
                Map<String, Object> r = tripService.trapStats(ctx);
                answer = renderTrap(intent, r);
                data = r;
                break;
            }
            case RISK_REPORT: {
                used.add("GET /api/stats/risk-report");
                Map<String, Object> r = reportService.riskReport(7, ctx);
                answer = String.valueOf(r.get("plainText"));
                data = r;
                break;
            }
            case MODEL_INFO: {
                used.add("GET /api/model/info");
                Map<String, Object> r = classifyService.info();
                answer = renderModel(r);
                data = r;
                break;
            }
            case TRIP_DETAIL: {
                used.add("GET /api/trip/{trip_id}");
                Map<String, Object> r = tripService.tripDetail(intent.tripId);
                answer = r == null ? "没有找到车次「" + intent.tripId + "」，请核对车次编号。"
                        : renderTripDetail(r);
                data = r;
                break;
            }
            case HELP: {
                answer = HELP_TEXT;
                data = null;
                break;
            }
            default: {
                used.add("GET /api/last-train");
                Map<String, Object> r = tripService.lastTrain(intent.from, intent.to, intent.timeMin, ctx);
                if (r.get("crossLine") != null) {
                    // 同线算法判定为跨线 → 自动补一次换乘编排，用户无需重新提问
                    used.add("GET /api/journey");
                    Map<String, Object> jr = tripService.journey(intent.from, intent.to, ctx);
                    answer = "这两站不在同一条线上。" + renderJourney(intent, jr);
                    data = jr;
                } else {
                    answer = renderLastTrain(intent, r);
                    data = r;
                }
                break;
            }
        }

        out.put("interfacesUsed", used);
        out.put("answer", answer);
        out.put("needClarify", false);
        out.put("data", data);

        // 异步落库，供风险周报聚类
        Map<String, Object> dm = asMap(data);
        Map<String, Object> last = dm == null ? null : asMap(dm.get("last"));
        queryLogService.log(queryLogService.aiChatEntry(
                intent.from, intent.to, intent.kind.name(),
                last != null,
                dm == null ? null : str(dm, "tripId"),
                last == null ? "none" : str(last, "riskLevel")));
        record(session, question, intent, dm, answer);
        return out;
    }

    // ------------------------------------------------------------ 多轮记忆

    /**
     * 把会话记忆回传给前端。
     *
     * 记忆是"隐式能力"，但隐式能力最容易让用户困惑（为什么它突然知道我在问哪条线），
     * 所以这里把"沿用了什么、承接的是第几轮"全部显式写进响应。
     */
    private void putContext(Map<String, Object> out, ChatSession session,
                            ChatContextResolver.Resolution r) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("sessionId", session.id);
        c.put("turn", session.size() + 1);
        c.put("memoryTurns", session.size());
        c.put("mode", r.mode.name());
        c.put("inherited", r.inherited);
        c.put("fromTurn", r.anchor == null ? null : r.anchorIndex);
        c.put("note", r.note);
        out.put("context", c);
    }

    /**
     * 顶层回显：sessionId / understood / inherited / missing。
     *
     * 这些信息 context 里其实都有，但 context 的结构是给"会话面板"用的；
     * 调用方（AI 编排 / 回归脚本）需要一层稳定的顶层契约：
     * understood=本句实际采用的槽位值，inherited=哪些槽位是从上文继承的，
     * missing=还缺什么。纯增量字段，老前端不受影响。
     */
    private void putTopLevelContext(Map<String, Object> out, ChatSession session,
                                    AiIntent intent, ChatContextResolver.Resolution r) {
        out.put("sessionId", session.id);
        Map<String, Object> u = new LinkedHashMap<>();
        u.put("from", intent.from);
        u.put("to", intent.to);
        // 25:30 这类跨日时刻按原值回显，不做 24 取模 —— 取模会把"次日凌晨"吞成"凌晨"
        u.put("time", intent.timeMin == null ? null
                : (intent.timeMin / 60) + String.format(":%02d", intent.timeMin % 60));
        u.put("date", intent.date);
        if (intent.timeNote != null) {
            u.put("timeNote", intent.timeNote);
        }
        out.put("understood", u);
        out.put("inherited", new ArrayList<>(r.inherited));
        out.put("missing", new ArrayList<>(intent.missing));
    }

    /** 站名合法性：两个槽位都必须能在路网站点表里找到 */
    private boolean stationsValid(AiIntent it) {
        if (it.from != null && !ruleModel.stationExists(it.from)) {
            return false;
        }
        return it.to == null || ruleModel.stationExists(it.to);
    }

    /** 记录本轮：只存槽位与结论摘要，供下一句继承 / 反问回溯 */
    private void record(ChatSession session, String question, AiIntent intent,
                        Map<String, Object> dm, Object answer) {
        String tripId = null;
        String depTime = null;
        String arrTime = null;
        Map<String, Object> last = dm == null ? null : asMap(dm.get("last"));
        if (last != null) {
            tripId = str(last, "tripId");
            depTime = str(last, "depTime");
            arrTime = str(last, "arrTime");
        } else if (dm != null) {
            tripId = str(dm, "tripId");
            Map<String, Object> best = asMap(dm.get("best"));
            if (best != null) {
                depTime = str(best, "latestDeparture");
                if (tripId == null) {
                    tripId = str(best, "tripId");
                }
            }
        }
        if (intent != null && intent.tripId != null) {
            tripId = intent.tripId;
        }
        chatMemory.append(session, new ChatTurn(
                question,
                intent == null ? null : intent.kind.name(),
                intent == null ? null : intent.from,
                intent == null ? null : intent.to,
                intent == null ? null : intent.date,
                intent == null ? null : intent.calendar,
                intent == null ? null : intent.timeMin,
                tripId, depTime, arrTime,
                answer == null ? null : String.valueOf(answer)));
    }

    /**
     * 追问上一轮结论的专用分支：只做解释与核对，不重新跑可达性判定。
     *
     * 为什么要单开一条分支：用户说"你不是说 22:49 那班是区间车吗，兰家沟不应该是终点站吗"，
     * 这既不是新查询，也不该被当成"从兰家沟出发"。把它当新问题解析，会得到
     * "已识别出发站兰家沟，请说明目的站"这种答非所问。这里改为：
     *   ① 用上一轮推荐的车次号取回该车次事实；
     *   ② 就"类型标签与终点站是否矛盾"给出明确更正或确认；
     *   ③ 复述上一轮的可达性结论（数值原样引用，不重新计算）。
     */
    private Map<String, Object> explain(String question, AiIntent intent,
                                        ChatContextResolver.Resolution res,
                                        IntentModel engine, ChatSession session) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("question", question);
        out.put("intent", intent.describe());
        out.put("engine", engine.name());
        out.put("engineDegraded", engine.degraded());
        out.put("formFallback", false);
        out.put("notice", "本条为对上一条结论的解释，未重新进行可达性判定。");
        putContext(out, session, res);
        putTopLevelContext(out, session, intent, res);

        List<String> used = new ArrayList<>();
        ChatTurn anchor = res.anchor;
        String tripId = intent.tripId != null ? intent.tripId : (anchor == null ? null : anchor.tripId);
        Map<String, Object> data = null;
        StringBuilder sb = new StringBuilder();

        if (tripId != null) {
            used.add("GET /api/trip/{trip_id}");
            Map<String, Object> d = tripService.tripDetail(tripId);
            if (d != null) {
                data = d;
                Map<String, Object> line = asMap(d.get("line"));
                String lineNum = line == null ? "该线路" : String.valueOf(line.get("num"));
                String end = str(d, "end");
                String type = str(d, "type");
                String typeText = str(d, "typeText");
                boolean endIsTerminal = Boolean.TRUE.equals(d.get("endIsTerminal"));
                boolean mislabeledShort = endIsTerminal
                        && ("short".equals(type) || "branch".equals(type));

                if (mislabeledShort) {
                    sb.append("你说得对，我上一轮那个说法不准确。车次 ").append(tripId)
                      .append(" 的终点「").append(end).append("」正是").append(lineNum)
                      .append("的正规终点——它是跑完全程的全程车，不是中途折返的区间车。")
                      .append("原来的「区间车」是上游车次目录里的类型标签（该方向被整批标成了 short），")
                      .append("现在系统改为按「终点是否为本线正规终点」反推，已显示为「全程车」。");
                } else if (!endIsTerminal) {
                    sb.append("这条确实是区间车：车次 ").append(tripId).append(" 的终点「")
                      .append(end).append("」不是").append(lineNum)
                      .append("的正规终点，列车到该站折返，之后的车站都不去。");
                } else {
                    sb.append("车次 ").append(tripId).append("：终点「").append(end)
                      .append("」，类型「").append(typeText).append("」，")
                      .append(d.get("depTime")).append(" 由始发站开出，")
                      .append(d.get("arrTime")).append(" 到达终点。");
                }
            }
        }

        if (sb.length() == 0 && anchor != null) {
            sb.append("上一轮我的结论是：").append(anchor.answer == null ? "—" : anchor.answer)
              .append("\n如果其中哪一句看着不对，直接指出来（比如「22:49 那班」或某个站名），我按车次逐项核对。");
        } else if (sb.length() == 0) {
            sb.append("还没有可以承接的上一轮结论。先把问题完整问一次，我再基于它回答你的追问。");
        }

        // 复述可达性结论：数值全部来自上一轮算法结果，不重新计算
        if (anchor != null && anchor.from != null && anchor.to != null && tripId != null
                && tripId.equals(anchor.tripId) && anchor.depTime != null) {
            sb.append("\n可达性结论不变：仍是从「").append(anchor.from).append("」坐 ")
              .append(anchor.depTime).append(" 发车的 ").append(anchor.tripId)
              .append(anchor.arrTime == null ? "" : "，" + anchor.arrTime + " 到达「" + anchor.to + "」")
              .append("。");
        }

        out.put("interfacesUsed", used);
        out.put("answer", sb.toString());
        out.put("needClarify", false);
        out.put("data", data);
        record(session, question, intent, data, sb.toString());
        return out;
    }

    // ------------------------------------------------------------ 结果转译

    /** 单站首末班口语化转译：直接正面回答"X站末班车几点"，不再反问目的站。 */
    private String renderStationTime(AiIntent it, Map<String, Object> r) {
        if (r == null || r.get("error") != null) {
            return "没查到「" + it.from + "」的首末班，请确认站名是否为成都地铁正式站名。";
        }
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> firstLast = (List<Map<String, Object>>) r.get("firstLast");
        if (firstLast == null || firstLast.isEmpty()) {
            return "「" + it.from + "」近期没有可查的首末班车次。";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("「").append(it.from).append("」的首末班（官方时刻数据）：\n");
        for (Map<String, Object> e : firstLast) {
            sb.append("· ").append(str(e, "lineNum")).append(" 开往 ")
              .append(str(e, "headsign")).append("：首班 ")
              .append(str(e, "firstDep")).append("，末班 ").append(str(e, "lastDep"));
            String dep = str(e, "lastDep");
            if (!dep.isBlank()) {
                sb.append("（").append(dep.length() >= 5 ? dep.substring(0, 5) : dep).append(" 发车）");
            }
            sb.append("\n");
        }
        sb.append("末班车以车站现场公告为准，建议提前 3–5 分钟到站。");
        return sb.toString();
    }

    private String renderLastTrain(AiIntent it, Map<String, Object> r) {
        if (r.get("error") != null) {
            return "查询失败：" + r.get("error") + "。请确认站名是否为成都地铁的正式站名。";
        }
        StringBuilder sb = new StringBuilder();
        Map<String, Object> line = asMap(r.get("line"));
        Map<String, Object> last = asMap(r.get("last"));
        if (last == null) {
            sb.append("「").append(it.from).append("」→「").append(it.to)
              .append("」在当前时刻之后已经没有可达车次了。");
            int non = asInt(r.get("nonServiceCount"));
            if (non > 0) {
                sb.append("注意：该方向还有 ").append(non)
                  .append(" 个在时刻表上可见、但被模型判定为非载客（回库/调试/空驶）的车次，")
                  .append("不能乘坐——这正是容易出现「虚假末班车」的情形。");
            }
            sb.append("建议改乘其他交通方式，或换一个更早的出发时间。");
            return sb.toString();
        }
        sb.append("「").append(it.from).append("」→「").append(it.to).append("」");
        if (line != null) {
            sb.append("（").append(line.get("num")).append("）");
        }
        sb.append("还能走。末班车是 ").append(last.get("depTime")).append(" 发车的 ")
          .append(last.get("typeText")).append("（车次 ").append(last.get("tripId"))
          .append("，终点 ").append(last.get("end"))
          .append("），预计 ").append(last.get("arrTime")).append(" 到达，全程 ")
          .append(last.get("travelMin")).append(" 分钟。");

        int non = asInt(r.get("nonServiceCount"));
        if (non > 0) {
            sb.append("已为你排除 ").append(non)
              .append(" 个模型判定为非载客的车次（载客概率低于 ")
              .append(classifyService.threshold()).append("），它们看起来更晚，实际坐不上。");
        }
        List<Map<String, Object>> traps = asList(r.get("traps"));
        if (traps != null && !traps.isEmpty()) {
            // 措辞按"事实"说：这些车次确实更晚，但到达不了目的站（反方向 / 区间折返 / 跳停）
            sb.append("另有 ").append(traps.size()).append(" 个车次比末班车还晚发车，但都到不了你要去的站：");
            int n = 0;
            for (Map<String, Object> t : traps) {
                if (n++ > 0) {
                    sb.append("；");
                }
                sb.append(t.get("depTime")).append(" 的 ").append(t.get("tripId"))
                  .append("（").append(t.get("typeText")).append("）");
                if (n >= 3) {
                    break;
                }
            }
            sb.append("——它们在时刻表上更晚，实际坐不上，务必不要等。");
        } else {
            sb.append("该方向没有比末班车更晚的坑人车次，但请提前 3-5 分钟到站。");
        }
        // 结构化日历信息在 calendarInfo；calendar 自契约统一后为可读字符串，故二者都要兜住
        Map<String, Object> cal = asMap(r.get("calendarInfo"));
        if (cal == null) {
            cal = asMap(r.get("calendar"));
        }
        if (cal != null && cal.get("note") != null) {
            sb.append("\n（日历口径：").append(cal.get("note")).append("）");
        }
        return sb.toString();
    }

    private String renderJourney(AiIntent it, Map<String, Object> r) {
        if (r.get("error") != null) {
            return "换乘查询失败：" + r.get("error") + "。";
        }
        Map<String, Object> best = asMap(r.get("best"));
        if (best == null) {
            return "没有找到从「" + it.from + "」到「" + it.to + "」的一次换乘方案。";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(best.get("advice")).append("。全程约 ").append(best.get("totalMin"))
          .append(" 分钟，换乘站留 ").append(best.get("walkBufferMin"))
          .append(" 分钟步行缓冲，实际富余 ").append(best.get("slackMin")).append(" 分钟。");

        List<Map<String, Object>> segs = asList(r.get("segs"));
        if (segs != null) {
            for (Map<String, Object> s : segs) {
                Map<String, Object> seg = asMap(s.get("seg"));
                if (seg == null) {
                    continue;
                }
                List<Map<String, Object>> traps = asList(seg.get("traps"));
                if (traps != null && !traps.isEmpty()) {
                    sb.append("\n提醒：在「").append(seg.get("from")).append("→")
                      .append(seg.get("to")).append("」这段，有 ").append(traps.size())
                      .append(" 个更晚发车但到不了的车次（如 ")
                      .append(traps.get(0).get("depTime")).append(" 的 ")
                      .append(traps.get(0).get("tripId")).append("，")
                      .append(traps.get(0).get("reason")).append("），不要误等。");
                }
            }
        }
        List<Map<String, Object>> alts = asList(r.get("alternatives"));
        if (alts != null && !alts.isEmpty()) {
            sb.append("\n其他换乘站方案（出发更早，可作为备选）：");
            for (int i = 0; i < Math.min(2, alts.size()); i++) {
                Map<String, Object> a = alts.get(i);
                sb.append(i > 0 ? "；" : "").append("经「").append(a.get("transferStation"))
                  .append("」，最晚 ").append(a.get("latestDeparture")).append(" 出发");
            }
            sb.append("。");
        }
        return sb.toString();
    }

    private String renderTrap(AiIntent it, Map<String, Object> r) {
        StringBuilder sb = new StringBuilder();
        sb.append("全网共识别出 ").append(r.get("total"))
          .append(" 个坑人车次（乘客能在中间站上车、但终点不是线路正规终点），覆盖 ")
          .append(r.get("lineCount")).append(" 条线路；同期模型判定的非载客车次为 ")
          .append(r.get("nonServiceTrips")).append(" 个。");
        List<Map<String, Object>> zones = asList(r.get("zones"));
        if (zones != null && !zones.isEmpty()) {
            sb.append("\n最集中的折返终点：");
            for (int i = 0; i < Math.min(3, zones.size()); i++) {
                Map<String, Object> z = zones.get(i);
                sb.append(i > 0 ? "、" : "").append(z.get("name"))
                  .append("（").append(z.get("count")).append(" 次，占比 ").append(z.get("r")).append("）");
            }
            sb.append("。");
        }
        List<Map<String, Object>> byLine = asList(r.get("byLine"));
        if (byLine != null && !byLine.isEmpty()) {
            Map<String, Object> top = byLine.get(0);
            sb.append("\n坑人车次最多的线路是 ").append(top.get("line"))
              .append("（").append(top.get("count")).append(" 个）");
            if (byLine.size() > 1) {
                sb.append("，其次是 ").append(byLine.get(1).get("line"))
                  .append("（").append(byLine.get(1).get("count")).append(" 个）");
            }
            sb.append("。");
        }
        Map<String, Object> risk = asMap(r.get("riskDistribution"));
        if (risk != null) {
            sb.append("\n风险画像：HIGH ").append(risk.get("HIGH"))
              .append(" / MEDIUM ").append(risk.get("MEDIUM"))
              .append(" / LOW ").append(risk.get("LOW")).append("。");
        }
        return sb.toString();
    }

    private String renderModel(Map<String, Object> r) {
        StringBuilder sb = new StringBuilder();
        sb.append("识别模型：").append(r.get("algorithm"))
          .append("，版本 ").append(r.get("modelVersion"))
          .append("，共 ").append(r.get("nEstimators")).append(" 棵树，最大深度 ")
          .append(r.get("maxDepth")).append("，工作阈值 ").append(r.get("threshold"))
          .append("（低于 0.5，因为漏检代价高于误报）。");
        Map<String, Object> m = asMap(r.get("testMetrics"));
        if (m != null) {
            sb.append("\n测试集指标：准确率 ").append(m.get("accuracy"))
              .append("，召回率 ").append(m.get("recall"))
              .append("，精确率 ").append(m.get("precision"))
              .append("，F1 ").append(m.get("f1"));
            if (m.get("auc") != null) {
                sb.append("，AUC ").append(m.get("auc"));
            }
            sb.append("。");
        }
        sb.append("\n已批量打分车次 ").append(r.get("batchPredictionCount"))
          .append(" 条，其中判定非载客 ").append(r.get("predictedNonServiceCount")).append(" 条。");
        sb.append("\n特征：").append(r.get("featureNames"));
        return sb.toString();
    }

    private String renderKnowledge(Map<String, Object> kb) {
        String title = str(kb, "title");
        String answer = str(kb, "answer");
        return (title == null || title.isBlank() ? "" : "「" + title + "」") + (answer == null ? "" : answer);
    }

    private String renderTripDetail(Map<String, Object> r) {
        StringBuilder sb = new StringBuilder();
        Map<String, Object> line = asMap(r.get("line"));
        sb.append("车次 ").append(r.get("id")).append("：")
          .append(line == null ? "" : line.get("num")).append(" ")
          .append(r.get("typeText")).append("，终点 ").append(r.get("end"))
          .append("，").append(r.get("depTime")).append(" 发车，")
          .append(r.get("arrTime")).append(" 到达终点，共停靠 ")
          .append(r.get("stopCount")).append(" 站。");
        sb.append("\n载客概率 ").append(r.get("serviceProb"))
          .append("，结论：").append(Boolean.TRUE.equals(r.get("isService"))
                  ? "载客车次（可乘坐）" : "非载客车次（不可乘坐）");
        sb.append("。");
        return sb.toString();
    }

    // ------------------------------------------------------------ 取值工具

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> asList(Object o) {
        return o instanceof List ? (List<Map<String, Object>>) o : null;
    }

    private Integer asInt(Object o) {
        return o instanceof Integer ? (Integer) o : 0;
    }

    private String str(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v == null ? null : String.valueOf(v);
    }
}
