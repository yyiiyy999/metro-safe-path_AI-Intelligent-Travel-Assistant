package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.service.QueryLogService;
import com.metrosafepath.service.TripService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 接口 2：GET /api/last-train
 * 单段末班车查询 + 坑人车次告警（核心接口）
 *
 * 参数：from 出发站名 / to 目的站名 / date(可选，yyyy-MM-dd 或 yyyyMMdd)
 *       time 最早发车 HH:MM(可选) / calendar(可选：auto|weekday|weekend|holiday)
 *
 * 判定以单次列车（Trip）为最小校验单元：逐车次解析停靠序列，
 * 先经机器学习模型过滤非载客车次，再判定"该车次是否真正到达目的站"。
 * calendar 参数经 CalendarService 解析为当日实际开行的 service_id 集合后
 * 真正参与车次过滤（工作日图含高峰加密，节假日撤销高峰加密回落周末图）。
 * 每次查询异步写入 MongoDB 日志（QueryLogService），支撑 B 端热门查询统计。
 */
@RestController
@RequestMapping("/api/last-train")
public class LastTrainController {

    private final TripService tripService;
    private final QueryLogService queryLogService;

    public LastTrainController(TripService tripService, QueryLogService queryLogService) {
        this.tripService = tripService;
        this.queryLogService = queryLogService;
    }

    @GetMapping
    public ResponseEntity<ApiResponse> lastTrain(@RequestParam("from") String from,
                                                 @RequestParam("to") String to,
                                                 @RequestParam(value = "date", required = false) String date,
                                                 @RequestParam(value = "time", required = false) String time,
                                                 @RequestParam(value = "calendar", required = false) String calendar) {
        from = TripService.normalizeStation(from);
        to = TripService.normalizeStation(to);

        Integer minDep = null;
        if (time != null && !time.isBlank()) {
            String[] p = time.trim().split(":");
            if (p.length != 2) {
                return bad("time 格式应为 HH:MM");
            }
            try {
                int h = Integer.parseInt(p[0].trim());
                int m = Integer.parseInt(p[1].trim());
                // 允许 24–29 时表示跨日运营时段（末班车 00:29 落库为 24:29），
                // 但拒绝 25:70 这类能算出"分钟数"却不存在的时间
                if (h < 0 || h > 29 || m < 0 || m > 59) {
                    return bad("time 应为 00:00–29:59 之间的时刻");
                }
                minDep = h * 60 + m;
            } catch (NumberFormatException e) {
                return bad("time 格式应为 HH:MM");
            }
        }

        TripService.QueryContext ctx = tripService.resolveContext(date, calendar);
        Map<String, Object> r = tripService.lastTrain(from, to, minDep, ctx);
        if (r.get("error") != null) {
            return bad(String.valueOf(r.get("error")));
        }
        if (r.get("crossLine") != null) {
            return bad("跨线路出行，请使用换乘校验接口 /api/journey");
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("from", from);
        data.put("to", to);
        data.put("date", date);
        data.put("time", time);
        data.put("calendar", r.get("calendar"));
        data.put("calendarInfo", r.get("calendarInfo"));
        data.put("line", r.get("line"));
        data.put("last", r.get("last"));
        data.put("next", r.get("next"));
        data.put("traps", r.get("traps"));
        data.put("trapCount", r.get("trapCount"));
        data.put("warnCount", r.get("warnCount"));
        data.put("nonService", r.get("nonService"));
        data.put("nonServiceCount", r.get("nonServiceCount"));
        data.put("reachableCount", r.get("reachableCount"));
        data.put("none", r.get("none"));
        data.put("model", r.get("model"));
        data.put("confidence", r.get("confidence"));
        // 热门 OD 预计算缓存命中标记：命中时为 true + 计算时间，未命中为 null（纯增量字段）
        data.put("cached", r.get("cached"));
        data.put("computedAt", r.get("computedAt"));
        if (r.get("alternatives") != null) {
            data.put("alternatives", r.get("alternatives"));
        }

        // 异步写 MongoDB 查询日志（@Async 线程池，不阻塞响应）
        Map<String, Object> last = asMap(r.get("last"));
        Map<String, Object> line = asMap(r.get("line"));
        String tripId = last == null ? null : String.valueOf(last.get("tripId"));
        String lineId = line == null ? null : String.valueOf(line.get("id"));
        queryLogService.log(queryLogService.lastTrainEntry(
                from, to, lineId, last != null, asInt(r.get("trapCount")),
                last == null ? "none" : String.valueOf(last.get("type")),
                tripId,
                last == null ? null : String.valueOf(last.get("depTime")),
                last == null ? "none" : String.valueOf(last.get("riskLevel")),
                asInt(r.get("nonServiceCount"))));
        return ResponseEntity.ok(ApiResponse.ok(data));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    private Integer asInt(Object o) {
        return o instanceof Integer ? (Integer) o : null;
    }

    private ResponseEntity<ApiResponse> bad(String msg) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(ApiResponse.err(400, msg));
    }
}
