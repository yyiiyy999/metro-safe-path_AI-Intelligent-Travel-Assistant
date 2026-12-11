-- ============================================================
-- 智哨 · 动态登车窗口闭环动作流水（一键叫车 / 通知站务 / 推送乘客）
-- 幂等：IF NOT EXISTS，可重复执行。
-- 说明：这三个动作当前为"业务受理落库"——真实写入 MySQL 并生成流水号，
--       与前端的纯 mock（只弹 toast）区分开；未来接入滴滴/站务/推送平台时，
--       只需在 ActionService 里增加对应Provider调用，表结构与接口契约不变。
-- ============================================================
CREATE TABLE IF NOT EXISTS boarding_actions (
  id           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  action_no    VARCHAR(32)  NOT NULL COMMENT '业务流水号，如 CALL-20261211-000001',
  action_type  VARCHAR(16)  NOT NULL COMMENT '动作类型：taxi=一键叫车 staff=通知站务 push=推送乘客',
  device_id    VARCHAR(64)  NOT NULL COMMENT '设备标识（前端UUID）',
  from_station VARCHAR(128) NOT NULL COMMENT '出发站',
  to_station   VARCHAR(128) NOT NULL COMMENT '目的站',
  trip_id      VARCHAR(64)  DEFAULT NULL COMMENT '关联车次',
  p_board      INT          DEFAULT NULL COMMENT '当时推演登车概率百分比',
  detail       VARCHAR(512) DEFAULT NULL COMMENT '动作详情/文案',
  status       VARCHAR(16)  NOT NULL DEFAULT 'ACCEPTED' COMMENT '状态：ACCEPTED 已受理 / SENT 已下发 / FAILED 失败',
  created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_action_no (action_no),
  KEY idx_device (device_id),
  KEY idx_type_time (action_type, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='动态登车窗口闭环动作流水';
