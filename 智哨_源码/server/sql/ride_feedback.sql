-- ============================================================
-- 智哨 · 乘车结果回流（乘车结论的真实结果验证）
-- 用途：用户查完"还赶得上吗"后标记"赶上了/没赶上"，形成真实效果数据，
--       作为模型校准数据源与"实际应用效果与迭代改进"的证据。
-- 幂等：IF NOT EXISTS，可重复执行。
-- ============================================================
CREATE TABLE IF NOT EXISTS ride_feedback (
  id           BIGINT       NOT NULL AUTO_INCREMENT COMMENT '主键',
  feedback_no  VARCHAR(32)  NOT NULL COMMENT '业务流水号 FB-yyyyMMdd-000001',
  device_id    VARCHAR(64)  NOT NULL COMMENT '设备标识（前端UUID）',
  from_station VARCHAR(128) NOT NULL COMMENT '出发站',
  to_station   VARCHAR(128) NOT NULL COMMENT '目的站',
  result       VARCHAR(16)  NOT NULL COMMENT '结果：caught=赶上 missed=没赶上',
  reason       VARCHAR(256) DEFAULT NULL COMMENT '原因（可选）：如 列车晚点/进站排队/找错站台',
  trip_id      VARCHAR(64)  DEFAULT NULL COMMENT '关联车次',
  p_board      INT          DEFAULT NULL COMMENT '当时系统给出的登车概率百分比',
  query_date   VARCHAR(16)  DEFAULT NULL COMMENT '当时查询的乘车日期 yyyy-MM-dd',
  created_at   DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '提交时间',
  PRIMARY KEY (id),
  UNIQUE KEY uk_feedback_no (feedback_no),
  KEY idx_device (device_id),
  KEY idx_result_time (result, created_at),
  KEY idx_od (from_station, to_station)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='乘车结果回流（真实效果验证）';
