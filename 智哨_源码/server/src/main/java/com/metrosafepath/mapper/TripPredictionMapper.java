package com.metrosafepath.mapper;

import com.metrosafepath.model.entity.TripPrediction;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 模型预测结果 Mapper（智能层）
 */
@Mapper
public interface TripPredictionMapper {

    TripPrediction findByTripId(@Param("tripId") String tripId);

    List<TripPrediction> findAll();

    int count();

    /** 模型判定为非载客的车次数（B 端统计用） */
    int countByPrediction(@Param("isServicePred") int isServicePred);

    String findModelVersion();
}
