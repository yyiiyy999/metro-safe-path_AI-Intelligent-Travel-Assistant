package com.metrosafepath.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Map;

/**
 * 出门提醒后台推送队列 Mapper。
 */
@Mapper
public interface ReminderPushMapper {

    /** 扫描进入出门前窗口、当天未触发、且队列里还没入队的提醒 */
    List<Map<String, Object>> findDueReminders(@Param("now") String nowMin,
                                               @Param("today") String today,
                                               @Param("windowEnd") int windowEnd);

    int enqueue(@Param("reminderId") long reminderId,
                @Param("deviceId") String deviceId,
                @Param("from") String from,
                @Param("to") String to,
                @Param("leaveTime") String leaveTime,
                @Param("fireDate") String fireDate);

    /** 客户端拉取待推送项 */
    List<Map<String, Object>> listPending(@Param("deviceId") String deviceId,
                                          @Param("limit") int limit);

    /** 确认已推送 */
    int ack(@Param("id") long id, @Param("deviceId") String deviceId);

    /** 标记提醒当天已触发（服务端权威去重） */
    int markReminderFired(@Param("reminderId") long reminderId, @Param("today") String today);

    /** 按队列记录 id 反查提醒并标记当天已触发 */
    int markReminderFiredByQueue(@Param("queueId") long queueId, @Param("today") String today);

    int countPending(@Param("deviceId") String deviceId);
}
