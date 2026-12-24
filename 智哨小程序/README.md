# 智哨出行 · 微信小程序

与现有网页端**共用同一套 Spring Boot 后端（40+ 个 `/api` 接口）**，功能对齐，网页端完全保留不受影响。

## 一、运行前必做（2 步）

### 1. 改后端地址
打开 `utils/config.js`，把 `BASE_URL` 改成你的后端地址：

- **局域网真机调试**：`http://<电脑局域网IP>:3000`（手机与电脑连同一 WiFi，电脑启动智哨后端，监听 0.0.0.0）
- **上线**：`https://<你的已备案域名>`，并在微信公众平台「开发管理 → 开发设置 → 服务器域名」把该域名加入 `request` 合法域名

### 2. 导入微信开发者工具
- 打开微信开发者工具 → 导入项目 → 选择本目录 `智哨小程序/`
- AppID 可先用「测试号」，或填你自己的小程序 AppID
- 开发阶段：右上角「详情 → 本地设置」勾选 **「不校验合法域名、web-view（业务域名）、TLS 版本以及 HTTPS 证书」**，否则 `http://` 局域网地址会被拦截

## 二、页面与功能对照

| 页面 | 对应网页端 | 对接接口 |
|---|---|---|
| 首页 `index` | 首页 | weather / service/status / announcements / predict/success-rate / ai/chat / feedback |
| 规划 `plan` | 路线规划 | plan/options / fare / latest-departure |
| 末班车 `last` | 末班车安全 | boarding-window / latest-departure / fallback / boarding-window/action / feedback |
| 周边 `around` | 周边服务 + 失物 | station/info / lf/official / lf/channels / lf/join / lf/messages / lf/message |
| 我的 `me` | 我的 | profile/summary / user/reminders / user/favorites / profile/timeline / settings/preferences / feedback/submit |
| 信息聚合 `digest` | 信息聚合 | weather / service/status / data/quality / predict/model-status / announcements |
| AI 助手 `chat` | AI 对话 | ai/chat |
| 登录 `login` | 登录注册 | account/register / account/login |
| 站点详情 `station` | 站点详情 | station/info |

站名统一用 `/api/stops` 的 366 座车站做 `picker` 选择，天然避免口语站名输入错误。

## 三、平台约束（诚实说明，与网页端一致）

1. **HTTPS 域名**：小程序 `wx.request` 强制 HTTPS + 合法域名白名单，`localhost` 无法被手机访问；开发用局域网 IP + 关闭域名校验，上线必须 HTTPS 备案域名。
2. **提醒 / 通知**：
   - 网页端靠 Service Worker 后台轮询弹系统通知（进程退出后收不到）。
   - 小程序**不支持 Service Worker**，不能常驻后台弹通知；如要"关掉小程序也能收到"，需接入**微信订阅消息**（需在公众平台配置消息模板、用户逐次授权，属后续专项）。
   - 目前 `utils/api.js` 的 `/api/reminders/*` 仍对接后端队列，可作为"提醒管理"使用，但**不会在小程序关闭后主动弹通知**。
3. **手机号一键登录**：需企业主体 + `getPhoneNumber` 授权，本版采用与网页端一致的手机号 + 密码体系。
4. **显式网页链接**：官网失物/公告的外链，小程序不能直接用 `wx.navigateTo` 打开，本版复制 url 到剪贴板提示用户在浏览器打开（如需内嵌需配置 `web-view` 业务域名）。

## 四、目录结构

```
智哨小程序/
├─ project.config.json / app.json / app.js / app.wxss / sitemap.json
├─ utils/
│  ├─ config.js   ← 后端地址（改这里）
│  ├─ api.js      ← 统一请求封装 / deviceId / token / 站名补全
│  └─ util.js     ← 日期、百分比、提示
└─ pages/         ← 9 个页面，每页 4 文件（json/wxml/js/wxss）
```
