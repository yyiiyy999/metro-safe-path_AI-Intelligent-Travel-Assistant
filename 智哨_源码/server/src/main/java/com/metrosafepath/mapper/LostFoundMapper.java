package com.metrosafepath.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Map;

/**
 * 失物互助频道 Mapper（实名 / 频道成员 / 消息）
 */
@Mapper
public interface LostFoundMapper {

    /* ---------- 实名 ---------- */
    Map<String, Object> findRealname(@Param("userId") long userId);

    int upsertRealname(@Param("userId") long userId, @Param("realName") String realName,
                       @Param("idNoMasked") String idNoMasked);

    /* ---------- 频道成员 ---------- */
    int joinChannel(@Param("userId") long userId, @Param("lineKey") String lineKey);

    int leaveChannel(@Param("userId") long userId, @Param("lineKey") String lineKey);

    int isMember(@Param("userId") long userId, @Param("lineKey") String lineKey);

    List<String> listJoinedLines(@Param("userId") long userId);

    List<Map<String, Object>> countMembersGroupByLine();

    /* ---------- 消息 ---------- */
    int postMessage(@Param("userId") long userId, @Param("lineKey") String lineKey,
                    @Param("realName") String realName, @Param("kind") String kind,
                    @Param("content") String content);

    /** 取某线路 id 大于 after 的消息，按 id 正序，限 limit 条 */
    List<Map<String, Object>> listMessages(@Param("lineKey") String lineKey,
                                           @Param("after") long after, @Param("limit") int limit);

    /* ---------- 论坛帖子 ---------- */
    int insertPost(@Param("lineKey") String lineKey, @Param("userId") long userId,
                    @Param("realName") String realName, @Param("kind") String kind,
                    @Param("title") String title, @Param("content") String content);

    long forumLastInsertId();

    Map<String, Object> getPost(@Param("id") long id);

    void incPostView(@Param("id") long id);

    /** 帖子列表：按线路、可选类型过滤，分页（id 倒序） */
    List<Map<String, Object>> listPosts(@Param("lineKey") String lineKey, @Param("kind") String kind,
                                        @Param("offset") int offset, @Param("limit") int limit);

    int countPosts(@Param("lineKey") String lineKey, @Param("kind") String kind);

    int addPostMedia(@Param("postId") long postId, @Param("mediaType") String mediaType,
                     @Param("fileName") String fileName, @Param("contentType") String contentType);

    List<Map<String, Object>> listPostMedia(@Param("postId") long postId);

    int insertReply(@Param("postId") long postId, @Param("userId") long userId,
                    @Param("realName") String realName, @Param("content") String content);

    List<Map<String, Object>> listReplies(@Param("postId") long postId);

    Map<String, Object> countReplies(@Param("postId") long postId);

    /* ---------- 找回率与匹配 ---------- */
    int markResolved(@Param("postId") long postId, @Param("userId") long userId);

    Map<String, Object> recoverySummary();

    List<Map<String, Object>> recoveryByLine();
}
