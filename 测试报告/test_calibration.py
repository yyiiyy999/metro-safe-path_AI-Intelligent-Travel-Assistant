# -*- coding: utf-8 -*-
"""专项验证：反馈看板与模型校准闭环的接口字段。输出 JSON 证据。"""
import json, urllib.request, datetime, os

OUT = r"D:\智哨\接口测试证据\calibration_verification.json"
B = "http://127.0.0.1:3000"

def get(path, **p):
    u = B + path + ("?" + urllib.parse.urlencode(p) if p else "")
    return json.loads(urllib.request.urlopen(u, timeout=20).read().decode())
import urllib.parse

r = get("/api/feedback/summary")
d = r.get("data") or {}
checks = {
    "接口连通": r.get("code") == 0,
    "累计统计(total/caught/missed/rate)": all(k in d for k in ("total", "caught", "missed", "rate")),
    "原因分布(reasons)": isinstance(d.get("reasons"), list),
    "概率分档校准(calibration)": isinstance(d.get("calibration"), list) and len(d.get("calibration", [])) > 0,
    "7日趋势(trend)": isinstance(d.get("trend"), list),
    "校准建议(suggestion)": bool(d.get("suggestion")),
    "样本量提示(basisNote)": bool(d.get("basisNote")),
}
report = {
    "验证时间": datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S"),
    "项目": "反馈看板与模型校准闭环接口验证",
    "接口": "GET /api/feedback/summary",
    "字段检查": checks,
    "全部通过": all(checks.values()),
    "实际数据": d,
}
json.dump(report, open(OUT, "w", encoding="utf-8"), ensure_ascii=False, indent=2)
print("=== 模型校准闭环验证 ===")
for k, v in checks.items():
    print(("PASS " if v else "FAIL ") + k)
print("全部通过:", report["全部通过"])
print("校准建议:", d.get("suggestion"))
print("证据:", OUT)
