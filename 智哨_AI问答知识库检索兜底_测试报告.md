# 智哨 · AI 问答知识库检索兜底 · 测试报告

> 版本 KB-20261224 · 无 LLM Key 时，用内置规则知识库检索正面回答常识类问题。数字来自真实执行结果。

## 一、本次优化

| 项 | 说明 |
| --- | --- |
| 问题 | AI 问答默认走规则意图解析，常识类问题（失物/购票/安检/运营时间…）只会回"没太理解" |
| 改法 | 新增 `KnowledgeBase`（`data/knowledge_base.json`，12 类条目）：关键词检索打分，意图解析为 UNKNOWN 或"只命中末班词但无站名"时兜底回答，标注 `basis=KB`；OD 查询仍走列车级算法 |
| 落点 | `ai/KnowledgeBase.java`（新增）、`ai/AiChatService.java`、`ai/AiIntent.java`、`data/knowledge_base.json`（新增） |

## 二、单元测试（73 / 73 通过）

新增 `KnowledgeBaseTest` 3 条（加载条目数、关键词命中、无命中返回 null）。

## 三、接口实测（POST /api/ai/chat，无 LLM Key）

| 问句 | 结果 |
| --- | --- |
| 我在车上丢了钱包怎么办 | ✅ 「失物招领」…（interfaces=knowledge-base） |
| 地铁几点停运 | ✅ 「运营时间」首班约6:00、末班约22:30–23:30… |
| 安检能带充电宝吗 | ✅ 「安检规定」… |
| 哪里能退票 | ✅ 「退票改签」… |
| 从春熙路到犀浦还能赶上末班车吗 | ✅ 仍走 `GET /api/last-train`，末班 23:32（未被知识库拦截） |

## 四、诚实边界

- 知识库为**静态规则知识**（官方指引/项目规则整理），非实时数据；涉及时刻/票务的答案均注明"以车站与官方公告为准"。
- 检索为**关键词打分**，非语义理解；未命中仍回"没太理解"。有 LLM Key 后可在同一 `IntentModel` 接口上替换为真 RAG，契约不变。

## 五、变更文件清单

- 新增：`ai/KnowledgeBase.java`、`data/knowledge_base.json`、`test/.../KnowledgeBaseTest.java`
- 修改：`ai/AiChatService.java`、`ai/AiIntent.java`、`README.md`
