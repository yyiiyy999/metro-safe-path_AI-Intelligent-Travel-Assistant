package com.metrosafepath.service;

import com.metrosafepath.mapper.BoardingActionMapper;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 登车窗口闭环动作服务。
 *
 * 三个动作（一键叫车 / 通知站务 / 推送乘客）在此真实受理并落库 MySQL，
 * 生成业务流水号，返回给前端展示。当前为"受理落库"语义——
 * 未接入第三方叫车/站务/推送平台，因此状态为 ACCEPTED（已受理），
 * detail 中如实注明；接入真实 Provider 时只需在此类增加调用并把状态改为 SENT。
 */
@Service
public class BoardingActionService {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Map<String, String> PREFIX = Map.of(
            "taxi", "CALL", "staff", "STAFF", "push", "PUSH");

    private final BoardingActionMapper mapper;
    private final AtomicInteger seq = new AtomicInteger(0);
    private volatile String seqDay = LocalDate.now().format(DAY);

    public BoardingActionService(BoardingActionMapper mapper) {
        this.mapper = mapper;
    }

    private String nextNo(String actionType) {
        String day = LocalDate.now().format(DAY);
        if (!day.equals(seqDay)) { seqDay = day; seq.set(0); }
        int n = seq.incrementAndGet();
        return PREFIX.getOrDefault(actionType, "ACT") + "-" + day + "-" + String.format("%06d", n);
    }

    public Map<String, Object> accept(String actionType, String deviceId, String from, String to,
                                      String tripId, Integer pBoard, String detail) {
        String no = nextNo(actionType);
        String d = (detail == null || detail.isBlank()) ? defaultDetail(actionType, from, to) : detail.trim();
        mapper.insert(no, actionType, deviceId, from, to, tripId, pBoard, d, "ACCEPTED");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("actionNo", no);
        out.put("actionType", actionType);
        out.put("status", "ACCEPTED");
        out.put("detail", d);
        out.put("acceptedAt", LocalDateTime.now().format(TS));
        out.put("note", "已真实写入 MySQL 动作流水表；尚未对接第三方平台，当前为业务受理状态。");
        return out;
    }

    public List<Map<String, Object>> list(String deviceId, int limit) {
        return mapper.listByDevice(deviceId, Math.max(1, Math.min(100, limit)));
    }

    private String defaultDetail(String actionType, String from, String to) {
        return switch (actionType) {
            case "taxi" -> "叫车请求已受理：" + from + " → " + to + "（估算，未对接网约车平台）";
            case "staff" -> "站务预警已受理：" + from + " 大客流/末班车滞留提醒（未对接站务系统）";
            case "push" -> "乘客通知已受理：" + from + " → " + to + " 替代方案（未对接消息平台）";
            default -> "动作已受理：" + from + " → " + to;
        };
    }
}
