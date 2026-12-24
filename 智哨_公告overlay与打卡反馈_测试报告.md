# 智哨 · 运营事件 overlay 与到站打卡反馈 · 功能优化与测试报告

> 版本 OVERLAY-20261224 · 覆盖两项：①官方公告→运营事件 overlay ②到站打卡半自动反馈（数据飞轮）。数字来自真实执行结果。

## 一、本次优化（2 项）

| 编号 | 功能 | 实现要点 | 落点文件 |
| --- | --- | --- | --- |
| ① | 官方公告 → 运营事件 overlay | `OfficialAnnouncementService` 新增 `events()` / `overlayFor(lineNum)`：解析公告标题（标题无关键词时落到摘要）里的延时/加开/停运/临时调整/恢复，提取线路与延长时间；新增 `GET /api/operation/events`；`LatestDepartureService` 在响应里附带 `operationOverlay`（线路专属事件优先，否则全网事件兜底），全部标注 `basis=ANNOUNCEMENT`，不伪造精确时刻 | `OfficialAnnouncementService`、`OperationController`（新增）、`LatestDepartureService` |
| ② | 到站打卡半自动反馈（数据飞轮） | `RideFeedbackService.checkin` + `POST /api/feedback/checkin`；前端提醒卡片新增「到站打卡 / 没赶上」一键按钮，点击即回填真实结果（result=caught/missed，reason 标注"到站打卡"），并自动移除已消费的提醒、刷新校准看板 | `RideFeedbackService`、`RideFeedbackController`、`app.js` |

## 二、单元测试（70 / 70 通过）

`mvn test` 全量通过：原 66 条 + 新增 `OfficialAnnouncementServiceTest` 4 条（事件类型/线路/分钟提取 + 完整事件解析）。前端 `node --check app.js` 通过。

## 三、接口/功能实测（全部通过）

实测环境：MySQL 8（3307）+ MongoDB（27017）+ 后端 jar（3000）。

| 接口/功能 | 结果 | 证据 |
| --- | --- | --- |
| **①** `GET /api/operation/events` | ✅ | 返回 4 条事件：`RESUME 2号线`、`TEMP_ADJUST ×2`、`DELAY_EXTEND 19号线`，`basis=ANNOUNCEMENT` |
| **①** `/api/latest-departure`（天府广场→犀浦，2号线） | ✅ | `operationOverlay.type=RESUME, line=2号线, basis=ANNOUNCEMENT`（线路专属优先） |
| **①** `/api/latest-departure`（火车南站→天府机场北，18号线） | ✅ | `operationOverlay.type=TEMP_ADJUST, basis=ANNOUNCEMENT`（全网事件兜底） |
| **②** `POST /api/feedback/checkin`（到站打卡） | ✅ | result=caught，生成 `feedbackNo`；该设备 `feedbackCount 0 → 1` |

## 四、诚实边界

- overlay 只解析"事件类型 / 线路 / 延长时间"，**不伪造实时延误时刻**；未标线路的事件按全网事件兜底，结论以官网原文为准。
- 到站打卡把反馈从"手工填表"降到"一键确认"，样本仍来自真人真实出行结果，不引入编造数据。

## 五、变更文件清单

- 新增：`controller/OperationController.java`、`test/.../OfficialAnnouncementServiceTest.java`
- 修改：`service/OfficialAnnouncementService.java`、`service/RideFeedbackService.java`、`controller/RideFeedbackController.java`、`service/LatestDepartureService.java`、`resources/static/js/app.js`、`README.md`
