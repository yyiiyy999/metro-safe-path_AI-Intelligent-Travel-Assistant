package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.service.OfficialAnnouncementService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 运营事件 overlay 接口（P1）。
 *
 * 把"拿不到的实时延误源"降级为"官网公告标题解析"：只输出事件类型 / 线路 / 延长时间，
 * 全部标注 basis=ANNOUNCEMENT，结论以官网原文为准，不伪造实时时刻。
 */
@RestController
@RequestMapping("/api/operation")
public class OperationController {

    private final OfficialAnnouncementService announcementService;

    public OperationController(OfficialAnnouncementService announcementService) {
        this.announcementService = announcementService;
    }

    @GetMapping("/events")
    public ApiResponse events() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("events", announcementService.events());
        m.put("basis", "ANNOUNCEMENT");
        m.put("note", "运营事件由官网公告标题解析（延时/加开/停运/临时调整），无实时延误源；"
                + "仅供出行参考，以官网原文为准。");
        return ApiResponse.ok(m);
    }
}
