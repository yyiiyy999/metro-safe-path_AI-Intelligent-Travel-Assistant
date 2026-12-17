# -*- coding: utf-8 -*-
"""把真实冒烟测试结果回填到接口测试用例模板。"""
import json
from openpyxl import load_workbook
from openpyxl.styles import PatternFill

TEMPLATE = r"D:\智哨\智哨_接口测试用例模板.xlsx"
RESULT = r"D:\智哨\接口测试证据\api_smoke_result.json"

data = json.load(open(RESULT, encoding="utf-8"))
results = data["results"]
summary = data["summary"]

# 接口编号 -> 该接口所有调用结果
smap = {}
for r in results:
    smap.setdefault(r["接口编号"], []).append(r)

wb = load_workbook(TEMPLATE)
green = PatternFill("solid", fgColor="D1FAE5")
amber = PatternFill("solid", fgColor="FEF3C7")

ws = wb["接口清单"]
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

ws3 = wb["测试用例"]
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

wb.save(TEMPLATE)
print("BACKFILLED:", TEMPLATE)
print("已测接口数(清单H列=是):", sum(1 for row in range(2, ws.max_row+1) if ws.cell(row,8).value == "是"))
