package com.metrosafepath.model.entity;

import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.LocalDateTime;

/**
 * 查询日志（MongoDB 集合 query_logs）
 *
 * 每次末班车 / 换乘查询异步落库，支撑两类 B 端分析：
 *   1. 热门查询 TopN（from + to 分组计数）；
 *   2. 查询日志聚类风险周报——按"小时段 × 线路 × 风险等级"聚类，
 *      识别末班车焦虑热点线路与时段（作品说明 AI 赋能模块②）。
 *
 * 字段设计围绕"可聚类"：hour（小时桶）、calendarPref（场景）、
 * riskLevel（末班车风险等级）、nonServiceCount（被模型过滤的非载客车次数）。
 */
@Document(collection = "query_logs")
public class QueryLog {

    @Id
    private String id;
    private String from;            // 出发站名
    private String to;              // 目的站名
    private String api;             // last-train / journey / ai-chat
    private String line;            // 线路（l1 / l3 / cross）
    private Boolean hasLast;        // 是否查到真实可达末班车
    private Integer trapCount;      // 坑人车次数
    private String resultType;      // full / branch / short / express / none / transfer
    private LocalDateTime queryTime;// 查询时间
    private Integer hour;           // 小时桶（0-23），便于按时段聚类

    /** 以下为对齐作品说明"查询日志智能分析"补充的字段 */
    private String tripId;          // 推荐的末班车次
    private String depTime;         // 末班车发车时刻 HH:MM
    private String riskLevel;       // 末班车风险等级 HIGH / MEDIUM / LOW / normal
    private Integer nonServiceCount;// 被模型过滤掉的非载客车次数
    private String transferStation; // 换乘站（跨线查询）
    private String calendarPref;    // 日历场景：auto / weekday / weekend / holiday

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getFrom() { return from; }
    public void setFrom(String from) { this.from = from; }

    public String getTo() { return to; }
    public void setTo(String to) { this.to = to; }

    public String getApi() { return api; }
    public void setApi(String api) { this.api = api; }

    public String getLine() { return line; }
    public void setLine(String line) { this.line = line; }

    public Boolean getHasLast() { return hasLast; }
    public void setHasLast(Boolean hasLast) { this.hasLast = hasLast; }

    public Integer getTrapCount() { return trapCount; }
    public void setTrapCount(Integer trapCount) { this.trapCount = trapCount; }

    public String getResultType() { return resultType; }
    public void setResultType(String resultType) { this.resultType = resultType; }

    public LocalDateTime getQueryTime() { return queryTime; }
    public void setQueryTime(LocalDateTime queryTime) { this.queryTime = queryTime; }

    public Integer getHour() { return hour; }
    public void setHour(Integer hour) { this.hour = hour; }

    public String getTripId() { return tripId; }
    public void setTripId(String tripId) { this.tripId = tripId; }

    public String getDepTime() { return depTime; }
    public void setDepTime(String depTime) { this.depTime = depTime; }

    public String getRiskLevel() { return riskLevel; }
    public void setRiskLevel(String riskLevel) { this.riskLevel = riskLevel; }

    public Integer getNonServiceCount() { return nonServiceCount; }
    public void setNonServiceCount(Integer nonServiceCount) { this.nonServiceCount = nonServiceCount; }

    public String getTransferStation() { return transferStation; }
    public void setTransferStation(String transferStation) { this.transferStation = transferStation; }

    public String getCalendarPref() { return calendarPref; }
    public void setCalendarPref(String calendarPref) { this.calendarPref = calendarPref; }
}
