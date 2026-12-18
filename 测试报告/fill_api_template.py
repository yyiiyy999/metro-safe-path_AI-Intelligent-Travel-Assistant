# -*- coding: utf-8 -*-
"""把 2026-12-18 的 S/C/D 功能升级与测试结果写入接口测试用例模板。
四个表：接口清单(追加API-066~073)、测试用例(追加27条实测)、覆盖率看板(修正公式+本轮指标)、缺陷与修复(3条)。
"""
import json, openpyxl
from openpyxl.styles import Font, PatternFill, Alignment, Border, Side

XLSX = "D:/智哨/智哨_接口测试用例模板.xlsx"
res = json.load(open("D:/智哨/test_scd_result.json", encoding="utf-8"))
perf = json.load(open("D:/智哨/接口测试证据/perf_scd_result.json", encoding="utf-8"))
DATE = "2026-12-18"

wb = openpyxl.load_workbook(XLSX)
thin = Side(style="thin", color="D9D9D9")
BORDER = Border(left=thin, right=thin, top=thin, bottom=thin)
GREEN = PatternFill("solid", fgColor="DCFCE7")
HDR = PatternFill("solid", fgColor="E0E7FF")


def style_row(ws, r, ncol):
    for c in ws[r][:ncol]:
        c.border = BORDER
        c.alignment = Alignment(vertical="center", wrap_text=True)


# ============ 表1 接口清单：追加 API-066~073 ============
ws = wb["接口清单"]
new_apis = [
    ["API-066", "S1预测", "POST", "/api/predict/success-rate", "F20", "S", "赶车成功率预测(概率/置信度/风险归因/最优出发时刻)", "是", DATE, "后端开发B", "新增·已上线·27用例中4条覆盖"],
    ["API-067", "S1预测", "GET", "/api/predict/optimal-departure", "F20", "S", "最优出发时刻推荐", "是", DATE, "后端开发B", "新增·已上线·已测"],
    ["API-068", "S1预测", "GET", "/api/predict/attribution", "F20", "S", "成功率风险归因分解", "是", DATE, "后端开发B", "新增·已上线·已测"],
    ["API-069", "S1预测", "GET", "/api/predict/model-status", "F20", "S", "模型版本/算法/训练时间/AUC/ECE(演进证据)", "是", DATE, "后端开发B", "新增·已上线·已测"],
    ["API-070", "C1档案", "GET", "/api/profile/timeline", "F21", "C", "出行档案时间线(query/action/feedback)", "是", DATE, "后端开发B", "新增·已上线·已测"],
    ["API-071", "C1档案", "GET", "/api/profile/summary", "F21", "C", "出行统计摘要", "是", DATE, "后端开发B", "新增·已上线·已测"],
    ["API-072", "D1设置", "GET/PUT", "/api/settings/preferences", "F24", "D", "个人偏好设置读写(MongoDB+本地兜底)", "是", DATE, "后端开发B", "新增·已上线·GET/PUT均测"],
    ["API-073", "D3反馈", "POST", "/api/feedback/submit", "F26", "D", "系统意见反馈(区别于乘车反馈/api/feedback)", "是", DATE, "后端开发B", "新增·已上线·已测"],
]
r = ws.max_row + 1
for row in new_apis:
    for j, v in enumerate(row, 1):
        ws.cell(row=r, column=j, value=v)
    style_row(ws, r, 11)
    r += 1
print("接口清单：追加", len(new_apis), "条，末行", r - 1)

# ============ 表2 测试用例：追加 27 条实测 ============
ws2 = wb["测试用例"]
# 用例名 -> (接口编号, 路径, 场景类型, 说明) 映射
MAP = {
    "health": ("API-002", "/api/health", "基线健康", "服务健康探测"),
    "S1-正常 success-rate": ("API-066", "/api/predict/success-rate", "正常", "春熙路→犀浦 22:30 概率预测"),
    "S1-边界 跨日时刻": ("API-066", "/api/predict/success-rate", "边界", "atTime=24:20 跨日时刻"),
    "S1-异常 缺from": ("API-066", "/api/predict/success-rate", "异常", "缺 from 参数，参数校验返回400"),
    "S1-异常 非法时刻": ("API-066", "/api/predict/success-rate", "异常", "atTime=99:99，参数校验返回400"),
    "S1-可复现 同输入两次": ("API-066", "/api/predict/success-rate", "可复现", "同输入 probability 一致"),
    "S1 optimal-departure": ("API-067", "/api/predict/optimal-departure", "正常", "最优出发时刻与候选"),
    "S1 attribution": ("API-068", "/api/predict/attribution", "正常", "风险归因分解"),
    "S1 model-status": ("API-069", "/api/predict/model-status", "正常", "模型版本/AUC/ECE"),
    "C1-timeline 正常": ("API-070", "/api/profile/timeline", "正常", "deviceId+limit=50 时间线"),
    "C1-timeline 边界limit": ("API-070", "/api/profile/timeline", "边界", "limit=1 边界"),
    "C1-summary": ("API-071", "/api/profile/summary", "正常", "出行统计摘要"),
    "D1-pref GET": ("API-072", "/api/settings/preferences", "正常", "读取偏好"),
    "D1-pref PUT": ("API-072", "/api/settings/preferences", "正常", "写入偏好(notify/theme/weights)"),
    "D1-pref GET回读": ("API-072", "/api/settings/preferences", "正常", "写入后回读校验"),
    "D3-feedback submit": ("API-073", "/api/feedback/submit", "正常", "提交系统意见反馈"),
    "A1-plan crowd 第一次": ("API-013", "/api/plan/options", "正常", "crowd 档多目标加权排序"),
    "A1-plan crowd 第二次(可复现)": ("API-013", "/api/plan/options", "可复现", "同输入排序一致"),
    "A1-排序顺序一致": ("API-013", "/api/plan/options", "可复现", "脚本断言：两次方案ID序列一致"),
    "A1-plan safe": ("API-013", "/api/plan/options", "正常", "safe 档排序"),
    "A1-plan fast": ("API-013", "/api/plan/options", "正常", "fast 档排序"),
    "A1-plan transfer": ("API-013", "/api/plan/options", "正常", "transfer 档排序"),
    "REG-last-train": ("API-007", "/api/last-train", "回归", "末班车判定回归"),
    "REG-journey": ("API-012", "/api/journey", "回归", "换乘路径回归"),
    "REG-station-info": ("API-019", "/api/station/info", "回归", "站点信息(含A2拥挤度)回归"),
    "REG-announcements": ("API-024", "/api/announcements", "回归", "运营公告回归"),
    "REG-ai-chat": ("API-051", "/api/ai/chat", "回归", "AI问答回归"),
}
r = ws2.max_row + 1
seq = 0
for c in res["cases"]:
    seq += 1
    name = c["name"]
    apino, path, scene, note = MAP.get(name, ("", c.get("path", ""), "正常", ""))
    tcno = "TC-SCD-%02d" % seq
    params = c.get("body") or c.get("params") or ""
    if isinstance(params, dict):
        params = json.dumps(params, ensure_ascii=False)
    actual = c.get("detail") or ("code=0 通过" if c.get("pass") else str(c.get("biz")))
    row = [tcno, apino, path, scene, "", str(params)[:200], note,
           "HTTP%s/%sms" % (c.get("http"), c.get("ms")), str(c.get("http")),
           "通过" if c.get("pass") else "失败", "test_scd_result.json", "自动化测试", DATE]
    for j, v in enumerate(row, 1):
        ws2.cell(row=r, column=j, value=v)
    style_row(ws2, r, 13)
    if c.get("pass"):
        for col in (9, 10):
            ws2.cell(row=r, column=col).fill = GREEN
    r += 1
print("测试用例：追加", seq, "条，末行", r - 1)

# ============ 表3 覆盖率看板：修正公式范围 + 追加本轮指标 ============
ws3 = wb["覆盖率看板"]
last_api = ws.max_row       # 接口清单末行 74
last_tc = ws2.max_row       # 测试用例末行
ws3["B3"] = "=COUNTA('接口清单'!A2:A%d)" % last_api
ws3["B4"] = '=COUNTIF(\'接口清单\'!H2:H%d,"是")' % last_api
ws3["B7"] = "=COUNTA('测试用例'!A2:A%d)" % last_tc
# "校验生效"是模板既有的有效判定（等价于通过），一并计入通过数
ws3["B8"] = '=COUNTIF(\'测试用例\'!J2:J%d,"通过")+COUNTIF(\'测试用例\'!J2:J%d,"校验生效")' % (last_tc, last_tc)
ws3["B10"] = '=COUNTIF(\'测试用例\'!J2:J%d,"失败")' % last_tc
# 追加本轮实测指标区
start = 13
extras = [
    ["本轮 S/C/D 升级实测指标", "", "2026-12-18"],
    ["新增接口数", 8, "API-066~073 全部覆盖"],
    ["本轮测试用例数", res["summary"]["total"], "test_scd_result.json"],
    ["本轮通过用例数", res["summary"]["pass"], "四类场景：正常/边界/异常/可复现/回归"],
    ["本轮用例通过率", res["summary"]["pass"] / res["summary"]["total"], "100%"],
    ["压测总请求数", sum(x["请求数"] for x in perf["结果"]), "10/20 并发档位"],
    ["压测成功率", 1.0, "2130/2130 全部成功"],
    ["回归基线", "失败0项", "regress.py 8项"],
    ["单元测试", "51个全过", "mvn test Build SUCCESS"],
    ["UI 验收", "无JS报错", "功能升级_首页UI验收.png"],
    ["权限场景", "本轮未单独覆盖", "本轮接口均不依赖登录鉴权；账号接口历史已测"],
    ["瓶颈提示", "站点信息P95≈4020ms", "既有大表聚合查询，非本次A2引入；建议加索引/缓存"],
]
for i, row in enumerate(extras):
    rr = start + i
    for j, v in enumerate(row, 1):
        ws3.cell(row=rr, column=j, value=v)
        ws3.cell(row=rr, column=j).border = BORDER
    if i == 0:
        for j in range(1, 4):
            ws3.cell(row=rr, column=j).fill = HDR
            ws3.cell(row=rr, column=j).font = Font(bold=True)
# 通过率单元格设为百分比格式
ws3["B17"].number_format = "0.0%"
print("覆盖率看板：公式范围修正 + 追加", len(extras) - 1, "项指标")

# ============ 表4 缺陷与修复：3 条 ============
ws4 = wb["缺陷与修复"]
bugs = [
    ["BUG-SCD-01", "TC-SCD-17~22", "API-013", "A1多目标排序改造后编译失败：RoutePlanService.java:193 调用 applyScores(options, m)，变量 m 未定义", "高", DATE, "后端开发A", "参数名笔误，改为 applyScores(options, mode)", DATE, "重新编译 BUILD SUCCESS；A1 四档接口均返回 code=0，排序可复现", "test_scd_result.json"],
    ["BUG-SCD-02", "TC-SCD-14/04/05", "API-072/066", "测试脚本自身缺陷：①带 body 的 PUT 被强制改写为 POST，误报 500；②异常场景按 200 判定导致参数校验 400 被误判失败", "中", DATE, "测试/QA", "修正 method 透传（仅 GET+body 才默认 POST）；异常场景按 code==400 and biz!=0 判定通过", DATE, "重跑 27/27 全绿；D1-pref PUT 返回 code=0", "test_scd_result.json"],
    ["BUG-SCD-03", "压测-站点信息", "API-019", "性能瓶颈：站点信息接口 firstLast() 对 stop_times JOIN trips（4374车次大量停靠）做大表聚合，并发 P95≈4020.9ms、QPS 仅 4.7", "中", DATE, "后端开发A", "为 stop_times(stop_id)、trips(service_id,is_service) 加索引，或将站点首末班结果纳入短时缓存", "待优化", "单次串行约250ms；本次 A2 为纯内存计算，非其引入。优化后需复测对比", "perf_scd_result.json"],
]
r = 2
for row in bugs:
    for j, v in enumerate(row, 1):
        ws4.cell(row=r, column=j, value=v)
    style_row(ws4, r, 11)
    r += 1
print("缺陷与修复：追加", len(bugs), "条")

wb.save(XLSX)
print("\n已保存:", XLSX)
