package com.metrosafepath.service;

import com.metrosafepath.model.entity.QueryLog;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 日志聚类器单测。
 *
 * 覆盖三类必须成立的性质：
 *   1. 可分性——人为构造的两类行为，必须被分到不同簇；
 *   2. 可复现——同一种子下重复运行，簇大小与 inertia 完全一致；
 *   3. 诚实降级——样本不足时不硬套 K-Means。
 */
class QueryLogClustererTest {

    private final QueryLogClusterer clusterer = new QueryLogClusterer();

    private QueryLog log(int hour, boolean hasLast, int trap, int nonService,
                         String resultType, String risk) {
        QueryLog q = new QueryLog();
        q.setFrom("宝台");
        q.setTo("簇桥");
        q.setHour(hour);
        q.setHasLast(hasLast);
        q.setTrapCount(trap);
        q.setNonServiceCount(nonService);
        q.setResultType(resultType);
        q.setRiskLevel(risk);
        q.setQueryTime(LocalDateTime.now());
        return q;
    }

    /** 深夜 + 未命中 + 非载客多 vs 白天 + 可达 + 无异常，两群必须分开 */
    private List<QueryLog> twoGroups() {
        List<QueryLog> logs = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            logs.add(log(22 + (i % 2), false, 2, 3, "none", "HIGH"));
        }
        for (int i = 0; i < 30; i++) {
            logs.add(log(9 + (i % 3), true, 0, 0, "full", "normal"));
        }
        return logs;
    }

    @Test
    @DisplayName("两类明显分离的行为被分到不同簇，且各簇纯度接近 100%")
    @SuppressWarnings("unchecked")
    void separatesTwoDistinctGroups() {
        Map<String, Object> r = clusterer.cluster(twoGroups(), 2);

        assertEquals("kmeans", r.get("mode"));
        assertEquals(60, r.get("sampleSize"));

        List<Map<String, Object>> cs = (List<Map<String, Object>>) r.get("clusters");
        assertEquals(2, cs.size());

        // 每个簇 30 条，且一个簇全是夜间未命中、另一个全是白天可达
        for (Map<String, Object> c : cs) {
            assertEquals(30, ((Number) c.get("size")).intValue());
            Map<String, Object> p = (Map<String, Object>) c.get("profile");
            double night = ((Number) p.get("nightRate")).doubleValue();
            double missed = ((Number) p.get("missedRate")).doubleValue();
            assertTrue((night == 1.0 && missed == 1.0) || (night == 0.0 && missed == 0.0),
                    "簇内应完全同质，实际 night=" + night + " missed=" + missed);
        }
    }

    @Test
    @DisplayName("同一种子重复运行，簇划分与 inertia 完全一致（可复现）")
    @SuppressWarnings("unchecked")
    void reproducibleWithFixedSeed() {
        Map<String, Object> a = clusterer.cluster(twoGroups(), 2);
        Map<String, Object> b = clusterer.cluster(twoGroups(), 2);

        assertEquals(a.get("inertia"), b.get("inertia"));
        assertEquals(a.get("iterations"), b.get("iterations"));

        List<Map<String, Object>> ca = (List<Map<String, Object>>) a.get("clusters");
        List<Map<String, Object>> cb = (List<Map<String, Object>>) b.get("clusters");
        for (int i = 0; i < ca.size(); i++) {
            assertEquals(ca.get(i).get("size"), cb.get(i).get("size"));
            assertEquals(ca.get(i).get("label"), cb.get(i).get("label"));
        }
    }

    @Test
    @DisplayName("样本不足时降级为分组统计，并给出原因")
    @SuppressWarnings("unchecked")
    void degradesWhenSampleTooSmall() {
        List<QueryLog> few = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            few.add(log(22, false, 1, 1, "none", "HIGH"));
        }
        Map<String, Object> r = clusterer.cluster(few, 4);

        assertEquals("grouping", r.get("mode"));
        assertNull(r.get("inertia"));
        assertNotNull(r.get("reason"));
        assertEquals(1, ((List<?>) r.get("clusters")).size());
    }

    @Test
    @DisplayName("空日志不抛异常，返回 0 样本")
    void handlesEmpty() {
        Map<String, Object> r = clusterer.cluster(new ArrayList<>(), 4);
        assertEquals(0, r.get("sampleSize"));
        assertEquals("grouping", r.get("mode"));
    }

    @Test
    @DisplayName("簇数与画像字段完整：size/share/label/profile/suggestion 均存在")
    @SuppressWarnings("unchecked")
    void clusterProfileIsComplete() {
        Map<String, Object> r = clusterer.cluster(twoGroups(), 2);
        List<Map<String, Object>> cs = (List<Map<String, Object>>) r.get("clusters");
        for (Map<String, Object> c : cs) {
            for (String k : new String[]{"id", "size", "share", "label", "profile",
                    "center", "samples", "suggestion", "rank"}) {
                assertNotNull(c.get(k), "缺少字段 " + k);
            }
        }
        // share 之和应约等于 1
        double sum = 0;
        for (Map<String, Object> c : cs) {
            sum += ((Number) c.get("share")).doubleValue();
        }
        assertEquals(1.0, sum, 0.01);
    }
}
