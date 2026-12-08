package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.service.TripService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 接口 5：GET /api/routes
 * 线路列表（含起终点与全部站）
 */
@RestController
@RequestMapping("/api/routes")
public class RoutesController {

    private final TripService tripService;

    public RoutesController(TripService tripService) {
        this.tripService = tripService;
    }

    @GetMapping
    public ApiResponse routes() {
        return ApiResponse.ok(tripService.routes());
    }
}
