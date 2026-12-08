package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.service.QueryLogService;
import com.metrosafepath.service.ReportService;
import com.metrosafepath.service.TripService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 接口 7：GET /api/stats/trap-trips
 * 坑人车次统计（B 端商业模式接口，全网络 17 条线路）
 *
 * 接口 9：GET /api/stats/hot-queries?limit=10
 * 热门查询 Top N（MongoDB 聚合，B 端运营报告数据源）
 *
 * AI 赋能接口 11：GET /api/stats/risk-report?days=7
 * 查询日志聚类 + 自然语言运营风险周报（作品说明 AI 赋能模块②）
 */
@RestController
@RequestMapping("/api/stats")
public class StatsController {

    private final TripService tripService;
    private final QueryLogService queryLogService;
    private final ReportService reportService;

    public StatsController(TripService tripService, QueryLogService queryLogService,
                           ReportService reportService) {
        this.tripService = tripService;
        this.queryLogService = queryLogService;
        this.reportService = reportService;
    }

    @GetMapping("/trap-trips")
    public ApiResponse stats(@RequestParam(value = "date", required = false) String date,
                             @RequestParam(value = "calendar", required = false) String calendar) {
        return ApiResponse.ok(tripService.trapStats(tripService.resolveContext(date, calendar)));
    }

    @GetMapping("/hot-queries")
    public ApiResponse hotQueries(@RequestParam(value = "limit", defaultValue = "10") int limit) {
        return ApiResponse.ok(queryLogService.hotQueries(Math.min(Math.max(limit, 1), 50)));
    }

    @GetMapping("/risk-report")
    public ApiResponse riskReport(@RequestParam(value = "days", defaultValue = "7") int days,
                                 @RequestParam(value = "date", required = false) String date,
                                 @RequestParam(value = "calendar", required = false) String calendar) {
        return ApiResponse.ok(reportService.riskReport(days, tripService.resolveContext(date, calendar)));
    }
}
