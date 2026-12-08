package com.metrosafepath.model.entity;

/**
 * 日历例外日实体（对应 calendar_dates 表）
 * exceptionType：1=当日增开，2=当日撤销。
 * 节假日通过撤销 WKD（工作日高峰加密）表达，使当日自动回落为周末图。
 */
public class CalendarDate {

    private String serviceId;
    private String date;
    private Integer exceptionType;

    public String getServiceId() { return serviceId; }
    public void setServiceId(String serviceId) { this.serviceId = serviceId; }

    public String getDate() { return date; }
    public void setDate(String date) { this.date = date; }

    public Integer getExceptionType() { return exceptionType; }
    public void setExceptionType(Integer exceptionType) { this.exceptionType = exceptionType; }
}
