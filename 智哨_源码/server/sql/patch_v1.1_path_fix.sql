-- ============================================================================
--  v1.1 路径规划代码补正 · 数据侧补丁
--  适用库：metrosafepath
--  执行方式：
--    mysql -uroot --default-character-set=utf8mb4 < patch_v1.1_path_fix.sql
--  本脚本幂等，可重复执行。
-- ============================================================================
--
--  背景：2026-10-20 测试发现 transfers 表 190 条换乘记录的最小接续时间
--  全部是 4 分钟，与"站内换乘步行距离因站而异"的事实不符，导致两处偏差：
--    · 三线换乘站（如中医大省医院）实际通道更长，4 分钟偏乐观；
--    · 机场/国铁枢纽（如成都东客站）换乘距离明显更远，4 分钟不足。
--  偏乐观的后果是系统给出"赶得上"的结论而用户实际赶不上，
--  因此按站分级上调，宁可让推荐出发时间早几分钟。
--
--  分级依据（工程估值，非实测步行时间，故 basis 统一标注 ESTIMATED）：
--    6 分钟 = 接驳国铁/机场的枢纽站（换乘距离长、客流大、需安检/长通道）
--    5 分钟 = 三线换乘站（多通道、导向复杂）
--    4 分钟 = 常规双线换乘站
--
--  取值方向说明：TripService 对同站多路径取 MAX，因此这里的值即"该站最小
--  安全接续时间"，不会被其它更乐观的记录拉低。
-- ============================================================================

USE metrosafepath;

-- 1) 新增溯源列（仅在缺失时添加；MySQL 不支持 ADD COLUMN IF NOT EXISTS，由调用方判断）
--    ALTER TABLE transfers
--      ADD COLUMN basis VARCHAR(16) NOT NULL DEFAULT 'ESTIMATED'
--      COMMENT '取值依据：OFFICIAL=运营实测 / ESTIMATED_HUB / ESTIMATED_3LINE / ESTIMATED_STD';

-- 2) 枢纽站：6 分钟
UPDATE transfers
SET min_transfer_min = 6, basis = 'ESTIMATED_HUB'
WHERE station_name IN (
    '成都东客站', '成都西站', '火车北站', '火车南站', '犀浦', '双流西站',
    '双流机场2航站楼东', '天府机场1号2号航站楼', '天府机场北', '天府站'
);

-- 3) 三线换乘站：5 分钟（火车南站已按枢纽取 6，这里被 min_transfer_min < 6 保护）
UPDATE transfers
SET min_transfer_min = 5, basis = 'ESTIMATED_3LINE'
WHERE min_transfer_min < 6
  AND station_name IN (
    '中医大省医院', '太平园', '孵化园', '火车南站', '福田', '西博城', '高升桥'
);

-- 4) 其余站：4 分钟（常规双线）
--    注意条件必须限定 basis='ESTIMATED'（尚未分类的原始行），
--    否则会把上面刚调成 5/6 的站重新压回 4 —— 第一版就踩了这个坑。
UPDATE transfers
SET min_transfer_min = 4, basis = 'ESTIMATED_STD'
WHERE basis = 'ESTIMATED';

-- 5) 自检：分级结果分布
SELECT min_transfer_min, basis, COUNT(*) AS pairs
FROM transfers
GROUP BY min_transfer_min, basis
ORDER BY min_transfer_min DESC;
