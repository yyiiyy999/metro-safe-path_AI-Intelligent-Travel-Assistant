-- ============================================================
-- 智哨 · 失物互助论坛（帖子/附件/回复），幂等可重复执行
-- 依赖：lf_realname / lf_member 已由 lostfound_channel.sql 建立
-- ============================================================

CREATE TABLE IF NOT EXISTS lf_post (
  id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  line_key    VARCHAR(16)  NOT NULL COMMENT '线路编号',
  user_id     BIGINT       NOT NULL COMMENT '发帖人账号ID',
  real_name   VARCHAR(64)  NOT NULL COMMENT '发帖人实名(脱敏显示)',
  kind        VARCHAR(16)  NOT NULL DEFAULT 'help' COMMENT 'lost寻物/found招领/help互助',
  title       VARCHAR(120) NOT NULL COMMENT '帖子标题',
  content     VARCHAR(4000) NOT NULL COMMENT '帖子正文',
  status      VARCHAR(16)  NOT NULL DEFAULT 'open' COMMENT 'open待处理/closed已找回已解决',
  view_count  INT          NOT NULL DEFAULT 0 COMMENT '浏览量',
  created_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '发布时间',
  PRIMARY KEY (id),
  KEY idx_lfp_line_id (line_key, id),
  KEY idx_lfp_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='失物互助-帖子';

CREATE TABLE IF NOT EXISTS lf_post_media (
  id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  post_id     BIGINT       NOT NULL COMMENT '帖子ID',
  media_type  VARCHAR(16)  NOT NULL COMMENT 'image图片/video视频',
  file_name   VARCHAR(255) NOT NULL COMMENT '存储文件名',
  content_type VARCHAR(64) NOT NULL COMMENT 'MIME类型',
  created_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  KEY idx_lfpm_post (post_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='失物互助-帖子附件(文件存服务端磁盘)';

CREATE TABLE IF NOT EXISTS lf_reply (
  id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  post_id     BIGINT       NOT NULL COMMENT '帖子ID',
  user_id     BIGINT       NOT NULL COMMENT '回复人账号ID',
  real_name   VARCHAR(64)  NOT NULL COMMENT '回复人实名',
  content     VARCHAR(1000) NOT NULL COMMENT '回复内容',
  created_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  KEY idx_lfr_post (post_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='失物互助-帖子回复';
