package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.service.TripService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 辅助接口：GET /api/trips
 * 车次目录（供前端车次明细下拉）；载客与否由机器学习模型判定
 */
@RestController
@RequestMapping("/api/trips")
public class TripsController {

    private final TripService tripService;

    public TripsController(TripService tripService) {
        this.tripService = tripService;
    }

    @GetMapping
    public ApiResponse trips(@RequestParam(value = "date", required = false) String date,
                             @RequestParam(value = "calendar", required = false) String calendar) {
        return ApiResponse.ok(tripService.trips(tripService.resolveContext(date, calendar)));
    }
}
