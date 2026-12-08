package com.metrosafepath.mapper;

import com.metrosafepath.model.entity.Transfer;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * 换乘 Mapper（换乘层）
 */
@Mapper
public interface TransferMapper {

    List<Transfer> findAll();

    List<Transfer> findByStationName(@Param("stationName") String stationName);

    /** 某换乘站的最小接续时间（分钟） */
    Integer findMinTransferMin(@Param("stationName") String stationName);

    /**
     * 某换乘站的接续时间，多路径取最大值（安全侧保守）。
     * 与 findMinTransferMin 并存：前者用于展示"最短可能换乘"，
     * 后者用于安全反推，避免因乐观取值给出赶不上的方案。
     */
    Integer findTransferMin(@Param("stationName") String stationName);

    /** 全部换乘站名 */
    List<String> findStationNames();

    int count();
}
