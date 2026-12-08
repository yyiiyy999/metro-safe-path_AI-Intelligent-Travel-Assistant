package com.metrosafepath.mapper;

import com.metrosafepath.model.entity.StopTime;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 停靠时刻 Mapper
 */
@Mapper
public interface StopTimeMapper {

    /** 某车次全部停靠（按 stop_seq 排序） */
    List<StopTime> findByTripId(@Param("tripId") String tripId);

    /** 批量：多车次全部停靠（一次查询，避免 N+1） */
    List<StopTime> findByTripIds(@Param("tripIds") List<String> tripIds);
}
