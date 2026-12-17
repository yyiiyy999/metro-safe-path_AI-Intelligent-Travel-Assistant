# -*- coding: utf-8 -*-
"""智哨系统 API 全量自动化测试：读接口 + 核心写接口，结果写 api_results.json"""
import json, time, urllib.parse, urllib.request, urllib.error, os, uuid

BASE = "http://127.0.0.1:3000"
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "api_results.json")
results = []

def call(name, module, method, path, params=None, body=None, headers=None, expect=200):
    url = BASE + path
    if params:
        url += "?" + urllib.parse.urlencode(params)
    data = None
    hdr = {"Accept": "application/json"}
    if body is not None:
        data = json.dumps(body).encode("utf-8")
        hdr["Content-Type"] = "application/json"
    if headers:
        hdr.update(headers)
    req = urllib.request.Request(url, data=data, headers=hdr, method=method)
    t0 = time.time()
    status, resp, err = None, None, None
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            status = r.status
            raw = r.read().decode("utf-8", "replace")
    except urllib.error.HTTPError as e:
        status = e.code
        raw = e.read().decode("utf-8", "replace")
    except Exception as e:
        err = str(e); raw = ""
    ms = round((time.time() - t0) * 1000)
    snippet = (raw or "")[:180].replace("\n", " ")
    ok = (status == expect) and not err
    results.append(dict(name=name, module=module, method=method, path=path,
                        params=params or {}, status=status, ms=ms, ok=ok,
                        err=err, snippet=snippet))
    print(("PASS" if ok else "FAIL"), f"{name:28s}", status, f"{ms}ms", snippet[:70])
    return raw

# ============ 1. 基础健康 ============
call("健康检查", "系统基础", "GET", "/api/health")
call("服务状态", "系统基础", "GET", "/api/service/status")

# ============ 2. 线路站点数据 ============
call("站点列表(17线)", "线路站点", "GET", "/api/stops")
call("线路列表", "线路站点", "GET", "/api/routes")
call("车次列表", "线路站点", "GET", "/api/trips")
call("规划选项", "线路站点", "GET", "/api/plan/options", {"from": "省体育馆", "to": "宽窄巷子"})

# ============ 3. 末班车/换乘/车次 ============
call("末班车查询(同线)", "末班车与换乘", "GET", "/api/last-train",
     {"from": "省体育馆", "to": "韦家碾"})
call("末班车跨线-正确拒绝", "末班车与换乘", "GET", "/api/last-train",
     {"from": "省体育馆", "to": "宽窄巷子"}, expect=400)
call("换乘规划", "末班车与换乘", "GET", "/api/journey",
     {"from": "省体育馆", "to": "宽窄巷子"})
call("最晚发车反推", "末班车与换乘", "GET", "/api/latest-departure",
     {"from": "省体育馆", "to": "宽窄巷子"})
call("日常出行计划", "末班车与换乘", "GET", "/api/daily/plan",
     {"from": "省体育馆", "to": "宽窄巷子"})
call("车次详情", "末班车与换乘", "GET", "/api/trip/L10246")

# ============ 4. 票价与站点信息 ============
call("票价估算", "票价与站点", "GET", "/api/fare", {"from": "天府广场", "to": "犀浦"})
call("站点信息", "票价与站点", "GET", "/api/station/info", {"name": "天府广场"})
call("设施点位", "票价与站点", "GET", "/api/facility-points", {"station": "天府广场"})
call("地点搜索", "票价与站点", "GET", "/api/place/search", {"keyword": "宽窄巷子"})
call("失物招领提示", "票价与站点", "GET", "/api/lostfound")

# ============ 5. 统计与数据质量 ============
call("坑人车次统计", "统计与模型", "GET", "/api/stats/trap-trips")
call("热门查询", "统计与模型", "GET", "/api/stats/hot-queries")
call("运营风险周报", "统计与模型", "GET", "/api/stats/risk-report")
call("模型信息", "统计与模型", "GET", "/api/model/info")
call("模型自检", "统计与模型", "GET", "/api/model/selftest")
call("数据质量", "统计与模型", "GET", "/api/data/quality")

# ============ 6. AI 助手 ============
call("AI问答-末班车", "AI助手", "GET", "/api/ai/chat",
     {"q": "从省体育馆到宽窄巷子末班车几点"})
call("AI问答-帮助", "AI助手", "GET", "/api/ai/chat", {"q": "帮助"})
call("AI问答-模型", "AI助手", "GET", "/api/ai/chat", {"q": "你的模型准确率多少"})
call("AI问答-POST多轮", "AI助手", "POST", "/api/ai/chat",
     body={"question": "从天府广场到犀浦末班车", "sessionId": ""})

# ============ 7. 天气与公告 ============
call("天气-默认成都", "天气公告", "GET", "/api/weather")
call("天气-定位北京", "天气公告", "GET", "/api/weather", {"lat": 39.9042, "lon": 116.4074})
call("天气-定位青羊区", "天气公告", "GET", "/api/weather", {"lat": 30.67, "lon": 104.03})
call("公告列表", "天气公告", "GET", "/api/announcements")

# ============ 8. 登车窗口与动作 ============
call("登车窗口计算", "闭环动作", "GET", "/api/boarding-window",
     {"from": "省体育馆", "to": "宽窄巷子"})
call("闭环动作流水", "闭环动作", "GET", "/api/boarding-window/actions",
     {"deviceId": "test-device-full", "limit": 10})

# ============ 9. 降级接口 ============
call("降级自检", "系统基础", "GET", "/api/fallback", {"from": "省体育馆", "to": "宽窄巷子"})

# ============ 10. 账号与用户数据（写操作，测试数据）============
phone = "139" + str(int(time.time()))[-8:]
call("用户注册", "账号体系", "POST", "/api/account/register",
     params={"provider": "phone", "identifier": phone, "password": "Test@123456", "nickname": "全测用户"})
login_raw = call("用户登录", "账号体系", "POST", "/api/account/login",
                 params={"provider": "phone", "identifier": phone, "password": "Test@123456"})

# ============ 11. 参数校验（异常输入，期望明确的4xx/404）============
call("末班车-缺参数拒绝", "参数校验", "GET", "/api/last-train", {}, expect=400)
call("车次-不存在拒绝", "参数校验", "GET", "/api/trip/NOTEXIST", {}, expect=404)
call("天气-非法坐标降级", "参数校验", "GET", "/api/weather", {"lat": 999, "lon": 999})

# 保存
with open(OUT, "w", encoding="utf-8") as f:
    json.dump(results, f, ensure_ascii=False, indent=2)
passed = sum(1 for r in results if r["ok"])
print(f"\n===== TOTAL {len(results)} | PASS {passed} | FAIL {len(results)-passed} =====")
print("saved:", OUT)
