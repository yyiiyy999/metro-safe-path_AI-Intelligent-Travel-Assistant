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
{"version":"lr-iso-v3","algorithm":"LogisticRegression + Isotonic(PAVA) + FusionCalibration",
 "sampleCount":488,"realSamples":8,"derivedSamples":480,"realRatio":0.0164,
 "auc":0.933,"ece":0.042,"stratified":{"period":{"深夜":{"n":31,"auc":0.91,"ece":0.038"}},"line":{"1":{"n":120,"auc":0.93,"ece":0.041"}}},
 "drift":{"hasBaseline":false,"meanAbsDelta":0,"maxAbsDelta":0,"note":"首次训练无上一版基线"},
 "feedbackSeen":8,"realHoldout":2,"evaluationScope":"留出集含 GTFS 派生样本，其标签来自 is_service 真值且与派生特征同源，AUC 可能偏高；真实反馈留出仅 2 条，请以校准看板真实赶上率为准",
 "coldStart":false,"evalMethod":"holdout(80/20)","basis":"DERIVED",
 "basisNote":"realSamples为真实反馈(REAL)；derivedSamples由GTFS车次特征派生(DERIVED/SIMULATED)；auc/ece在留出集评估并按线路/时段分层；drift为反馈增量重训后相对上一版的概率偏移"}
```

**实现要点（v3）**：纯 Java 轻量实现（不引入新依赖）——逻辑回归 SGD + Isotonic PAVA 校准；修复 Isotonic 打分尺度不一致（训练用 logit、推理原误用 sigmoid），并对"融合后概率"再做一次 Isotonic 校准，使评估与用户实际看到的概率同口径；真实反馈样本在 SGD 中权重 2.0；反馈每新增 5 条自动增量重训并记录新旧模型概率漂移；新增 `stratified`（线路/时段分层 AUC/ECE，n<3 不输出指标）与 `drift` 字段；其余字段向后兼容。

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

### 3.4 闭环动作状态机（2026-12-21 新增）
- `POST /api/boarding-window/action` 受理后状态为 `ACCEPTED`，`GET /api/boarding-window/actions` 返回 `status / updatedAt / feedbackResult`。
- `PUT /api/boarding-window/action/{actionNo}/status`
  请求体：`{"status":"COMPLETED"|"FEEDBACK","deviceId":"dev-001","feedbackResult":"caught"|"missed"}`
  状态流转：`ACCEPTED → COMPLETED → FEEDBACK`；`ACCEPTED → FEEDBACK` 亦允许（用户直接反馈）。非法流转返回 400。
- `POST /api/feedback` 新增可选 `actionNo` 字段：反馈落库成功后自动把关联动作推进到 `FEEDBACK`，返回 `linkedActionNo`。
- 说明：未对接第三方叫车/站务/平台，`COMPLETED` 表示用户或运营确认完成，不是第三方执行成功。

---

## 四、A 级算法优化（P0/P1，**保持接口契约不变**）

> 以下改动只调整内部算法，所有现有响应字段保持原样；如新增解释性字段，必须是可选新增。

### 4.1 A1 — /api/plan/options 四档排序
- 现状：`RoutePlanService.comparatorOf()` 单指标字典序。
- 目标：改为多目标加权评分 `Score = w1·安全余量 + w2·(−耗时) + w3·(−换乘) + w4·(−拥挤)`，四档用不同权重向量；若用户在 D1 显式保存了 `weights`，则个性化微调。
- 新增参数：`deviceId`（可选）。未传或用户未显式保存权重时，行为与优化前完全一致；保存后读取 `safety/time/transfer/crowd` 并归一化覆盖档位权重。
- 约束：候选集仍全部来自 `TripService` 已过车次级校验结果，**绝不放宽安全约束**；同输入必须同输出（可复现）；`overLimit` 时间容忍逻辑保留。
- 新增字段：`score`、`scoreBreakdown`、`personalized`（是否启用用户权重）、`weightsUsed`（本次实际权重向量）。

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

## 六、官方失物招领（2026-12-18 追加，P1；保留原列表样式 + 整块跳官网）

### 6.1 GET /api/lf/official
参数：`line`（保留兼容，官网数据无线路字段，接口忽略该参数，返回全部）

响应 `data`（保留原列表字段，供界面展示物品名 + 地点·时间·状态；点击整块跳官网）：
```json
{
  "items": [
    {"title":"【官方】手套","pickplace":"升仙湖","picktime":"2026-12-18 17:14:30",
     "status":"未领取","date":"2026-12-18",
     "url":"https://www.chengdurail.com/kf_swl.jsp?urltype=tree.TreeTempUrl&wbtreeid=1791",
     "basis":"REAL_LIVE"}
  ],
  "count": 50, "basis": "REAL_LIVE",
  "source": "成都轨道集团官网实时抓取",
  "updatedAt": "2026-12-18 17:19:44",
  "note": "数据来自成都轨道集团官网失物招领栏目，点击可前往官网核对详情；领取请以官网与车站工作人员核对为准。",
  "hotline": "028-61638000"
}
```

**实现要点**：
- `OfficialLostFoundService`：POST 抓官网公开接口 `getLostAndFound.jsp`，取物品名 + 拾获地点 / 时间 / 状态用于列表展示；每条给官网栏目页回链（`url`）。
- 低频：30 分钟缓存 + 每天 08:10 定时刷新（`@Scheduled`，与运营公告 06:10 错开 2 小时），不绕过反爬、不给官网造成负载。
- 失败降级：内置 3 条快照，`basis` 标 `REAL`、source 标"快照"，不冒充实时。
- 数据分级：实时 `REAL_LIVE`、快照 `REAL`，UI 显示来源徽章与更新时间。
- **前端交互（用户明确要求）**：失物招领指引弹窗"官方实时失物"区块**保留原来的列表样式与文案**（物品名 + 地点·时间·状态），不改成公告卡片；**整张卡片可点击**（手型光标 + hover 反馈），点击标题/列表/空白区任一处均 `window.open` 跳转官网失物招领栏目页核对详情，且只触发一次。官网无单条详情链接，统一回链栏目页。
- **帖子详情**：失物互助频道内"成都轨道集团"发布的官方帖子，点击时不再本地弹详情展示完整内容，而是直接跳转官网核对（其他用户帖子保留详情/回复功能）。

---

## 七、UI 体验修正（2026-12-18 追加）

以下为前端体验修正，不涉及接口契约变更，仅记录实现口径：

1. **首页天气加载**：`/api/weather` 后端正常；首页原写死占位文本且定位失败要等 8 秒。改为加载态"天气查询中…"、定位超时 3s / 兜底 3.5s，失败显示"天气暂不可用"，与"我的"页运营信息区块统一实时取数。
2. **字号真实缩放**：D1 偏好 fontSize 由原 `body.font-size`（对固定 px 无效）改为 CSS 变量 `--fs-scale`：页面 256 处 `font-size:Npx` 改为 `calc(Npx * var(--fs-scale))`，`applyFontSize` 设置根变量（small=0.9 / normal=1 / large=1.15）。**只缩放文字，不改容器布局**；`#prefFont` 加 change 监听即时生效并写本地。
3. **出门提醒标签**：原"功能预览"标注过时，出门提醒实际已接后端（`/api/user/reminders` 增删查 + MySQL + Service Worker 后台通知 + 到点 fired 回写），标签改为"已接入后端"；`health` 静态清单补上 `/api/user/reminders`、`/api/user/favorites`。

---

## 八、AI 助手单站首末班意图（2026-12-21 追加）

`POST /api/ai/chat` 新增意图 `STATION_TIME`，用于回答"某某站末班车几点/首班几点"这类**只给站名、问该站时刻**的问题。

- **识别口径**：站名 + 问句含 `末班/首班/几点/收车/发车时间/时刻表/最晚/最早`；无目的站。规则解析层仍可产出 `LAST_TRAIN`，由 `AiChatService.chat()` 在表单兜底之后统一转为 `STATION_TIME`（规则/LLM 解析都覆盖）。
- `AiIntent.Kind.STATION_TIME` 的 `usable()` 只需 `from`，不要求 `to`；不再走澄清分支。
- **编排**：直接调用 `GET /api/station/info?name=<站名>` 的 `firstLast`（REAL），`renderStationTime` 转成口语化文案，列出各线路、各方向的首班/末班。
- 响应 `intent.kind=STATION_TIME`、`needClarify=false`、`interfacesUsed=["GET /api/station/info"]`、`answer` 含首末班明细。
- 与 OD 末班车查询（`LAST_TRAIN`，需起终点）互斥：给了起终点仍走原末班车/换乘编排，行为不变；原有 200 条意图测试集 100% 通过。

---

## 九、S1 v4 / A2 算法口径更新（2026-12-21 追加）

**S1 主模型升级（gbdt-iso-v4）**：
- `POST /api/predict/success-rate` 主模型由逻辑回归 SGD 升级为轻量 GBDT：CART 回归树 + 梯度提升拟合 logit 残差（零第三方依赖，固定种子可复现），与 LR 线性先验做 0.5/0.5 集成，经 Isotonic 二次校准 + 小样本收缩 + 全局去偏。
- 新增响应字段 `confidenceInterval`：`{lower, upper, level:0.90, basis:"DERIVED", note}`，为留出集校准残差 |p−y| 的 90 分位经验区间（非参数化置信区间，如实标注）。
- `GET /api/predict/model-status` 的 `algorithm` 字段反映 GBDT 口径；`version=gbdt-iso-v4`。
- **实测（2026-12-21）**：AUC 0.899、ECE 0.061（真实反馈增至 21 条后深夜小样本揭示系统性高估，未达 ≤0.05 验收线，如实留档于 model_eval.json，需更多真实反馈复核）。

**A2 拥挤度天气/节假日修正**：
- `CrowdModel.value(station, minute, lineCount)` 保持原签名与行为（兼容既有调用）；
- 新增重载 `value(station, minute, lineCount, weatherSeverity, holiday)`：在分钟分段曲线+星期修正基础上叠加天气因子（严重度 0–1 → +0~18%）与节假日因子（-12%），仍为确定性 SIMULATED。
- `RoutePlanService` 通过可选注入 `WeatherService` 取当前天气 code 映射严重度，并按当天日期判定节假日；`crowd` 对象新增 `weatherSeverity`/`holiday` 字段，note 说明修正口径。

---

## 十、V2 功能优化字段增补（2026-12-23 追加，全部向后兼容）

V2 完成 8 项独立可实现的优化，均为**响应字段增量**，不改动既有请求参数与契约。

| 端点 | 新增字段 | 说明 | 关联 |
|---|---|---|---|
| `GET /api/health` | `optimizationVersion=V2-20261223`、`staticVersion=20261223`、3 条 reminders 接口清单 | 版本与接口清单同步 | O14 |
| `GET /api/profile/summary` | `accuracy:{sampleCount, buckets:[{bucket,cnt,avgPredicted,actualRate}], avgPredicted, avgActual, basis, basisNote}` | 本人真实反馈的预测-实际分档命中；样本 <20 明示仅参考 | O3 |
| `GET /api/reminders/status` | 可选 `deviceId` 参数；`pendingCount`、`notifyTypes`、`reachability` | 提醒可达边界与类型说明 | O4 |
| `POST /api/reminders/due/ack` | `reason`（ACKED 或失败重试提示） | 确认失败可重新拉取再确认 | O4 |
| `POST /api/boarding-window/action` | `receipt:{receiptNo, acceptedAt, fulfillmentCode, disclaimer}` | 业务受理回执，非第三方真实下单 | O6 |
| `GET /api/model/selftest` | `cacheHit=true`（命中 60s 缓存时） | 逐树遍历结果缓存 | O13 |
| `GET /api/stats/risk-report`、`/api/stats/trap-trips` | `cacheHit=true`（命中 300s 缓存时） | 聚合密集接口缓存 | O13 |
| `POST /api/lf/post`、`/api/lf/reply` | `privacyGuard`（发帖响应）；脱敏后的 title/content | 手机号/身份证落库前脱敏、违禁词拦截（400） | O12 |
| 全部响应 | 头 `X-Content-Type-Options:nosniff`、`X-Frame-Options:SAMEORIGIN`、`Referrer-Policy`、`X-Trace-Id`；/api/** 的 `Cache-Control:no-store` | 安全响应头 + 登录接口 120 次/分限流 + 敏感操作审计日志 | O15 |

**验收（2026-12-23 实测）**：V2 契约 14/14、全量接口冒烟 66/66（0 失败）、单测 54/54、回归基线 0 失败、浏览器 UI 无 JS 报错。详见《智哨_V2优化实施与验收报告.html》。
