package com.metrosafepath.service;

import com.metrosafepath.mapper.RideFeedbackMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 乘车结果回流服务：把用户"赶上了/没赶上"的真实结果落库，
 * 形成模型校准数据源与"实际应用效果与迭代改进"的可核查证据。
 */
@Service
public class RideFeedbackService {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final RideFeedbackMapper mapper;
    /** 可选：乘车反馈回流时把关联动作流水推进到 FEEDBACK */
    private BoardingActionService actionService;
    private final AtomicInteger seq = new AtomicInteger(0);
    private volatile String seqDay = LocalDate.now().format(DAY);

    public RideFeedbackService(RideFeedbackMapper mapper) {
        this.mapper = mapper;
        this.seq.set(maxSeqOfDay(seqDay));
    }

    @Autowired(required = false)
    public void setBoardingActionService(BoardingActionService actionService) {
        this.actionService = actionService;
    }

    private int maxSeqOfDay(String day) {
        try {
            Integer v = mapper.maxSeq("FB", day);
            return v == null ? 0 : v;
        } catch (Exception ignored) {
            return 0; // 表未建/DB 暂不可用，插入侧有撞号重试
        }
    }

    private String nextNo() {
        String day = LocalDate.now().format(DAY);
        if (!day.equals(seqDay)) {
            seqDay = day;
            seq.set(maxSeqOfDay(day));
        }
        return "FB-" + day + "-" + String.format("%06d", seq.incrementAndGet());
    }

    public Map<String, Object> submit(String deviceId, String from, String to, String result,
                                      String reason, String tripId, Integer pBoard, String queryDate,
                                      String actionNo) {
        String no = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            no = nextNo();
            try {
                mapper.insert(no, deviceId, from, to, result, reason, tripId, pBoard, queryDate);
                break;
            } catch (org.springframework.dao.DuplicateKeyException e) {
                if (attempt == 2) throw e;
                seq.set(maxSeqOfDay(LocalDate.now().format(DAY)));
            }
        }
        // 闭环：若本次反馈关联了叫车/站务/推送流水，推进动作状态到 FEEDBACK
        if (actionNo != null && !actionNo.isBlank() && actionService != null) {
            try {
                actionService.transition(actionNo, "FEEDBACK", deviceId, result);
            } catch (IllegalArgumentException ignored) {
                // 流水已完成/状态不允许时不阻断反馈落库，前端仍提示反馈成功
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("feedbackNo", no);
        out.put("result", result);
        out.put("submittedAt", LocalDateTime.now().format(TS));
        out.put("linkedActionNo", actionNo);
        out.put("note", "真实结果已写入 MySQL；将用于模型校准与效果验证。");
        return out;
    }

    /**
     * 到站打卡（半自动反馈）：用户到站/没赶上时一键记录，免去手工填写，
     * 大幅降低反馈摩擦、加快真实样本积累（数据飞轮）。
     * result 缺省为 caught（"我到了"），missed 表示"没赶上"。
     */
    public Map<String, Object> checkin(String deviceId, String from, String to, String result) {
        String r = "missed".equalsIgnoreCase(result) ? "missed" : "caught";
        String reason = "到站打卡（半自动·" + ("missed".equals(r) ? "没赶上" : "赶上了") + "）";
        return submit(deviceId, from, to, r, reason, null, null, LocalDate.now().toString(), null);
    }

    public List<Map<String, Object>> mine(String deviceId, int limit) {
        return mapper.listByDevice(deviceId, Math.max(1, Math.min(100, limit)));
    }

    public Map<String, Object> summary() {
        Map<String, Object> out = new LinkedHashMap<>(mapper.summary());
        long total = num(out.get("total"));
        long caught = num(out.get("caught"));
        out.put("rate", total == 0 ? null : Math.round(caught * 1000.0 / total) / 10.0);
        out.put("reasons", mapper.reasonBreakdown(10));
        out.put("calibration", mapper.calibrationByBucket());
        out.put("trend", mapper.dailyTrend(7));
        out.put("suggestion", calibrationSuggestion());
        out.put("basisNote", "基于用户主动回传的真实结果；样本量小于20时仅供参考，不作为模型参数调整依据。");
        return out;
    }

    /** 预测概率 vs 实际赶上率的偏差建议 */
    private String calibrationSuggestion() {
        try {
            java.util.List<Map<String, Object>> buckets = mapper.calibrationByBucket();
            if (buckets == null || buckets.isEmpty()) return "暂无足够反馈数据，继续收集后给出校准建议。";
            for (Map<String, Object> b : buckets) {
                Object ap = b.get("avgPredicted"), ar = b.get("actualRate");
                if (!(ap instanceof Number) || !(ar instanceof Number)) continue;
                double predicted = ((Number) ap).doubleValue(), actual = ((Number) ar).doubleValue();
                double gap = predicted - actual;
                if (gap > 10) return "在「" + b.get("bucket") + "」档，预测登车概率比实际赶上率高 "
                        + Math.round(gap) + " 个百分点，建议该档概率下调以更保守。";
                if (gap < -10) return "在「" + b.get("bucket") + "」档，实际赶上率比预测高 "
                        + Math.round(-gap) + " 个百分点，该档概率偏保守，可适度上调。";
            }
            return "各档预测与实际基本吻合，暂不需要调整概率模型。";
        } catch (Exception e) {
            return "校准分析暂不可用。";
        }
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }
}
