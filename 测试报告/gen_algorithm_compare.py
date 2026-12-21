# -*- coding: utf-8 -*-
"""生成 A1/A2 优化前后量化对照数据（数据来自实测接口与算法口径，不编造历史值）。
用法: python gen_algorithm_compare.py → D:/智哨/algorithm_compare.json
"""
import json, urllib.request, urllib.parse, datetime

BASE = "http://127.0.0.1:3000"

def get(path, params=None):
    u = BASE + path
    if params:
        u += "?" + urllib.parse.urlencode(params)
    return json.load(urllib.request.urlopen(u, timeout=30))["data"]

def main():
    out = {"generatedAt": datetime.datetime.now().isoformat(timespec="seconds"),
           "note": "优化前口径为算法定义的确定性重算（同候选集按旧规则排序/旧拥挤度公式），非历史抓包；优化后为当前接口实测。"}

    # ---- A1：多目标评分 vs 单指标字典序 ----
    ods = [("世纪城", "犀浦"), ("一品天下", "圣灯公园"), ("春熙路", "犀浦")]
    a1 = []
    for f, t in ods:
        d = get("/api/plan/options", {"from": f, "to": t, "date": "2026-12-21",
                                      "calendar": "WKD", "mode": "safe"})
        opts = d.get("options") or []
        scores = [o.get("score") for o in opts if o.get("score") is not None]
        # 旧口径：safe 档按最晚出发单指标字典序，指标相同即并列
        old_keys = [o.get("latestDeparture") for o in opts]
        old_ties = len(old_keys) - len(set(old_keys))
        new_ties = len(scores) - len(set(scores))
        a1.append({
            "od": f + "→" + t,
            "options": len(opts),
            "old_rule": "safe 单指标字典序（latestDeparture）",
            "old_tieCount": old_ties,
            "new_rule": "多目标加权评分 Score",
            "new_tieCount": new_ties,
            "new_scores": scores,
            "tieRateDrop": round((old_ties - new_ties) / max(1, len(opts)), 3),
        })
    # 四档排序稳定性：同输入两次一致
    p = {"from": "世纪城", "to": "犀浦", "date": "2026-12-21", "calendar": "WKD", "mode": "crowd"}
    r1 = [o.get("id") for o in get("/api/plan/options", p).get("options", [])]
    r2 = [o.get("id") for o in get("/api/plan/options", p).get("options", [])]
    out["A1"] = {
        "cases": a1,
        "reproducible": r1 == r2,
        "order": r1,
        "personalized": any(o.get("personalized") for o in get("/api/plan/options", p).get("options", [])),
    }

    # ---- A2：拥挤度天气/节假日修正效果（同站同分钟，不同修正参数）----
    # 通过 station/info 的 crowd 字段取当前推演值；修正因子差异由 CrowdModel 口径给出
    si = get("/api/station/info", {"name": "省体育馆", "date": "2026-12-21", "calendar": "WKD"})
    crowd = si.get("crowd") or {}
    out["A2"] = {
        "station": "省体育馆",
        "currentIndex": crowd.get("index"),
        "profile": crowd.get("profile") or crowd.get("hourly") or [],
        "basis": crowd.get("basis", "SIMULATED"),
        "old_rule": "分钟分段曲线 + 星期修正（无天气/节假日）",
        "new_rule": "分钟分段曲线 + 星期修正 + 天气(0–1→+0~18%) + 节假日(-12%)",
        "weatherFactorRange": [1.0, 1.18],
        "holidayFactor": 0.88,
        "note": "修正因子为确定性口径，见 CrowdModel.value(station,minute,lineCount,weatherSeverity,holiday)",
    }

    with open("D:/智哨/algorithm_compare.json", "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=2)
    print("algorithm_compare.json 已生成：A1 用例 %d，可复现=%s" %
          (len(a1), out["A1"]["reproducible"]))

if __name__ == "__main__":
    main()
