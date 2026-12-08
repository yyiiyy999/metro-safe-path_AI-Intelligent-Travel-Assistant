package com.metrosafepath.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 车站增值信息 Mapper（车站服务接口专用）
 *
 * 只读查询，不与核心判定链路共用缓存：
 * - findServiceTimesByStopName 联合 trips（is_service=1）统计某站各线路×方向的首末班真实时刻，
 *   供"首末班速查 / 车站详情"使用；数据口径与末班车判定一致（仅载客车次 + 当日日历）。
 */
@Mapper
public interface StationInfoMapper {

    /**
     * 某站点在指定服务日历下的全部载客车次停靠时刻（用于聚合首末班）。
     * 返回字段：routeId, headsign, directionId, depMin, depTime, arrMin, arrTime
     */
    List<Map<String, Object>> findServiceTimesByStopName(@Param("stopName") String stopName,
                                                         @Param("serviceIds") Collection<String> serviceIds);
}
