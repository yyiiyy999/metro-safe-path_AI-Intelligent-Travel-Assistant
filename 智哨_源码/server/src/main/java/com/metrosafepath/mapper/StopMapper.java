package com.metrosafepath.mapper;

import com.metrosafepath.model.entity.Stop;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 站点 Mapper（站点层）
 *
 * findLineIdsByStopName 与 findCommonStations 是通用换乘算法的基础：
 * 前者给出"某站被哪些线路服务"，后者给出"两条线路共同服务的站"，
 * 从而无需任何硬编码换乘站。
 */
@Mapper
public interface StopMapper {

    /** 某线路全部站点（按 seq 排序） */
    List<Stop> findByLine(@Param("lineId") String lineId);

    /** 按站名查所属线路（同名多线取排序第一条，用于单段查询） */
    String findLineByStopName(@Param("stopName") String stopName);

    /** 某站被哪些线路服务（全部） */
    List<String> findLineIdsByStopName(@Param("stopName") String stopName);

    /** 全部站点 */
    List<Stop> findAll();

    /** 同名站点所有行（换乘站在多线各一行） */
    List<Stop> findByStopName(@Param("stopName") String stopName);

    /** 两条线路共同服务的站名（即候选换乘站） */
    List<String> findCommonStations(@Param("lineA") String lineA, @Param("lineB") String lineB);

    /** 全部换乘站名 */
    List<String> findTransferStationNames();

    /** 站点总数（去重站名） */
    int countUniqueStations();
}
