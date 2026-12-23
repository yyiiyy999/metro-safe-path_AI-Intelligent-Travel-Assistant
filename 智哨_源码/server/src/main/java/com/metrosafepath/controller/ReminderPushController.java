package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.service.ReminderPushService;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 出门提醒后台推送接口（供 Service Worker 在页面关闭后拉取）。
 *
 * GET  /api/reminders/due?deviceId=   拉取待推送的到点提醒
 * POST /api/reminders/due/ack         确认已推送 {id, deviceId}
 * GET  /api/reminders/status          后台扫描器状态（自检/验收）
 */
@RestController
@RequestMapping("/api/reminders")
public class ReminderPushController {

    private final ReminderPushService service;

    public ReminderPushController(ReminderPushService service) {
        this.service = service;
    }

    @GetMapping("/due")
    public ApiResponse due(@RequestParam("deviceId") String deviceId,
                           @RequestParam(value = "limit", required = false) Integer limit) {
        return ApiResponse.ok(service.pending(deviceId, limit == null ? 20 : limit));
    }

    @PostMapping("/due/ack")
    public ApiResponse ack(@RequestBody Map<String, Object> body) {
        Object idv = body.get("id"), dev = body.get("deviceId");
        if (!(idv instanceof Number) || dev == null || String.valueOf(dev).isBlank()) {
            return ApiResponse.err(400, "需要 id 与 deviceId");
        }
        return ApiResponse.ok(service.ack(((Number) idv).longValue(), String.valueOf(dev).trim()));
    }

    @GetMapping("/status")
    public ApiResponse status(@RequestParam(value = "deviceId", required = false) String deviceId) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("schedulerEnabled", true);
        out.put("lastEnqueued", service.getLastEnqueued());
        out.put("pendingCount", deviceId == null || deviceId.isBlank()
                ? 0 : service.countPending(deviceId));
        out.put("notifyTypes", java.util.List.of("出门提醒", "到站提醒"));
        out.put("reachability", "页面关闭但浏览器仍运行时由 Service Worker 后台通知触达；"
                + "浏览器进程完全退出后纯 Web 无法保证触达（平台限制）。");
        out.put("note", "服务端每30秒扫描进入出门前10分钟窗口的提醒并入队；Service Worker 后台拉取后弹系统通知并 ack。");
        return ApiResponse.ok(out);
    }
}
