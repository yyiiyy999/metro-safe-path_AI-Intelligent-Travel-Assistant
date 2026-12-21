# -*- coding: utf-8 -*-
"""从运行中的 /api/predict/model-status 生成 model_eval.json（数据零手写，全部来自实测）。
用法: python gen_model_eval.py → D:/智哨/model_eval.json
"""
import json, urllib.request, datetime

BASE = "http://127.0.0.1:3000"

def get(path):
    return json.load(urllib.request.urlopen(BASE + path, timeout=30))["data"]

def main():
    status = get("/api/predict/model-status")
    out = {
        "generatedAt": datetime.datetime.now().isoformat(timespec="seconds"),
        "source": "GET /api/predict/model-status（运行时实测）",
        "version": status.get("version"),
        "algorithm": status.get("algorithm"),
        "evalMethod": status.get("evalMethod"),
        "samples": {
            "total": status.get("sampleCount"),
            "real": status.get("realSamples"),
            "derived": status.get("derivedSamples"),
            "realRatio": status.get("realRatio"),
            "realHoldout": status.get("realHoldout"),
            "feedbackSeen": status.get("feedbackSeen"),
        },
        "metrics": {
            "auc": status.get("auc"),
            "ece": status.get("ece"),
            "aucThreshold": 0.80,
            "eceThreshold": 0.05,
            "aucPass": (status.get("auc") or 0) >= 0.80,
            "ecePass": (status.get("ece") or 1) <= 0.05,
        },
        "stratified": status.get("stratified"),
        "drift": status.get("drift"),
        "evaluationScope": status.get("evaluationScope"),
        "basis": status.get("basis"),
        "basisNote": status.get("basisNote"),
        "note": "指标来自留出集（80/20）实测；GTFS 派生样本标签与派生特征同源，AUC 可能偏高，真实反馈留出仅 %s 条。" % status.get("realHoldout"),
    }
    with open("D:/智哨/model_eval.json", "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=2)
    print("model_eval.json 已生成：AUC=%s ECE=%s 版本=%s" %
          (out["metrics"]["auc"], out["metrics"]["ece"], out["version"]))

if __name__ == "__main__":
    main()
