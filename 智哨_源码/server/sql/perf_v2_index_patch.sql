-- ============================================================
-- 智哨 · V2 性能与体验优化索引补丁（幂等，可重复执行）
-- 配套 O3 个人准确率看板 / O4 提醒队列 / O13 慢接口治理
-- 用法：mysql -h127.0.0.1 -P3307 -uroot --password= metrosafepath < 本文件
-- ============================================================

SET @db = DATABASE();

DROP PROCEDURE IF EXISTS zhishao_perf_v2_indexes;
DELIMITER $$
CREATE PROCEDURE zhishao_perf_v2_indexes()
BEGIN
  -- O3：按设备 + 时间倒序取个人反馈，加速个人准确率与分档命中统计
  IF NOT EXISTS (SELECT 1 FROM information_schema.STATISTICS
                 WHERE TABLE_SCHEMA=@db AND TABLE_NAME='ride_feedback'
                   AND INDEX_NAME='idx_device_date') THEN
    ALTER TABLE ride_feedback ADD INDEX idx_device_date (device_id, created_at DESC, result, p_board);
  END IF;

  -- O13：按结果 + 查询日期聚合校准分档
  IF NOT EXISTS (SELECT 1 FROM information_schema.STATISTICS
                 WHERE TABLE_SCHEMA=@db AND TABLE_NAME='ride_feedback'
                   AND INDEX_NAME='idx_result_date') THEN
    ALTER TABLE ride_feedback ADD INDEX idx_result_date (result, query_date);
  END IF;

  -- O4：提醒队列按设备 + 状态拉取待推送项
  IF NOT EXISTS (SELECT 1 FROM information_schema.STATISTICS
                 WHERE TABLE_SCHEMA=@db AND TABLE_NAME='reminder_push_queue'
                   AND INDEX_NAME='idx_dev_status_time') THEN
    ALTER TABLE reminder_push_queue ADD INDEX idx_dev_status_time (device_id, status, created_at DESC);
  END IF;

  -- O6：闭环动作按设备 + 状态 + 更新时间回读
  IF NOT EXISTS (SELECT 1 FROM information_schema.STATISTICS
                 WHERE TABLE_SCHEMA=@db AND TABLE_NAME='boarding_actions'
                   AND INDEX_NAME='idx_dev_status_updated') THEN
    ALTER TABLE boarding_actions ADD INDEX idx_dev_status_updated (device_id, status, updated_at DESC);
  END IF;
END$$
DELIMITER ;

CALL zhishao_perf_v2_indexes();
DROP PROCEDURE IF EXISTS zhishao_perf_v2_indexes;
