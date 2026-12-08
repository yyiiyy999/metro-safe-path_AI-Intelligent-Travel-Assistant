package com.metrosafepath.model.entity;

/**
 * 运营日历实体（对应 calendar 表）
 * DAILY = 每日基础图；WKD = 工作日高峰加密车次。
 */
public class CalendarEntry {

    private String serviceId;
    private Integer monday;
    private Integer tuesday;
    private Integer wednesday;
    private Integer thursday;
    private Integer friday;
    private Integer saturday;
    private Integer sunday;
    private String startDate;
    private String endDate;

    public String getServiceId() { return serviceId; }
    public void setServiceId(String serviceId) { this.serviceId = serviceId; }

    public Integer getMonday() { return monday; }
    public void setMonday(Integer monday) { this.monday = monday; }

    public Integer getTuesday() { return tuesday; }
    public void setTuesday(Integer tuesday) { this.tuesday = tuesday; }

    public Integer getWednesday() { return wednesday; }
    public void setWednesday(Integer wednesday) { this.wednesday = wednesday; }

    public Integer getThursday() { return thursday; }
    public void setThursday(Integer thursday) { this.thursday = thursday; }

    public Integer getFriday() { return friday; }
    public void setFriday(Integer friday) { this.friday = friday; }

    public Integer getSaturday() { return saturday; }
    public void setSaturday(Integer saturday) { this.saturday = saturday; }

    public Integer getSunday() { return sunday; }
    public void setSunday(Integer sunday) { this.sunday = sunday; }

    public String getStartDate() { return startDate; }
    public void setStartDate(String startDate) { this.startDate = startDate; }

    public String getEndDate() { return endDate; }
    public void setEndDate(String endDate) { this.endDate = endDate; }

    /** 按 ISO 星期序号取当日是否开行（1=周一 … 7=周日） */
    public boolean runsOn(int isoDayOfWeek) {
        switch (isoDayOfWeek) {
            case 1: return isOne(monday);
            case 2: return isOne(tuesday);
            case 3: return isOne(wednesday);
            case 4: return isOne(thursday);
            case 5: return isOne(friday);
            case 6: return isOne(saturday);
            case 7: return isOne(sunday);
            default: return false;
        }
    }

    private boolean isOne(Integer v) { return v != null && v == 1; }
}
