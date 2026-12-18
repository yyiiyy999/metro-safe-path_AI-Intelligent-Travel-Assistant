# 智哨 S/C/D 功能与 A 级算法优化 — 接口契约

> 本文件是前后端并行开发的唯一契约，也是交付文档之一。
> 基线：系统运行于 http://localhost:3000，后端 Spring Boot 3.3.5 + Java 17，统一响应包裹 `ApiResponse`（`{code:0,msg:"ok",data:{...}}`）。
> 所有新增响应字段必须**向后兼容**：只增不删，旧字段保持原语义。

## 通用约定
- 时间：日期 `date=YYYY-MM-DD`，日历 `calendar=WKD|DAILY|...`，时刻 `atTime=HH:MM`（支持 24-29 跨日）。
- 设备：`deviceId` 字符串，最长 64。
- 错误：参数错误走 `GlobalExceptionHandler` / `ApiResponse.err(400, msg)`，HTTP 400。
- 数据分级：新增推断字段必须带 `basis`（REAL / DERIVED / ESTIMATED / SIMULATED），响应带 `basisNote`。

---

## 一、S1 赶车成功率预测（新增，P0）

### 1.1 POST /api/predict/success-rate
请求体：
```json
{ "from":"春熙路", "to":"犀浦", "date":"2026-12-18", "calendar":"WKD", "atTime":"22:30", "deviceId":"dev-001" }
```
响应 `data`：
```json
{
  "from":"春熙路", "to":"犀浦", "atTime":"22:30",
  "probability": 0.86,              // 赶上末班车的概率 [0,1]
  "confidence": 0.78,               // 模型置信度 [0,1]
  "level": "high",                  // high | medium | low
  "levelLabel": "稳妥",             // 稳妥 | 注意 | 高风险
  "advice": "建议 22:28 前出发，赶上概率约 86%",
  "optimalDeparture": "22:28",      // 满足 P>=0.95 的最晚出发时刻，若达不到则给 P 最高者
  "factors": [                      // 风险归因，按影响绝对值降序，最多 5 项
    {"key":"slack","label":"换乘余量","impact":"negative","detail":"换乘余量仅 4 分钟","weight":0.31},
    {"key":"weather","label":"天气","impact":"negative","detail":"降雨，步行时间上浮","weight":0.12},
    {"key":"punctuality","label":"线路准点率","impact":"positive","detail":"该线历史准点率 94%","weight":0.08}
  ],
  "modelVersion":"lr-iso-v2", "trainedAt":"2026-12-18T11:59:42",
  "coldStart": false,               // 是否走规则基线冷启动（v2 已脱离冷启动）
  "basis":"DERIVED", "basisNote":"概率由真实反馈+GTFS派生样本训练的逻辑回归经 Isotonic 校准，再与确定性规则基线融合得出"
}
```

### 1.2 GET /api/predict/optimal-departure
参数：`from,to,date,calendar,atTime`（atTime 可选，作为搜索起点）
响应 `data`：
```json
{"optimalDeparture":"22:28","targetProbability":0.95,
 "candidates":[{"departure":"22:20","probability":0.93},{"departure":"22:24","probability":0.89},{"departure":"22:28","probability":0.86}]}
```

### 1.3 GET /api/predict/attribution
参数：`from,to,date,calendar,atTime`
响应 `data`：`{"factors":[ ...同 1.1 的 factors 结构... ],"basis":"DERIVED"}`

### 1.4 GET /api/predict/model-status
响应 `data`：
```json
{"version":"lr-iso-v2","algorithm":"LogisticRegression + Isotonic(PAVA)","trainedAt":"2026-12-18T11:59:42",
 "sampleCount":488,"realSamples":8,"derivedSamples":480,"auc":0.933,"ece":0.067,
 "lastUpdated":"2026-12-18T11:59:42","coldStart":false,"evalMethod":"holdout(80/20)",
 "basisNote":"realSamples为真实反馈(REAL)；derivedSamples由GTFS车次特征派生(DERIVED/SIMULATED,非编造用户反馈)；auc/ece在留出验证集上评估"}
```

**实现要点**：纯 Java 轻量实现（不引入新依赖）——逻辑回归 SGD + Isotonic PAVA 校准；训练样本 = `ride_feedback` 真实反馈（REAL）+ `trip_features` 真实车次特征派生样本（DERIVED/SIMULATED，标签用 is_service 真实载客判定，非编造用户反馈）；固定随机种子保证可复现；样本不足（<30）时 `coldStart=true` 回退确定性规则基线；推理概率 = 0.6×模型校准概率 + 0.4×规则基线（保证随余量单调可解释）；AUC/ECE 用 80/20 留出法在验证集评估（非样本内自评），来源字段 realSamples/derivedSamples 透明可查。

---

## 二、C 级基础功能（新增，P1，UI 为主）

### 2.1 GET /api/profile/timeline
参数：`deviceId, limit(默认50)`
响应 `data`：
```json
{"total":12,"items":[
  {"type":"query","time":"2026-12-18 21:50","from":"春熙路","to":"犀浦","title":"查询末班车","detail":"22:30 出发方案","refId":"q-102"},
  {"type":"action","time":"2026-12-18 21:52","from":"春熙路","to":"犀浦","title":"叫车闭环动作","detail":"流水号 BA-20261218-001","refId":"BA-20261218-001"},
  {"type":"feedback","time":"2026-12-18 22:40","from":"春熙路","to":"犀浦","title":"反馈：赶上了","detail":"换乘余量充足","refId":"fb-88"}
]}
```
来源：聚合 `query_logs` + `boarding_actions` + `ride_feedback`（按 deviceId 过滤，时间倒序）。

### 2.2 GET /api/profile/summary
参数：`deviceId`
响应 `data`：`{"queryCount":42,"actionCount":7,"feedbackCount":5,"caughtRate":0.8,"topFrom":"春熙路","topTo":"犀浦","joinDays":13}`

### 2.3 C2 / C3 复用现有接口
- C2 收藏：复用 `/api/user/favorites`（API-032~038），前端新增"常用路线"快捷入口层。
- C3 公告：复用 `/api/announcements`；天气：复用现有 `WeatherService` 前端调用（若无独立接口，前端用固定示例 + basis 标注，接口不可用时降级）。

---

## 三、D 级基础功能（新增，P2，UI 为主）

### 3.1 GET /api/settings/preferences
参数：`deviceId`
响应 `data`：
```json
{"deviceId":"dev-001","notify":true,"theme":"auto","fontSize":"normal","defaultFrom":"春熙路","defaultTo":"犀浦",
 "weights":{"safety":0.4,"time":0.25,"transfer":0.2,"crowd":0.15}}
```

### 3.2 PUT /api/settings/preferences
请求体：同 3.1 的 data 结构。响应 `data`：回读后的完整偏好。
> 存储：优先用已运行的 MongoDB；若不便则用应用内并发容器 + JSON 文件持久化到 `D:/zhishao-runtime/data/`。**不要改 MySQL schema**。

### 3.3 POST /api/feedback/submit（系统意见反馈，与乘车反馈 /api/feedback 区分）
请求体：`{"deviceId":"dev-001","category":"功能建议","content":"希望增加...","contact":"optional"}`
响应 `data`：`{"id":"sf-12","createdAt":"2026-12-18 10:40:00","status":"received"}`
> 注意路径不冲突：乘车反馈是 `/api/feedback`（POST），系统反馈是 `/api/feedback/submit`（POST）。

---

## 四、A 级算法优化（P0/P1，**保持接口契约不变**）

> 以下改动只调整内部算法，所有现有响应字段保持原样；如新增解释性字段，必须是可选新增。

### 4.1 A1 — /api/plan/options 四档排序
- 现状：`RoutePlanService.comparatorOf()` 单指标字典序。
- 目标：改为多目标加权评分 `Score = w1·安全余量 + w2·(−耗时) + w3·(−换乘) + w4·(−拥挤)`，四档用不同权重向量；若用户在 D1 设置了 `weights`，则个性化微调。
- 约束：候选集仍全部来自 `TripService` 已过车次级校验结果，**绝不放宽安全约束**；同输入必须同输出（可复现）；`overLimit` 时间容忍逻辑保留。
- 可选新增字段：`score`（综合分）、`scoreBreakdown`（各项分），前端可选择展示。

### 4.2 A2 — CrowdModel 拥挤度
- 现状：`CrowdModel.value()` 按站名哈希 ±3 抖动 + 整点峰谷。
- 目标：改为按分钟粒度的分段客流曲线（早高峰 7:30-9:00、晚高峰 17:30-19:30、平峰、深夜 22:00 后回落），换乘站按真实线路数加权，加入星期（工作日/周末）修正因子。
- 约束：保持确定性可复现；`basis` 仍标注 SIMULATED；值域 5-95；`level()`/`severity()` 分档不变。

### 4.3 A3 — 末班车动态安全余量
- 现状：`TransferTimeService` / `BoardingWindowService` 中步行缓冲为固定值。
- 目标：基于换乘站特性与天气（若有）动态计算余量，恶劣天气上浮；输出余量计算依据。
- 约束：不改变 `lastTrain` / `journey` 的返回结构；安全方向只能"更保守"（余量只增不减），避免误判赶上。

---

## 五、前后端分工边界（避免冲突）
- **后端文件**：只改 `server/src/main/java/**` 与 `server/src/main/resources/sql/**`（如需加表走 MongoDB/JSON，不改 MySQL）。
- **前端文件**：只改 `server/src/main/resources/static/index.html` 单文件。
- 前端所有新功能调用上述契约；**接口不可用时必须优雅降级**（显示提示/隐藏模块），不得白屏或报错外泄。
- 新增 UI 入口：首页决策台加"成功率仪表盘"卡片；"我的"页加常用路线/时间线/偏好设置/帮助/反馈入口；底部 tabbar 保持现有 5 个 tab，不改变主导航结构。

---

## 六、官方失物招领索引（2026-12-18 追加，P1；同日改为公告式回链）

### 6.1 GET /api/lf/official
参数：`line`（保留兼容，官网数据无线路字段，接口忽略该参数，返回全部索引）

响应 `data`（与 `/api/announcements` 同口径，只含索引字段，不落地条目内容）：
```json
{
  "items": [
    {"type":"失物招领","title":"【官方】手套","date":"2026-12-18",
     "summary":"官网最新发布，点击“查看官网原文”核对全文与领取方式。",
     "url":"https://www.chengdurail.com/kf_swl.jsp?urltype=tree.TreeTempUrl&wbtreeid=1791",
     "basis":"REAL_LIVE","sourceNote":"来源：成都轨道集团官网失物招领栏目 · 更新于 2026-12-18 16:43:58 · 以官网原文为准"}
  ],
  "count": 50, "basis": "REAL_LIVE",
  "source": "成都轨道集团官网实时抓取",
  "updatedAt": "2026-12-18 16:43:58",
  "note": "仅展示标题索引，领取请以官网与车站工作人员核对为准。",
  "hotline": "028-61638000"
}
```

**实现要点（合规优先）**：
- `OfficialLostFoundService`：POST 抓官网公开接口 `getLostAndFound.jsp`，**只提取物品名 + 拾获日期作标题索引**，**不落地拾获地点 / 状态 / 电话 / 描述等条目内容**——与运营公告"标题 + 回链"同口径，避免完整内容本地化展示。
- 每条给官网栏目页回链（`url`），用户点"查看官网原文"到官网核对全文与领取方式（官网无单条详情链接，统一回链栏目页）。
- 低频：30 分钟缓存 + 每天 08:10 定时刷新（`@Scheduled`，与运营公告 06:10 错开 2 小时），不绕过反爬、不给官网造成负载。
- 失败降级：内置 3 条索引快照（同样只含标题/日期/回链），`basis` 标 `REAL`、source 标"快照"，不冒充实时。
- 数据分级：实时 `REAL_LIVE`、快照 `REAL`，UI 显示来源徽章与更新时间。
- 前端入口：失物招领指引弹窗"官方失物索引"区块，用公告卡片样式展示，每条带"查看官网原文"回链；接口失败优雅降级不白屏。
- **合规背景**：官网法律声明要求"未经书面许可不得复制/擅自使用内容"，故从"完整条目本地展示"调整为"标题索引 + 回链"的合理引用形态。

---

## 七、UI 体验修正（2026-12-18 追加）

以下为前端体验修正，不涉及接口契约变更，仅记录实现口径：

1. **首页天气加载**：`/api/weather` 后端正常；首页原写死占位文本且定位失败要等 8 秒。改为加载态"天气查询中…"、定位超时 3s / 兜底 3.5s，失败显示"天气暂不可用"，与"我的"页运营信息区块统一实时取数。
2. **字号真实缩放**：D1 偏好 fontSize 由原 `body.font-size`（对固定 px 无效）改为 CSS 变量 `--fs-scale`：页面 256 处 `font-size:Npx` 改为 `calc(Npx * var(--fs-scale))`，`applyFontSize` 设置根变量（small=0.9 / normal=1 / large=1.15）。**只缩放文字，不改容器布局**；`#prefFont` 加 change 监听即时生效并写本地。
3. **出门提醒标签**：原"功能预览"标注过时，出门提醒实际已接后端（`/api/user/reminders` 增删查 + MySQL + Service Worker 后台通知 + 到点 fired 回写），标签改为"已接入后端"；`health` 静态清单补上 `/api/user/reminders`、`/api/user/favorites`。
