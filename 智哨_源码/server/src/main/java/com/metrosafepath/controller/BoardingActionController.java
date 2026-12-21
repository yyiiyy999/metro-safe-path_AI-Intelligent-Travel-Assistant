package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.service.BoardingActionService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 动态登车窗口闭环动作接口。
 *
 * POST /api/boarding-window/action  受理并落库一个动作（taxi/staff/push）
 * GET  /api/boarding-window/actions 查询某设备的动作流水
 */
@RestController
@RequestMapping("/api/boarding-window")
public class BoardingActionController {

    private final BoardingActionService actionService;

    public BoardingActionController(BoardingActionService actionService) {
        this.actionService = actionService;
    }

    @PostMapping("/action")
    public ResponseEntity<ApiResponse> accept(@RequestBody Map<String, Object> body) {
        String type = str(body.get("actionType"));
        if (!type.equals("taxi") && !type.equals("staff") && !type.equals("push")) {
            return bad("actionType 应为 taxi / staff / push");
        }
        String device = str(body.get("deviceId"));
        if (device.isBlank() || device.length() > 64) return bad("deviceId 必填且不超过 64 字符");
        String from = str(body.get("from")), to = str(body.get("to"));
        if (from.isBlank() || to.isBlank()) return bad("from / to 必填");
        String tripId = str(body.get("tripId"));
        Integer pBoard = body.get("pBoard") instanceof Number n ? n.intValue() : null;
        String detail = str(body.get("detail"));

        Map<String, Object> data = actionService.accept(type, device, from, to, tripId, pBoard, detail);
        return ResponseEntity.ok(ApiResponse.ok(data));
    }

    @GetMapping("/actions")
    public ResponseEntity<ApiResponse> list(@RequestParam("deviceId") String deviceId,
                                            @RequestParam(value = "limit", required = false) Integer limit) {
        List<Map<String, Object>> data = actionService.list(deviceId, limit == null ? 20 : limit);
        return ResponseEntity.ok(ApiResponse.ok(data));
    }

    /**
     * 状态流转：PUT /api/boarding-window/action/{actionNo}/status
     * body: {"status":"COMPLETED"|"FEEDBACK","deviceId":"...","feedbackResult":"caught|missed"}
     */
    @PutMapping("/action/{actionNo}/status")
    public ResponseEntity<ApiResponse> transition(@PathVariable("actionNo") String actionNo,
                                                  @RequestBody Map<String, Object> body) {
        String target = str(body.get("status")).toUpperCase();
        if (!target.equals("COMPLETED") && !target.equals("FEEDBACK")) {
            return bad("status 只支持 COMPLETED / FEEDBACK");
        }
        String device = str(body.get("deviceId"));
        String feedbackResult = str(body.get("feedbackResult"));
        try {
            return ResponseEntity.ok(ApiResponse.ok(
                    actionService.transition(actionNo, target,
                            device.isBlank() ? null : device,
                            feedbackResult.isBlank() ? null : feedbackResult)));
        } catch (IllegalArgumentException e) {
            return bad(e.getMessage());
        }
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private ResponseEntity<ApiResponse> bad(String msg) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(ApiResponse.err(400, msg));
    }
}
