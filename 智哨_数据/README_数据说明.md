# 04_数据 · 数据库数据与恢复说明

本目录保存「智哨」系统的全部**持久化数据**，与代码分离存放，便于备份、迁移和换机器重建。

## 内容

| 文件 / 目录 | 说明 |
| --- | --- |
| `metrosafepath_full.sql` | MySQL 8 全量导出（10 张表 + 结构 + 数据 + 触发器/存储过程），约 9 MB。含 17 条线路 / 366 座车站 / 4701 个车次 / 全部停站时刻与换乘关系 / 模型特征与预测结果 |
| `schema.sql` | 仅建表结构（空库初始化用），与 `03_系统原型/server/sql/schema.sql` 一致 |
| `mongodb_metrosafepath/` | MongoDB `metrosafepath` 库导出，当前含 `query_logs`（60 条查询日志）。每条一个 JSON 数组文件，`_summary.txt` 为条数汇总 |
| `工具_导出MongoDB.py` | 重新导出 MongoDB 的脚本（`pymongo` 读取本地库 → 写入本目录） |
| `metrosafepath_full.sql` 的上游 | GTFS 原始时刻表在 `03_系统原型/源码仓库/metro-safe-path_原始仓库/data/source/`（`schedule.json` / `stations.json`），可用 `tools/build_sql.py` 重新生成 SQL |

> 数据链路：GTFS 原始 JSON → `tools/build_sql.py` → MySQL 三层表（线路—车次—停站时刻）
> → `ml/train.py` 产出 `model.json` → 后端在线推理。任一层都可从上一层重算，不依赖中间产物。

## MySQL 数据表清单

`calendar`（日历例外日）、`calendar_dates`、`data_manifest`（数据口径与来源登记）、
`routes`（线路）、`stops`（车站）、`stop_times`（停站时刻）、`transfers`（换乘）、
`trips`（车次）、`trip_features`（13 维特征）、`trip_predictions`（载客概率预测）。

## 恢复方式

### MySQL（换电脑 / 库被删时）

```bat
:: 1) 建库并导入（-uroot 无密码，与本项目 application.yml 一致）
Z:\devtools\mysql\mysql-8.0.24-winx64\bin\mysql.exe -uroot < Z:\msp\04_数据\metrosafepath_full.sql

:: 2) 校验
Z:\devtools\mysql\mysql-8.0.24-winx64\bin\mysql.exe -uroot -e "USE metrosafepath; SHOW TABLES; SELECT COUNT(*) FROM trips;"
```

只想要空结构：把上面的文件换成 `schema.sql`。

### MongoDB

```bat
:: 启动 mongod 后，用 Python 把 JSON 灌回 query_logs
python -c "import json,glob,os;from pymongo import MongoClient;c=MongoClient('mongodb://127.0.0.1:27017');db=c['metrosafepath'];db['query_logs'].drop();[db['query_logs'].insert_many(json.load(open(f,encoding='utf-8'))) for f in glob.glob(r'Z:\msp\04_数据\mongodb_metrosafepath\query_logs.json')]"
```

`query_logs` 只是运营洞察的日志样本，缺失不影响核心查询功能，系统会自动累积新记录。

## 数据口径说明

`data_manifest` 表登记了每条数据的来源与口径。前端对到站时间标注 **REAL / ESTIMATED** 两种状态：
真实时刻表数据标 REAL，由模型推算的标 ESTIMATED，避免把推算值当官方时刻表使用。

### transfers 换乘接续时间分级（v1.1，2026-10-20）

v1.0 的 190 条换乘记录全部是 4 分钟。现按换乘站规模分级（工程估值，非实测步行时间，
`basis` 列标注依据，可重放补丁 `03_系统原型/server/sql/patch_v1.1_path_fix.sql`）：

| min_transfer_min | basis | 站类 | 数量 |
|---|---|---|---|
| 6 | ESTIMATED_HUB | 接驳国铁/机场枢纽（成都东客站、火车北站、犀浦、双流机场2航站楼东等 10 站） | 24 条 |
| 5 | ESTIMATED_3LINE | 三线换乘站（中医大省医院、太平园、孵化园、福田、西博城、高升桥） | 36 条 |
| 4 | ESTIMATED_STD | 常规双线换乘站 | 130 条 |

后端对同站多路径取 MAX（安全侧保守），见 `TripService.transferMin`。

## 注意

- MySQL 导出于 2026-10-20（v1.1：含 `transfers.basis` 列与分级结果），
  口径为 `mysqldump --single-transaction --routines --triggers`，可直接重放。
- 本目录不含二进制数据文件（`ibdata1`、WiredTiger 等），只含逻辑导出，跨版本可移植。
