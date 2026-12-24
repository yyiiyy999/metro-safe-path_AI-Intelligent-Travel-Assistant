package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.service.PersonalizeService;
import com.metrosafepath.service.PreferenceStore;
import com.metrosafepath.service.ProfileService;
import com.metrosafepath.service.SystemFeedbackService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * C1 个人画像 + D 级基础功能接口。
 *
 * GET  /api/profile/timeline         个人时间线（query/action/feedback 合并倒序）
 * GET  /api/profile/summary          画像统计
 * GET  /api/settings/preferences     读取偏好
 * PUT  /api/settings/preferences     更新偏好
 * POST /api/feedback/submit          系统意见反馈（区别于乘车反馈 /api/feedback）
 *
 * 参数校验与响应风格对齐 RideFeedbackController。
 */
@RestController
public class ProfileController {

    private final ProfileService profileService;
    private final PreferenceStore preferenceStore;
    private final SystemFeedbackService feedbackService;
    private final PersonalizeService personalizeService;

    public ProfileController(ProfileService profileService, PreferenceStore preferenceStore,
                             SystemFeedbackService feedbackService,
                             PersonalizeService personalizeService) {
        this.profileService = profileService;
        this.preferenceStore = preferenceStore;
        this.feedbackService = feedbackService;
        this.personalizeService = personalizeService;
    }

    @GetMapping("/api/profile/timeline")
    public ResponseEntity<ApiResponse> timeline(
            @RequestParam("deviceId") String deviceId,
            @RequestParam(value = "limit", required = false) Integer limit) {
        if (!validDevice(deviceId)) return bad("deviceId 必填且不超过 64 字符");
        int l = limit == null ? 50 : limit;
        if (l < 1 || l > 200) l = 50;
        return ResponseEntity.ok(ApiResponse.ok(profileService.timeline(deviceId, l)));
    }

    @GetMapping("/api/profile/summary")
    public ResponseEntity<ApiResponse> summary(@RequestParam("deviceId") String deviceId) {
        if (!validDevice(deviceId)) return bad("deviceId 必填且不超过 64 字符");
        return ResponseEntity.ok(ApiResponse.ok(profileService.summary(deviceId)));
    }

    /** P2 个性化深化：常用路线智能推荐（收藏/反馈/提醒三源 OD 聚合） */
    @GetMapping("/api/profile/frequent-ods")
    public ResponseEntity<ApiResponse> frequentOds(
            @RequestParam("deviceId") String deviceId,
            @RequestParam(value = "limit", required = false) Integer limit) {
        if (!validDevice(deviceId)) return bad("deviceId 必填且不超过 64 字符");
        int l = limit == null ? 6 : limit;
        if (l < 1 || l > 20) l = 6;
        return ResponseEntity.ok(ApiResponse.ok(personalizeService.frequentOds(deviceId, l)));
    }

    @GetMapping("/api/settings/preferences")
    public ResponseEntity<ApiResponse> getPreferences(@RequestParam("deviceId") String deviceId) {
        if (!validDevice(deviceId)) return bad("deviceId 必填且不超过 64 字符");
        return ResponseEntity.ok(ApiResponse.ok(preferenceStore.get(deviceId)));
    }

    @PutMapping("/api/settings/preferences")
    public ResponseEntity<ApiResponse> putPreferences(@RequestBody Map<String, Object> body) {
        String deviceId = str(body == null ? null : body.get("deviceId"));
        if (!validDevice(deviceId)) return bad("deviceId 必填且不超过 64 字符");
        return ResponseEntity.ok(ApiResponse.ok(preferenceStore.save(deviceId, body)));
    }

    @PostMapping("/api/feedback/submit")
    public ResponseEntity<ApiResponse> submitFeedback(@RequestBody Map<String, Object> body) {
        String deviceId = str(body == null ? null : body.get("deviceId"));
        String category = str(body == null ? null : body.get("category"));
        String content = str(body == null ? null : body.get("content"));
        String contact = str(body == null ? null : body.get("contact"));
        if (!validDevice(deviceId)) return bad("deviceId 必填且不超过 64 字符");
        if (category.isEmpty()) return bad("category 必填");
        if (content.isEmpty()) return bad("content 必填");
        if (content.length() > 2000) content = content.substring(0, 2000);
        if (contact.length() > 128) contact = contact.substring(0, 128);
        return ResponseEntity.ok(ApiResponse.ok(
                feedbackService.submit(deviceId, category, content, contact)));
    }

    private static boolean validDevice(String deviceId) {
        return deviceId != null && !deviceId.isBlank() && deviceId.length() <= 64;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    private ResponseEntity<ApiResponse> bad(String msg) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(ApiResponse.err(400, msg));
    }
}
