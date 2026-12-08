package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.service.QueryLogService;
import com.metrosafepath.service.TransferTimeService;
import com.metrosafepath.service.TripService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 接口 3：GET /api/journey
 * 换乘路径校验 —— "目标车次锁定反推"算法
 *
 * 参数：from 出发站名 / to 目的站名 / date(可选) / calendar(可选)
 *
 * 先锁定目标线路车次及其到达换乘站时刻，计入步行缓冲时间后反推起点线路
 * 最晚可乘车次，输出"最晚几点出发能赶上"的确定性结论与坑人车次告警。
 * 候选换乘站由 stops 表同名站关系枚举，不依赖任何硬编码换乘站。
 */
@RestController
@RequestMapping("/api/journey")
public class JourneyController {

    private final TripService tripService;
    private final QueryLogService queryLogService;

    public JourneyController(TripService tripService, QueryLogService queryLogService) {
        this.tripService = tripService;
        this.queryLogService = queryLogService;
    }

    @GetMapping
    public ResponseEntity<ApiResponse> journey(@RequestParam("from") String from,
                                               @RequestParam("to") String to,
                                               @RequestParam(value = "date", required = false) String date,
                                               @RequestParam(value = "calendar", required = false) String calendar,
                                               @RequestParam(value = "transferWalk", required = false) String transferWalk,
                                               @RequestParam(value = "via", required = false) String via) {
        // 站名先规范化：用户手输常带首尾空格，不该被判成"站点不存在"
        from = TripService.normalizeStation(from);
        to = TripService.normalizeStation(to);
        if (transferWalk != null && !TransferTimeService.MODE_NORMAL.equals(transferWalk)
                && !TransferTimeService.MODE_SLOW.equals(transferWalk)) {
            return bad("transferWalk 只支持 normal 或 slow");
        }
        TripService.QueryContext ctx = tripService.resolveContext(date, calendar);
        // 步行档位是请求级状态：设定后本次换乘枚举里所有 transferMin 都按该档修正，
        // 必须在 finally 清掉 —— Tomcat 线程会复用，泄漏会让下一个无辜请求按慢行算
        TransferTimeService.setWalkMode(transferWalk);
        Map<String, Object> r;
        try {
            // via 可选：前端「方案对比」里点开某个换乘方案时传换乘站名，
            // 让该方案成为 best（segments / 时刻全部同源），不传则与旧行为一致
            r = tripService.journey(from, to, via, ctx);
        } finally {
            TransferTimeService.clear();
        }
        if (r.get("error") != null) {
            return bad(String.valueOf(r.get("error")));
        }
        if (r.get("sameLine") != null) {
            return bad("同线路出行，请使用 /api/last-train 做单段校验");
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("from", from);
        data.put("to", to);
        data.put("transferWalk", TransferTimeService.MODE_SLOW.equals(transferWalk) ? "slow" : "normal");
        data.put("date", date);
        data.put("calendar", r.get("calendar"));
        data.put("calendarInfo", r.get("calendarInfo"));
        data.put("transfer", r.get("transfer"));
        // 2 次换乘时 transfer 只代表第一处换乘，完整换乘信息看 transfers
        data.put("transfers", r.get("transfers"));
        data.put("transferCount", r.get("transferCount") == null ? 1 : r.get("transferCount"));
        data.put("pathType", r.get("pathType") == null ? "ONE_TRANSFER" : r.get("pathType"));
        // via 回显：前端据此确认"点开的方案确实生效"，未命中时仍返回最晚出发方案
        data.put("via", r.get("via"));
        data.put("viaApplied", r.get("viaApplied"));
        data.put("segs", r.get("segs"));
        data.put("best", r.get("best"));
        data.put("alternatives", r.get("alternatives"));
        data.put("candidateTransferStations", r.get("candidateTransferStations"));
        data.put("exploredPaths", r.get("exploredPaths"));
        data.put("budgetHit", r.get("budgetHit"));
        data.put("model", r.get("model"));
        data.put("confidence", r.get("confidence"));

        // 异步写 MongoDB 查询日志
        Map<String, Object> best = asMap(r.get("best"));
        Map<String, Object> transfer = asMap(r.get("transfer"));
        boolean found = best != null;
        int trapCount = 0;
        if (r.get("segs") instanceof List) {
            for (Object o : (List<?>) r.get("segs")) {
                Map<?, ?> seg = (Map<?, ?>) ((Map<?, ?>) o).get("seg");
                Object n = seg == null ? null : seg.get("trapCount");
                if (n instanceof Integer) {
                    trapCount += (Integer) n;
                }
            }
        }
        queryLogService.log(queryLogService.journeyEntry(
                from, to, found,
                transfer == null ? null : String.valueOf(transfer.get("station")),
                best == null ? null : String.valueOf(best.get("latestDeparture")),
                trapCount));
        return ResponseEntity.ok(ApiResponse.ok(data));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    private ResponseEntity<ApiResponse> bad(String msg) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(ApiResponse.err(400, msg));
    }
}
