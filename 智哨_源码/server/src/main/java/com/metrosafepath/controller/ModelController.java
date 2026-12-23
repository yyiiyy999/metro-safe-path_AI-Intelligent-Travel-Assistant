package com.metrosafepath.controller;

import com.metrosafepath.common.ApiResponse;
import com.metrosafepath.common.SimpleTtlCache;
import com.metrosafepath.service.TripClassifyService;
import com.metrosafepath.service.TripService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 智能层诊断接口
 *
 *  GET  /api/model/info      模型信息（版本、算法、特征顺序、测试集指标、特征重要度）
 *  GET  /api/model/selftest  Java 与 Python 特征一致性自检（在线推理可上线的先决条件）
 *  POST /api/model/reload    数据管线重跑后热更新模型与缓存
 */
@RestController
@RequestMapping("/api/model")
public class ModelController {

    private final TripClassifyService classifyService;
    private final TripService tripService;
    /** O13：模型自检逐树遍历 4701 条约 1s，按 limit 缓存 60s，避免重复高 CPU 扫描 */
    private final SimpleTtlCache selftestCache = new SimpleTtlCache(60, 32);

    public ModelController(TripClassifyService classifyService, TripService tripService) {
        this.classifyService = classifyService;
        this.tripService = tripService;
    }

    @GetMapping("/info")
    public ApiResponse info() {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("model", classifyService.info());
        data.put("decisionPolicy", tripService.decisionPolicy());
        data.put("featureEngineering", featureDoc());
        return ApiResponse.ok(data);
    }

    @GetMapping("/selftest")
    public ApiResponse selftest(@RequestParam(value = "limit", defaultValue = "300") int limit) {
        int n = Math.min(Math.max(limit, 1), 5000);
        String key = "selftest:" + n;
        Map<String, Object> cached = selftestCache.get(key);
        if (cached != null) {
            Map<String, Object> out = new LinkedHashMap<>(cached);
            out.put("cacheHit", true);
            return ApiResponse.ok(out);
        }
        Map<String, Object> fresh = classifyService.selfTest(n);
        selftestCache.put(key, fresh);
        return ApiResponse.ok(fresh);
    }

    @PostMapping("/reload")
    public ApiResponse reload() {
        selftestCache.clear();
        return ApiResponse.ok(tripService.reloadCaches());
    }

    /** 特征工程说明：让"为什么这些特征"可解释、可审计 */
    private Map<String, Object> featureDoc() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("names", com.metrosafepath.service.FeatureExtractor.FEATURE_NAMES);
        m.put("version", com.metrosafepath.service.FeatureExtractor.FEATURE_VERSION);
        m.put("groups", Map.of(
                "路径完整度", java.util.List.of("stop_count", "path_coverage",
                        "terminus_pos_ratio", "reaches_terminus", "is_branch"),
                "开行时段", java.util.List.of("dep_min", "span_min", "is_overnight"),
                "运行时分规律性", java.util.List.of("avg_interval", "interval_std",
                        "max_interval", "irregular_count"),
                "方向", java.util.List.of("direction_id")));
        m.put("leakageGuard", "刻意排除 headsign（终点站文案）等标签泄漏字段，"
                + "仅使用时刻表本身可观测量，避免模型退化为字符串匹配");
        m.put("note", "Java 侧 FeatureExtractor 与 Python 侧 ml/features.py 共用同一特征顺序与公式");
        return m;
    }
}
