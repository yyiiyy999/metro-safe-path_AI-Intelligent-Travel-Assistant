package com.metrosafepath.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Map;

/**
 * 用户个人数据 Mapper（收藏路线 / 出门提醒）
 * 登录用户按 user_id 分区；未登录按 device_id 匿名分区。
 */
@Mapper
public interface UserDataMapper {

    /* ---------- 收藏 ---------- */
    List<Map<String, Object>> listFavoritesByUser(@Param("userId") long userId);

    List<Map<String, Object>> listFavorites(@Param("deviceId") String deviceId);

    int addFavorite(@Param("deviceId") String deviceId, @Param("userId") Long userId,
                    @Param("from") String from, @Param("to") String to);

    int deleteFavorite(@Param("deviceId") String deviceId, @Param("userId") Long userId,
                       @Param("id") long id);

    /* ---------- 提醒 ---------- */
    List<Map<String, Object>> listRemindersByUser(@Param("userId") long userId);

    List<Map<String, Object>> listReminders(@Param("deviceId") String deviceId);

    int addReminder(@Param("deviceId") String deviceId, @Param("userId") Long userId,
                    @Param("from") String from, @Param("to") String to,
                    @Param("leaveTime") String leaveTime);

    int deleteReminder(@Param("deviceId") String deviceId, @Param("userId") Long userId,
                       @Param("id") long id);

    int markReminderFired(@Param("deviceId") String deviceId, @Param("userId") Long userId,
                          @Param("id") long id, @Param("firedDate") String firedDate);
}
