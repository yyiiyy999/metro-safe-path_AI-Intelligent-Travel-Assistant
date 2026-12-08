package com.metrosafepath.model.entity;

/**
 * 线路实体（对应 routes 表）
 * timetableSource 标注该线时刻表来源：real=真实采集，estimated=推演待补全。
 * 服务层据此在响应中给出数据覆盖度标记，避免把推演数据当作真实结论输出。
 */
public class Route {

    private String routeId;
    private String routeNum;
    private String routeName;
    private String color;
    private String note;
    private String timetableSource;

    public String getRouteId() { return routeId; }
    public void setRouteId(String routeId) { this.routeId = routeId; }

    public String getRouteNum() { return routeNum; }
    public void setRouteNum(String routeNum) { this.routeNum = routeNum; }

    public String getRouteName() { return routeName; }
    public void setRouteName(String routeName) { this.routeName = routeName; }

    public String getColor() { return color; }
    public void setColor(String color) { this.color = color; }

    public String getNote() { return note; }
    public void setNote(String note) { this.note = note; }

    public String getTimetableSource() { return timetableSource; }
    public void setTimetableSource(String timetableSource) { this.timetableSource = timetableSource; }

    /** 是否为真实采集时刻表 */
    public boolean isRealTimetable() { return !"estimated".equalsIgnoreCase(timetableSource); }
}
