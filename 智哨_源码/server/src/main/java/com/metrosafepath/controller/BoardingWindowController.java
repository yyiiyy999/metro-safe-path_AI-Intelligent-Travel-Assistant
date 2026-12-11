package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.service.BoardingWindowService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 接口：GET /api/boarding-window —— 动态登车窗口（个人化决策）。
 *
 * 参数与 /api/latest-departure 完全对齐（from / to / date / time / walk / buffer / calendar），
 * 额外增加：
 *   profile  可选 normal|luggage|elderly|accessible
 *   delay    可选 0–60，模拟列车延误分钟，未接 ATS 前默认 0
 *   crowd    可选 0–100，覆盖站点拥挤度，未传则取站点推演值
 *
 * 返回 pBoard（登车概率）、actionSeconds（剩余行动秒数）、decision（可执行决策）
 * 与 fallbackOptions（兜底方案），供末班车安全页的「我的登车窗口」卡使用。
 */
@RestController
@RequestMapping("/api/boarding-window")
public class BoardingWindowController {

    private final BoardingWindowService boardingWindowService;

    public BoardingWindowController(BoardingWindowService boardingWindowService) {
        this.boardingWindowService = boardingWindowService;
    }

    @GetMapping
    public ResponseEntity<ApiResponse> window(
            @RequestParam("from") String from,
            @RequestParam("to") String to,
            @RequestParam(value = "date", required = false) String date,
            @RequestParam(value = "time", required = false) String time,
            @RequestParam(value = "walk", required = false) Integer walk,
            @RequestParam(value = "buffer", required = false) Integer buffer,
            @RequestParam(value = "calendar", required = false) String calendar,
            @RequestParam(value = "profile", required = false) String profile,
            @RequestParam(value = "delay", required = false) Integer delay,
            @RequestParam(value = "crowd", required = false) Integer crowd) {

        if (walk != null && (walk < 0 || walk > 120)) {
            return bad("walk 应为 0–120 分钟");
        }
        if (buffer != null && (buffer < 0 || buffer > 30)) {
            return bad("buffer 应为 0–30 分钟");
        }
        if (delay != null && (delay < 0 || delay > 60)) {
            return bad("delay 应为 0–60 分钟");
        }
        if (crowd != null && (crowd < 0 || crowd > 100)) {
            return bad("crowd 应为 0–100");
        }
        if (profile != null && !profile.matches("normal|luggage|elderly|accessible")) {
            return bad("profile 应为 normal / luggage / elderly / accessible");
        }

        Map<String, Object> data = boardingWindowService.compute(
                from, to, date, time, walk, buffer, calendar, profile, delay, crowd);
        if (data.get("error") != null) {
            return bad(String.valueOf(data.get("error")));
        }
        return ResponseEntity.ok(ApiResponse.ok(data));
    }

    private ResponseEntity<ApiResponse> bad(String msg) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(ApiResponse.err(400, msg));
    }
}
