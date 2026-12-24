package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.service.RideFeedbackService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 乘车结果回流接口。
 *
 * POST /api/feedback            提交"赶上了/没赶上"
 * GET  /api/feedback/mine       回查本人反馈
 * GET  /api/feedback/summary    汇总统计（运营/模型校准）
 */
@RestController
@RequestMapping("/api/feedback")
public class RideFeedbackController {

    private final RideFeedbackService service;

    public RideFeedbackController(RideFeedbackService service) {
        this.service = service;
    }

    @PostMapping
    public ResponseEntity<ApiResponse> submit(@RequestBody Map<String, Object> body) {
        String device = str(body.get("deviceId"));
        String from = str(body.get("from"));
        String to = str(body.get("to"));
        String result = str(body.get("result"));
        if (device.isBlank() || device.length() > 64) return bad("deviceId 必填且不超过 64 字符");
        if (from.isBlank() || to.isBlank()) return bad("from / to 必填");
        if (!result.equals("caught") && !result.equals("missed")) return bad("result 应为 caught / missed");
        String reason = str(body.get("reason"));
        if (reason.length() > 256) reason = reason.substring(0, 256);
        String tripId = str(body.get("tripId"));
        Integer pBoard = body.get("pBoard") instanceof Number n ? n.intValue() : null;
        String queryDate = str(body.get("queryDate"));
        String actionNo = str(body.get("actionNo"));
        return ResponseEntity.ok(ApiResponse.ok(
                service.submit(device, from, to, result, reason, tripId, pBoard, queryDate,
                        actionNo.isBlank() ? null : actionNo)));
    }

    /** 到站打卡：一键半自动回填"赶上了/没赶上"，降低反馈摩擦 */
    @PostMapping("/checkin")
    public ResponseEntity<ApiResponse> checkin(@RequestBody Map<String, Object> body) {
        String device = str(body.get("deviceId"));
        String from = str(body.get("from"));
        String to = str(body.get("to"));
        String result = str(body.get("result"));
        if (device.isBlank() || device.length() > 64) return bad("deviceId 必填且不超过 64 字符");
        if (from.isBlank() || to.isBlank()) return bad("from / to 必填");
        return ResponseEntity.ok(ApiResponse.ok(service.checkin(device, from, to, result)));
    }

    @GetMapping("/mine")
    public ApiResponse mine(@RequestParam("deviceId") String deviceId,
                            @RequestParam(value = "limit", required = false) Integer limit) {
        return ApiResponse.ok(service.mine(deviceId, limit == null ? 20 : limit));
    }

    @GetMapping("/summary")
    public ApiResponse summary() {
        return ApiResponse.ok(service.summary());
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private ResponseEntity<ApiResponse> bad(String msg) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(ApiResponse.err(400, msg));
    }
}
