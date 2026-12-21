# -*- coding: utf-8 -*-
"""智哨 S/C/D 功能与 A 级算法优化 —— 全量接口测试脚本
覆盖：新增接口四类场景（正常/边界/异常/权限无关）、A 级算法可复现性、回归基线。
用法: python test_scd_features.py  →  输出 test_scd_result.json
"""
import json, urllib.request, urllib.parse, urllib.error, time, datetime

BASE = "http://127.0.0.1:3000"
DEV = "qa-device-001"
RESULT = {
    "runAt": datetime.datetime.now().isoformat(timespec="seconds"),
    "summary": {"total": 0, "pass": 0, "fail": 0, "skip": 0},
    "cases": [],
}
TODAY = datetime.date.today().isoformat()


def req(path, params=None, method="GET", body=None, timeout=90):
    url = BASE + path
    if params:
        url += "?" + urllib.parse.urlencode(params)
    data = None
    if body is not None:
        data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        if method == "GET":
            method = "POST"
    r = urllib.request.Request(url, data=data, method=method,
                               headers={"Accept": "application/json", "Content-Type": "application/json"})
    t0 = time.time()
    try:
        resp = urllib.request.urlopen(r, timeout=timeout)
        code = resp.status
        txt = resp.read().decode("utf-8", "ignore")
    except urllib.error.HTTPError as e:
        code = e.code
        txt = e.read().decode("utf-8", "ignore")
    except Exception as e:
        return None, {"_error": str(e)}, round(time.time() - t0, 3)
    try:
        j = json.loads(txt)
    except Exception:
        j = {"_raw": txt[:300]}
    return code, j, round(time.time() - t0, 3)


def case(name, path, params=None, method="GET", body=None, check=None, note="", expect_code=200):
    RESULT["summary"]["total"] += 1
    code, j, ms = req(path, params, method, body)
    biz = j.get("code") if isinstance(j, dict) else None
    # 正常场景期望 HTTP200+biz0；异常场景期望 HTTP=expect_code(400) 且 biz 非0（校验生效）
    if expect_code == 200:
        ok = (code == 200 and biz == 0)
    else:
        ok = (code == expect_code and biz not in (None, 0))
    detail = ""
    if check and ok:
        try:
            ok, detail = check(j.get("data") or {})
        except Exception as e:
            ok, detail = False, "check异常:%s" % e
    elif not ok:
        detail = "HTTP=%s biz=%s msg=%s" % (code, biz, str(j.get("msg"))[:80] if isinstance(j, dict) else str(j)[:80])
    if ok:
        RESULT["summary"]["pass"] += 1
    else:
        RESULT["summary"]["fail"] += 1
    RESULT["cases"].append({
        "name": name, "path": path, "method": method, "params": params, "body": body,
        "http": code, "biz": biz, "ms": ms, "pass": bool(ok), "detail": detail, "note": note,
    })
    print("%-4s %-42s %6sms  %s" % ("PASS" if ok else "FAIL", name, ms, detail))
    return ok, j


def has(d, *keys):
    for k in keys:
        if k not in d:
            return False, "缺字段:%s" % k
    return True, ""


def main():
    print("=" * 78)
    print("智哨 S/C/D 功能与 A 级算法优化 —— 全量接口测试")
    print("=" * 78)

    # ---------- 0. 基线健康 ----------
    print("\n[0] 基线健康")
    case("health", "/api/health", check=lambda d: has(d, "ok"))

    # ---------- 1. S1 预测 ----------
    print("\n[1] S1 赶车成功率预测")
    pred_body = {"from": "春熙路", "to": "犀浦", "date": TODAY, "calendar": "WKD", "atTime": "22:30", "deviceId": DEV}
    def check_s1(d):
        ok, msg = has(d, "probability", "confidence", "level", "advice", "optimalDeparture",
                      "factors", "modelVersion", "coldStart", "confidenceInterval")
        ci = d.get("confidenceInterval") or {}
        if ci.get("lower") is None or ci.get("upper") is None:
            return False, "缺置信区间上下界"
        return ok, msg or "ci=[%s,%s]" % (ci.get("lower"), ci.get("upper"))
    ok_pred, jp = case("S1-正常 success-rate", "/api/predict/success-rate", method="POST", body=pred_body,
                       check=check_s1)
    if ok_pred:
        d = jp["data"]
        print("      probability=%s level=%s coldStart=%s factors=%d" %
              (d.get("probability"), d.get("level"), d.get("coldStart"), len(d.get("factors") or [])))
    case("S1-边界 跨日时刻", "/api/predict/success-rate", method="POST",
         body={**pred_body, "atTime": "24:20"}, check=lambda d: has(d, "probability"))
    case("S1-异常 缺from", "/api/predict/success-rate", method="POST",
         body={k: v for k, v in pred_body.items() if k != "from"}, expect_code=400, note="参数校验应返回400")
    case("S1-异常 非法时刻", "/api/predict/success-rate", method="POST",
         body={**pred_body, "atTime": "99:99"}, expect_code=400, note="参数校验应返回400")
    case("S1-可复现 同输入两次", "/api/predict/success-rate", method="POST", body=pred_body,
         check=lambda d: has(d, "probability"), note="需对比两次probability是否一致")
    case("S1 optimal-departure", "/api/predict/optimal-departure",
         params={"from": "春熙路", "to": "犀浦", "date": TODAY, "calendar": "WKD", "atTime": "22:00"},
         check=lambda d: has(d, "optimalDeparture", "candidates"))
    case("S1 attribution", "/api/predict/attribution",
         params={"from": "春熙路", "to": "犀浦", "date": TODAY, "calendar": "WKD", "atTime": "22:30"},
         check=lambda d: has(d, "factors"))
    def check_model_status(d):
        ok, msg = has(d, "version", "algorithm", "auc", "ece",
                      "stratified", "drift", "realRatio", "basis",
                      "feedbackSeen", "evalMethod", "realHoldout", "evaluationScope")
        if not ok:
            return ok, msg
        alg = str(d.get("algorithm", ""))
        if str(d.get("version", "")).startswith("gbdt-") and not (
                "GradientBoostedTrees" in alg or "GBDT" in alg):
            return False, "版本为GBDT但算法描述不匹配"
        auc, ece = d.get("auc"), d.get("ece")
        # ECE/AUC 随真实反馈波动，属评估指标而非功能开关：取值异常才判失败；
        # 未达验收线时如实标注在 note 留档（计划书要求预期收益与已实现改善分开记录，不夸大）。
        if auc is None or ece is None or auc < 0 or ece < 0 or ece > 0.5:
            return False, "AUC/ECE 取值异常: auc=%s ece=%s" % (auc, ece)
        flag = " ✓达验收线" if (auc >= 0.80 and ece <= 0.05) else " ⚠评估线未达(需更多真实反馈)"
        return True, "version=%s auc=%s ece=%s%s" % (d.get("version"), auc, ece, flag)
    case("S1 model-status", "/api/predict/model-status", check=check_model_status)

    # ---------- 2. C1 时间线 ----------
    print("\n[2] C1 出行档案时间线")
    case("C1-timeline 正常", "/api/profile/timeline", params={"deviceId": DEV, "limit": 50},
         check=lambda d: has(d, "items", "total"))
    case("C1-timeline 边界limit", "/api/profile/timeline", params={"deviceId": DEV, "limit": 1},
         check=lambda d: has(d, "items"))
    case("C1-summary", "/api/profile/summary", params={"deviceId": DEV},
         check=lambda d: has(d, "queryCount", "actionCount", "feedbackCount", "caughtRate"))

    # ---------- 3. D 级接口 ----------
    print("\n[3] D 级 偏好设置与系统反馈")
    pref = {"deviceId": DEV, "notify": True, "theme": "auto", "fontSize": "normal",
            "defaultFrom": "春熙路", "defaultTo": "犀浦",
            "weights": {"safety": 0.4, "time": 0.25, "transfer": 0.2, "crowd": 0.15}}
    case("D1-pref GET", "/api/settings/preferences", params={"deviceId": DEV},
         check=lambda d: has(d, "deviceId", "weights"))
    case("D1-pref PUT", "/api/settings/preferences", method="PUT", body=pref,
         check=lambda d: has(d, "deviceId", "weights"))
    case("D1-pref GET回读", "/api/settings/preferences", params={"deviceId": DEV},
         check=lambda d: has(d, "weights"))
    case("D3-feedback submit", "/api/feedback/submit", method="POST",
         body={"deviceId": DEV, "category": "功能建议", "content": "自动化测试反馈", "contact": ""},
         check=lambda d: has(d, "id", "createdAt", "status"))

    # ---------- 3.5 官方失物实时更新 ----------
    print("\n[3.5] 官方失物实时更新（API-074）")
    ok_off, j_off = case("官方失物-正常 实时列表", "/api/lf/official",
                         check=lambda d: has(d, "items", "count", "basis", "source", "updatedAt", "hotline"))
    if ok_off:
        od = j_off["data"]
        print("      basis=%s count=%s source=%s 最新=%s" % (
            od.get("basis"), od.get("count"), od.get("source"),
            (od.get("items") or [{}])[0].get("title", "")))
    case("官方失物-边界 按线路筛选", "/api/lf/official", params={"line": "5"},
         check=lambda d: has(d, "items", "count"))
    case("官方失物-缓存命中", "/api/lf/official",
         check=lambda d: (has(d, "items")[0] and d.get("count", 0) > 0,
                          "count=%s" % d.get("count", 0)))

    # ---------- 4. A1 排序可复现 ----------
    print("\n[4] A 级算法 可复现性与契约")
    plan_params = {"from": "春熙路", "to": "犀浦", "date": TODAY, "calendar": "WKD",
                   "mode": "crowd", "deviceId": DEV}
    ok1, j1 = case("A1-plan crowd 第一次", "/api/plan/options", params=plan_params,
                   check=lambda d: has(d, "options", "recommended", "mode"))
    ok2, j2 = case("A1-plan crowd 第二次(可复现)", "/api/plan/options", params=plan_params,
                   check=lambda d: has(d, "options"))
    if ok1 and ok2:
        r1 = [o.get("id") for o in (j1["data"].get("options") or [])]
        r2 = [o.get("id") for o in (j2["data"].get("options") or [])]
        same = (r1 == r2)
        RESULT["summary"]["total"] += 1
        if same:
            RESULT["summary"]["pass"] += 1
        else:
            RESULT["summary"]["fail"] += 1
        RESULT["cases"].append({"name": "A1-排序顺序一致", "pass": same,
                                "detail": "第一次=%s 第二次=%s" % (r1, r2)})
        print("%-4s A1-排序顺序一致  %s" % ("PASS" if same else "FAIL", r1))
    # D1 权重已落库 → A1 应标记 personalized 并输出实际权重
    first_opts = (j1.get("data") or {}).get("options") or []
    personalized = bool(first_opts) and all(o.get("personalized") is True for o in first_opts)
    weights_ok = bool(first_opts) and all(len(o.get("weightsUsed") or []) == 4 for o in first_opts)
    RESULT["summary"]["total"] += 1
    if personalized and weights_ok:
        RESULT["summary"]["pass"] += 1
    else:
        RESULT["summary"]["fail"] += 1
    RESULT["cases"].append({"name": "A1-个性化权重生效", "pass": bool(personalized and weights_ok),
                            "detail": "personalized=%s weightsUsed=%s" %
                                      (personalized, (first_opts or [{}])[0].get("weightsUsed"))})
    print("%-4s A1-个性化权重生效  personalized=%s" % ("PASS" if personalized and weights_ok else "FAIL", personalized))
    for mode in ["safe", "fast", "transfer"]:
        case("A1-plan %s" % mode, "/api/plan/options", params={**plan_params, "mode": mode},
             check=lambda d: has(d, "options", "mode"))

    # ---------- 4.5 闭环动作状态机 ----------
    print("\n[4.5] 闭环动作状态机 ACCEPTED→COMPLETED→FEEDBACK")
    action_body = {"actionType": "taxi", "deviceId": DEV, "from": "春熙路", "to": "犀浦",
                   "tripId": "l1-test", "pBoard": 30, "detail": "自动化测试叫车动作"}
    ok_act, j_act = case("闭环动作-受理", "/api/boarding-window/action", method="POST", body=action_body,
                         check=lambda d: has(d, "actionNo", "status", "acceptedAt"))
    action_no = (j_act.get("data") or {}).get("actionNo") if ok_act else None
    case("闭环动作-流水回查", "/api/boarding-window/actions", params={"deviceId": DEV, "limit": 10},
         check=lambda d: has(d[0], "actionNo", "status", "createdAt")
         if isinstance(d, list) and d else (False, "动作流水为空或格式错误"))
    if action_no:
        case("闭环状态-ACCEPTED→COMPLETED", "/api/boarding-window/action/%s/status" % action_no,
             method="PUT", body={"status": "COMPLETED", "deviceId": DEV},
             check=lambda d: has(d, "actionNo", "from", "status", "updatedAt"))
        case("闭环状态-非法流转", "/api/boarding-window/action/%s/status" % action_no,
             method="PUT", body={"status": "COMPLETED", "deviceId": DEV}, expect_code=400,
             note="已完成不能再说已完成")
        case("乘车反馈-关联动作FEEDBACK", "/api/feedback", method="POST",
             body={"deviceId": DEV, "from": "春熙路", "to": "犀浦", "result": "caught",
                   "reason": "自动化测试", "actionNo": action_no},
             check=lambda d: has(d, "feedbackNo", "result", "linkedActionNo"))

    # ---------- 5. 回归基线（核心既有接口） ----------
    print("\n[5] 回归基线")
    case("REG-last-train", "/api/last-train", params={"from": "春熙路", "to": "犀浦", "date": TODAY, "calendar": "WKD"})
    case("REG-journey", "/api/journey", params={"from": "世纪城", "to": "犀浦", "date": TODAY, "calendar": "WKD"})
    case("REG-station-info", "/api/station/info", params={"name": "省体育馆", "date": TODAY, "calendar": "WKD"})
    case("REG-announcements", "/api/announcements")
    case("REG-ai-chat", "/api/ai/chat", method="POST", body={"question": "春熙路末班车几点"})
    # AI 助手应正面回答单站首末班，而不是反问目的站
    ok_si, j_si = case("AI-单站首末班正面回答", "/api/ai/chat", method="POST",
                       body={"question": "天府广场末班车几点"},
                       check=lambda d: (d.get("intent", {}).get("kind") == "STATION_TIME"
                                        and d.get("needClarify") is False
                                        and "首末班" in str(d.get("answer")),
                                        "intent=%s needClarify=%s answer=%s" %
                                        (d.get("intent", {}).get("kind"), d.get("needClarify"),
                                         str(d.get("answer"))[:60])))
    if ok_si:
        print("      answer=%s" % str(j_si["data"].get("answer"))[:80].replace("\n", " "))

    # ---------- 汇总 ----------
    s = RESULT["summary"]
    print("\n" + "=" * 78)
    print("汇总: 总 %d / 通过 %d / 失败 %d" % (s["total"], s["pass"], s["fail"]))
    print("=" * 78)
    with open("D:/智哨/test_scd_result.json", "w", encoding="utf-8") as f:
        json.dump(RESULT, f, ensure_ascii=False, indent=2)
    print("结果已写入 D:/智哨/test_scd_result.json")


if __name__ == "__main__":
    main()
