-- ============================================================
-- 智哨 · 用户账号体系补丁（便携版启动脚本自动导入，幂等可重复执行）
-- 来源：server/sql/user_data.sql + server/sql/user_account.sql
-- 说明：便携版 metrosafepath_full.sql 只含 12 张交通数据表，
--       账号体系 4 张表需由此补丁补齐，否则注册/登录报 500。
-- 顺序：先建 user_favorites/user_reminders，再建 app_users/app_sessions 并加 user_id 列。
-- ============================================================

-- ---------- 1. 用户个人数据表 ----------
CREATE TABLE IF NOT EXISTS user_favorites (
  id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  device_id   VARCHAR(64)  NOT NULL COMMENT '设备标识（前端UUID）',
  from_station VARCHAR(128) NOT NULL COMMENT '出发站',
  to_station   VARCHAR(128) NOT NULL COMMENT '目的站',
  created_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '收藏时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_device_od (device_id, from_station, to_station),
  KEY idx_device (device_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='用户常用路线收藏';

CREATE TABLE IF NOT EXISTS user_reminders (
  id           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  device_id    VARCHAR(64)  NOT NULL COMMENT '设备标识（前端UUID）',
  from_station VARCHAR(128) NOT NULL COMMENT '出发站',
  to_station   VARCHAR(128) NOT NULL COMMENT '目的站',
  leave_time   VARCHAR(8)   NOT NULL COMMENT '最晚出门时间 HH:mm',
  fired_date   VARCHAR(16)  DEFAULT NULL COMMENT '最近一次弹窗日期 yyyy-MM-dd（防当日重复）',
  created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (id),
  KEY idx_device (device_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='用户出门提醒';

-- ---------- 2. 用户账号表 ----------
CREATE TABLE IF NOT EXISTS app_users (
  id            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '用户ID',
  provider      VARCHAR(16)  NOT NULL COMMENT '注册来源：phone/wechat/qq',
  identifier    VARCHAR(64)  NOT NULL COMMENT '账号标识：手机号/微信号/QQ号',
  password_hash VARCHAR(128) NOT NULL COMMENT '密码哈希（SHA-256(salt+pwd)，格式 salt$hash）',
  nickname      VARCHAR(64)  DEFAULT NULL COMMENT '昵称',
  avatar        MEDIUMTEXT   DEFAULT NULL COMMENT '头像(base64 data URL)',
  created_at    DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  last_login_at DATETIME     DEFAULT NULL,
  PRIMARY KEY (id),
  UNIQUE KEY uk_provider_id (provider, identifier)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='用户账号';

CREATE TABLE IF NOT EXISTS app_sessions (
  token      VARCHAR(64)  NOT NULL COMMENT '登录令牌',
  user_id    BIGINT       NOT NULL COMMENT '用户ID',
  created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  expires_at DATETIME     NOT NULL COMMENT '过期时间',
  PRIMARY KEY (token),
  KEY idx_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='登录会话';

-- ---------- 3. 幂等加列：未登录时用 device_id，登录后用 user_id ----------
-- MySQL 8.0 无 ADD COLUMN IF NOT EXISTS，用存储过程兼容重复执行
-- 列存在性查 information_schema.COLUMNS，索引存在性查 information_schema.STATISTICS
SET @db = DATABASE();

DROP PROCEDURE IF EXISTS zhishao_add_col;
DELIMITER $$
CREATE PROCEDURE zhishao_add_col()
BEGIN
  IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'user_favorites' AND COLUMN_NAME = 'user_id') THEN
    ALTER TABLE user_favorites ADD COLUMN user_id BIGINT NULL COMMENT '登录用户ID' AFTER device_id;
  END IF;
  IF NOT EXISTS (SELECT 1 FROM information_schema.STATISTICS
                 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'user_favorites' AND INDEX_NAME = 'idx_user') THEN
    ALTER TABLE user_favorites ADD KEY idx_user (user_id);
  END IF;
  IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'user_reminders' AND COLUMN_NAME = 'user_id') THEN
    ALTER TABLE user_reminders ADD COLUMN user_id BIGINT NULL COMMENT '登录用户ID' AFTER device_id;
  END IF;
  IF NOT EXISTS (SELECT 1 FROM information_schema.STATISTICS
                 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'user_reminders' AND INDEX_NAME = 'idx_user') THEN
    ALTER TABLE user_reminders ADD KEY idx_user (user_id);
  END IF;
  IF NOT EXISTS (SELECT 1 FROM information_schema.COLUMNS
                 WHERE TABLE_SCHEMA = @db AND TABLE_NAME = 'app_users' AND COLUMN_NAME = 'avatar') THEN
    ALTER TABLE app_users ADD COLUMN avatar MEDIUMTEXT NULL COMMENT '头像(base64 data URL)' AFTER nickname;
  END IF;
END$$
DELIMITER ;
CALL zhishao_add_col();
DROP PROCEDURE IF EXISTS zhishao_add_col;


-- ---------- 4. 失物互助频道（实名制） ----------
CREATE TABLE IF NOT EXISTS lf_realname (
  id            BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  user_id       BIGINT       NOT NULL COMMENT '账号ID',
  real_name     VARCHAR(64)  NOT NULL COMMENT '真实姓名',
  id_no_masked  VARCHAR(32)  NOT NULL COMMENT '脱敏身份证号（前6后4，中间*）',
  verified_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '实名登记时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_lfr_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='失物互助-用户实名信息(模拟实名)';

CREATE TABLE IF NOT EXISTS lf_member (
  id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  user_id     BIGINT       NOT NULL COMMENT '账号ID',
  line_key    VARCHAR(16)  NOT NULL COMMENT '线路编号：1/2/.../S3',
  joined_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '加入时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_lfm_user_line (user_id, line_key),
  KEY idx_lfm_line (line_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='失物互助-用户加入的线路频道';

CREATE TABLE IF NOT EXISTS lf_message (
  id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  line_key    VARCHAR(16)  NOT NULL COMMENT '线路编号',
  user_id     BIGINT       NOT NULL COMMENT '发送者账号ID',
  real_name   VARCHAR(64)  NOT NULL COMMENT '发送者实名(脱敏显示用)',
  kind        VARCHAR(16)  NOT NULL DEFAULT 'help' COMMENT '消息类型：lost寻物/found招领/help互助',
  content     VARCHAR(500) NOT NULL COMMENT '消息内容',
  created_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '发送时间',
  PRIMARY KEY (id),
  KEY idx_lfmsg_line_id (line_key, id),
  KEY idx_lfmsg_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='失物互助-线路频道消息';


-- ---------- 5. 失物互助论坛（帖子/附件/回复） ----------
CREATE TABLE IF NOT EXISTS lf_post (
  id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  line_key    VARCHAR(16)  NOT NULL COMMENT '线路编号',
  user_id     BIGINT       NOT NULL COMMENT '发帖人账号ID',
  real_name   VARCHAR(64)  NOT NULL COMMENT '发帖人实名(脱敏显示)',
  kind        VARCHAR(16)  NOT NULL DEFAULT 'help' COMMENT 'lost寻物/found招领/help互助',
  title       VARCHAR(120) NOT NULL COMMENT '帖子标题',
  content     VARCHAR(4000) NOT NULL COMMENT '帖子正文',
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
