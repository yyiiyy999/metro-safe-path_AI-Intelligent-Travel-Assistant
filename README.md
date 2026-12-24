# 智哨 · 城市轨道交通末班车安全智能预警系统

基于 Spring Boot 3.3.5（JDK 17）的后端服务，提供末班车决策、路径规划、站点服务、失物招领、AI 问答等能力。

## 目录说明

| 路径 | 内容 |
| --- | --- |
| `智哨_源码/server/src/main/java` | Java 后端源码（controller / service / mapper / model / ai 等） |
| `智哨_源码/server/src/main/resources` | MyBatis Mapper、模型、静态页面与配置 |
| `智哨_源码/server/sql` | 数据库建表与补丁脚本 |
| `智哨_数据` | 全量 SQL、数据说明、原始时刻表与数据构建脚本 |
| `前端原型` | H5 页面原型及截图 |
| `测试报告` | 系统测试报告 |
| `智哨_可运行程序` | 启动脚本与大模型配置模板（不含 jar 与运行时） |
| 根目录 `*.html` | 评审建议、测试与站点标注报告 |
| `build_sql.py`、`schedule.json` | 数据构建脚本与时刻表源数据 |

## 本地运行

1. 准备 JDK 17、MySQL 8、MongoDB，并导入 `智哨_数据/metrosafepath_full.sql`（库名 `metrosafepath`）。
2. 在 `智哨_源码/server` 目录执行 `mvn spring-boot:run`（或打包后运行 jar）。
3. 浏览器访问 `http://localhost:3000`。

**Docker 一键部署（推荐）**：在仓库根目录执行 `docker compose up -d --build`，首次启动自动导入全量 SQL 到 MySQL 并拉起 MongoDB 与后端（含健康检查）。

数据库地址、MongoDB 地址等默认配置见 `智哨_源码/server/src/main/resources/application.yml`。大模型解析默认关闭，API Key、高德 Key、管理 Token 均通过环境变量注入；未配置时系统自动降级为本地规则/估算模式。

环境变量一览：

| 变量 | 用途 | 未配置时 |
| --- | --- | --- |
| `METRO_LLM_ENDPOINT` / `METRO_LLM_API_KEY` / `METRO_LLM_MODEL` | 大模型意图解析 | 降级为本地规则解析 |
| `AMAP_KEY` | 高德 Web 服务 Key（`/api/fare` 真实票价） | 降级为站序估算 |
| `AMAP_JS_KEY` | 高德 JS SDK Key（前端真实地图底图，经 `GET /api/config/amap` 下发） | 前端降级为 SVG 路线示意 |
| `METRO_ADMIN_TOKEN` | 管理接口鉴权（`/api/cache/**` 写操作） | 仅允许本机直连 |

## O17 近期优化

| 功能 | 说明 |
| --- | --- |
| 个性化缓冲时间 | `/api/latest-departure` 新增可选 `deviceId`。基于本人真实乘车反馈的"没赶上率"折算安全余量（只增不减，上限 5 分钟）；无反馈时按偏好「步速档位」（`pace=slow/normal/fast`，设置页可选）做冷启动代理。响应新增 `personalBufferMinutes/Basis/Note` 与 `feasibleWithoutPersonalBuffer`（显式暴露"个人缓冲是否让临界结论翻转"）。 |
| 换乘失败联程退路 | `/api/fallback` 在跨线换乘于末班时段接续失败时，输出 `PARTIAL_TAXI` 方案（先坐地铁到最近换乘站，剩余里程打车），直打车方案里程依据升级为 `TRANSFER_ROUTE`。 |
| 高德 Key 环境变量化 | 前端不再硬编码高德 Key，改由后端 `GET /api/config/amap` 从 `AMAP_JS_KEY` 下发；未配置时前端自动降级为 SVG 路线示意。 |
| 拥挤度 DERIVED（P1） | 拥挤度在确定性推演（SIMULATED）底座上叠加「查询日志热度」修正：某站作为起/终点被查询越多则出行需求越集中。样本不足时自动回退 SIMULATED（带门控，不把数据改坏），样本足够时标注 `basis=DERIVED/MIXED`。 |
| 个性化深化（P2） | 新增 `GET /api/profile/frequent-ods`：聚合本人收藏/乘车反馈/出门提醒，输出常用路线智能推荐；路线排序对命中「常用换乘站」的方案给有界加成（`personalBoost`，只破同分不破安全底线）。 |
| 容器化（P3） | 新增 `docker-compose.yml` + `智哨_源码/server/Dockerfile`：MySQL 8 + MongoDB 7 + 后端一键起，含健康检查与密钥环境变量注入。 |
| 运营事件 overlay | 新增 `GET /api/operation/events`：解析官网公告标题/摘要里的延时/加开/停运/临时调整，`/api/latest-departure` 响应带 `operationOverlay`（basis=ANNOUNCEMENT，不伪造实时时刻，以官网原文为准）。 |
| 到站打卡半自动反馈 | 新增 `POST /api/feedback/checkin`：提醒卡片「到站打卡 / 没赶上」一键回填真实结果，降低反馈摩擦、加快样本积累（数据飞轮）。 |
| 模型校准优化（深夜分层去偏 + 查询日志弱监督） | S1 成功率模型新增：按时段（早高峰/平峰/晚高峰/深夜）的残差收缩校正（`periodOffsets`，样本越少压得越轻），并用"夜间未查到可达末班车"的查询日志作弱负样本（`queryLogSamples`），压制深夜系统性高估。 |
| 准点率真实派生 | 线路准点率从 `trip_features` 发车间隔标准差（`interval_std`）聚合派生（间隔越稳越准点，`basis=DERIVED`），替换原哈希占位；`/api/predict/model-status` 暴露 `linePunctuality` / `networkPunctuality`。 |
| AI 问答知识库检索兜底 | 无 LLM Key 时，问答层用内置规则知识库（`data/knowledge_base.json`，失物/购票/安检/运营时间/换乘/无障碍/优惠/退票/延时/寄存/夜间接驳/客服热线）做关键词检索兜底，命中即正面回答并标注 `basis=KB`；OD 查询仍走列车级算法。 |
| 失物匹配与找回率 | 失物论坛新增：①失物↔招领疑似匹配（物品关键词+线路+时间打分）②发帖人「标记已找回」闭环 ③找回率看板 `GET /api/lf/recovery`（寻物帖已找回占比，`basis=DERIVED`）。 |

## 说明

仓库仅包含项目代码、脚本、数据与文档；压缩包、jar 包、数据库运行文件、密钥及便携版运行时未纳入版本管理。
