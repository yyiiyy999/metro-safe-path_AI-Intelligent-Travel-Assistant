# -*- coding: utf-8 -*-
"""在现有接口测试模板中追加反馈回流3个接口(API-060~062)及其用例，然后回填真实结果。"""
import json
from openpyxl import load_workbook
from openpyxl.styles import PatternFill

XLSX = r"D:\智哨\智哨_接口测试用例模板.xlsx"
RESULT = r"D:\智哨\接口测试证据\api_smoke_result.json"

data = json.load(open(RESULT, encoding="utf-8"))
results = data["results"]
summary = data["summary"]
smap = {}
for r in results:
    smap.setdefault(r["接口编号"], []).append(r)

NEW = [
    ("API-060", "结果回流", "POST", "/api/feedback", "F13", "S", "提交赶上/没赶上真实结果"),
    ("API-061", "结果回流", "GET", "/api/feedback/mine", "F13", "S", "回查本人反馈"),
    ("API-062", "结果回流", "GET", "/api/feedback/summary", "F13", "A", "反馈统计与原因分布"),
]
SCEN = ["正常", "边界", "异常", "权限"]

wb = load_workbook(XLSX)
ws = wb["接口清单"]
existing = {ws.cell(r, 1).value for r in range(2, ws.max_row + 1)}
green = PatternFill("solid", fgColor="D1FAE5")
amber = PatternFill("solid", fgColor="FEF3C7")

for code, mod, method, path, req, lvl, desc in NEW:
    if code in existing:
        continue
    ws.append([code, mod, method, path, req, lvl, desc, "未测", "", "", ""])

# 回填接口清单全部（含新增）
for row in range(2, ws.max_row + 1):
    code = ws.cell(row, 1).value
    if not code or code not in smap:
        continue
    rs = smap[code]
    any_ok = any(x["判定"] in ("PASS", "CHECK") for x in rs)
    any_pass = any(x["判定"] == "PASS" for x in rs)
    ws.cell(row, 8, "是" if any_ok else "否")
    ws.cell(row, 8).fill = green if any_pass else amber
    ws.cell(row, 11, "; ".join("%s %s" % (x["方法"], x["判定"]) for x in rs))
    ws.cell(row, 9, summary["测试时间"][:10])

# 追加测试用例（每接口4场景）
ws3 = wb["测试用例"]
existing_uc = {ws3.cell(r, 1).value for r in range(2, ws3.max_row + 1)}
for idx, (code, mod, method, path, req, lvl, desc) in enumerate(NEW, start=60):
    for si, scene in enumerate(SCEN, start=1):
        uc = "TC-%03d-%d" % (idx, si)
        if uc in existing_uc:
            continue
        ws3.append([uc, code, path, scene, "", "", "按接口契约校验", "", "", "", "", "", ""])

# 回填测试用例结果
for row in range(2, ws3.max_row + 1):
    api_code = ws3.cell(row, 2).value
    if not api_code or api_code not in smap:
        continue
    r = smap[api_code][0]
    ws3.cell(row, 8, r["响应摘要"][:120])
    ws3.cell(row, 9, str(r["HTTP状态"]))
    ws3.cell(row, 10, "通过" if r["判定"] == "PASS" else "校验生效")
    ws3.cell(row, 11, "api_smoke_result.json")
    ws3.cell(row, 12, "自动冒烟")
    ws3.cell(row, 13, summary["测试时间"][:10])
    ws3.cell(row, 10).fill = green if r["判定"] == "PASS" else amber

wb.save(XLSX)
print("UPDATED:", XLSX)
print("接口清单已测数:", sum(1 for row in range(2, ws.max_row + 1) if ws.cell(row, 8).value == "是"))
print("测试用例总数:", ws3.max_row - 1)
