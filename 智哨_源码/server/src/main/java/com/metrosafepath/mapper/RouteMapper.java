package com.metrosafepath.mapper;

import com.metrosafepath.model.entity.Route;
import org.apache.ibatis.annotations.Mapper;

import java.util.List;

/**
 * 线路 Mapper（线路层）
 */
@Mapper
public interface RouteMapper {

    List<Route> findAll();

    Route findById(String routeId);

    /** 时刻表来源为真实采集的线路数 */
    int countRealTimetable();
}
