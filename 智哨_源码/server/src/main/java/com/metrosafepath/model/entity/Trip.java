package com.metrosafepath.model.entity;

/**
 * 车次实体（对应 trips 表）
 *
 * tripType  full=全程 / short=区间（中途折返）/ branch=支线 / nonService=非载客
 * isService 机器学习监督标签：1=载客车次，0=非载客车次（回库、调试）
 * dataSource 逐站时刻来源 REAL=真实采集 / DERIVED=真实锚点推演 / ESTIMATED=整线推演
 */
public class Trip {

    private String tripId;
    private String routeId;
    private String serviceId;
    private String direction;
    private Integer directionId;
    private String tripType;
    private String headsign;
    private Integer depMin;
    private Integer endMin;
    private Integer stopCount;
    private Integer isService;
    private String dataSource;
    private Integer sortSeq;

    public String getTripId() { return tripId; }
    public void setTripId(String tripId) { this.tripId = tripId; }

    public String getRouteId() { return routeId; }
    public void setRouteId(String routeId) { this.routeId = routeId; }

    public String getServiceId() { return serviceId; }
    public void setServiceId(String serviceId) { this.serviceId = serviceId; }

    public String getDirection() { return direction; }
    public void setDirection(String direction) { this.direction = direction; }

    public Integer getDirectionId() { return directionId; }
    public void setDirectionId(Integer directionId) { this.directionId = directionId; }

    public String getTripType() { return tripType; }
    public void setTripType(String tripType) { this.tripType = tripType; }

    public String getHeadsign() { return headsign; }
    public void setHeadsign(String headsign) { this.headsign = headsign; }

    public Integer getDepMin() { return depMin; }
    public void setDepMin(Integer depMin) { this.depMin = depMin; }

    public Integer getEndMin() { return endMin; }
    public void setEndMin(Integer endMin) { this.endMin = endMin; }

    public Integer getStopCount() { return stopCount; }
    public void setStopCount(Integer stopCount) { this.stopCount = stopCount; }

    public Integer getIsService() { return isService; }
    public void setIsService(Integer isService) { this.isService = isService; }

    public String getDataSource() { return dataSource; }
    public void setDataSource(String dataSource) { this.dataSource = dataSource; }

    public Integer getSortSeq() { return sortSeq; }
    public void setSortSeq(Integer sortSeq) { this.sortSeq = sortSeq; }
}
