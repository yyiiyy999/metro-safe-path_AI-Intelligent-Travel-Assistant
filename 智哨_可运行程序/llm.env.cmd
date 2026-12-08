@echo off
rem ============================================================
rem  智哨 · 大模型接入配置
rem
rem  三项都生效才算启用：ENDPOINT + MODEL + API_KEY。
rem  缺任何一项，系统自动走本地规则解析（功能不变，只是听不懂自由句式）。
rem
rem  Key 有三种给法，按优先级：
rem    1) 系统环境变量 METRO_LLM_API_KEY（setx 设一次，永久生效，不随项目文件走）
rem    2) 双击「启动智哨.cmd」时按提示粘贴（只在本次内存里，不落盘，最干净）
rem    3) 若你把下面第 3 项取消注释并填上，则会写进本文件（自己的 key 才建议这么做）
rem
rem  别人的 key 请一律走第 1 或第 2 种，本文件永远保持为空。
rem ============================================================

rem ---------- 1) 接口地址：必须写到 /chat/completions 结尾，选一个取消注释 ----------
rem    智谱 GLM      https://open.bigmodel.cn/api/paas/v4/chat/completions
rem    通义千问      https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions
rem    DeepSeek      https://api.deepseek.com/chat/completions
rem    本地 Ollama   http://127.0.0.1:11434/v1/chat/completions
rem    实验室自建    http://你的内网地址/v1/chat/completions
set "METRO_LLM_ENDPOINT=https://api.deepseek.com/chat/completions"

rem ---------- 2) 模型名称：必须和服务商文档完全一致 ----------
rem    智谱 -> glm-4-flash（或 glm-4-plus）  通义 -> qwen-plus
rem    DeepSeek -> deepseek-chat             Ollama -> qwen2.5:7b
set "METRO_LLM_MODEL=deepseek-chat"

rem ---------- 3) API Key ----------
rem    默认不在此处保存。留空时启动脚本会提示你粘贴，粘贴的内容只在内存中。
rem    set "METRO_LLM_API_KEY="
