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
        // 从数据库当天最大序号初始化，避免服务重启后计数器归零撞唯一键
        this.seq.set(maxSeqOfDay(seqDay));
    }

    /** 读取当天数据库里所有前缀的最大序号；DB 异常时返回 0（由插入重试兜底） */
    private int maxSeqOfDay(String day) {
        int max = 0;
        for (String p : PREFIX.values()) {
            try {
                Integer v = mapper.maxSeq(p, day);
                if (v != null && v > max) max = v;
            } catch (Exception ignored) {
                // 表不存在/DB 暂不可用：退化为从 0 起，插入侧有撞号重试
            }
        }
        return max;
    }

    private String nextNo(String actionType) {
        String day = LocalDate.now().format(DAY);
        if (!day.equals(seqDay)) {
            seqDay = day;
            seq.set(maxSeqOfDay(day));
        }
        int n = seq.incrementAndGet();
        return PREFIX.getOrDefault(actionType, "ACT") + "-" + day + "-" + String.format("%06d", n);
    }

    public Map<String, Object> accept(String actionType, String deviceId, String from, String to,
                                      String tripId, Integer pBoard, String detail) {
        String d = (detail == null || detail.isBlank()) ? defaultDetail(actionType, from, to) : detail.trim();
        String no = null;
        // 撞号重试：若唯一键冲突（多实例/历史数据），按 DB 当前最大值重新编号
        for (int attempt = 0; attempt < 3; attempt++) {
            no = nextNo(actionType);
            try {
                mapper.insert(no, actionType, deviceId, from, to, tripId, pBoard, d, "ACCEPTED");
                break;
            } catch (org.springframework.dao.DuplicateKeyException e) {
                if (attempt == 2) throw e;
                seq.set(maxSeqOfDay(LocalDate.now().format(DAY)));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("actionNo", no);
        out.put("actionType", actionType);
        out.put("status", "ACCEPTED");
        out.put("detail", d);
        out.put("acceptedAt", LocalDateTime.now().format(TS));
        out.put("note", "已真实写入 MySQL 动作流水表；尚未对接第三方平台，当前为业务受理状态。");
        out.put("receipt", Map.of(
                "receiptNo", no,
                "acceptedAt", LocalDateTime.now().format(TS),
                "fulfillmentCode", "ACCEPTED",
                "disclaimer", "业务受理回执；非第三方真实下单，可通过 GET /api/boarding-window/actions 凭设备回查。"));
        return out;
    }

    public List<Map<String, Object>> list(String deviceId, int limit) {
        return mapper.listByDevice(deviceId, Math.max(1, Math.min(100, limit)));
    }

    /**
     * 闭环状态流转：ACCEPTED → COMPLETED → FEEDBACK。
     * 未对接第三方平台，"已完成"由用户/运营确认，"已反馈"由乘车结果回流自动写入。
     */
    public Map<String, Object> transition(String actionNo, String target, String deviceId,
                                          String feedbackResult) {
        Map<String, Object> row = mapper.findByActionNo(actionNo);
        if (row == null) throw new IllegalArgumentException("动作流水不存在：" + actionNo);
        if (deviceId != null && !deviceId.isBlank()
                && !deviceId.equals(String.valueOf(row.get("deviceId")))) {
            throw new IllegalArgumentException("该动作流水不属于当前设备");
        }
        String current = String.valueOf(row.get("status"));
        boolean ok = ("COMPLETED".equals(target) && "ACCEPTED".equals(current))
                || ("FEEDBACK".equals(target)
                    && ("ACCEPTED".equals(current) || "COMPLETED".equals(current)));
        if (!ok) throw new IllegalArgumentException(
                "不允许从 " + current + " 流转到 " + target);
        if ("FEEDBACK".equals(target)
                && !"caught".equals(feedbackResult) && !"missed".equals(feedbackResult)) {
            throw new IllegalArgumentException("feedbackResult 应为 caught / missed");
        }
        mapper.updateStatus(actionNo, target, feedbackResult);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("actionNo", actionNo);
        out.put("from", current);
        out.put("status", target);
        out.put("feedbackResult", feedbackResult);
        out.put("updatedAt", LocalDateTime.now().format(TS));
        out.put("note", "状态已真实写入 MySQL；平台未对接第三方，COMPLETED 表示用户/运营确认完成。");
        return out;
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
