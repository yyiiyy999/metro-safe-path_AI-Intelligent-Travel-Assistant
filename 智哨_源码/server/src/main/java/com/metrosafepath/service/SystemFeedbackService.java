package com.metrosafepath.service;

import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * D3 系统意见反馈（与乘车反馈 /api/feedback 区分）。
 *
 * 存储优先用 MongoDB 集合 system_feedback；不可用时退化为应用内并发容器，
 * 接口始终返回 {id, createdAt, status:"received"}（契约 3.3）。
 */
@Service
public class SystemFeedbackService {

    private static final String COLLECTION = "system_feedback";
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final MongoTemplate mongoTemplate;
    private final AtomicLong seq = new AtomicLong(0);
    private final ConcurrentHashMap<String, Map<String, Object>> memory = new ConcurrentHashMap<>();

    public SystemFeedbackService(MongoTemplate mongoTemplate) {
        this.mongoTemplate = mongoTemplate;
    }

    public Map<String, Object> submit(String deviceId, String category, String content, String contact) {
        String createdAt = LocalDateTime.now().format(TS);
        String id = "sf-" + LocalDate.now().format(DAY) + "-"
                + String.format("%05d", seq.incrementAndGet());

        Document doc = new Document();
        doc.put("_id", id);
        doc.put("deviceId", deviceId);
        doc.put("category", category);
        doc.put("content", content);
        doc.put("contact", contact == null ? "" : contact);
        doc.put("createdAt", createdAt);
        doc.put("status", "received");
        try {
            mongoTemplate.insert(doc, COLLECTION);
        } catch (Exception ignored) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("deviceId", deviceId);
            m.put("category", category);
            m.put("content", content);
            m.put("contact", contact == null ? "" : contact);
            m.put("createdAt", createdAt);
            m.put("status", "received");
            memory.put(id, m);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("createdAt", createdAt);
        out.put("status", "received");
        return out;
    }
}
