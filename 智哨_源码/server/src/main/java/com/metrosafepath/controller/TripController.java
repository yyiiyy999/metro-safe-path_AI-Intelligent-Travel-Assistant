package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.service.TripService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 接口 4：GET /api/trip/{trip_id}
 * 单趟车次完整停靠序列；不存在返回 404
 *
 * date / calendar 为可选参数（追加式，不影响既有调用），
 * 仅用于回填响应中的运营日历说明。
 */
@RestController
@RequestMapping("/api/trip")
public class TripController {

    private final TripService tripService;

    public TripController(TripService tripService) {
        this.tripService = tripService;
    }

    @GetMapping("/{tripId}")
    public ResponseEntity<ApiResponse> tripDetail(@PathVariable String tripId,
                                                  @RequestParam(value = "date", required = false) String date,
                                                  @RequestParam(value = "calendar", required = false) String calendar) {
        Map<String, Object> r = tripService.tripDetail(tripId, tripService.resolveContext(date, calendar));
        if (r == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(ApiResponse.err(404, "车次不存在"));
        }
        return ResponseEntity.ok(ApiResponse.ok(r));
    }
}
