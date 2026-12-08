package com.metrosafepath.service;

import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 运营状态服务（真实计算，替代前端写死的 chip 文案）
 *
 * 依据当前时刻判断是否处于成都地铁常规运营时段，并结合末班车服务在线状态，
 * 给出 chip 文案与详情。时段口径为工程约定（全网首班约 06:00、末班约 23:30），
 * 精确到单线的末班时刻请以 /api/last-train 为准。
 *
 * basis：SCHEDULE_RULE（基于运营时刻规则计算）
 */
@Service
public class ServiceStatusService {

    private static final LocalTime OPEN = LocalTime.of(6, 0);
    private static final LocalTime CLOSE = LocalTime.of(23, 30);
    private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm");

    public Map<String, Object> status() {
        ZoneId cz = ZoneId.of("Asia/Shanghai");
        LocalTime now = LocalTime.now(cz);
        LocalDate date = LocalDate.now(cz);

        boolean inService = !now.isBefore(OPEN) && !now.isAfter(CLOSE);
        int minutesToClose = (int) java.time.Duration.between(now, CLOSE).toMinutes();

        String chip, detail;
        if (inService) {
            chip = "地铁运营中 · 末班车服务在线";
            detail = "当前处于常规运营时段（06:00–23:30），距全网参考收车约 " + minutesToClose + " 分钟。"
                    + "具体线路末班时刻请以查询结果为准。";
        } else if (now.isBefore(OPEN)) {
            int toOpen = (int) java.time.Duration.between(now, OPEN).toMinutes();
            chip = "地铁未开始运营 · 末班车服务在线";
            detail = "当前为运营前时段，距首班约 " + toOpen + " 分钟。可提前查询今日末班规划。";
        } else {
            int toOpen = (int) java.time.Duration.between(now, OPEN.plusHours(24)).toMinutes();
            chip = "地铁已收车 · 末班车服务在线";
            detail = "当前已过全网参考收车时间（23:30），距明日首班约 " + toOpen + " 分钟。"
                    + "末班车查询与兜底方案仍可正常使用。";
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("chip", chip);
        data.put("detail", detail);
        data.put("inService", inService);
        data.put("now", now.format(HM));
        data.put("date", date.toString());
        data.put("open", OPEN.format(HM));
        data.put("close", CLOSE.format(HM));
        data.put("basis", "SCHEDULE_RULE");
        data.put("basisNote", "运营状态按全网参考时段（06:00–23:30）结合当前时刻计算，非实时调度信号；"
                + "精确末班时刻以 /api/last-train 结果为准。");
        return data;
    }
}
