package com.metrosafepath.model.entity;

/**
 * 停靠时刻实体（对应 stop_times 表）
 * arrMin / depMin 为分钟数（支持跨天比较），arrTime / depTime 为展示用 HH:MM:SS。
 * 到发时刻分离后，站间运行时间与停站时间可分别建模，不再依赖任何硬编码算法。
 */
public class StopTime {

    private String tripId;
    private String stopId;
    private String stopName;
    private Integer stopSeq;
    private Integer arrMin;
    private Integer depMin;
    private String arrTime;
    private String depTime;

    public String getTripId() { return tripId; }
    public void setTripId(String tripId) { this.tripId = tripId; }

    public String getStopId() { return stopId; }
    public void setStopId(String stopId) { this.stopId = stopId; }

    public String getStopName() { return stopName; }
    public void setStopName(String stopName) { this.stopName = stopName; }

    public Integer getStopSeq() { return stopSeq; }
    public void setStopSeq(Integer stopSeq) { this.stopSeq = stopSeq; }

    public Integer getArrMin() { return arrMin; }
    public void setArrMin(Integer arrMin) { this.arrMin = arrMin; }

    public Integer getDepMin() { return depMin; }
    public void setDepMin(Integer depMin) { this.depMin = depMin; }

    public String getArrTime() { return arrTime; }
    public void setArrTime(String arrTime) { this.arrTime = arrTime; }

    public String getDepTime() { return depTime; }
    public void setDepTime(String depTime) { this.depTime = depTime; }
}
