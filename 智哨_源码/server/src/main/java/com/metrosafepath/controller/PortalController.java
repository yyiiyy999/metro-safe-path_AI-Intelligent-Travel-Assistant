package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.service.AccountService;
import com.metrosafepath.service.ServiceStatusService;
import com.metrosafepath.service.UserDataService;
import com.metrosafepath.service.WeatherService;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 门户增强接口（纯增量，不触碰既有判定链路）
 *
 * 天气/运营状态 + 收藏/提醒（登录用户按账号，未登录按设备）。
 * 收藏提醒接口可选 header X-Auth-Token：带有效 token 则读写账号数据，否则读写匿名设备数据。
 */
@RestController
@RequestMapping("/api")
public class PortalController {

    private final WeatherService weatherService;
    private final ServiceStatusService serviceStatusService;
    private final UserDataService userDataService;
    private final AccountService accountService;

    public PortalController(WeatherService weatherService,
                            ServiceStatusService serviceStatusService,
                            UserDataService userDataService,
                            AccountService accountService) {
        this.weatherService = weatherService;
        this.serviceStatusService = serviceStatusService;
        this.userDataService = userDataService;
        this.accountService = accountService;
    }

    @GetMapping("/weather")
    public ApiResponse weather(@RequestParam(required = false) Double lat,
                               @RequestParam(required = false) Double lon) {
        // 带合法坐标：按用户所在位置查询；否则保持默认（成都）
        if (lat != null && lon != null
                && lat >= -90 && lat <= 90 && lon >= -180 && lon <= 180) {
            return ApiResponse.ok(weatherService.current(lat, lon));
        }
        return ApiResponse.ok(weatherService.current());
    }

    @GetMapping("/service/status")
    public ApiResponse serviceStatus() {
        return ApiResponse.ok(serviceStatusService.status());
    }

    /** 从 token 解析 userId，未登录返回 null */
    private Long currentUserId(String token) {
        Map<String, Object> u = accountService.currentUser(token);
        if (u == null || u.get("id") == null) return null;
        return ((Number) u.get("id")).longValue();
    }

    @GetMapping("/user/favorites")
    public ApiResponse listFavorites(@RequestParam("deviceId") String deviceId,
                                     @RequestHeader(value = "X-Auth-Token", required = false) String token) {
        return ApiResponse.ok(userDataService.listFavorites(deviceId, currentUserId(token)));
    }

    @PostMapping("/user/favorites")
    public ApiResponse addFavorite(@RequestParam("deviceId") String deviceId,
                                   @RequestParam("from") String from,
                                   @RequestParam("to") String to,
                                   @RequestHeader(value = "X-Auth-Token", required = false) String token) {
        return ApiResponse.ok(userDataService.addFavorite(deviceId, currentUserId(token), from, to));
    }

    @DeleteMapping("/user/favorites/{id}")
    public ApiResponse deleteFavorite(@RequestParam("deviceId") String deviceId,
                                      @PathVariable("id") long id,
                                      @RequestHeader(value = "X-Auth-Token", required = false) String token) {
        return ApiResponse.ok(userDataService.deleteFavorite(deviceId, currentUserId(token), id));
    }

    @GetMapping("/user/reminders")
    public ApiResponse listReminders(@RequestParam("deviceId") String deviceId,
                                     @RequestHeader(value = "X-Auth-Token", required = false) String token) {
        return ApiResponse.ok(userDataService.listReminders(deviceId, currentUserId(token)));
    }

    @PostMapping("/user/reminders")
    public ApiResponse addReminder(@RequestParam("deviceId") String deviceId,
                                   @RequestParam("from") String from,
                                   @RequestParam("to") String to,
                                   @RequestParam("leaveTime") String leaveTime,
                                   @RequestHeader(value = "X-Auth-Token", required = false) String token) {
        return ApiResponse.ok(userDataService.addReminder(deviceId, currentUserId(token), from, to, leaveTime));
    }

    @DeleteMapping("/user/reminders/{id}")
    public ApiResponse deleteReminder(@RequestParam("deviceId") String deviceId,
                                      @PathVariable("id") long id,
                                      @RequestHeader(value = "X-Auth-Token", required = false) String token) {
        return ApiResponse.ok(userDataService.deleteReminder(deviceId, currentUserId(token), id));
    }

    @PostMapping("/user/reminders/{id}/fired")
    public ApiResponse markFired(@RequestParam("deviceId") String deviceId,
                                 @PathVariable("id") long id,
                                 @RequestHeader(value = "X-Auth-Token", required = false) String token) {
        return ApiResponse.ok(userDataService.markFired(deviceId, currentUserId(token), id));
    }
}
