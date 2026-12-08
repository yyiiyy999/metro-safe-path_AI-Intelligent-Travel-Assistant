-- ============================================================================
-- 智哨 MetroSafePath · MySQL 数据模型
-- 项目：「智哨」——基于机器学习的城市轨道交通末班车安全智能预警系统
--
-- 由 tools/build_sql.py 自动生成，请勿手工修改。
-- 重新生成：python tools/build_sql.py
--
-- 分层结构（对应作品说明"线路—车次—站点时刻"三层数据模型）
--   线路层  routes
--   站点层  stops
--   车次层  trips
--   时刻层  stop_times
-- 支撑结构
--   换乘层  transfers
--   日历层  calendar / calendar_dates
--   智能层  trip_features / trip_predictions
--   溯源层  data_manifest
-- ============================================================================

CREATE DATABASE IF NOT EXISTS metrosafepath
  DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
USE metrosafepath;

SET FOREIGN_KEY_CHECKS = 0;
DROP TABLE IF EXISTS trip_predictions;
DROP TABLE IF EXISTS trip_features;
DROP TABLE IF EXISTS data_manifest;
DROP TABLE IF EXISTS stop_times;
DROP TABLE IF EXISTS trips;
DROP TABLE IF EXISTS transfers;
DROP TABLE IF EXISTS calendar_dates;
DROP TABLE IF EXISTS calendar;
DROP TABLE IF EXISTS stops;
DROP TABLE IF EXISTS routes;
SET FOREIGN_KEY_CHECKS = 1;

-- ---------------------------------------------------------------------------
-- 线路层：一条线路一行。timetable_source 标注该线时刻表的数据来源，
-- 使"真实数据"与"推演数据"在数据层即可区分，避免结论失真。
-- ---------------------------------------------------------------------------
CREATE TABLE routes (
    route_id         VARCHAR(10)  NOT NULL COMMENT '线路ID，如 l1',
    route_num        VARCHAR(20)  NOT NULL COMMENT '显示名，如 1号线',
    route_name       VARCHAR(64)  NOT NULL COMMENT '线路全名',
    color            VARCHAR(10)  DEFAULT NULL COMMENT '线路标识色',
    note             VARCHAR(255) DEFAULT NULL COMMENT '交路特征说明',
    timetable_source VARCHAR(16)  NOT NULL COMMENT '时刻表来源 real=真实采集 estimated=推演待补',
    PRIMARY KEY (route_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='线路层';

-- ---------------------------------------------------------------------------
-- 站点层：按线路+线内站序存储。换乘站在多条线各占一行，
-- parent_station 为物理站标识（同名站归并），支撑跨线换乘匹配。
-- ---------------------------------------------------------------------------
CREATE TABLE stops (
    stop_id        VARCHAR(24) NOT NULL COMMENT '站点ID，如 L1_M01 / L1_B101',
    stop_name      VARCHAR(50) NOT NULL COMMENT '站点名称',
    line_id        VARCHAR(10) NOT NULL COMMENT '所属线路',
    seq            INT         NOT NULL COMMENT '线内站序（主线 1..n，支线专有站 101+）',
    is_transfer    TINYINT     NOT NULL DEFAULT 0 COMMENT '是否换乘站',
    is_terminal    TINYINT     NOT NULL DEFAULT 0 COMMENT '是否正规终点站（主线两端 + 支线末端）',
    parent_station VARCHAR(50) NOT NULL COMMENT '物理站标识（同名站聚合）',
    PRIMARY KEY (stop_id),
    KEY idx_stop_name (stop_name),
    KEY idx_line (line_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='站点层';

-- ---------------------------------------------------------------------------
-- 换乘层：站内换乘关系与最小接续时间（分钟）。
-- 通用换乘算法依赖此表，不依赖任何硬编码换乘站。
-- ---------------------------------------------------------------------------
CREATE TABLE transfers (
    from_stop_id     VARCHAR(24) NOT NULL COMMENT '到达站ID',
    to_stop_id       VARCHAR(24) NOT NULL COMMENT '换乘后出发站ID',
    station_name     VARCHAR(50) NOT NULL COMMENT '换乘站名',
    min_transfer_min INT         NOT NULL COMMENT '最小换乘接续时间（分钟）：枢纽6/三线5/常规4',
    transfer_type    TINYINT     NOT NULL DEFAULT 2 COMMENT 'GTFS transfer_type：2=需最小时间',
    basis            VARCHAR(16) NOT NULL DEFAULT 'ESTIMATED'
                     COMMENT '取值依据：OFFICIAL=运营实测 / ESTIMATED_HUB / ESTIMATED_3LINE / ESTIMATED_STD',
    PRIMARY KEY (from_stop_id, to_stop_id),
    KEY idx_station (station_name)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='换乘层';

-- ---------------------------------------------------------------------------
-- 日历层：工作日 / 周末基础图，节假日以 calendar_dates 例外日表达。
-- 采用 GTFS 标准做法，接口 calendar 参数据此解析当日实际开行车次。
-- ---------------------------------------------------------------------------
CREATE TABLE calendar (
    service_id VARCHAR(16) NOT NULL COMMENT '服务ID：DAILY=每日基础图 WKD=工作日高峰加密',
    monday     TINYINT     NOT NULL,
    tuesday    TINYINT     NOT NULL,
    wednesday  TINYINT     NOT NULL,
    thursday   TINYINT     NOT NULL,
    friday     TINYINT     NOT NULL,
    saturday   TINYINT     NOT NULL,
    sunday     TINYINT     NOT NULL,
    start_date DATE        NOT NULL,
    end_date   DATE        NOT NULL,
    PRIMARY KEY (service_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='运营日历';

CREATE TABLE calendar_dates (
    service_id     VARCHAR(16) NOT NULL,
    date           DATE        NOT NULL,
    exception_type TINYINT     NOT NULL COMMENT '1=当日增开 2=当日撤销',
    PRIMARY KEY (service_id, date)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='日历例外日（节假日）';

-- ---------------------------------------------------------------------------
-- 车次层：一次完整列车行程（Trip）。
-- is_service 为机器学习监督标签：1=载客车次，0=非载客车次（回库/调试）。
-- data_source 标注该车次逐站时刻的来源，保证数据可追溯。
-- ---------------------------------------------------------------------------
CREATE TABLE trips (
    trip_id     VARCHAR(16) NOT NULL COMMENT '车次ID',
    route_id    VARCHAR(10) NOT NULL COMMENT '所属线路',
    service_id  VARCHAR(16) NOT NULL COMMENT '所属服务（日历）',
    direction   VARCHAR(64) NOT NULL COMMENT '运行方向（以终点站标识）',
    direction_id TINYINT    NOT NULL DEFAULT 0 COMMENT 'GTFS 方向：0=下行 1=上行',
    trip_type   VARCHAR(16) NOT NULL COMMENT 'full=全程 short=区间 branch=支线 non_service=非载客',
    headsign    VARCHAR(64) NOT NULL COMMENT '终点站名',
    dep_min     INT         NOT NULL COMMENT '起点发车（分钟，0-1500 支持跨天）',
    end_min     INT         NOT NULL COMMENT '终点到达（分钟）',
    stop_count  INT         NOT NULL COMMENT '停靠站数量',
    is_service  TINYINT     NOT NULL COMMENT '1=载客 0=非载客（机器学习标签）',
    data_source VARCHAR(16) NOT NULL COMMENT 'REAL=真实逐站时刻 DERIVED=真实锚点推演 ESTIMATED=整线推演',
    sort_seq    INT         NOT NULL COMMENT '展示顺序',
    PRIMARY KEY (trip_id),
    KEY idx_route (route_id),
    KEY idx_service (service_id),
    KEY idx_dep (dep_min),
    KEY idx_type (trip_type)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='车次层';

-- ---------------------------------------------------------------------------
-- 时刻层：车次逐站到发时刻（分钟数存储，支持跨天比较）。
-- ---------------------------------------------------------------------------
CREATE TABLE stop_times (
    trip_id   VARCHAR(16) NOT NULL,
    stop_seq  INT         NOT NULL COMMENT '停靠顺序 1..n',
    stop_id   VARCHAR(24) NOT NULL COMMENT '站点ID',
    stop_name VARCHAR(50) NOT NULL COMMENT '站点名称（冗余，便于免联表检索）',
    arr_min   INT         NOT NULL COMMENT '到达分钟数',
    dep_min   INT         NOT NULL COMMENT '发车分钟数',
    arr_time  VARCHAR(8)  NOT NULL COMMENT '到达 HH:MM:SS 展示用',
    dep_time  VARCHAR(8)  NOT NULL COMMENT '发车 HH:MM:SS 展示用',
    PRIMARY KEY (trip_id, stop_seq),
    KEY idx_stop_name (stop_name),
    KEY idx_stop_id (stop_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='时刻层';

-- ---------------------------------------------------------------------------
-- 智能层 · 车次特征表：非载客车次识别模型的可观测特征。
-- 仅包含可从时刻表本身计算得到的字段，不含终点站文案等标签泄漏字段。
-- ---------------------------------------------------------------------------
CREATE TABLE trip_features (
    trip_id           VARCHAR(16)  NOT NULL,
    stop_count        INT          NOT NULL COMMENT '停站数量',
    path_coverage     DECIMAL(6,4) NOT NULL COMMENT '路径覆盖率：停站数/线路总站数',
    terminus_pos_ratio DECIMAL(6,4) NOT NULL COMMENT '终点站在线路站序中的相对位置',
    reaches_terminus  TINYINT      NOT NULL COMMENT '是否抵达线路正规终点',
    dep_min           INT          NOT NULL COMMENT '开行时刻（分钟）',
    span_min          INT          NOT NULL COMMENT '全程运行时长（分钟）',
    avg_interval      DECIMAL(6,3) NOT NULL COMMENT '平均站间运行间隔',
    interval_std      DECIMAL(6,3) NOT NULL COMMENT '站间间隔标准差',
    max_interval      INT          NOT NULL COMMENT '最大站间间隔',
    irregular_count   INT          NOT NULL COMMENT '异常间隔数量（>12 分钟）',
    is_overnight      TINYINT      NOT NULL COMMENT '是否跨天运行',
    direction_id      TINYINT      NOT NULL COMMENT '运行方向',
    is_branch         TINYINT      NOT NULL COMMENT '是否走支线路径',
    service_id        VARCHAR(16)  NOT NULL COMMENT '所属服务',
    is_service        TINYINT      NOT NULL COMMENT '监督标签：1=载客 0=非载客',
    feature_version   VARCHAR(16)  NOT NULL COMMENT '特征版本',
    PRIMARY KEY (trip_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='车次特征（机器学习）';

-- ---------------------------------------------------------------------------
-- 智能层 · 模型预测表：模型在线推理结果，供服务层在可达性判定前过滤非载客车次。
-- ---------------------------------------------------------------------------
CREATE TABLE trip_predictions (
    trip_id         VARCHAR(16)  NOT NULL,
    model_version   VARCHAR(48)  NOT NULL COMMENT '模型版本标识',
    service_prob    DECIMAL(6,5) NOT NULL COMMENT '模型预测的载客概率',
    is_service_pred TINYINT      NOT NULL COMMENT '预测结论：1=载客 0=非载客',
    risk_level      VARCHAR(8)   NOT NULL COMMENT '风险等级',
    updated_at      DATETIME     NOT NULL,
    PRIMARY KEY (trip_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='模型预测结果';

-- ---------------------------------------------------------------------------
-- 溯源层：数据资产版本信息，支撑作品说明承诺的"增量更新与版本化管理"。
-- ---------------------------------------------------------------------------
CREATE TABLE data_manifest (
    item         VARCHAR(64)  NOT NULL COMMENT '数据项',
    value        VARCHAR(255) NOT NULL COMMENT '取值',
    updated_at   DATE         NOT NULL,
    PRIMARY KEY (item)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='数据版本溯源';
