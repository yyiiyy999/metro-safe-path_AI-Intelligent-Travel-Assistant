package com.metrosafepath.model.entity;

/**
 * 换乘关系实体（对应 transfers 表）
 * 通用换乘算法的唯一依据——不依赖任何硬编码换乘站。
 */
public class Transfer {

    private String fromStopId;
    private String toStopId;
    private String stationName;
    private Integer minTransferMin;
    private Integer transferType;
    /** 取值依据：OFFICIAL / ESTIMATED_HUB / ESTIMATED_3LINE / ESTIMATED_STD（v1.1 补映射） */
    private String basis;

    public String getFromStopId() { return fromStopId; }
    public void setFromStopId(String fromStopId) { this.fromStopId = fromStopId; }

    public String getToStopId() { return toStopId; }
    public void setToStopId(String toStopId) { this.toStopId = toStopId; }

    public String getStationName() { return stationName; }
    public void setStationName(String stationName) { this.stationName = stationName; }

    public Integer getMinTransferMin() { return minTransferMin; }
    public void setMinTransferMin(Integer minTransferMin) { this.minTransferMin = minTransferMin; }

    public Integer getTransferType() { return transferType; }

    public String getBasis() { return basis; }

    public void setBasis(String basis) { this.basis = basis; }
    public void setTransferType(Integer transferType) { this.transferType = transferType; }
}
