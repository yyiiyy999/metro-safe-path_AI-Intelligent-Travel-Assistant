package com.metrosafepath.service;

import com.metrosafepath.mapper.UserDataMapper;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用户个人数据服务（收藏路线 / 出门提醒）
 *
 * 登录用户按 userId 云端保存；未登录用 deviceId 匿名保存（登录时自动迁移到账号）。
 * 输入做白名单校验，防脏数据。
 */
@Service
public class UserDataService {

    private static final int MAX_DEVICE = 64, MAX_STATION = 128;
    private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm");

    private final UserDataMapper mapper;

    public UserDataService(UserDataMapper mapper) {
        this.mapper = mapper;
    }

    private void checkDevice(String deviceId) {
        if (deviceId == null || deviceId.isBlank() || deviceId.length() > MAX_DEVICE)
            throw new IllegalArgumentException("invalid deviceId");
    }

    private String cleanStation(String s, String label) {
        if (s == null || s.isBlank() || s.length() > MAX_STATION)
            throw new IllegalArgumentException("invalid " + label);
        return s.trim();
    }

    /* ---------- 收藏 ---------- */
    public List<Map<String, Object>> listFavorites(String deviceId, Long userId) {
        checkDevice(deviceId);
        return userId != null ? mapper.listFavoritesByUser(userId) : mapper.listFavorites(deviceId);
    }

    public Map<String, Object> addFavorite(String deviceId, Long userId, String from, String to) {
        checkDevice(deviceId);
        String f = cleanStation(from, "from"), t = cleanStation(to, "to");
        if (f.equals(t)) throw new IllegalArgumentException("出发站与目的站不能相同");
        mapper.addFavorite(deviceId, userId, f, t);
        return result("已收藏");
    }

    public Map<String, Object> deleteFavorite(String deviceId, Long userId, long id) {
        checkDevice(deviceId);
        mapper.deleteFavorite(deviceId, userId, id);
        return result("已删除");
    }

    /* ---------- 提醒 ---------- */
    public List<Map<String, Object>> listReminders(String deviceId, Long userId) {
        checkDevice(deviceId);
        return userId != null ? mapper.listRemindersByUser(userId) : mapper.listReminders(deviceId);
    }

    public Map<String, Object> addReminder(String deviceId, Long userId, String from, String to, String leaveTime) {
        checkDevice(deviceId);
        String f = cleanStation(from, "from"), t = cleanStation(to, "to");
        validateTime(leaveTime);
        mapper.addReminder(deviceId, userId, f, t, leaveTime.trim());
        return result("已添加提醒");
    }

    public Map<String, Object> deleteReminder(String deviceId, Long userId, long id) {
        checkDevice(deviceId);
        mapper.deleteReminder(deviceId, userId, id);
        return result("已删除");
    }

    public Map<String, Object> markFired(String deviceId, Long userId, long id) {
        checkDevice(deviceId);
        mapper.markReminderFired(deviceId, userId, id, LocalDate.now().toString());
        return result("ok");
    }

    private static void validateTime(String time) {
        if (time == null || !time.matches("\\d{1,2}:\\d{2}"))
            throw new IllegalArgumentException("invalid leaveTime");
        try {
            LocalTime.parse(time.length() == 4 ? "0" + time : time, HM);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("invalid leaveTime");
        }
    }

    private static Map<String, Object> result(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("msg", msg);
        return m;
    }
}
