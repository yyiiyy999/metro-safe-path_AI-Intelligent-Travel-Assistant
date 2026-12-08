package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.service.AmapPlaceService;
import com.metrosafepath.service.StationInfoService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 车站增值服务接口（纯增量，不触碰既有判定链路）
 *
 * - GET /api/station/info   车站详情：线路归属/首末班（REAL）+ 出口/设施/拥挤度/夜间接驳/POI（SIMULATED）
 * - GET /api/fare           票价估算（站序×平均站距 ESTIMATED + 成都里程计价规则）
 * - GET /api/announcements  运营公告（示例数据）
 * - GET /api/lostfound      失物招领通用指引
 */
@RestController
@RequestMapping("/api")
public class StationInfoController {

    private final StationInfoService stationInfoService;
    private final AmapPlaceService amapPlaceService;

    public StationInfoController(StationInfoService stationInfoService, AmapPlaceService amapPlaceService) {
        this.stationInfoService = stationInfoService;
        this.amapPlaceService = amapPlaceService;
    }

    @GetMapping("/station/info")
    public ApiResponse stationInfo(@RequestParam(value = "name", required = false) String name,
                                   @RequestParam(value = "date", required = false) String date,
                                   @RequestParam(value = "calendar", required = false) String calendar) {
        Map<String, Object> data = stationInfoService.stationInfo(name, date, calendar);
        return ApiResponse.ok(data);
    }

    @GetMapping("/fare")
    public ApiResponse fare(@RequestParam(value = "from", required = false) String from,
                            @RequestParam(value = "to", required = false) String to) {
        return ApiResponse.ok(stationInfoService.fare(from, to));
    }

    @GetMapping("/announcements")
    public ApiResponse announcements() {
        return ApiResponse.ok(stationInfoService.announcements());
    }

    /** 真实室内设施点位（可选数据源）；按站名索引，basis=REAL */
    @GetMapping("/facility-points")
    public ApiResponse facilityPoints() {
        return ApiResponse.ok(stationInfoService.facilityPoints());
    }

    /** 高德真实站点坐标（Web 服务地理编码）；不可用返回 enabled=false */
    @GetMapping("/place/geocode")
    public ApiResponse geocode(@RequestParam(value = "name", required = false) String name) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("enabled", amapPlaceService.isEnabled());
        double[] ll = amapPlaceService.geocode(name);
        m.put("lng", ll != null ? ll[0] : null);
        m.put("lat", ll != null ? ll[1] : null);
        m.put("basis", ll != null ? "REAL" : null);
        return ApiResponse.ok(m);
    }

    /** 高德真实 POI 搜索（Web 服务）；不可用返回空列表 */
    @GetMapping("/place/search")
    public ApiResponse placeSearch(@RequestParam(value = "keyword", required = false) String keyword,
                                   @RequestParam(value = "limit", defaultValue = "5") int limit) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("enabled", amapPlaceService.isEnabled());
        m.put("list", amapPlaceService.search(keyword, limit));
        return ApiResponse.ok(m);
    }

    @GetMapping("/lostfound")
    public ApiResponse lostfound() {
        return ApiResponse.ok(stationInfoService.lostfound());
    }
}
