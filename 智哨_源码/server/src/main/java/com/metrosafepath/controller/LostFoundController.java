package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.service.LostFoundService;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 失物互助频道接口（实名制，登录用户按地铁线路互助）
 *
 * GET  /api/lf/channels                        频道列表 + 登录/实名状态
 * POST /api/lf/verify?realName=&idNo=          实名登记（模拟）
 * POST /api/lf/join?line=1                     加入线路频道（需实名）
 * POST /api/lf/leave?line=1                    退出线路频道
 * GET  /api/lf/messages?line=1&after=0&limit=50 拉取消息（需加入）
 * POST /api/lf/message?line=1&kind=help&content= 发消息（需实名+加入）
 */
@RestController
@RequestMapping("/api/lf")
public class LostFoundController {

    private final LostFoundService service;

    public LostFoundController(LostFoundService service) { this.service = service; }

    @GetMapping("/channels")
    public ApiResponse channels(@RequestHeader(value = "X-Auth-Token", required = false) String token) {
        return ApiResponse.ok(service.channels(token));
    }

    @PostMapping("/verify")
    public ApiResponse verify(@RequestHeader(value = "X-Auth-Token", required = false) String token,
                              @RequestParam("realName") String realName,
                              @RequestParam("idNo") String idNo) {
        return ApiResponse.ok(service.verify(token, realName, idNo));
    }

    @PostMapping("/join")
    public ApiResponse join(@RequestHeader(value = "X-Auth-Token", required = false) String token,
                            @RequestParam("line") String line) {
        return ApiResponse.ok(service.join(token, line));
    }

    @PostMapping("/leave")
    public ApiResponse leave(@RequestHeader(value = "X-Auth-Token", required = false) String token,
                             @RequestParam("line") String line) {
        return ApiResponse.ok(service.leave(token, line));
    }

    @GetMapping("/messages")
    public ApiResponse messages(@RequestHeader(value = "X-Auth-Token", required = false) String token,
                                @RequestParam("line") String line,
                                @RequestParam(value = "after", defaultValue = "0") long after,
                                @RequestParam(value = "limit", defaultValue = "50") int limit) {
        return ApiResponse.ok(service.messages(token, line, after, limit));
    }

    @PostMapping("/message")
    public ApiResponse message(@RequestHeader(value = "X-Auth-Token", required = false) String token,
                               @RequestParam("line") String line,
                               @RequestParam(value = "kind", defaultValue = "help") String kind,
                               @RequestParam("content") String content) {
        return ApiResponse.ok(service.post(token, line, kind, content));
    }
}
