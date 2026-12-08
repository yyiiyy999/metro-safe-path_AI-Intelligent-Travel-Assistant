package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.service.TripService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 接口 1：GET /api/stops
 * 返回全部站点（线路站序 + 站名→线路聚合 + 换乘站标记），前端下拉框数据源
 */
@RestController
@RequestMapping("/api/stops")
public class StopsController {

    private final TripService tripService;

    public StopsController(TripService tripService) {
        this.tripService = tripService;
    }

    @GetMapping
    public ApiResponse listStops(@RequestParam(value = "date", required = false) String date,
                                 @RequestParam(value = "calendar", required = false) String calendar) {
        return ApiResponse.ok(tripService.stops(tripService.resolveContext(date, calendar)));
    }
}
