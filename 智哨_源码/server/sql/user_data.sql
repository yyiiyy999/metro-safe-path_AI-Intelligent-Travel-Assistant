-- ============================================================
-- 智哨 · 用户个人数据表（收藏路线 / 出门提醒）
-- 建表口径：device_id 由前端生成 UUID 持久化在 localStorage，
--           以此区分不同浏览器/设备，无需登录即可云端保存个人数据。
-- 幂等：IF NOT EXISTS，可重复执行。
-- ============================================================

-- 常用路线收藏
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

-- 出门提醒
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
