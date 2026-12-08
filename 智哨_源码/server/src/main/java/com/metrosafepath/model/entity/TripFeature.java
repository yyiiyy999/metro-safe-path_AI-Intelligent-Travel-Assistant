package com.metrosafepath.model.entity;

import java.math.BigDecimal;

/**
 * 车次特征实体（对应 trip_features 表）
 * 字段全部可由时刻表本身观测得到，不含终点站文案等标签泄漏字段。
 */
public class TripFeature {

    private String tripId;
    private Integer stopCount;
    private BigDecimal pathCoverage;
    private BigDecimal terminusPosRatio;
    private Integer reachesTerminus;
    private Integer depMin;
    private Integer spanMin;
    private BigDecimal avgInterval;
    private BigDecimal intervalStd;
    private Integer maxInterval;
    private Integer irregularCount;
    private Integer isOvernight;
    private Integer directionId;
    private Integer isBranch;
    private String serviceId;
    private Integer isService;
    private String featureVersion;

    public String getTripId() { return tripId; }
    public void setTripId(String tripId) { this.tripId = tripId; }

    public Integer getStopCount() { return stopCount; }
    public void setStopCount(Integer stopCount) { this.stopCount = stopCount; }

    public BigDecimal getPathCoverage() { return pathCoverage; }
    public void setPathCoverage(BigDecimal pathCoverage) { this.pathCoverage = pathCoverage; }

    public BigDecimal getTerminusPosRatio() { return terminusPosRatio; }
    public void setTerminusPosRatio(BigDecimal terminusPosRatio) { this.terminusPosRatio = terminusPosRatio; }

    public Integer getReachesTerminus() { return reachesTerminus; }
    public void setReachesTerminus(Integer reachesTerminus) { this.reachesTerminus = reachesTerminus; }

    public Integer getDepMin() { return depMin; }
    public void setDepMin(Integer depMin) { this.depMin = depMin; }

    public Integer getSpanMin() { return spanMin; }
    public void setSpanMin(Integer spanMin) { this.spanMin = spanMin; }

    public BigDecimal getAvgInterval() { return avgInterval; }
    public void setAvgInterval(BigDecimal avgInterval) { this.avgInterval = avgInterval; }

    public BigDecimal getIntervalStd() { return intervalStd; }
    public void setIntervalStd(BigDecimal intervalStd) { this.intervalStd = intervalStd; }

    public Integer getMaxInterval() { return maxInterval; }
    public void setMaxInterval(Integer maxInterval) { this.maxInterval = maxInterval; }

    public Integer getIrregularCount() { return irregularCount; }
    public void setIrregularCount(Integer irregularCount) { this.irregularCount = irregularCount; }

    public Integer getIsOvernight() { return isOvernight; }
    public void setIsOvernight(Integer isOvernight) { this.isOvernight = isOvernight; }

    public Integer getDirectionId() { return directionId; }
    public void setDirectionId(Integer directionId) { this.directionId = directionId; }

    public Integer getIsBranch() { return isBranch; }
    public void setIsBranch(Integer isBranch) { this.isBranch = isBranch; }

    public String getServiceId() { return serviceId; }
    public void setServiceId(String serviceId) { this.serviceId = serviceId; }

    public Integer getIsService() { return isService; }
    public void setIsService(Integer isService) { this.isService = isService; }

    public String getFeatureVersion() { return featureVersion; }
    public void setFeatureVersion(String featureVersion) { this.featureVersion = featureVersion; }
}
