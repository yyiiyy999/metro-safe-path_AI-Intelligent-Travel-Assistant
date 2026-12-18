package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.service.PredictionService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * S1 赶车成功率预测接口。
 *
 * POST /api/predict/success-rate      赶车成功率（概率 / 归因 / 最晚出发）
 * GET  /api/predict/optimal-departure 最晚出发时刻搜索
 * GET  /api/predict/attribution       风险归因
 * GET  /api/predict/model-status      模型状态
 *
 * 参数校验与响应风格对齐 RideFeedbackController：
 * 必填缺失返回 ApiResponse.err(400, msg) + HTTP 400，字段白名单拷贝。
 */
@RestController
@RequestMapping("/api/predict")
public class PredictionController {

    private final PredictionService service;

    public PredictionController(PredictionService service) {
        this.service = service;
    }

    @PostMapping("/success-rate")
    public ResponseEntity<ApiResponse> successRate(@RequestBody Map<String, Object> body) {
        String from = str(body.get("from"));
        String to = str(body.get("to"));
        String date = str(body.get("date"));
        String calendar = str(body.get("calendar"));
        String atTime = str(body.get("atTime"));
        String deviceId = str(body.get("deviceId"));
        if (from.isBlank() || to.isBlank()) return bad("from / to 必填");
        if (deviceId.length() > 64) return bad("deviceId 不能超过 64 字符");
        if (atTime.isBlank()) return bad("atTime 必填（HH:MM）");
        return ResponseEntity.ok(ApiResponse.ok(
                service.successRate(from, to, date, calendar, atTime, deviceId)));
    }

    @GetMapping("/optimal-departure")
    public ResponseEntity<ApiResponse> optimalDeparture(
            @RequestParam("from") String from,
            @RequestParam("to") String to,
            @RequestParam(value = "date", required = false) String date,
            @RequestParam(value = "calendar", required = false) String calendar,
            @RequestParam(value = "atTime", required = false) String atTime,
            @RequestParam(value = "deviceId", required = false) String deviceId) {
        if (from.isBlank() || to.isBlank()) return bad("from / to 必填");
        return ResponseEntity.ok(ApiResponse.ok(
                service.optimalDeparture(from, to, date, calendar, atTime, deviceId)));
    }

    @GetMapping("/attribution")
    public ResponseEntity<ApiResponse> attribution(
            @RequestParam("from") String from,
            @RequestParam("to") String to,
            @RequestParam(value = "date", required = false) String date,
            @RequestParam(value = "calendar", required = false) String calendar,
            @RequestParam(value = "atTime", required = false) String atTime,
            @RequestParam(value = "deviceId", required = false) String deviceId) {
        if (from.isBlank() || to.isBlank()) return bad("from / to 必填");
        return ResponseEntity.ok(ApiResponse.ok(
                service.attribution(from, to, date, calendar, atTime, deviceId)));
    }

    @GetMapping("/model-status")
    public ApiResponse modelStatus() {
        return ApiResponse.ok(service.modelStatus());
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private ResponseEntity<ApiResponse> bad(String msg) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(ApiResponse.err(400, msg));
    }
}
