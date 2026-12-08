package com.metrosafepath.service;

import com.metrosafepath.service.TripService.QueryContext;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 热门 OD 预计算（提示词 6）。
 *
 * 夜间 22:00-24:00 是末班车查询尖峰，而热门 OD 的结论在"同一张运行图"下全天不变，
 * 完全可以在尖峰到来之前算好存起来。预热时机选在每天首班车前（05:00）：
 * 那个时候昨天的缓存刚好全部过期（TTL 24h），新运行图（周末/工作日切换）也已生效。
 *
 * 全流程任何一步失败都静默跳过该条，绝不让预热失败影响线上查询——
 * 缓存是优化，不是依赖。
 */
@Service
public class PrecomputeService {

    private static final int TOP_N = 200;
    private static final int WINDOW_DAYS = 30;

    private final QueryLogService queryLogService;
    private final TripService tripService;
    private final OdCacheStore odCacheStore;
    /** 防止 rebuild 被并发触发（定时 + 手动同时来） */
    private final AtomicBoolean running = new AtomicBoolean(false);

    public PrecomputeService(QueryLogService queryLogService, TripService tripService,
                             OdCacheStore odCacheStore) {
        this.queryLogService = queryLogService;
        this.tripService = tripService;
        this.odCacheStore = odCacheStore;
    }

    /** 每天首班车前一小时预热（成都地铁首班约 06:00） */
    @Scheduled(cron = "0 0 5 * * ?")
    public void scheduledRebuild() {
        try {
            rebuild();
        } catch (Exception ignored) {
            // 定时任务失败只影响今天的命中率，不影响正确性
        }
    }

    /**
     * 手动触发预热（POST /api/cache/rebuild）。
     * 同步做三件轻量事：统计 Mongo 热门 OD → 落 od_hot → 刷新内存名单；
     * 重活（逐条计算 + 写缓存）在调用方线程同步执行但逐条容错，
     * 200 条量级在缓存命中的 TripService 上通常秒级完成。
     */
    public Map<String, Object> rebuild() {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!running.compareAndSet(false, true)) {
            out.put("status", "SKIP");
            out.put("message", "上一次预热仍在进行中");
            return out;
        }
        try {
            // ① 最近 30 天查询量 Top N 的 OD 组合
            List<Map<String, Object>> ods = queryLogService.hotOds(TOP_N, WINDOW_DAYS);
            List<Map<String, Object>> hot = new ArrayList<>();
            for (Map<String, Object> od : ods) {
                int count = od.get("count") instanceof Number ? ((Number) od.get("count")).intValue() : 0;
                // 冷门阈值：30 天内查询不足 HOT_THRESHOLD 次的组合不值得占缓存
                if (count < OdCacheStore.HOT_THRESHOLD) {
                    continue;
                }
                hot.add(od);
            }

            // ② 热门名单落库 + 刷新内存副本（先刷新名单，回填才认这些 OD）
            if (!hot.isEmpty()) {
                odCacheStore.saveHotOds(hot);
            }
            odCacheStore.refreshHotKeys();

            // ③ 逐条预计算"当天最后一班"，写 od_last_train_cache
            QueryContext ctx = tripService.resolveContext(null, "auto");
            int ok = 0;
            int fail = 0;
            for (Map<String, Object> od : hot) {
                String from = String.valueOf(od.get("from"));
                String to = String.valueOf(od.get("to"));
                try {
                    Map<String, Object> r = tripService.lastTrain(from, to, null, ctx);
                    if (r.get("error") == null && r.get("crossLine") == null
                            && r.get("last") != null) {
                        odCacheStore.putAsync(from, to, ctx, r);
                        ok++;
                    } else {
                        fail++;
                    }
                } catch (Exception e) {
                    fail++;
                }
            }

            out.put("status", "OK");
            out.put("windowDays", WINDOW_DAYS);
            out.put("topScanned", ods.size());
            out.put("hotCount", hot.size());
            out.put("threshold", OdCacheStore.HOT_THRESHOLD);
            out.put("computed", ok);
            out.put("skipped", fail);
            out.put("cacheRows", odCacheStore.cacheRowCount());
            out.put("serviceHash", odCacheStore.serviceHash(ctx));
            return out;
        } finally {
            running.set(false);
        }
    }
}
