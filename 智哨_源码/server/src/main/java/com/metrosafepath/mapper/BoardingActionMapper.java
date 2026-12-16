package com.metrosafepath.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Map;

/**
 * 动态登车窗口闭环动作流水 Mapper。
 */
@Mapper
public interface BoardingActionMapper {

    int insert(@Param("actionNo") String actionNo,
               @Param("actionType") String actionType,
               @Param("deviceId") String deviceId,
               @Param("from") String from,
               @Param("to") String to,
               @Param("tripId") String tripId,
               @Param("pBoard") Integer pBoard,
               @Param("detail") String detail,
               @Param("status") String status);

    List<Map<String, Object>> listByDevice(@Param("deviceId") String deviceId,
                                           @Param("limit") int limit);

    /** 当天指定前缀的最大流水序号（用于重启后接续，避免撞唯一键） */
    Integer maxSeq(@Param("prefix") String prefix, @Param("day") String day);
}
