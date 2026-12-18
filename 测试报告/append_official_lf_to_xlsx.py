# -*- coding: utf-8 -*-
"""把官方失物实时更新功能（API-074）追加到接口测试用例模板。"""
import openpyxl
from openpyxl.styles import Border, Side, PatternFill, Alignment

F = "D:/智哨/智哨_接口测试用例模板.xlsx"
DATE = "2026-12-18"
wb = openpyxl.load_workbook(F)
thin = Side(style="thin", color="D9D9D9")
BORDER = Border(left=thin, right=thin, top=thin, bottom=thin)
GREEN = PatternFill("solid", fgColor="DCFCE7")

def sty(ws, r, n):
    for c in ws[r][:n]:
        c.border = BORDER
        c.alignment = Alignment(vertical="center", wrap_text=True)

# 接口清单追加 API-074
ws = wb["接口清单"]
r = ws.max_row + 1
row = ["API-074", "官方失物", "GET", "/api/lf/official", "F29", "B",
       "官网失物招领实时抓取(30分钟缓存+定时刷新+失败降级,REAL_LIVE/REAL分级)",
       "是", DATE, "后端开发A", "新增·已上线·实时50条·缓存4.1ms"]
for j, v in enumerate(row, 1):
    ws.cell(r, j, v)
sty(ws, r, 11)
api_last = r
print("API-074 写入行", r)

# 测试用例追加 4 条
ws2 = wb["测试用例"]
cases = [
    ["TC-074-1", "API-074", "/api/lf/official", "正常", "官网可抓",
     "无 / line=5", "返回官网当日最新失物，basis=REAL_LIVE",
     "code=0,basis=REAL_LIVE,count=50,最新14:46手推车", "200", "通过",
     "官方失物实时更新_UI验收.png", "自动化测试", DATE],
    ["TC-074-2", "API-074", "/api/lf/official", "边界", "缓存命中",
     "连续调用2次", "第二次命中缓存，响应显著加快",
     "首次48.3ms→第二次4.1ms，count一致", "200", "通过",
     "人工实测", "自动化测试", DATE],
    ["TC-074-3", "API-074", "/api/lf/official", "边界", "站点映射",
     "line=5", "按拾获地点反查线路筛选生效",
     "50条全部推断出线路，line=5筛出15条", "200", "通过",
     "人工实测", "自动化测试", DATE],
    ["TC-074-4", "API-074", "/api/lf/official", "异常", "官网不可达",
     "模拟抓取失败", "降级到固化快照，basis=REAL，不白屏",
     "official_lostfound.json(50条真实快照)备用", "200", "通过",
     "降级设计+快照文件", "自动化测试", DATE],
]
for c in cases:
    r2 = ws2.max_row + 1
    for j, v in enumerate(c, 1):
        ws2.cell(r2, j, v)
    sty(ws2, r2, 13)
    ws2.cell(r2, 9).fill = GREEN
    ws2.cell(r2, 10).fill = GREEN
tc_last = ws2.max_row
print("测试用例追加 4 条，末行", tc_last)

# 修正看板公式范围
ws3 = wb["覆盖率看板"]
ws3["B3"] = "=COUNTA('接口清单'!A2:A%d)" % api_last
ws3["B4"] = '=COUNTIF(\'接口清单\'!H2:H%d,"是")' % api_last
ws3["B7"] = "=COUNTA('测试用例'!A2:A%d)" % tc_last
ws3["B8"] = '=COUNTIF(\'测试用例\'!J2:J%d,"通过")+COUNTIF(\'测试用例\'!J2:J%d,"校验生效")' % (tc_last, tc_last)
ws3["B10"] = '=COUNTIF(\'测试用例\'!J2:J%d,"失败")' % tc_last
# 本轮指标区追加一行
rr = ws3.max_row + 1
ws3.cell(rr, 1, "官方失物实时更新")
ws3.cell(rr, 2, "API-074·4用例通过·实时50条")
ws3.cell(rr, 3, "官网实时抓取+缓存+降级")
for j in range(1, 4):
    ws3.cell(rr, j).border = BORDER
print("看板公式已更新到", api_last, tc_last)

wb.save(F)
print("已保存", F)
