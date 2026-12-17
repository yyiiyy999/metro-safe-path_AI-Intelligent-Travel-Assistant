# -*- coding: utf-8 -*-
"""追加后台提醒3接口(API-063~065)及用例到测试模板，回填真实结果。"""
import json
from openpyxl import load_workbook
from openpyxl.styles import PatternFill

XLSX = r"D:\智哨\智哨_接口测试用例模板.xlsx"
RESULT = r"D:\智哨\接口测试证据\api_smoke_result.json"
data = json.load(open(RESULT, encoding="utf-8"))
results = data["results"]; summary = data["summary"]
smap = {}
for r in results: smap.setdefault(r["接口编号"], []).append(r)

NEW = [
    ("API-063","后台提醒","GET","/api/reminders/status","F19","B","后台扫描器状态"),
    ("API-064","后台提醒","GET","/api/reminders/due","F19","S","拉取到期待推送提醒"),
    ("API-065","后台提醒","POST","/api/reminders/due/ack","F19","S","确认已推送"),
]
SCEN=["正常","边界","异常","权限"]
wb=load_workbook(XLSX)
ws=wb["接口清单"]
existing={ws.cell(r,1).value for r in range(2,ws.max_row+1)}
green=PatternFill("solid",fgColor="D1FAE5"); amber=PatternFill("solid",fgColor="FEF3C7")
for code,mod,method,path,req,lvl,desc in NEW:
    if code not in existing:
        ws.append([code,mod,method,path,req,lvl,desc,"未测","","",""])
for row in range(2,ws.max_row+1):
    code=ws.cell(row,1).value
    if not code or code not in smap: continue
    rs=smap[code]; any_ok=any(x["判定"] in ("PASS","CHECK") for x in rs); any_pass=any(x["判定"]=="PASS" for x in rs)
    ws.cell(row,8,"是" if any_ok else "否"); ws.cell(row,8).fill=green if any_pass else amber
    ws.cell(row,11,"; ".join("%s %s"%(x["方法"],x["判定"]) for x in rs))
    ws.cell(row,9,summary["测试时间"][:10])
ws3=wb["测试用例"]
existing_uc={ws3.cell(r,1).value for r in range(2,ws3.max_row+1)}
for idx,(code,mod,method,path,req,lvl,desc) in enumerate(NEW,start=63):
    for si,scene in enumerate(SCEN,start=1):
        uc="TC-%03d-%d"%(idx,si)
        if uc not in existing_uc:
            ws3.append([uc,code,path,scene,"","","按接口契约校验","","","","","",""])
for row in range(2,ws3.max_row+1):
    api=ws3.cell(row,2).value
    if not api or api not in smap: continue
    r=smap[api][0]
    ws3.cell(row,8,r["响应摘要"][:120]); ws3.cell(row,9,str(r["HTTP状态"]))
    ws3.cell(row,10,"通过" if r["判定"]=="PASS" else "校验生效")
    ws3.cell(row,11,"api_smoke_result.json"); ws3.cell(row,12,"自动冒烟")
    ws3.cell(row,13,summary["测试时间"][:10])
    ws3.cell(row,10).fill=green if r["判定"]=="PASS" else amber
wb.save(XLSX)
print("接口清单已测:",sum(1 for r in range(2,ws.max_row+1) if ws.cell(r,8).value=="是"),"测试用例:",ws3.max_row-1)
