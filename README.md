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

数据库地址、MongoDB 地址等默认配置见 `智哨_源码/server/src/main/resources/application.yml`。大模型解析默认关闭，API Key、高德 Key、管理 Token 均通过环境变量注入；未配置时系统自动降级为本地规则/估算模式。

## 说明

仓库仅包含项目代码、脚本、数据与文档；压缩包、jar 包、数据库运行文件、密钥及便携版运行时未纳入版本管理。
