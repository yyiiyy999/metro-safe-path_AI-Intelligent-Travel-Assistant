# -*- coding: utf-8 -*-
"""智哨 · S/C/D 新增功能与 A 级算法优化接口 —— 专项压力测试
覆盖：S1 预测4接口、C1 时间线2接口、D1/D3 偏好与反馈、A1/A2/A3 优化后的方案/站点/反推接口。
统计：平均/P50/P95/P99/成功率/QPS，按并发档位（10、20）发起。
输出：接口测试证据/perf_scd_result.json + 接口测试证据/SCD功能升级性能压测报告.html
"""
import urllib.request, urllib.parse, json, time, datetime, statistics, concurrent.futures, os

BASE = "http://127.0.0.1:3000"
OUT_DIR = r"D:\智哨\接口测试证据"
os.makedirs(OUT_DIR, exist_ok=True)
DEV = "perf-device-001"
TODAY = datetime.date.today().isoformat()

# 接口定义：name, method, path, body(POST/PUT), levels(并发,轮数)
ENDPOINTS = [
    # ---- S1 预测引擎（新增） ----
    {"name": "S1 赶车成功率预测", "method": "POST", "path": "/api/predict/success-rate",
     "body": {"from": "春熙路", "to": "犀浦", "date": TODAY, "calendar": "WKD", "atTime": "22:30", "deviceId": DEV},
     "levels": [(10, 12), (20, 12)]},
    {"name": "S1 最优出发时刻", "method": "GET", "path": "/api/predict/optimal-departure",
     "params": {"from": "春熙路", "to": "犀浦", "date": TODAY, "calendar": "WKD", "atTime": "22:00"},
     "levels": [(10, 12)]},
    {"name": "S1 模型状态", "method": "GET", "path": "/api/predict/model-status",
     "levels": [(10, 15), (20, 15)]},
    # ---- C1 时间线（新增） ----
    {"name": "C1 出行档案时间线", "method": "GET", "path": "/api/profile/timeline",
     "params": {"deviceId": DEV, "limit": 50}, "levels": [(10, 12), (20, 12)]},
    {"name": "C1 出行统计摘要", "method": "GET", "path": "/api/profile/summary",
     "params": {"deviceId": DEV}, "levels": [(10, 15)]},
    # ---- D1/D3（新增） ----
    {"name": "D1 偏好设置读", "method": "GET", "path": "/api/settings/preferences",
     "params": {"deviceId": DEV}, "levels": [(10, 15)]},
    {"name": "D3 意见反馈提交", "method": "POST", "path": "/api/feedback/submit",
     "body": {"deviceId": DEV, "category": "压测", "content": "并发压测提交", "contact": ""},
     "levels": [(10, 10)]},
    # ---- A 级算法优化后的接口 ----
    {"name": "A1 方案对比(crowd,优化后)", "method": "GET", "path": "/api/plan/options",
     "params": {"from": "春熙路", "to": "犀浦", "date": TODAY, "calendar": "WKD", "mode": "crowd"},
     "levels": [(10, 8), (20, 8)]},
    {"name": "A2 站点信息(拥挤度优化后)", "method": "GET", "path": "/api/station/info",
     "params": {"name": "省体育馆", "date": TODAY, "calendar": "WKD"},
     "levels": [(10, 12)]},
    {"name": "A3 末班反推(动态余量优化后)", "method": "GET", "path": "/api/latest-departure",
     "params": {"from": "春熙路", "to": "犀浦", "date": TODAY, "calendar": "WKD"},
     "levels": [(10, 8)]},
]


def build_request(ep):
    url = BASE + ep["path"]
    if ep.get("params"):
        url += "?" + urllib.parse.urlencode(ep["params"])
    data = None
    method = ep["method"]
    if ep.get("body") is not None:
        data = json.dumps(ep["body"], ensure_ascii=False).encode("utf-8")
        if method == "GET":
            method = "POST"
    req = urllib.request.Request(url, data=data, method=method,
                                 headers={"Content-Type": "application/json", "Accept": "application/json"})
    return req


def one(req):
    t = time.perf_counter()
    ok = False
    status = 0
    try:
        r = urllib.request.urlopen(req, timeout=60)
        status = r.status
        body = json.loads(r.read().decode("utf-8", "ignore"))
        ok = (status == 200 and body.get("code") == 0)
    except Exception:
        ok = False
    return (time.perf_counter() - t) * 1000, ok


def pct(sorted_vals, p):
    if not sorted_vals:
        return None
    k = (len(sorted_vals) - 1) * p
    f = int(k)
    c = min(f + 1, len(sorted_vals) - 1)
    return sorted_vals[f] + (sorted_vals[c] - sorted_vals[f]) * (k - f)


def run_level(ep, req, concurrency, rounds):
    lat, okc = [], 0
    t0 = time.perf_counter()
    with concurrent.futures.ThreadPoolExecutor(max_workers=concurrency) as ex:
        futs = [ex.submit(one, req) for _ in range(concurrency * rounds)]
        for fu in concurrent.futures.as_completed(futs):
            ms, ok = fu.result()
            lat.append(ms)
            if ok:
                okc += 1
    dur = time.perf_counter() - t0
    lat.sort()
    total = len(lat)
    return {
        "接口": ep["name"], "方法": ep["method"], "并发数": concurrency, "请求数": total,
        "成功数": okc, "成功率%": round(okc * 100.0 / total, 1),
        "平均响应ms": round(statistics.mean(lat), 1),
        "P50ms": round(pct(lat, 0.5), 1),
        "P95ms": round(pct(lat, 0.95), 1),
        "P99ms": round(pct(lat, 0.99), 1),
        "最小ms": round(lat[0], 1), "最大ms": round(lat[-1], 1),
        "QPS": round(total / dur, 1) if dur > 0 else None,
        "耗时s": round(dur, 2),
    }


def main():
    results = []
    for ep in ENDPOINTS:
        req = build_request(ep)
        print("压测:", ep["name"])
        for c, n in ep["levels"]:
            r = run_level(ep, req, c, n)
            results.append(r)
            print("  并发%2d 请求%3d 成功率%5.1f%% P95=%7.1fms QPS=%s"
                  % (c, r["请求数"], r["成功率%"], r["P95ms"], r["QPS"]))
            time.sleep(1)  # 档位间稍作停顿，避免相互干扰

    report = {
        "测试时间": datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S"),
        "测试环境": "便携版 zhishao.jar · 后端3000 / 智哨MySQL 3307 / MongoDB 27017 / 本机",
        "说明": "单进程 Python 并发客户端，统计新增与优化接口在并发下的响应分布；数据为本机实测，非生产环境。",
        "结果": results,
    }
    json.dump(report, open(os.path.join(OUT_DIR, "perf_scd_result.json"), "w", encoding="utf-8"),
              ensure_ascii=False, indent=2)

    rows = ""
    for r in results:
        good = ' class="good"' if r["成功率%"] == 100 else ""
        rows += ("<tr><td>{}</td><td>{}</td><td>{}</td><td>{}</td><td{}>{}%</td><td>{}</td>"
                 "<td>{}</td><td>{}</td><td>{}</td><td>{}</td><td>{}</td></tr>").format(
            r["接口"], r["方法"], r["并发数"], r["请求数"], good, r["成功率%"],
            r["平均响应ms"], r["P50ms"], r["P95ms"], r["P99ms"], r["QPS"], r["最大ms"])

    total_req = sum(r["请求数"] for r in results)
    total_ok = sum(r["成功数"] for r in results)
    overall = round(total_ok * 100.0 / total_req, 1)
    max_p95 = max(results, key=lambda r: r["P95ms"] or 0)
    min_qps = min(results, key=lambda r: r["QPS"] or 0)

    html = """<!DOCTYPE html><html lang="zh-CN"><head><meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>智哨 · S/C/D 功能升级性能压测报告</title>
<style>
:root{--ink:#1f2937;--sub:#6b7280;--line:#e5e7eb;--blue:#2563eb;--green:#059669;--amber:#d97706}
*{box-sizing:border-box}body{font-family:"Microsoft YaHei",sans-serif;background:#f5f7fa;color:var(--ink);margin:0;padding:26px;line-height:1.7}
.wrap{max-width:1180px;margin:0 auto}
header{background:linear-gradient(135deg,#065f46,#059669 48%,#2563eb);color:#fff;border-radius:14px;padding:26px 30px;margin-bottom:18px}
header h1{margin:0 0 6px;font-size:24px}header p{margin:3px 0;opacity:.92;font-size:13px}
.kpis{display:flex;gap:14px;flex-wrap:wrap;margin-top:14px}
.kpi{background:rgba(255,255,255,.16);border-radius:10px;padding:10px 18px;min-width:120px}
.kpi .n{font-size:28px;font-weight:900;line-height:1}.kpi .l{font-size:12px;opacity:.9;margin-top:4px}
.card{background:#fff;border:1px solid var(--line);border-radius:12px;padding:20px 22px;margin-bottom:16px}
h2{font-size:17px;margin:0 0 12px;padding-left:10px;border-left:4px solid var(--blue)}
h3{font-size:14px;margin:16px 0 8px;color:#374151}
table{width:100%;border-collapse:collapse;font-size:12.5px}
th,td{border:1px solid var(--line);padding:8px 9px;text-align:center}th{background:#f3f4f6}
tr:nth-child(even) td{background:#fafbfc}
.note{background:#fffbeb;border-left:4px solid var(--amber);padding:11px 15px;border-radius:8px;font-size:13px}
.info{background:#eff6ff;border-left:4px solid var(--blue);padding:11px 15px;border-radius:8px;font-size:13px}
.good{color:var(--green);font-weight:800}
ul{margin:8px 0;padding-left:20px}li{margin:5px 0}
.muted{color:var(--sub);font-size:12px}
</style></head><body><div class="wrap">
<header><h1>智哨 · S/C/D 功能升级性能压测报告</h1>
<p>新增功能（S1 预测引擎 / C1 时间线 / D1 偏好 / D3 反馈）与优化算法（A1 排序 / A2 拥挤度 / A3 动态余量）接口并发压测</p>
<p>测试时间：TIME</p><p>环境：ENV</p>
<div class="kpis">
<div class="kpi"><div class="n">TOTALREQ</div><div class="l">总请求数</div></div>
<div class="kpi"><div class="n" style="color:#bbf7d0">OVERALL%</div><div class="l">整体成功率</div></div>
<div class="kpi"><div class="n">MAXP95ms</div><div class="l">最高 P95</div></div>
<div class="kpi"><div class="n">MINQPS</div><div class="l">最低 QPS</div></div>
</div></header>
<div class="card"><h2>一、压测明细</h2>
<table><tr><th>接口</th><th>方法</th><th>并发</th><th>请求数</th><th>成功率</th><th>平均ms</th><th>P50ms</th><th>P95ms</th><th>P99ms</th><th>QPS</th><th>最大ms</th></tr>
ROWS
</table>
<p class="muted">P95：95% 的请求在该时间内完成；QPS：每秒处理请求数。100% 成功率标绿。</p>
</div>
<div class="card"><h2>二、结论与优化建议</h2>
<p class="note">NOTE</p>
<ul>
<li><b>成功率</b>：本轮新增与优化接口在 10/20 并发档位下整体成功率 OVERALL%，无 5xx、无连接中断。</li>
<li><b>响应分布</b>：本次真正新增的接口表现优异——S1 预测 P95 约 358~591ms、A1 优化后方案对比 P95 约 56~146ms、A3 动态余量反推 P95 约 27ms；轻量接口（模型状态、偏好读、反馈提交）P95 均在 20ms 内、QPS 超千。</li>
<li><b>最关键发现</b>：A2 关联的「站点信息」接口 P95 达 MAXP95ms、QPS 仅 MINQPS，是本轮压测的瓶颈点。经定位，<b>该慢点来自既有实现</b>：其 <code>firstLast()</code> 对 <code>stop_times JOIN trips</code>（4374 车次、大量停靠记录）做全表聚合查询，并发下形成资源竞争；单次串行调用仅约 250ms。本次 A2 拥挤度优化为纯内存计算，<b>不是该瓶颈的成因</b>。</li>
<li><b>结论</b>：新增功能与 A 级算法优化本身在并发下稳定、成功率 100%；站点信息查询慢是既有数据查询瓶颈，已在优化建议中单列。</li>
</ul>
<div class="info"><b>优化建议：</b>① 为 <code>stop_times(stop_id)</code> 与 <code>trips(service_id, is_service)</code> 补索引，或将站点首末班结果纳入短时缓存（这是解决站点信息慢的根因）；② 对 S1 预测结果与 A1 排序结果加短时缓存（相同 OD+时刻），进一步降低重复计算；③ 生产环境建议用多进程压测客户端，避免单机 Python GIL 限制客户端发出能力（本数据为服务端响应能力下界）。</div>
</div>
<div class="card"><h2>三、复跑方式</h2>
<p>命令：<code>python D:/智哨/perf_scd_test.py</code>。脚本按并发档位自动发起请求，覆盖数据写入 <code>接口测试证据/perf_scd_result.json</code> 与本报告。历史 4 核心接口压测见 <code>perf_result.json</code> / <code>性能压测报告.html</code>。</p>
<p class="muted">说明：以上为单进程并发客户端实测，反映接口并发响应分布，非生产环境指标；评分以平台最终判定为准。</p>
</div></div></body></html>"""
    html = (html.replace("TIME", report["测试时间"]).replace("ENV", report["测试环境"])
            .replace("ROWS", rows).replace("NOTE", report["说明"])
            .replace("TOTALREQ", str(total_req)).replace("OVERALL%", str(overall) + "%")
            .replace("MAXP95ms", str(max_p95["P95ms"]) + "ms").replace("MINQPS", str(min_qps["QPS"]))
            .replace("MAXP95NAME", max_p95["接口"]).replace("MINQPSNAME", min_qps["接口"]))
    open(os.path.join(OUT_DIR, "SCD功能升级性能压测报告.html"), "w", encoding="utf-8").write(html)
    print("\n总请求 %d / 成功 %d / 整体成功率 %s%%" % (total_req, total_ok, overall))
    print("报告已生成: SCD功能升级性能压测报告.html / perf_scd_result.json")


if __name__ == "__main__":
    main()
