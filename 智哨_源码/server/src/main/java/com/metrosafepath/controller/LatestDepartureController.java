package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.model.entity.QueryLog;
import com.metrosafepath.service.LatestDepartureService;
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
import java.util.Map;

/**
 * 接口：GET /api/latest-departure —— 最晚出发时间反推。
 *
 * 参数：
 *   from / to  必填，站名
 *   date       可选，yyyy-MM-dd 或 yyyyMMdd
 *   time       可选，HH:MM；缺省为当前时刻。传了表示"我打算这个点出发"
 *   walk       可选，步行到站分钟数，默认 8
 *   buffer     可选，安检与站台余量分钟数，默认 2
 *   calendar   可选，auto|weekday|weekend|holiday
 *
 * 与 /api/last-train 的关系：判定引擎完全复用，只是把结论从"能不能赶上"
 * 翻译成"最晚几点出门"。两个接口对同一 OD 的末班车次必须一致。
 */
@RestController
@RequestMapping("/api/latest-departure")
public class LatestDepartureController {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final LatestDepartureService latestDepartureService;
    private final QueryLogService queryLogService;

    public LatestDepartureController(LatestDepartureService latestDepartureService,
                                     QueryLogService queryLogService) {
        this.latestDepartureService = latestDepartureService;
        this.queryLogService = queryLogService;
    }

    @GetMapping
    public ResponseEntity<ApiResponse> latestDeparture(
            @RequestParam("from") String from,
            @RequestParam("to") String to,
            @RequestParam(value = "date", required = false) String date,
            @RequestParam(value = "time", required = false) String time,
            @RequestParam(value = "walk", required = false) Integer walk,
            @RequestParam(value = "buffer", required = false) Integer buffer,
            @RequestParam(value = "deviceId", required = false) String deviceId,
            @RequestParam(value = "calendar", required = false) String calendar) {

        if (walk != null && (walk < 0 || walk > 120)) {
            return bad("walk 应为 0–120 分钟");
        }
        if (buffer != null && (buffer < 0 || buffer > 30)) {
            return bad("buffer 应为 0–30 分钟");
        }

        Map<String, Object> data = latestDepartureService.compute(
                from, to, date, time, walk, buffer, calendar, deviceId);
        if (data.get("error") != null) {
            return bad(String.valueOf(data.get("error")));
        }

        Map<String, Object> resp = new LinkedHashMap<>(data);
        // 统一补一个 from/to 回显，前端表单校验用（服务层已做过站名归一化）
        resp.put("from", data.get("from"));
        resp.put("to", data.get("to"));

        logQuery(from, to, data);
        return ResponseEntity.ok(ApiResponse.ok(resp));
    }

    /**
     * 异步写查询日志。
     * api 标记为 latest-departure，与 last-train 分开统计 ——
     * 否则"最晚出发反推"会被算进末班车查询量，污染热点分析。
     */
    private void logQuery(String from, String to, Map<String, Object> data) {
        try {
            QueryLog e = new QueryLog();
            e.setFrom(from);
            e.setTo(to);
            e.setApi("latest-departure");
            Map<String, Object> lastTrip = asMap(data.get("lastTrip"));
            boolean hasLast = lastTrip != null;
            e.setHasLast(hasLast);
            e.setLine(hasLast ? String.valueOf(lastTrip.get("routeId")) : "none");
            e.setTripId(hasLast ? String.valueOf(lastTrip.get("tripId")) : null);
            e.setDepTime(hasLast ? String.valueOf(lastTrip.get("boardTime")) : null);
            e.setResultType(hasLast
                    ? (lastTrip.get("transferCount") == null ? "single" : "transfer")
                    : String.valueOf(data.get("reason")));
            e.setTrapCount(0);
            e.setNonServiceCount(0);
            LocalDateTime now = LocalDateTime.now(ZONE);
            e.setQueryTime(now);
            e.setHour(now.getHour());
            queryLogService.log(e);
        } catch (Exception ignored) {
            // 日志失败不影响主流程
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    private ResponseEntity<ApiResponse> bad(String msg) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(ApiResponse.err(400, msg));
    }
}
