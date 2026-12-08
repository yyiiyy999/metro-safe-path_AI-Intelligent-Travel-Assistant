-- ============================================================
-- 智哨 · 用户账号体系（手机号 / 微信 / QQ 注册）
-- ============================================================

-- 用户表：provider + identifier 唯一确定一个账号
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

-- 会话表：token 鉴权，7 天有效
CREATE TABLE IF NOT EXISTS app_sessions (
  token      VARCHAR(64)  NOT NULL COMMENT '登录令牌',
  user_id    BIGINT       NOT NULL COMMENT '用户ID',
  created_at DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  expires_at DATETIME     NOT NULL COMMENT '过期时间',
  PRIMARY KEY (token),
  KEY idx_user (user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='登录会话';

-- 收藏/提醒表增加 user_id 列（可空：未登录时用 device_id）
ALTER TABLE user_favorites  ADD COLUMN user_id BIGINT NULL COMMENT '登录用户ID' AFTER device_id;
ALTER TABLE user_favorites  ADD KEY idx_user (user_id);
ALTER TABLE user_reminders  ADD COLUMN user_id BIGINT NULL COMMENT '登录用户ID' AFTER device_id;
ALTER TABLE user_reminders  ADD KEY idx_user (user_id);
