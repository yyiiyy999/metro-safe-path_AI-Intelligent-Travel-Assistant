-- ============================================================
-- 智哨 · 出门提醒后台推送队列表
-- 用途：服务端定时任务扫描到点的提醒入队；Service Worker 在后台拉取并弹系统通知，
--       实现"页面关闭、浏览器仍开启"时也能提醒。
-- 幂等：IF NOT EXISTS，可重复执行。
-- ============================================================
CREATE TABLE IF NOT EXISTS reminder_push_queue (
  id          BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  reminder_id BIGINT       NOT NULL COMMENT '关联 user_reminders.id',
  device_id   VARCHAR(64)  NOT NULL COMMENT '设备标识',
  from_station VARCHAR(128) NOT NULL COMMENT '出发站',
  to_station  VARCHAR(128) NOT NULL COMMENT '目的站',
  leave_time  VARCHAR(8)   NOT NULL COMMENT '最晚出门时间 HH:MM',
  fire_date   VARCHAR(16)  NOT NULL COMMENT '应触发日期 yyyy-MM-dd',
  status      VARCHAR(16)  NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING 待推送 / ACKED 已确认',
  created_at  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '入队时间',
  acked_at    DATETIME     DEFAULT NULL COMMENT '确认时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_reminder_day (reminder_id, fire_date),
  KEY idx_device_status (device_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='出门提醒后台推送队列';
