package com.metrosafepath.model.entity;

/**
 * 站点实体（对应 stops 表）
 * 换乘站在多条线路各占一行，parentStation（物理站标识）用于跨线换乘匹配。
 */
public class Stop {

    private String stopId;
    private String stopName;
    private String lineId;
    private Integer seq;
    private Integer isTransfer;
    private Integer isTerminal;
    private String parentStation;

    public String getStopId() { return stopId; }
    public void setStopId(String stopId) { this.stopId = stopId; }

    public String getStopName() { return stopName; }
    public void setStopName(String stopName) { this.stopName = stopName; }

    public String getLineId() { return lineId; }
    public void setLineId(String lineId) { this.lineId = lineId; }

    public Integer getSeq() { return seq; }
    public void setSeq(Integer seq) { this.seq = seq; }

    public Integer getIsTransfer() { return isTransfer; }
    public void setIsTransfer(Integer isTransfer) { this.isTransfer = isTransfer; }

    public Integer getIsTerminal() { return isTerminal; }
    public void setIsTerminal(Integer isTerminal) { this.isTerminal = isTerminal; }

    public String getParentStation() { return parentStation; }
    public void setParentStation(String parentStation) { this.parentStation = parentStation; }
}
