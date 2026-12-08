package com.metrosafepath.mapper;

import com.metrosafepath.model.entity.TripFeature;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 车次特征 Mapper（智能层）
 */
@Mapper
public interface TripFeatureMapper {

    TripFeature findByTripId(@Param("tripId") String tripId);

    List<TripFeature> findAll();

    int count();
}
