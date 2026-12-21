package com.metrosafepath.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;
import java.util.Map;

/**
 * 乘车结果回流 Mapper。
 */
@Mapper
public interface RideFeedbackMapper {

    int insert(@Param("feedbackNo") String feedbackNo,
               @Param("deviceId") String deviceId,
               @Param("from") String from,
               @Param("to") String to,
               @Param("result") String result,
               @Param("reason") String reason,
               @Param("tripId") String tripId,
               @Param("pBoard") Integer pBoard,
               @Param("queryDate") String queryDate);

    List<Map<String, Object>> listByDevice(@Param("deviceId") String deviceId,
                                           @Param("limit") int limit);

    /** 汇总统计：总数/赶上/没赶上/赶上率 */
    Map<String, Object> summary();

    /** 原因分布 */
    List<Map<String, Object>> reasonBreakdown(@Param("limit") int limit);

    /** 按预测概率分档的赶上率（用于模型校准） */
    List<Map<String, Object>> calibrationByBucket();

    /** 最近 N 天反馈趋势 */
    List<Map<String, Object>> dailyTrend(@Param("days") int days);

    /** 当天指定前缀的最大流水序号 */
    Integer maxSeq(@Param("prefix") String prefix, @Param("day") String day);

    /**
     * S1 成功率模型训练样本读取（注解 SQL，避免改动 mapper XML）。
     * 只取 Java 侧构造特征需要的列；结果按时间倒序，最多 limit 条。
     */
    @Select("SELECT feedback_no AS feedbackNo, device_id AS deviceId, "
            + "from_station AS `from`, to_station AS `to`, result, reason, "
            + "trip_id AS tripId, p_board AS pBoard, query_date AS queryDate, "
            + "DATE_FORMAT(created_at, '%Y-%m-%d %H:%i:%s') AS createdAt "
            + "FROM ride_feedback ORDER BY created_at DESC LIMIT #{limit}")
    List<Map<String, Object>> listForTraining(@Param("limit") int limit);

    /** 当前反馈总量：用于判定是否需要增量重训（漂移监控） */
    @Select("SELECT COUNT(*) FROM ride_feedback")
    int count();
}
