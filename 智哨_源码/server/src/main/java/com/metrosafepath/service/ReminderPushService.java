package com.metrosafepath.service;

import com.metrosafepath.mapper.ReminderPushMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 出门提醒后台推送服务。
 *
 * 服务端每 30 秒扫描进入"出门前 10 分钟"窗口、当天未触发的提醒，写入推送队列表。
 * 前端 Service Worker 即使在页面关闭后（浏览器仍运行）也能拉取队列并弹系统通知，
 * 然后 ack 确认，服务端据此把提醒标记为当天已触发。
 *
 * Azure/FCM 等厂商推送不在本方案内——纯 Web 在浏览器进程退出后无法保证触达，
 * 这是平台限制，已在需求文档如实说明。
 */
@Service
public class ReminderPushService {

    private static final Logger log = LoggerFactory.getLogger(ReminderPushService.class);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final ReminderPushMapper mapper;
    private volatile int lastEnqueued = 0;

    public ReminderPushService(ReminderPushMapper mapper) {
        this.mapper = mapper;
    }

    /** 每 30 秒扫描一次到点提醒并入队 */
    @Scheduled(fixedDelay = 30000, initialDelay = 8000)
    public void scanDueReminders() {
        try {
            LocalDateTime now = LocalDateTime.now();
            int cur = now.getHour() * 60 + now.getMinute();
            String today = now.format(DAY);
            int windowEnd = cur + 10;   // 出门前 10 分钟窗口：当前 ~ 当前+10分钟
            List<Map<String, Object>> due = mapper.findDueReminders(String.valueOf(cur), today, windowEnd);
            int n = 0;
            for (Map<String, Object> r : due) {
                try {
                    long id = ((Number) r.get("reminderId")).longValue();
                    mapper.enqueue(id, str(r.get("deviceId")), str(r.get("from")),
                            str(r.get("to")), str(r.get("leaveTime")), today);
                    n++;
                } catch (Exception e) {
                    log.warn("提醒入队失败 reminderId={} : {}", r.get("reminderId"), e.getMessage());
                }
            }
            if (n > 0) log.info("提醒后台扫描：本次入队 {} 条", n);
            lastEnqueued = n;
        } catch (Exception e) {
            log.warn("提醒后台扫描异常：{}", e.getMessage());
        }
    }

    public List<Map<String, Object>> pending(String deviceId, int limit) {
        return mapper.listPending(deviceId, Math.max(1, Math.min(50, limit)));
    }

    /** 确认推送：队列标 ACKED，并把对应提醒标记当天已触发（O4：补失败原因与重试提示） */
    public Map<String, Object> ack(long id, String deviceId) {
        int q = mapper.ack(id, deviceId);
        String today = LocalDate.now().format(DAY);
        // 取提醒 id 反查标记（ack 只按队列 id，这里用 device+队列记录同步标记）
        mapper.markReminderFiredByQueue(id, today);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("acked", q > 0);
        out.put("queueId", id);
        out.put("reason", q > 0 ? "ACKED"
                : "队列项不存在、已确认或设备不匹配；可重新拉取 GET /api/reminders/due 后再确认");
        return out;
    }

    public int countPending(String deviceId) {
        Integer n = mapper.countPending(deviceId);
        return n == null ? 0 : n;
    }

    public int getLastEnqueued() { return lastEnqueued; }

    private static String str(Object o) { return o == null ? "" : String.valueOf(o); }
}
