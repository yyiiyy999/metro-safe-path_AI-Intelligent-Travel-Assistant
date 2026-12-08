package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.service.DailyPlanService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 日常出行方案接口（与末班车优先体系独立）
 *
 * GET /api/daily/plan?from=&to=&date=&calendar=&atTime=
 *
 * 返回首班车、指定时刻之后最近一班、当天可用车次表、发车间隔、票价等综合信息。
 * atTime 省略时取服务器当前时刻（Asia/Shanghai）。
 */
@RestController
@RequestMapping("/api/daily")
public class DailyPlanController {

    private final DailyPlanService dailyPlanService;

    public DailyPlanController(DailyPlanService dailyPlanService) {
        this.dailyPlanService = dailyPlanService;
    }

    @GetMapping("/plan")
    public ApiResponse plan(@RequestParam("from") String from,
                            @RequestParam("to") String to,
                            @RequestParam(value = "date", required = false) String date,
                            @RequestParam(value = "calendar", required = false) String calendar,
                            @RequestParam(value = "atTime", required = false) String atTime) {
        Map<String, Object> data = dailyPlanService.plan(from, to, date, calendar, atTime);
        return ApiResponse.ok(data);
    }
}
