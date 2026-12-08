# -*- coding: utf-8 -*-
"""
MySQL 数据模型生成器
================================================
输出两个文件：

  java-backend/sql/schema.sql   表结构（提交入库，体积稳定）
  java-backend/sql/data.sql     全量数据（构建产物，不入库，由本脚本生成）

数据模型对应申请书「研究内容 1」的"线路—车次—站点时刻"三层结构，并扩展出
换乘层、日历层与机器学习两张表（特征表 + 预测结果表）。

用法：python tools/build_sql.py
"""

import os
import io
import json
import sys
import datetime

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from metro_data import (build_network, SQL_DIR, DATA_DIR, fmt_hms, fmt_min,  # noqa: E402
                        DEFAULT_TRANSFER_BUFFER, sha1_of_file, SOURCE_DIR, LEGACY_SOURCE_DIR)

FEATURE_JSON = os.path.join(DATA_DIR, "trip_features.json")
PREDICTION_JSON = os.path.join(DATA_DIR, "trip_predictions.json")

SCHEMA_SQL = u"""-- ============================================================================
-- 智哨 MetroSafePath · MySQL 数据模型
-- 项目：「智哨」——基于机器学习的城市轨道交通末班车安全智能预警系统
--
-- 由 tools/build_sql.py 自动生成，请勿手工修改。
-- 重新生成：python tools/build_sql.py
--
-- 分层结构（对应申请书"线路—车次—站点时刻"三层数据模型）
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
    min_transfer_min INT         NOT NULL COMMENT '最小换乘接续时间（分钟）',
    transfer_type    TINYINT     NOT NULL DEFAULT 2 COMMENT 'GTFS transfer_type：2=需最小时间',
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
-- 溯源层：数据资产版本信息，支撑申请书承诺的"增量更新与版本化管理"。
-- ---------------------------------------------------------------------------
CREATE TABLE data_manifest (
    item         VARCHAR(64)  NOT NULL COMMENT '数据项',
    value        VARCHAR(255) NOT NULL COMMENT '取值',
    updated_at   DATE         NOT NULL,
    PRIMARY KEY (item)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='数据版本溯源';
"""


def _esc(s):
    if s is None:
        return "NULL"
    return "'" + str(s).replace("\\", "\\\\").replace("'", "''") + "'"


def _batch_insert(f, table, cols, rows, batch=200):
    """分批多值 INSERT，兼顾体积与导入速度"""
    if not rows:
        return
    head = "INSERT INTO %s (%s) VALUES\n" % (table, ", ".join(cols))
    for i in range(0, len(rows), batch):
        chunk = rows[i:i + batch]
        f.write(head)
        f.write(",\n".join("(" + ", ".join(_esc(v) for v in r) + ")" for r in chunk))
        f.write(";\n")


def build(net, out_path, only_route_ids=None, dataset_version="2026.09-v1"):
    """生成数据 SQL。

    参数 only_route_ids 不为 None 时进入**增量模式**：只输出这些线路的
    DELETE + INSERT，可直接灌入已有库，不必跑 9MB 全量脚本。
    换乘关系与日历表与线路无关（或跨线路），增量模式下整体重建——
    这两张表规模只有数十行，重写成本可忽略。
    """
    keep = set(only_route_ids) if only_route_ids is not None else None
    incremental = keep is not None

    def pick(rows, key):
        return rows if not incremental else [x for x in rows if x[key] in keep]

    routes = pick(net.routes, "route_id")
    stops = pick(net.stops, "line_id")
    trips = pick(net.trips, "route_id")

    line_by_id = {l["id"]: l for l in net.lines}
    stop_order = {}
    for s in stops:
        stop_order.setdefault(s["line_id"], {})[s["stop_name"]] = s["seq"]

    with io.open(out_path, "w", encoding="utf-8", newline="\n") as f:
        if incremental:
            ids = sorted(keep)
            quoted = ",".join("'%s'" % x for x in ids)
            f.write("-- 智哨 MetroSafePath · 增量数据（仅含变更线路）\n")
            f.write("-- 由 tools/run_pipeline.py --incremental 自动生成于 %s\n"
                    % datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S"))
            f.write("-- 覆盖线路：%s\n" % "、".join(ids))
            f.write("USE metrosafepath;\n\n")
            f.write("-- 派生表先按变更线路清理（此时 trips 仍是旧数据，子查询才查得到）\n")
            f.write("DELETE FROM trip_features WHERE trip_id IN "
                    "(SELECT trip_id FROM trips WHERE route_id IN (%s));\n" % quoted)
            f.write("DELETE FROM trip_predictions WHERE trip_id IN "
                    "(SELECT trip_id FROM trips WHERE route_id IN (%s));\n" % quoted)
            f.write("-- 主数据删除顺序：时刻 -> 车次 -> 站点 -> 线路\n")
            f.write("DELETE FROM stop_times WHERE trip_id IN "
                    "(SELECT trip_id FROM trips WHERE route_id IN (%s));\n" % quoted)
            f.write("DELETE FROM trips WHERE route_id IN (%s);\n" % quoted)
            f.write("DELETE FROM stops WHERE line_id IN (%s);\n" % quoted)
            f.write("DELETE FROM routes WHERE route_id IN (%s);\n" % quoted)
            f.write("-- 换乘关系与日历表规模小且跨线路，整体重建\n")
            f.write("DELETE FROM transfers;\n")
            f.write("DELETE FROM calendar;\n")
            f.write("DELETE FROM calendar_dates;\n")
            f.write("DELETE FROM data_manifest;\n\n")
        else:
            f.write("-- 智哨 MetroSafePath · 全量数据\n")
            f.write("-- 由 tools/build_sql.py 自动生成于 %s，请勿手工修改。\n"
                    % datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S"))
            f.write("USE metrosafepath;\n\n")

        # ---- routes
        _batch_insert(f, "routes",
                      ["route_id", "route_num", "route_name", "color", "note", "timetable_source"],
                      [[r["route_id"], r["route_num"], r["route_name"], r["color"], r["note"],
                        r["timetable_source"]] for r in routes])
        f.write("\n")

        # ---- stops
        _batch_insert(f, "stops",
                      ["stop_id", "stop_name", "line_id", "seq", "is_transfer",
                       "is_terminal", "parent_station"],
                      [[s["stop_id"], s["stop_name"], s["line_id"], s["seq"],
                        s["is_transfer"], s.get("is_terminal", 0), s["parent_station"]]
                       for s in stops])
        f.write("\n")

        # ---- transfers
        _batch_insert(f, "transfers",
                      ["from_stop_id", "to_stop_id", "station_name", "min_transfer_min", "transfer_type"],
                      [[t["from_stop_id"], t["to_stop_id"], t["station_name"],
                        DEFAULT_TRANSFER_BUFFER, 2] for t in net.transfers])
        f.write("\n")

        # ---- calendar / calendar_dates
        _batch_insert(f, "calendar",
                      ["service_id", "monday", "tuesday", "wednesday", "thursday", "friday",
                       "saturday", "sunday", "start_date", "end_date"],
                      [[c["service_id"], c["monday"], c["tuesday"], c["wednesday"], c["thursday"],
                        c["friday"], c["saturday"], c["sunday"], c["start_date"], c["end_date"]]
                       for c in net.calendar])
        _batch_insert(f, "calendar_dates", ["service_id", "date", "exception_type"],
                      [[c["service_id"], c["date"], c["exception_type"]] for c in net.calendar_dates])
        f.write("\n")

        # ---- trips
        trip_rows = []
        for t in trips:
            line = line_by_id[t["route_id"]]
            canonical = line["stations"]
            first_stop = t["stop_times"][0]["stop_name"]
            direction_id = 0 if (canonical and first_stop == canonical[0]) else 1
            trip_rows.append([t["trip_id"], t["route_id"], t["service_id"], t["direction"],
                              direction_id, t["trip_type"], t["headsign"], t["dep_min"],
                              t["end_min"], len(t["stop_times"]), t["is_service"],
                              t["data_source"], t["sort_seq"]])
        _batch_insert(f, "trips",
                      ["trip_id", "route_id", "service_id", "direction", "direction_id",
                       "trip_type", "headsign", "dep_min", "end_min", "stop_count",
                       "is_service", "data_source", "sort_seq"], trip_rows)
        f.write("\n")

        # ---- stop_times
        st_rows = []
        for t in trips:
            for st in t["stop_times"]:
                st_rows.append([t["trip_id"], st["stop_seq"], st["stop_id"], st["stop_name"],
                                st["arr_min"], st["dep_min"],
                                fmt_hms(st["arr_min"]), fmt_hms(st["dep_min"])])
        st_rows.sort(key=lambda r: (r[0], r[1]))
        _batch_insert(f, "stop_times",
                      ["trip_id", "stop_seq", "stop_id", "stop_name", "arr_min", "dep_min",
                       "arr_time", "dep_time"], st_rows, batch=400)
        f.write("\n")

        # ---- trip_features（若 ML 管线已产出）
        if os.path.exists(FEATURE_JSON):
            with io.open(FEATURE_JSON, encoding="utf-8") as jf:
                feats = json.load(jf)
            cols = ["trip_id", "stop_count", "path_coverage", "terminus_pos_ratio",
                    "reaches_terminus", "dep_min", "span_min", "avg_interval", "interval_std",
                    "max_interval", "irregular_count", "is_overnight", "direction_id",
                    "is_branch", "service_id", "is_service", "feature_version"]
            tl = {t["trip_id"]: t["route_id"] for t in net.trips}
            rows = [[d.get(c) for c in cols] for d in feats
                    if not incremental or tl.get(d.get("trip_id")) in keep]
            _batch_insert(f, "trip_features", cols, rows)
            f.write("\n")

        # ---- trip_predictions（若模型已产出）
        if os.path.exists(PREDICTION_JSON):
            with io.open(PREDICTION_JSON, encoding="utf-8") as jf:
                preds = json.load(jf)
            cols = ["trip_id", "model_version", "service_prob", "is_service_pred",
                    "risk_level", "updated_at"]
            now = datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S")
            tl2 = {t["trip_id"]: t["route_id"] for t in net.trips}
            rows = [[d.get("trip_id"), d.get("model_version"), d.get("service_prob"),
                     d.get("is_service_pred"), d.get("risk_level"), now] for d in preds
                    if not incremental or tl2.get(d.get("trip_id")) in keep]
            _batch_insert(f, "trip_predictions", cols, rows)
            f.write("\n")

        # ---- data_manifest
        today = datetime.date.today().strftime("%Y-%m-%d")
        items = [
            ("dataset_version", dataset_version),
            ("generated_at", datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S")),
            ("line_count", str(net.stats["line_count"])),
            ("line_real_timetable", str(net.stats["route_with_real_timetable"])),
            ("line_estimated_timetable", str(net.stats["route_with_estimated_timetable"])),
            ("stop_entry_count", str(net.stats["stop_entry_count"])),
            ("unique_station_count", str(net.stats["unique_station_count"])),
            ("transfer_station_count", str(net.stats["transfer_station_count"])),
            ("transfer_pair_count", str(net.stats["transfer_pair_count"])),
            ("trip_count", str(net.stats["trip_count"])),
            ("service_trip_count", str(net.stats["service_trip_count"])),
            ("non_service_trip_count", str(net.stats["non_service_trip_count"])),
            ("stop_time_count", str(net.stats["stop_time_count"])),
            ("anomaly_count", str(net.stats["anomaly_count"])),
            ("source_stations_sha1", sha1_of_file(os.path.join(SOURCE_DIR, "stations.json")) or ""),
            ("source_schedule_sha1", sha1_of_file(os.path.join(SOURCE_DIR, "schedule.json")) or ""),
        ]
        _batch_insert(f, "data_manifest", ["item", "value", "updated_at"],
                      [[k, v, today] for k, v in items])

        f.write("\n-- 数据导入完成\n")

    return os.path.getsize(out_path)


def write_schema(path=None):
    path = path or os.path.join(SQL_DIR, "schema.sql")
    with io.open(path, "w", encoding="utf-8", newline="\n") as f:
        f.write(SCHEMA_SQL)
    return path


if __name__ == "__main__":
    schema = write_schema()
    net = build_network()
    data = os.path.join(SQL_DIR, "data.sql")
    size = build(net, data)
    print("表结构 ->", schema)
    print("数据   -> %s (%.1f MB)" % (data, size / 1024.0 / 1024.0))
    for k, v in net.stats.items():
        print("  %-32s %s" % (k, v))
