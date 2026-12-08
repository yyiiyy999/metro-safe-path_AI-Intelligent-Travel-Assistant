package com.metrosafepath.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.Map;

/**
 * 用户账号 Mapper（注册/登录/会话）
 */
@Mapper
public interface UserAccountMapper {

    Map<String, Object> findUser(@Param("provider") String provider, @Param("identifier") String identifier);

    Map<String, Object> findUserById(@Param("id") long id);

    int insertUser(@Param("provider") String provider, @Param("identifier") String identifier,
                   @Param("passwordHash") String passwordHash, @Param("nickname") String nickname,
                   @Param("avatar") String avatar);

    long lastInsertId();

    int updateLastLogin(@Param("id") long id);

    int updateAvatar(@Param("id") long id, @Param("avatar") String avatar);

    int insertSession(@Param("token") String token, @Param("userId") long userId,
                      @Param("expiresAt") String expiresAt);

    Map<String, Object> findSession(@Param("token") String token);

    int deleteSession(@Param("token") String token);

    int deleteExpiredSessions(@Param("now") String now);

    /** 登录时把该设备下的匿名收藏/提醒迁移到账号 */
    int adoptFavorites(@Param("userId") long userId, @Param("deviceId") String deviceId);

    int adoptReminders(@Param("userId") long userId, @Param("deviceId") String deviceId);
}
