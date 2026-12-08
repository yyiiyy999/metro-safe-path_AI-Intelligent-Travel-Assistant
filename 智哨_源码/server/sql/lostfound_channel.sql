-- ============================================================
-- 智哨 · 地铁线路失物互助频道（实名制）补丁，幂等可重复执行
-- 用户实名 lf_realname / 频道成员 lf_member / 频道消息 lf_message
-- ============================================================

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
