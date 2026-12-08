package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.service.OdCacheStore;
import com.metrosafepath.service.PrecomputeService;
import com.metrosafepath.service.TripService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 接口：POST /api/cache/rebuild —— 手动触发热门 OD 预热。
 *
 * 仅本机调试用：只放行回环地址（127.0.0.1 / ::1）。
 * 预热本身是幂等的重建操作，但不应暴露给任意来源——
 * 恶意高频触发会白白烧 CPU 去重算同一批 OD。
 */
@RestController
@RequestMapping("/api/cache")
public class CacheAdminController {

    private final PrecomputeService precomputeService;
    private final OdCacheStore odCacheStore;
    private final TripService tripService;

    /**
     * BUG-04 修复：管理接口鉴权。
     * 配置了 metro.admin.token 时，必须带匹配的 X-Admin-Token 头（生产环境推荐）；
     * 未配置时退回"仅回环且无代理转发头"判断，防止反向代理下 RemoteAddr 恒为 127.0.0.1 被绕过。
     */
    @Value("${metro.admin.token:}")
    private String adminToken;

    public CacheAdminController(PrecomputeService precomputeService, OdCacheStore odCacheStore,
                                TripService tripService) {
        this.precomputeService = precomputeService;
        this.odCacheStore = odCacheStore;
        this.tripService = tripService;
    }

    @PostMapping("/rebuild")
    public ResponseEntity<ApiResponse> rebuild(HttpServletRequest request) {
        if (!isAuthorized(request)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.err(403, "预热接口仅限本机调用"));
        }
        Map<String, Object> data = new LinkedHashMap<>(precomputeService.rebuild());
        data.put("hotKeys", odCacheStore.hotCount());
        return ResponseEntity.ok(ApiResponse.ok(data));
    }

    /** 缓存现状：热门名单 + 已缓存条目（运维排查用） */
    @GetMapping("/status")
    public ResponseEntity<ApiResponse> status(HttpServletRequest request) {
        if (!isAuthorized(request)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.err(403, "仅限本机调用"));
        }
        return ResponseEntity.ok(ApiResponse.ok(odCacheStore.snapshot()));
    }

    /**
     * 验收用钩子：把某条缓存写成非法 JSON，验证查询走静默降级。
     * 同样仅限本机；正常部署不会有人调它。
     */
    @PostMapping("/corrupt")
    public ResponseEntity<ApiResponse> corrupt(@RequestParam("from") String from,
                                               @RequestParam("to") String to,
                                               HttpServletRequest request) {
        if (!isAuthorized(request)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(ApiResponse.err(403, "仅限本机调用"));
        }
        odCacheStore.corruptForTest(from, to,
                odCacheStore.serviceHash(tripService.resolveContext(null, "auto")));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("corrupted", from + ">" + to);
        return ResponseEntity.ok(ApiResponse.ok(data));
    }

    /** BUG-04 修复：优先密钥鉴权，其次严格回环（拒绝代理转发头） */
    private boolean isAuthorized(HttpServletRequest request) {
        String token = adminToken == null ? "" : adminToken.trim();
        if (!token.isEmpty()) {
            // 生产模式：必须提供匹配的管理密钥，不再信任任何来源地址
            return token.equals(request.getHeader("X-Admin-Token"));
        }
        // 未配置密钥：仅信任真正的本机直连。
        // 若存在 X-Forwarded-For / X-Real-IP，说明经过代理，RemoteAddr 恒为回环不可信 → 拒绝。
        String xff = request.getHeader("X-Forwarded-For");
        String xri = request.getHeader("X-Real-IP");
        if ((xff != null && !xff.isBlank()) || (xri != null && !xri.isBlank())) {
            return false;
        }
        return isLoopback(request);
    }

    private boolean isLoopback(HttpServletRequest request) {
        String ip = request.getRemoteAddr();
        return "127.0.0.1".equals(ip) || "0:0:0:0:0:0:0:1".equals(ip) || "::1".equals(ip);
    }
}
