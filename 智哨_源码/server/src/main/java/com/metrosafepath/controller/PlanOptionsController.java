package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.service.RoutePlanService;
import com.metrosafepath.service.TransferTimeService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 接口：GET /api/plan/options
 *
 * 一次返回某个 OD 的**全部可行换乘方案**，并按用户选择的出行偏好排序：
 *   mode=safe（默认，末班车安全优先）| fast（用时最短）| transfer（换乘最少）| crowd（避开拥挤）
 *
 * 与 /api/journey 的关系：
 * - 候选集完全同源（同一次车次级载客校验），因此偏好只改变排序，不会引入坐不上的车次；
 * - 额外给出每个方案的可比指标（全程耗时、换乘次数、拥挤度指数、最晚出发）与推荐理由；
 * - atTime 支持"我 x 点之后才走"，此时已错过的方案会标记 missed 而不是直接消失。
 *
 * 参数：from / to 必填；date、calendar、transferWalk 与 /api/journey 同义；
 *       atTime（HH:MM，允许 24:29 这类跨日运营时刻）、mode 可选。
 */
@RestController
@RequestMapping("/api/plan")
public class PlanOptionsController {

    private final RoutePlanService routePlanService;

    public PlanOptionsController(RoutePlanService routePlanService) {
        this.routePlanService = routePlanService;
    }

    @GetMapping("/options")
    public ResponseEntity<ApiResponse> options(@RequestParam("from") String from,
                                              @RequestParam("to") String to,
                                              @RequestParam(value = "date", required = false) String date,
                                              @RequestParam(value = "calendar", required = false) String calendar,
                                              @RequestParam(value = "atTime", required = false) String atTime,
                                              @RequestParam(value = "mode", required = false) String mode,
                                              @RequestParam(value = "transferWalk", required = false) String transferWalk,
                                              @RequestParam(value = "deviceId", required = false) String deviceId) {
        if (transferWalk != null && !TransferTimeService.MODE_NORMAL.equals(transferWalk)
                && !TransferTimeService.MODE_SLOW.equals(transferWalk)) {
            return bad("transferWalk 只支持 normal 或 slow");
        }
        // 步行档位是请求级状态（ThreadLocal），必须成对清理，
        // 否则 Tomcat 线程复用时会把 slow 档泄漏给下一个请求
        TransferTimeService.setWalkMode(transferWalk);
        try {
            return ResponseEntity.ok(ApiResponse.ok(
                    routePlanService.plan(from, to, date, calendar, atTime, mode, deviceId)));
        } catch (IllegalArgumentException e) {
            return bad(e.getMessage());
        } finally {
            TransferTimeService.clear();
        }
    }

    private ResponseEntity<ApiResponse> bad(String msg) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(ApiResponse.err(400, msg));
    }
}
