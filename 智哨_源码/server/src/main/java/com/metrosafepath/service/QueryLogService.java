package com.metrosafepath.service;

import com.metrosafepath.model.entity.QueryLog;
import org.bson.Document;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.aggregation.AggregationResults;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 查询日志服务（MongoDB 落地）
 *
 * 职责：
 *   1. 异步写入 @Async + 线程池，不阻塞末班车查询主流程；
 *   2. 聚合分析：热门查询 TopN、小时分布、线路分布、(线路 × 小时) 交叉网格——
 *      为 AI 赋能模块②"查询日志聚类 + 自然语言运营风险周报"提供数据基础。
 */
@Service
public class QueryLogService {

    private final MongoTemplate mongoTemplate;

    public QueryLogService(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    // ------------------------------------------------------------ 写入

    /** 异步写入一条查询日志（线程池执行，主线程不等待） */
    @Async("queryLogExecutor")
    public void log(QueryLog entry) {
        if (entry.getQueryTime() == null) {
            entry.setQueryTime(LocalDateTime.now());
        }
        if (entry.getHour() == null) {
            entry.setHour(entry.getQueryTime().getHour());
        }
        mongoTemplate.insert(entry);
    }

    /** 末班车查询日志 */
    public QueryLog lastTrainEntry(String from, String to, String lineId, boolean hasLast,
                                   Integer trapCount, String resultType, String tripId,
                                   String depTime, String riskLevel, Integer nonServiceCount) {
        QueryLog e = base(from, to, "last-train", lineId, hasLast, trapCount, resultType);
        e.setTripId(tripId);
        e.setDepTime(depTime);
        e.setRiskLevel(riskLevel);
        e.setNonServiceCount(nonServiceCount);
        return e;
    }

    /** 换乘查询日志 */
    public QueryLog journeyEntry(String from, String to, boolean hasLast, String transferStation,
                                 String latestDeparture, Integer trapCount) {
        QueryLog e = base(from, to, "journey", "cross", hasLast, trapCount,
                hasLast ? "transfer" : "none");
        e.setTransferStation(transferStation);
        e.setDepTime(latestDeparture);
        e.setRiskLevel(hasLast ? "normal" : "none");
        return e;
    }

    /** AI 问答查询日志：记录被编排调用的意图与命中的接口 */
    public QueryLog aiChatEntry(String from, String to, String intent, boolean hasLast,
                                String tripId, String riskLevel) {
        QueryLog e = base(from, to, "ai-chat", null, hasLast, 0, intent);
        e.setTripId(tripId);
        e.setRiskLevel(riskLevel);
        return e;
    }

    private QueryLog base(String from, String to, String api, String line,
                          boolean hasLast, Integer trapCount, String resultType) {
        QueryLog e = new QueryLog();
        e.setFrom(from);
        e.setTo(to);
        e.setApi(api);
        e.setLine(line);
        e.setHasLast(hasLast);
        e.setTrapCount(trapCount);
        e.setResultType(resultType);
        e.setQueryTime(LocalDateTime.now());
        e.setHour(LocalDateTime.now().getHour());
        return e;
    }

    // ------------------------------------------------------------ 聚合

    /** 热门查询 Top N（B 端统计）：按 出发站 + 目的站 分组计数 */
    /**
     * 热门 OD 统计（限定时间窗）：预计算缓存用它挑出"最近 N 天最值得预热的组合"。
     * from==to 或空站名的记录无意义，这里直接过滤掉。
     */
    public List<Map<String, Object>> hotOds(int limit, int days) {
        LocalDateTime since = LocalDateTime.now().minusDays(days);
        // from==to 的剔除放在 Java 侧做：Mongo 的字段间不等比较要 $expr，复杂度不值当
        org.springframework.data.mongodb.core.query.Criteria c =
                org.springframework.data.mongodb.core.query.Criteria.where("queryTime").gte(since)
                        .andOperator(
                                org.springframework.data.mongodb.core.query.Criteria.where("from").ne(""),
                                org.springframework.data.mongodb.core.query.Criteria.where("to").ne(""));
        Aggregation agg = Aggregation.newAggregation(
                Aggregation.match(c),
                Aggregation.group("from", "to").count().as("count"),
                Aggregation.sort(Sort.by(Sort.Direction.DESC, "count")),
                Aggregation.limit(limit)
        );
        List<Map<String, Object>> list = new ArrayList<>();
        for (Document doc : aggregate(agg)) {
            Document id = (Document) doc.get("_id");
            String f = id == null ? "" : id.getString("from");
            String t = id == null ? "" : id.getString("to");
            if (f == null || f.isBlank() || t == null || t.isBlank() || f.equals(t)) {
                continue;       // 双保险：聚合层再剔一次
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("from", f);
            m.put("to", t);
            m.put("count", doc.getInteger("count"));
            list.add(m);
        }
        return list;
    }

    public List<Map<String, Object>> hotQueries(int limit) {
        Aggregation agg = Aggregation.newAggregation(
                Aggregation.group("from", "to").count().as("count"),
                Aggregation.sort(Sort.by(Sort.Direction.DESC, "count")),
                Aggregation.limit(limit)
        );
        List<Map<String, Object>> list = new ArrayList<>();
        for (Document doc : aggregate(agg)) {
            Document id = (Document) doc.get("_id");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("from", id == null ? "" : id.getString("from"));
            m.put("to", id == null ? "" : id.getString("to"));
            m.put("count", doc.getInteger("count"));
            list.add(m);
        }
        return list;
    }

    /** 按单个字段分组计数（line / hour / resultType / riskLevel / transferStation 等） */
    public List<Map<String, Object>> countBy(String field, int limit) {
        Aggregation agg = Aggregation.newAggregation(
                Aggregation.group(field).count().as("count"),
                Aggregation.sort(Sort.by(Sort.Direction.DESC, "count")),
                Aggregation.limit(limit)
        );
        List<Map<String, Object>> list = new ArrayList<>();
        for (Document doc : aggregate(agg)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", doc.get("_id") == null ? "unknown" : String.valueOf(doc.get("_id")));
            m.put("count", doc.getInteger("count"));
            list.add(m);
        }
        return list;
    }

    /**
     * 热点聚类网格：按 (线路, 小时) 交叉分组计数。
     * 这是"末班车焦虑热点线路与时段"识别的核心聚合——
     * 计数越高说明该线路在该时段被夜间出行者集中查询。
     */
    public List<Map<String, Object>> hourLineGrid(int limit) {
        Aggregation agg = Aggregation.newAggregation(
                Aggregation.group("line", "hour").count().as("count"),
                Aggregation.sort(Sort.by(Sort.Direction.DESC, "count")),
                Aggregation.limit(limit)
        );
        List<Map<String, Object>> list = new ArrayList<>();
        for (Document doc : aggregate(agg)) {
            Document id = (Document) doc.get("_id");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("line", id == null || id.get("line") == null ? "unknown" : String.valueOf(id.get("line")));
            m.put("hour", id == null || id.get("hour") == null ? -1 : id.getInteger("hour"));
            m.put("count", doc.getInteger("count"));
            list.add(m);
        }
        return list;
    }

    /**
     * 焦虑样本：夜间（21 时后）未查到可达末班车的查询。
     * 这类查询代表真实的"可能滞留"情形，是周报要重点提示的对象。
     */
    public List<Map<String, Object>> strandedSamples(int limit) {
        Aggregation agg = Aggregation.newAggregation(
                Aggregation.match(org.springframework.data.mongodb.core.query.Criteria
                        .where("hasLast").is(false)),
                Aggregation.match(org.springframework.data.mongodb.core.query.Criteria
                        .where("hour").gte(21)),
                Aggregation.group("from", "to").count().as("count"),
                Aggregation.sort(Sort.by(Sort.Direction.DESC, "count")),
                Aggregation.limit(limit)
        );
        List<Map<String, Object>> list = new ArrayList<>();
        for (Document doc : aggregate(agg)) {
            Document id = (Document) doc.get("_id");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("from", id == null ? "" : id.getString("from"));
            m.put("to", id == null ? "" : id.getString("to"));
            m.put("count", doc.getInteger("count"));
            list.add(m);
        }
        return list;
    }

    /**
     * 取统计窗口内的原始日志，供 K-Means 聚类使用。
     *
     * <p>只做"取数"，不做任何分桶——聚类必须看到逐条向量，
     * 一旦在数据库里先分组，7 维行为特征就被破坏成计数了。</p>
     *
     * @param since 起始时间，null 表示不限（全库最近 limit 条）
     * @param limit 条数上限，防止日志量过大拖慢周报
     */
    public List<QueryLog> recentSince(LocalDateTime since, int limit) {
        org.springframework.data.mongodb.core.query.Query q =
                new org.springframework.data.mongodb.core.query.Query();
        if (since != null) {
            q.addCriteria(org.springframework.data.mongodb.core.query.Criteria
                    .where("queryTime").gte(since));
        }
        q.with(Sort.by(Sort.Direction.DESC, "queryTime"));
        q.limit(Math.max(1, limit));
        return mongoTemplate.find(q, QueryLog.class, "query_logs");
    }

    /**
     * 夜间（21 点后）未查到可达末班车的查询日志：弱监督负样本来源。
     * 这些是系统自身确定性判定的结果（该 OD 该时段确实无车可乘），
     * 用于给模型补"深夜 miss"先验，压制深夜系统性高估。
     */
    public List<QueryLog> recentNightUnreachable(int days, int limit) {
        LocalDateTime since = LocalDateTime.now().minusDays(Math.max(1, days));
        org.springframework.data.mongodb.core.query.Criteria c =
                org.springframework.data.mongodb.core.query.Criteria.where("queryTime").gte(since)
                        .and("hour").gte(21)
                        .and("hasLast").is(false);
        org.springframework.data.mongodb.core.query.Query q =
                new org.springframework.data.mongodb.core.query.Query(c)
                        .with(Sort.by(Sort.Direction.DESC, "queryTime"))
                        .limit(Math.max(1, limit));
        return mongoTemplate.find(q, QueryLog.class, "query_logs");
    }

    /**
     * 站点热度：最近 N 天内查询日志里作为「出发站」或「目的站」出现的计数。
     *
     * 这是拥挤度 DERIVED 信号的自产数据源——不需要官方 AFC 客流，
     * 查询次数越多代表该站出行需求越集中。返回 Map&lt;站名, 计数&gt;，
     * 供 CrowdDerivedService 做有门控的修正（样本不足时不生效）。
     */
    public Map<String, Integer> stationHeat(int days) {
        LocalDateTime since = LocalDateTime.now().minusDays(Math.max(1, days));
        org.springframework.data.mongodb.core.query.Criteria c =
                org.springframework.data.mongodb.core.query.Criteria.where("queryTime").gte(since)
                        .andOperator(
                                org.springframework.data.mongodb.core.query.Criteria.where("from").ne(""),
                                org.springframework.data.mongodb.core.query.Criteria.where("to").ne(""));
        Map<String, Integer> heat = new LinkedHashMap<>();
        for (Map<String, Object> m : countGroup("from", c)) {
            heat.merge(String.valueOf(m.get("key")),
                    ((Number) m.get("count")).intValue(), Integer::sum);
        }
        for (Map<String, Object> m : countGroup("to", c)) {
            heat.merge(String.valueOf(m.get("key")),
                    ((Number) m.get("count")).intValue(), Integer::sum);
        }
        return heat;
    }

    /** 单字段分组计数（带时间窗过滤），返回 [{key, count}] */
    private List<Map<String, Object>> countGroup(String field,
                                                 org.springframework.data.mongodb.core.query.Criteria c) {
        Aggregation agg = Aggregation.newAggregation(
                Aggregation.match(c),
                Aggregation.group(field).count().as("count")
        );
        List<Map<String, Object>> list = new ArrayList<>();
        for (Document doc : aggregate(agg)) {
            String key = doc.get("_id") == null ? "" : String.valueOf(doc.get("_id"));
            if (key.isBlank()) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", key);
            m.put("count", doc.getInteger("count"));
            list.add(m);
        }
        return list;
    }

    public long total() {
        return mongoTemplate.getCollection("query_logs").countDocuments();
    }

    public long countWhere(org.springframework.data.mongodb.core.query.Criteria c) {
        return mongoTemplate.count(org.springframework.data.mongodb.core.query.Query.query(c), "query_logs");
    }

    @SuppressWarnings("unchecked")
    private List<Document> aggregate(Aggregation agg) {
        AggregationResults<Document> results = mongoTemplate.aggregate(agg, "query_logs", Document.class);
        return results.getMappedResults();
    }
}
