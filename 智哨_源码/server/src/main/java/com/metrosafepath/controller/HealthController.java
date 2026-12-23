package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.service.CalendarService;
import com.metrosafepath.service.TripClassifyService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.management.ManagementFactory;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 接口 6：GET /api/health
 * 服务健康检查（含接口清单、数据规模与模型状态）
 */
@RestController
public class HealthController {

    private final CalendarService calendarService;
    private final TripClassifyService classifyService;

    public HealthController(CalendarService calendarService, TripClassifyService classifyService) {
        this.calendarService = calendarService;
        this.classifyService = classifyService;
    }

    @GetMapping("/api/health")
    public ApiResponse health() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("ok", true);
        data.put("service", "智哨 MetroSafePath API");
        data.put("version", "1.0.0");
        data.put("optimizationVersion", "V2-20261223");
        data.put("staticVersion", "20261223");
        data.put("statusText", "Spring Boot 3.3.5 · MySQL 8（GTFS 三层数据模型）· MongoDB（查询日志）· 机器学习在线推理 · V2 优化（安全/性能/无障碍/闭环）");
        data.put("time", Instant.now().toString());
        data.put("uptimeSec", ManagementFactory.getRuntimeMXBean().getUptime() / 1000);
        data.put("calendarServices", calendarService.allServiceIds());
        data.put("holidayExceptionDays", calendarService.holidayExceptionCount());
        data.put("model", modelState());
        data.put("interfaces", List.of(
                ep("/api/stops", "GET", "站点列表（线路站序 + 换乘站标记，前端下拉）"),
                ep("/api/last-train", "GET", "单段末班车查询 + 坑人车次告警（列车级校验）"),
                ep("/api/journey", "GET", "换乘路径校验（目标车次锁定反推，可传 via 指定换乘站）"),
                ep("/api/plan/options", "GET", "出行偏好方案对比（安全优先/用时最短/换乘最少/避开拥挤）"),
                ep("/api/station/info", "GET", "车站详情（首末班真实时刻 + 出口/设施/拥挤度/夜间接驳）"),
                ep("/api/fare", "GET", "票价估算（站序里程折算，跨线自动选中转站）"),
                ep("/api/announcements", "GET", "运营公告"),
                ep("/api/lostfound", "GET", "失物招领指引"),
                ep("/api/latest-departure", "GET", "最晚出发时间反推（低可信自动加保守余量）"),
                ep("/api/fallback", "GET", "赶不上末班车时的兜底方案（压缩余量 / 邻近站 / 打车估算）"),
                ep("/api/data/quality", "GET", "时刻表数据集体检（REAL / DERIVED / ESTIMATED 构成）"),
                ep("/api/trip/{trip_id}", "GET", "单趟车次完整停靠序列明细"),
                ep("/api/routes", "GET", "线路列表（含起终点与正规终点）"),
                ep("/api/trips", "GET", "车次目录（辅助接口）"),
                ep("/api/health", "GET", "服务健康检查"),
                ep("/api/stats/trap-trips", "GET", "坑人车次统计（B 端，全网络 17 线）"),
                ep("/api/stats/hot-queries", "GET", "热门查询 TopN（MongoDB 聚合）"),
                ep("/api/stats/risk-report", "GET", "查询日志聚类 + 自然语言运营风险周报（AI 赋能）"),
                ep("/api/ai/chat", "GET/POST", "对话式出行问答助手（意图解析 + 接口编排）"),
                ep("/api/model/info", "GET", "模型信息与特征工程说明"),
                ep("/api/model/selftest", "GET", "Java 与 Python 特征一致性自检"),
                ep("/api/model/reload", "POST", "数据管线重跑后热更新模型与缓存"),
                ep("/api/predict/success-rate", "POST", "S1 赶车成功率智能预测（LR+Isotonic 校准，含风险归因）"),
                ep("/api/predict/optimal-departure", "GET", "S1 最优出发时刻推荐"),
                ep("/api/predict/attribution", "GET", "S1 风险归因分解"),
                ep("/api/predict/model-status", "GET", "S1 预测模型版本/AUC/ECE 分层评估与漂移状态"),
                ep("/api/boarding-window/action", "POST", "闭环动作受理落库（叫车/站务/推送）"),
                ep("/api/boarding-window/actions", "GET", "闭环动作流水回查（含状态与反馈结果）"),
                ep("/api/boarding-window/action/{actionNo}/status", "PUT", "闭环动作状态流转 ACCEPTED→COMPLETED→FEEDBACK"),
                ep("/api/feedback", "POST", "乘车结果回流（可用于闭环动作 FEEDBACK 关联）"),
                ep("/api/profile/timeline", "GET", "C1 出行档案历史时间线（查询/动作/反馈）"),
                ep("/api/profile/summary", "GET", "C1 出行统计摘要"),
                ep("/api/settings/preferences", "GET/PUT", "D1 偏好设置读写"),
                ep("/api/feedback/submit", "POST", "D3 系统意见反馈提交"),
                ep("/api/lf/official", "GET", "官网官方失物招领实时抓取（30分钟缓存+降级快照）"),
                ep("/api/user/reminders", "GET/POST", "出门提醒增删查（MySQL 持久化 + Service Worker 后台通知）"),
                ep("/api/user/favorites", "GET/POST/DELETE", "常用路线收藏（MySQL 持久化 + 本地降级）"),
                ep("/api/reminders/status", "GET", "O4 提醒后台扫描器状态与可达边界（可传 deviceId）"),
                ep("/api/reminders/due", "GET", "O4 拉取待推送提醒队列（Service Worker 后台）"),
                ep("/api/reminders/due/ack", "POST", "O4 确认提醒推送并标记当天已触发")));
        return ApiResponse.ok(data);
    }

    private Map<String, Object> modelState() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("available", classifyService.isReady());
        m.put("modelVersion", classifyService.model().modelVersion);
        m.put("threshold", classifyService.threshold());
        m.put("batchPredictions", classifyService.predictionMap().size());
        return m;
    }

    private Map<String, Object> ep(String path, String method, String purpose) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("path", path);
        m.put("method", method);
        m.put("purpose", purpose);
        m.put("status", "done");
        return m;
    }
}
