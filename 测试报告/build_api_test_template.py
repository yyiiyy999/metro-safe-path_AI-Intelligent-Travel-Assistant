# -*- coding: utf-8 -*-
"""生成智哨接口测试用例模板（基于源码 Controller 注解整理的真实端点）"""
from openpyxl import Workbook
from openpyxl.styles import Font, PatternFill, Alignment, Border, Side
from openpyxl.worksheet.datavalidation import DataValidation
from openpyxl.formatting.rule import CellIsRule
from openpyxl.utils import get_column_letter

OUT = r"D:\智哨\智哨_接口测试用例模板.xlsx"

# (模块, 方法, 路径, 需求编号, 等级, 说明)
EPS = [
    ("系统", "GET", "/api", "F12", "C", "根接口/服务探测"),
    ("系统", "GET", "/api/health", "F12", "C", "健康检查"),
    ("系统", "GET", "/api/fallback", "F12", "C", "兜底策略查询"),
    ("系统", "GET", "/api/cache/status", "F12", "C", "缓存状态"),
    ("系统", "POST", "/api/cache/rebuild", "F12", "C", "缓存重建"),
    ("系统", "POST", "/api/cache/corrupt", "F12", "C", "缓存故障注入"),
    ("末班车", "GET", "/api/last-train", "F01", "S", "末班车时间与状态"),
    ("末班车", "GET", "/api/latest-departure", "F01", "A", "最近发车"),
    ("登车窗口", "GET", "/api/boarding-window", "F02", "S", "聚合窗口/概率/兜底"),
    ("闭环动作", "POST", "/api/boarding-window/action", "F03", "S", "动作受理并生成流水号"),
    ("闭环动作", "GET", "/api/boarding-window/actions", "F03", "S", "按设备回查动作"),
    ("行程规划", "GET", "/api/journey", "F04", "A", "行程查询"),
    ("行程规划", "GET", "/api/plan/options", "F04", "A", "方案选项"),
    ("行程规划", "GET", "/api/routes", "F04", "A", "线路列表"),
    ("行程规划", "GET", "/api/trips", "F04", "A", "行程列表"),
    ("行程规划", "GET", "/api/trip/{tripId}", "F04", "A", "行程详情"),
    ("行程规划", "GET", "/api/daily/plan", "F04", "A", "日程计划"),
    ("站点位置", "GET", "/api/stops", "F05", "A", "站点列表"),
    ("站点位置", "GET", "/api/station/info", "F05", "A", "站点信息"),
    ("站点位置", "GET", "/api/facility-points", "F05", "A", "设施点位"),
    ("站点位置", "GET", "/api/place/geocode", "F05", "B", "地理编码"),
    ("站点位置", "GET", "/api/place/search", "F05", "B", "地点搜索"),
    ("站点位置", "GET", "/api/fare", "F05", "A", "票价查询"),
    ("公告门户", "GET", "/api/announcements", "F06", "A", "公告（实时/降级）"),
    ("公告门户", "GET", "/api/weather", "F06", "B", "天气"),
    ("公告门户", "GET", "/api/service/status", "F06", "B", "服务状态"),
    ("账号", "POST", "/api/account/register", "F07", "B", "注册"),
    ("账号", "POST", "/api/account/login", "F07", "B", "登录"),
    ("账号", "GET", "/api/account/me", "F07", "B", "当前用户"),
    ("账号", "POST", "/api/account/logout", "F07", "B", "登出"),
    ("账号", "POST", "/api/account/avatar", "F07", "C", "头像上传"),
    ("个性化", "GET", "/api/user/favorites", "F08", "B", "收藏列表"),
    ("个性化", "POST", "/api/user/favorites", "F08", "B", "新增收藏"),
    ("个性化", "DELETE", "/api/user/favorites/{id}", "F08", "B", "删除收藏"),
    ("个性化", "GET", "/api/user/reminders", "F08", "B", "提醒列表"),
    ("个性化", "POST", "/api/user/reminders", "F08", "B", "新增提醒"),
    ("个性化", "DELETE", "/api/user/reminders/{id}", "F08", "B", "删除提醒"),
    ("个性化", "POST", "/api/user/reminders/{id}/fired", "F08", "B", "触发提醒"),
    ("失物招领", "GET", "/api/lf/channels", "F09", "B", "频道列表"),
    ("失物招领", "POST", "/api/lf/verify", "F09", "B", "身份核验"),
    ("失物招领", "POST", "/api/lf/join", "F09", "B", "加入频道"),
    ("失物招领", "POST", "/api/lf/leave", "F09", "B", "离开频道"),
    ("失物招领", "GET", "/api/lf/messages", "F09", "B", "消息列表"),
    ("失物招领", "POST", "/api/lf/message", "F09", "B", "发送消息"),
    ("失物招领", "GET", "/api/lf/posts", "F09", "B", "帖子列表"),
    ("失物招领", "POST", "/api/lf/post", "F09", "B", "发帖"),
    ("失物招领", "GET", "/api/lf/post", "F09", "B", "帖子详情"),
    ("失物招领", "POST", "/api/lf/reply", "F09", "B", "回复"),
    ("失物招领", "GET", "/api/lf/media/{name}", "F09", "C", "媒体资源"),
    ("失物招领", "GET", "/api/lostfound", "F09", "B", "失物查询"),
    ("AI模型", "GET", "/api/ai/chat", "F10", "C", "AI对话(GET)"),
    ("AI模型", "POST", "/api/ai/chat", "F10", "C", "AI对话(POST)"),
    ("AI模型", "GET", "/api/model/info", "F10", "C", "模型信息"),
    ("AI模型", "GET", "/api/model/selftest", "F10", "C", "模型自检"),
    ("AI模型", "POST", "/api/model/reload", "F10", "C", "模型重载"),
    ("运营观测", "GET", "/api/data/quality", "F11", "C", "数据质量"),
    ("运营观测", "GET", "/api/stats/trap-trips", "F11", "C", "陷阱行程"),
    ("运营观测", "GET", "/api/stats/hot-queries", "F11", "C", "热门查询"),
    ("运营观测", "GET", "/api/stats/risk-report", "F11", "C", "风险报告"),
]

THIN = Side(style="thin", color="D1D5DB")
BORDER = Border(left=THIN, right=THIN, top=THIN, bottom=THIN)
HDR_FILL = PatternFill("solid", fgColor="1E3A8A")
HDR_FONT = Font(color="FFFFFF", bold=True, size=11)
TITLE_FONT = Font(bold=True, size=14, color="1E3A8A")

wb = Workbook()

# ---------- Sheet 1 使用说明 ----------
ws = wb.active
ws.title = "使用说明"
ws.column_dimensions["A"].width = 22
ws.column_dimensions["B"].width = 95
rows = [
    ("文件", "智哨接口测试用例模板（依据源码 Controller 注解整理，共 59 个可测端点）"),
    ("目的", "把接口测试从 18 个扩到全量覆盖，满足评分标准『完整度—已测接口25分 / 覆盖15分』的留证要求。"),
    ("重要规则", "评分平台明确：接口数量或测试通过本身不直接加分。每个接口必须同时给出覆盖场景和回查/验收结果。"),
    ("步骤1", "在【接口清单】中把已经测过的 18 个接口『是否已测』改为『是』，并填测试日期。"),
    ("步骤2", "在【测试用例】中逐行填写实际结果、状态码、是否通过、证据文件名。四类场景：正常/边界/异常/权限。"),
    ("步骤3", "失败用例同步登记到【缺陷与修复】，修复后在原用例行更新为通过并保留前后证据。"),
    ("步骤4", "【覆盖率看板】自动统计接口覆盖率与用例通过率，截图即可作为提交证据。"),
    ("证据命名", "需求编号_接口编号_场景_日期.png，例如 F03_API10_正常_20261220.png"),
    ("截图要求", "每个接口至少保留一张『请求 + 响应』截图；异常与权限场景需能看到错误码或提示文案。"),
    ("优先级", "先测 S 级（F01末班车、F02登车窗口、F03闭环动作）与 A 级核心接口，再补 B/C 级。"),
]
ws["A1"] = "智哨 · 接口测试用例模板"
ws["A1"].font = Font(bold=True, size=18, color="1E3A8A")
ws.merge_cells("A1:B1")
for i, (k, v) in enumerate(rows, start=3):
    ws.cell(i, 1, k).font = Font(bold=True, color="1E40AF")
    ws.cell(i, 1).alignment = Alignment(vertical="top")
    ws.cell(i, 2, v).alignment = Alignment(wrap_text=True, vertical="top")
    ws.row_dimensions[i].height = 30

# ---------- Sheet 2 接口清单 ----------
ws2 = wb.create_sheet("接口清单")
h2 = ["接口编号", "模块", "请求方法", "路径", "需求编号", "等级", "接口说明", "是否已测", "测试日期", "负责人", "备注"]
ws2.append(h2)
for idx, (mod, method, path, req, lvl, desc) in enumerate(EPS, start=1):
    ws2.append([f"API-{idx:03d}", mod, method, path, req, lvl, desc, "未测", "", "", ""])
widths2 = [12, 12, 12, 38, 12, 8, 26, 12, 14, 12, 24]
for i, w in enumerate(widths2, start=1):
    ws2.column_dimensions[get_column_letter(i)].width = w
for c in ws2[1]:
    c.fill = HDR_FILL; c.font = HDR_FONT; c.alignment = Alignment(horizontal="center", vertical="center")
ws2.freeze_panes = "A2"
ws2.auto_filter.ref = f"A1:K{ws2.max_row}"
dv_yn = DataValidation(type="list", formula1='"未测,是,否,阻塞"', allow_blank=True)
ws2.add_data_validation(dv_yn); dv_yn.add(f"H2:H{ws2.max_row}")
dv_lvl = DataValidation(type="list", formula1='"S,A,B,C"', allow_blank=True)
ws2.add_data_validation(dv_lvl); dv_lvl.add(f"F2:F{ws2.max_row}")
ws2.conditional_formatting.add(f"H2:H{ws2.max_row}",
    CellIsRule(operator="equal", formula=['"是"'], fill=PatternFill("solid", fgColor="D1FAE5")))

# ---------- Sheet 3 测试用例 ----------
ws3 = wb.create_sheet("测试用例")
h3 = ["用例编号", "接口编号", "接口路径", "场景类型", "前置条件", "请求参数/输入", "预期结果", "实际结果", "状态码", "是否通过", "证据文件名", "执行人", "执行日期"]
ws3.append(h3)
SCEN = [
    ("正常", "使用合法参数调用，返回 200 与预期字段", "正常入参"),
    ("边界", "参数取空/极值为边界，校验行为符合定义", "空值、极值、超长"),
    ("异常", "传入非法/不存在参数，返回明确错误码与提示，不白屏", "非法ID、错误类型"),
    ("权限", "未登录/越权访问时按接口鉴权要求返回明确结果", "无 token、他人设备"),
]
sample = {
    "API-010": ("deviceId=test-device-001;type=叫车", "返回流水号 actionNo，数据库新增一条记录"),
    "API-025": ("from=春熙路&to=天府广场&time=22:30", "返回登车窗口区间、载客概率与兜底文案"),
    "API-049": ("模拟官网抓取失败", "返回缓存公告，页面标注『降级/缓存』，有可见提示"),
}
for idx, (mod, method, path, req, lvl, desc) in enumerate(EPS, start=1):
    code = f"API-{idx:03d}"
    for si, (scene, expect, inp) in enumerate(SCEN, start=1):
        pre, exp = "", expect
        if code in sample:
            pre, exp = sample[code]
        ws3.append([f"TC-{idx:03d}-{si}", code, path, scene, pre, inp if code in sample else "", exp, "", "", "", "", "", ""])
for i, w in enumerate([14, 12, 34, 12, 25, 28, 38, 24, 10, 12, 30, 12, 14], start=1):
    ws3.column_dimensions[get_column_letter(i)].width = w
for c in ws3[1]:
    c.fill = HDR_FILL; c.font = HDR_FONT; c.alignment = Alignment(horizontal="center", vertical="center")
ws3.freeze_panes = "C2"
ws3.auto_filter.ref = f"A1:M{ws3.max_row}"
dv_scene = DataValidation(type="list", formula1='"正常,边界,异常,权限"', allow_blank=True)
ws3.add_data_validation(dv_scene); dv_scene.add(f"D2:D{ws3.max_row}")
dv_pass = DataValidation(type="list", formula1='"通过,失败,阻塞,未执行"', allow_blank=True)
ws3.add_data_validation(dv_pass); dv_pass.add(f"J2:J{ws3.max_row}")
ws3.conditional_formatting.add(f"J2:J{ws3.max_row}",
    CellIsRule(operator="equal", formula=['"通过"'], fill=PatternFill("solid", fgColor="D1FAE5")))
ws3.conditional_formatting.add(f"J2:J{ws3.max_row}",
    CellIsRule(operator="equal", formula=['"失败"'], fill=PatternFill("solid", fgColor="FEE2E2")))

# ---------- Sheet 4 覆盖率看板 ----------
ws4 = wb.create_sheet("覆盖率看板")
ws4.column_dimensions["A"].width = 30
ws4.column_dimensions["B"].width = 18
ws4.column_dimensions["C"].width = 60
ws4["A1"] = "接口测试覆盖率看板（自动统计）"
ws4["A1"].font = TITLE_FONT
ws4.merge_cells("A1:C1")
items = [
    ("接口总数", f"=COUNTA('接口清单'!A2:A{ws2.max_row})", "源码 Controller 注解整理的端点数"),
    ("已测接口数", f'=COUNTIF(\'接口清单\'!H2:H{ws2.max_row},"是")', "把已测的18个标为『是』后自动更新"),
    ("未测接口数", "=B3-B4", "按优先级继续推进"),
    ("接口覆盖率", "=IFERROR(B4/B3,0)", "已测/总数，目标 100%"),
    ("测试用例总数", f"=COUNTA('测试用例'!A2:A{ws3.max_row})", "每接口 4 类场景"),
    ("通过用例数", f'=COUNTIF(\'测试用例\'!J2:J{ws3.max_row},"通过")', "需填『是否通过』"),
    ("用例通过率", "=IFERROR(B8/B7,0)", "通过/总数，目标 ≥95%"),
    ("失败用例数", f'=COUNTIF(\'测试用例\'!J2:J{ws3.max_row},"失败")', "同步登记到缺陷表"),
]
for r, (k, v, note) in enumerate(items, start=3):
    ws4.cell(r, 1, k).font = Font(bold=True)
    ws4.cell(r, 2, v).font = Font(bold=True, color="1E40AF")
    ws4.cell(r, 3, note).alignment = Alignment(wrap_text=True)
ws4["B6"].number_format = "0.0%"
ws4["B9"].number_format = "0.0%"
for r in range(3, 11):
    for c in range(1, 4):
        ws4.cell(r, c).border = BORDER
ws4["A12"] = "提示：截图本页即可作为『已测接口/覆盖』项的评分证据；同时附上每个接口的请求+响应截图目录。"
ws4["A12"].font = Font(italic=True, color="B45309")

# ---------- Sheet 5 缺陷与修复 ----------
ws5 = wb.create_sheet("缺陷与修复")
h5 = ["缺陷编号", "关联用例", "接口编号", "问题描述", "严重度", "发现日期", "负责人", "修复方案", "修复日期", "复验结果", "复验证据文件"]
ws5.append(h5)
for i, w in enumerate([12, 14, 12, 40, 10, 14, 12, 36, 14, 14, 28], start=1):
    ws5.column_dimensions[get_column_letter(i)].width = w
for c in ws5[1]:
    c.fill = HDR_FILL; c.font = HDR_FONT; c.alignment = Alignment(horizontal="center", vertical="center")
ws5.freeze_panes = "A2"
ws5.auto_filter.ref = f"A1:K{ws5.max_row}"
dv_sev = DataValidation(type="list", formula1='"致命,严重,一般,轻微"', allow_blank=True)
ws5.add_data_validation(dv_sev); dv_sev.add(f"E2:E200")
dv_re = DataValidation(type="list", formula1='"通过,未通过,待复验"', allow_blank=True)
ws5.add_data_validation(dv_re); dv_re.add(f"J2:J200")

wb.save(OUT)
print("SAVED:", OUT)
print("ENDPOINTS:", len(EPS), "TESTCASES:", ws3.max_row - 1)
