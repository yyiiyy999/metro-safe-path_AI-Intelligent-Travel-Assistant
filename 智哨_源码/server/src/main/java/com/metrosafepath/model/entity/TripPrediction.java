package com.metrosafepath.model.entity;

import java.math.BigDecimal;

/**
 * 模型预测结果实体（对应 trip_predictions 表）
 * 服务层在可达性判定前先查询此表，过滤掉模型判定的非载客车次。
 */
public class TripPrediction {

    private String tripId;
    private String modelVersion;
    private BigDecimal serviceProb;
    private Integer isServicePred;
    private String riskLevel;
    private String updatedAt;

    public String getTripId() { return tripId; }
    public void setTripId(String tripId) { this.tripId = tripId; }

    public String getModelVersion() { return modelVersion; }
    public void setModelVersion(String modelVersion) { this.modelVersion = modelVersion; }

    public BigDecimal getServiceProb() { return serviceProb; }
    public void setServiceProb(BigDecimal serviceProb) { this.serviceProb = serviceProb; }

    public Integer getIsServicePred() { return isServicePred; }
    public void setIsServicePred(Integer isServicePred) { this.isServicePred = isServicePred; }

    public String getRiskLevel() { return riskLevel; }
    public void setRiskLevel(String riskLevel) { this.riskLevel = riskLevel; }

    public String getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(String updatedAt) { this.updatedAt = updatedAt; }
}
