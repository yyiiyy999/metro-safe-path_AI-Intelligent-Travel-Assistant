package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.service.DataQualityService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 接口：GET /api/data/quality —— 数据集体检（时刻表来源分布、分线路覆盖率）。
 *
 * 放在"运营洞察"页使用：让运营方一眼看出哪些线路的时刻是实测、哪些是推算，
 * 从而决定下一轮数据采集该补哪条线，而不是靠感觉。
 */
@RestController
@RequestMapping("/api/data")
public class DataQualityController {

    private final DataQualityService dataQualityService;

    public DataQualityController(DataQualityService dataQualityService) {
        this.dataQualityService = dataQualityService;
    }

    @GetMapping("/quality")
    public ResponseEntity<ApiResponse> quality() {
        return ResponseEntity.ok(ApiResponse.ok(dataQualityService.quality()));
    }
}
