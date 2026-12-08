package com.metrosafepath.mapper;

import com.metrosafepath.model.entity.Trip;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 车次 Mapper（车次层）
 *
 * serviceIds 为空时不过滤服务，返回该线全部车次；
 * 传入有效服务集合时，只返回当日实际开行的车次——日历适配即由此实现。
 */
@Mapper
public interface TripMapper {

    /** 某线路车次（按当日服务过滤，按发车时刻排序） */
    List<Trip> findByRoute(@Param("routeId") String routeId,
                           @Param("serviceIds") List<String> serviceIds);

    Trip findById(@Param("tripId") String tripId);

    List<Trip> findAll();

    /** 全部车次（含非载客），供模型评测与 B 端统计使用 */
    List<Trip> findAllWithNonService();

    /** 某线路最晚发车时刻（分钟），无车次返回 null */
    Integer findLastDepMin(@Param("routeId") String routeId,
                           @Param("serviceIds") List<String> serviceIds);
}
