package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 前端运行配置接口（密钥轮换配套）。
 *
 * 高德 JS SDK Key 只通过环境变量 AMAP_JS_KEY 注入，由后端下发；
 * 前端源码不再硬编码任何密钥，仓库被遍历时也不会泄露。
 */
@RestController
public class ConfigController {

    @Value("${metro.amap.js-key:}")
    private String amapJsKey;

    @GetMapping("/api/config/amap")
    public ResponseEntity<ApiResponse> amap() {
        Map<String, Object> m = new LinkedHashMap<>();
        boolean configured = amapJsKey != null && !amapJsKey.isBlank();
        m.put("jsKey", configured ? amapJsKey.trim() : "");
        m.put("configured", configured);
        m.put("note", configured ? "高德 JS SDK Key 来自环境变量 AMAP_JS_KEY" : "未配置 AMAP_JS_KEY，前端降级为路线示意图");
        return ResponseEntity.ok(ApiResponse.ok(m));
    }
}
