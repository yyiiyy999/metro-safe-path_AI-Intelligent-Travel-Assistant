package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.model.entity.QueryLog;
import com.metrosafepath.service.FallbackService;
import com.metrosafepath.service.QueryLogService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 接口：GET /api/fallback —— 赶不上末班车时怎么办。
 *
 * 参数与 /api/latest-departure 完全对齐（from / to / date / time / walk / buffer / calendar），
 * 这样前端可以把同一份表单直接喂给两个接口，不必维护两套参数。
 */
@RestController
@RequestMapping("/api/fallback")
public class FallbackController {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final FallbackService fallbackService;
    private final QueryLogService queryLogService;

    public FallbackController(FallbackService fallbackService, QueryLogService queryLogService) {
        this.fallbackService = fallbackService;
        this.queryLogService = queryLogService;
    }

    @GetMapping
    public ResponseEntity<ApiResponse> fallback(
            @RequestParam("from") String from,
            @RequestParam("to") String to,
            @RequestParam(value = "date", required = false) String date,
            @RequestParam(value = "time", required = false) String time,
            @RequestParam(value = "walk", required = false) Integer walk,
            @RequestParam(value = "buffer", required = false) Integer buffer,
            @RequestParam(value = "calendar", required = false) String calendar) {

        if (walk != null && (walk < 0 || walk > 120)) {
            return bad("walk 应为 0–120 分钟");
        }
        if (buffer != null && (buffer < 0 || buffer > 30)) {
            return bad("buffer 应为 0–30 分钟");
        }

        Map<String, Object> data = fallbackService.compute(
                from, to, date, time, walk, buffer, calendar);
        if (data.get("error") != null) {
            return bad(String.valueOf(data.get("error")));
        }

        logQuery(from, to, data);
        return ResponseEntity.ok(ApiResponse.ok(new LinkedHashMap<>(data)));
    }

    /**
     * 查询日志单独标记 api=fallback。
     * 这个计数本身就是运营指标：「多少人赶不上」「赶不上的人有多少拿到了可用方案」，
     * 混进 last-train 里就白统计了。
     */
    @SuppressWarnings("unchecked")
    private void logQuery(String from, String to, Map<String, Object> data) {
        try {
            QueryLog e = new QueryLog();
            e.setFrom(from);
            e.setTo(to);
            e.setApi("fallback");
            e.setHasLast(!"NO_SERVICE".equals(data.get("status")));
            e.setLine("none");
            e.setTripId(null);
            e.setDepTime(null);
            e.setResultType(String.valueOf(data.get("status")));
            Object opts = data.get("options");
            e.setTrapCount(opts instanceof List ? ((List<?>) opts).size() : 0);
            e.setNonServiceCount(0);
            LocalDateTime now = LocalDateTime.now(ZONE);
            e.setQueryTime(now);
            e.setHour(now.getHour());
            queryLogService.log(e);
        } catch (Exception ignored) {
            // 日志失败不影响主流程
        }
    }

    private ResponseEntity<ApiResponse> bad(String msg) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(ApiResponse.err(400, msg));
    }
}
