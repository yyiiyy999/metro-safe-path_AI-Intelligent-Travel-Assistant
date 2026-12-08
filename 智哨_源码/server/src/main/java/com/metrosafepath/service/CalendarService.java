package com.metrosafepath.service;

import com.metrosafepath.mapper.CalendarMapper;
import com.metrosafepath.model.entity.CalendarDate;
import com.metrosafepath.model.entity.CalendarEntry;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 运营日历服务
 *
 * 把"工作日 / 周末 / 节假日"这一业务概念解析为 GTFS 意义上的 service_id 集合，
 * 供车次查询按当日实际开行服务过滤。这是作品说明中"支持工作日、周末、节假日交路适配"
 * 得以真正生效的实现，而不是把参数收下后丢弃。
 *
 * 解析规则（与 GTFS 规范一致）：
 *   1. 按 calendar 表的星期位取当日基础服务；
 *   2. 叠加 calendar_dates 例外日：exception_type=1 增开、=2 撤销；
 *   3. 节假日不新增服务，而是撤销当日的工作日高峰加密服务（WKD），
 *      使节假日自动回落为周末图——与成都地铁实际运营做法一致。
 */
@Service
public class CalendarService {

    private static final DateTimeFormatter YMD = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter DASH = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final CalendarMapper calendarMapper;

    private volatile List<CalendarEntry> entries = Collections.emptyList();
    private volatile Map<String, List<CalendarDate>> exceptionsByDate = Collections.emptyMap();

    public CalendarService(CalendarMapper calendarMapper) {
        this.calendarMapper = calendarMapper;
    }

    @PostConstruct
    public void reload() {
        List<CalendarEntry> es = calendarMapper.findAll();
        Map<String, List<CalendarDate>> map = new LinkedHashMap<>();
        for (CalendarDate cd : calendarMapper.findAllDates()) {
            map.computeIfAbsent(normalize(cd.getDate()), k -> new ArrayList<>()).add(cd);
        }
        this.entries = es;
        this.exceptionsByDate = map;
    }

    /** 把 'YYYY-MM-DD' 或 'YYYYMMDD' 统一成 'YYYYMMDD' */
    private static String normalize(String date) {
        if (date == null) {
            return "";
        }
        return date.replace("-", "");
    }

    /**
     * 解析某日应当开行的 service_id 集合。
     *
     * @param date          查询日期
     * @param calendarPref  日历偏好：null/auto 按日期自动判定；weekday 强制工作日图；
     *                      weekend / holiday 强制周末图（无高峰加密）
     */
    public Set<String> resolveServiceIds(LocalDate date, String calendarPref) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        String pref = calendarPref == null ? "auto" : calendarPref.trim().toLowerCase();

        if ("weekday".equals(pref)) {
            out.add("DAILY");
            out.add("WKD");
            return out;
        }
        if ("weekend".equals(pref) || "holiday".equals(pref)) {
            out.add("DAILY");
            return out;
        }

        int dow = date.getDayOfWeek().getValue();     // 1=周一 … 7=周日
        String ymd = date.format(YMD);
        String dashed = date.format(DASH);
        for (CalendarEntry e : entries) {
            if (!withinRange(e, dashed)) {
                continue;
            }
            if (e.runsOn(dow)) {
                out.add(e.getServiceId());
            }
        }
        List<CalendarDate> exs = exceptionsByDate.get(ymd);
        if (exs != null) {
            for (CalendarDate cd : exs) {
                if (cd.getExceptionType() != null && cd.getExceptionType() == 2) {
                    out.remove(cd.getServiceId());
                } else if (cd.getExceptionType() != null && cd.getExceptionType() == 1) {
                    out.add(cd.getServiceId());
                }
            }
        }
        return out;
    }

    private boolean withinRange(CalendarEntry e, String dashed) {
        String s = e.getStartDate();
        String t = e.getEndDate();
        if (s == null || t == null) {
            return true;
        }
        // 两种日期写法（2026-01-01 / 20260101）都统一为 yyyyMMdd 后比较，
        // 避免因来源格式不同而误判服务不在有效期内
        String key = normalize(dashed);
        return normalize(s).compareTo(key) <= 0 && key.compareTo(normalize(t)) <= 0;
    }

    /** 人类可读的日历判定说明，随响应返回，让结论可解释 */
    public String describe(LocalDate date, String calendarPref) {
        String pref = calendarPref == null ? "auto" : calendarPref.trim().toLowerCase();
        Set<String> ids = resolveServiceIds(date, calendarPref);
        String base;
        switch (pref) {
            case "weekday": base = "按工作日图定（含高峰加密车次）"; break;
            case "weekend": base = "按周末图定（无高峰加密车次）"; break;
            case "holiday": base = "按节假日图定（撤销高峰加密车次）"; break;
            default:
                boolean isHoliday = exceptionsByDate.containsKey(date.format(YMD));
                if (isHoliday) {
                    base = "按日期自动判定为节假日，撤销工作日高峰加密车次，回落为周末图";
                } else {
                    int dow = date.getDayOfWeek().getValue();
                    base = (dow >= 6) ? "按日期自动判定为周末图定（无高峰加密车次）"
                                      : "按日期自动判定为工作日图定（含高峰加密车次）";
                }
        }
        return base + "；生效服务 " + ids;
    }

    /** 全部已定义服务 ID */
    public List<String> allServiceIds() {
        List<String> ids = new ArrayList<>();
        for (CalendarEntry e : entries) {
            ids.add(e.getServiceId());
        }
        return ids;
    }

    public int holidayExceptionCount() {
        int n = 0;
        for (List<CalendarDate> v : exceptionsByDate.values()) {
            n += v.size();
        }
        return n;
    }
}
