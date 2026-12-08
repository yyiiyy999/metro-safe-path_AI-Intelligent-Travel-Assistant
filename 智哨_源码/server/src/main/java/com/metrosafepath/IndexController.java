package com.metrosafepath;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 项目根路径提示：服务名 + 接口索引
 */
@RestController
public class IndexController {

    @GetMapping("/api")
    public Map<String, Object> index() {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("service", "智哨 MetroSafePath");
        r.put("title", "基于机器学习的城市轨道交通末班车安全智能预警系统");
        r.put("note", "以单次列车（Trip）为最小校验单元；非载客车次由机器学习识别；"
                + "跨线换乘采用「目标车次锁定反推」算法");
        r.put("health", "/api/health");
        r.put("stops", "/api/stops");
        r.put("lastTrain", "/api/last-train?from=天府广场&to=犀浦&date=" + java.time.LocalDate.now());
        r.put("journey", "/api/journey?from=天府广场&to=宽窄巷子");
        r.put("trapStats", "/api/stats/trap-trips");
        r.put("riskReport", "/api/stats/risk-report?days=7");
        r.put("aiChat", "/api/ai/chat?q=" + "从天府广场到犀浦还能赶上末班车吗");
        r.put("modelInfo", "/api/model/info");
        r.put("modelSelfTest", "/api/model/selftest?limit=200");
        r.put("interfaces", List.of("stops", "routes", "trips", "trip/{id}", "last-train",
                "journey", "health", "stats/trap-trips", "stats/hot-queries",
                "stats/risk-report", "ai/chat", "model/info", "model/selftest", "model/reload"));
        return r;
    }
}
