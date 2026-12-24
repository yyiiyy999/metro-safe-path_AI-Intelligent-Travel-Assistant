#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""P0 验收实测脚本：真跑 P0-1 / P0-3 / P0-4，原始响应落盘 p0_verify_result.json。
所有数字来自真实接口调用，不编造。"""
import urllib.request, urllib.parse, json, datetime, time, os

B = "http://127.0.0.1:3000"
DEV = "p0-verify-20261224"
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "p0_verify_result.json")

def now():
    return datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S")

def req(method, path, body=None, headers=None):
    url = B + path
    hdr = {"Content-Type": "application/json"}
    if headers:
        hdr.update(headers)
    data = json.dumps(body, ensure_ascii=False).encode("utf-8") if body is not None else None
    r = urllib.request.Request(url, data=data, headers=hdr, method=method)
    t0 = time.time()
    http_code = 200
    try:
        with urllib.request.urlopen(r, timeout=20) as resp:
            raw = resp.read().decode("utf-8")
    except urllib.error.HTTPError as e:
        http_code = e.code
        raw = e.read().decode("utf-8", errors="replace")
    ms = round((time.time() - t0) * 1000, 1)
    try:
        j = json.loads(raw)
    except Exception:
        j = {"raw": raw[:500]}
    return {"ts": now(), "method": method, "path": path, "ms": ms,
            "http": http_code, "status": j.get("code"), "data": j.get("data"), "msg": j.get("msg")}

def q(s):
    return urllib.parse.quote(s, safe="")

result = {"generatedAt": now(), "deviceId": DEV, "base": B,
          "health": None, "P0_1": {}, "P0_3": {}, "P0_4": {}}

# 基线版本
result["health"] = req("GET", "/api/health")["data"]

# ================= P0-1 三项功能四段证据 =================
# 功能A1：生成乘车窗口并登记行动
f1 = []
f1.append(("发起", req("GET", f"/api/boarding-window?from={q('春熙路')}&to={q('犀浦')}&time=22:30")))
bw = f1[0][1]["data"] or {}
act = req("POST", "/api/boarding-window/action", {
    "actionType": "push", "deviceId": DEV, "from": "春熙路", "to": "犀浦",
    "tripId": bw.get("tripId"), "pBoard": bw.get("pBoard"), "detail": "P0-1 验收实测"})
f1.append(("处理", act))
f1.append(("结果", req("GET", f"/api/boarding-window/actions?deviceId={q(DEV)}&limit=10")))
action_no = (act.get("data") or {}).get("actionNo")
if action_no:
    f1.append(("状态流转", req("PUT", f"/api/boarding-window/action/{q(action_no)}/status",
                              {"status": "COMPLETED", "deviceId": DEV})))
    f1.append(("回查", req("GET", f"/api/boarding-window/actions?deviceId={q(DEV)}&limit=10")))
result["P0_1"]["A1_生成乘车窗口并登记行动"] = [
    {"stage": s, **r} for s, r in f1]

# 功能A2：回填乘车结果并查看校准提醒
f2 = []
f2.append(("发起", req("POST", "/api/feedback", {
    "deviceId": DEV, "from": "春熙路", "to": "犀浦", "result": "caught",
    "reason": "P0-1 验收实测", "pBoard": bw.get("pBoard"),
    "actionNo": action_no})))
f2.append(("结果_汇总", req("GET", "/api/feedback/summary")))
f2.append(("结果_校准", req("GET", f"/api/profile/summary?deviceId={q(DEV)}")))
f2.append(("回查", req("GET", f"/api/feedback/mine?deviceId={q(DEV)}&limit=10")))
result["P0_1"]["A2_回填乘车结果并查看校准提醒"] = [
    {"stage": s, **r} for s, r in f2]

# 功能B1：获取运营公告与天气提示
f3 = []
f3.append(("发起_公告", req("GET", "/api/announcements")))
f3.append(("处理_天气", req("GET", "/api/weather")))
f3.append(("结果_服务状态", req("GET", "/api/service/status")))
f3.append(("回查_公告", req("GET", "/api/announcements")))
result["P0_1"]["B1_获取运营公告与天气提示"] = [
    {"stage": s, **r} for s, r in f3]

# ================= P0-3 提醒链路证据 =================
p3 = []
p3.append(("状态自检", req("GET", f"/api/reminders/status?deviceId={q(DEV)}")))
p3.append(("设置提醒", req("POST", f"/api/user/reminders?deviceId={q(DEV)}&from={q('春熙路')}&to={q('犀浦')}&leaveTime=23:21")))
p3.append(("提醒列表", req("GET", f"/api/user/reminders?deviceId={q(DEV)}")))
p3.append(("拉取待推送队列", req("GET", f"/api/reminders/due?deviceId={q(DEV)}")))
result["P0_3"] = {"chain": [{"stage": s, **r} for s, r in p3]}

# ================= P0-4 失物线索闭环证据 =================
# 核算表流程：注册或登录 → 进入对应线路 → 查看失物报告
p4 = []
ident = "139" + datetime.datetime.now().strftime("%H%M%S") + "88"  # 11位测试手机号
reg = req("POST", f"/api/account/register?provider=phone&identifier={ident}&password=Verify@2026&nickname={q('P0验收')}")
login = req("POST", f"/api/account/login?provider=phone&identifier={ident}&password=Verify@2026&deviceId={q(DEV)}")
token = ((login.get("data") or {}).get("token")) or ((reg.get("data") or {}).get("token"))
auth = {"X-Auth-Token": token} if token else {}
p4.append(("发起_注册", reg))
p4.append(("发起_登录", login))
p4.append(("发起_失物指引", req("GET", "/api/lostfound")))
p4.append(("处理_官方失物", req("GET", "/api/lf/official")))
p4.append(("处理_论坛频道", req("GET", "/api/lf/channels", headers=auth)))
p4.append(("处理_实名登记", req("POST", f"/api/lf/verify?realName={q('测试用户')}&idNo=51010119900101123X", headers=auth)))
p4.append(("处理_加入线路", req("POST", f"/api/lf/join?line={q('1')}", headers=auth)))
p4.append(("结果_线路失物消息", req("GET", f"/api/lf/messages?line={q('1')}&limit=20", headers=auth)))
p4.append(("回查_官方失物", req("GET", "/api/lf/official")))
result["P0_4"] = {"chain": [{"stage": s, **r} for s, r in p4], "tokenUsed": bool(token)}

with open(OUT, "w", encoding="utf-8") as f:
    json.dump(result, f, ensure_ascii=False, indent=2)

# 摘要打印
print("=== 生成 ===", OUT)
for k, v in result["P0_1"].items():
    print(k, "->", [(x["stage"], x["status"], x["ms"]) for x in v])
print("P0_3 ->", [(x["stage"], x["status"], x["ms"]) for x in result["P0_3"]["chain"]])
print("P0_4 ->", [(x["stage"], x["status"], x["ms"]) for x in result["P0_4"]["chain"]])
print("health:", result["health"].get("optimizationVersion"), result["health"].get("staticVersion"))
