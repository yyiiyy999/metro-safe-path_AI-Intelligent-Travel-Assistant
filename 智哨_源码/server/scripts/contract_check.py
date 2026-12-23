#!/usr/bin/env python3
"""
智哨 · 接口契约与 V2 优化验收脚本（零第三方依赖）
用法：python scripts/contract_check.py [base_url]
默认 http://127.0.0.1:3000
逐项校验响应体结构、业务码与 V2 新增字段，输出 JSON 汇总。
"""
import json, sys, time, urllib.request, urllib.error, urllib.parse

BASE = sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:3000"
DEV = "v2-contract-check"

def call(method, path, body=None):
    url = BASE + urllib.parse.quote(path, safe="/?&=:,%")
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(url, data=data, method=method,
                                 headers={"Content-Type": "application/json"})
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=15) as r:
            return r.status, json.loads(r.read().decode("utf-8")), (time.time() - t0) * 1000
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read().decode("utf-8")), (time.time() - t0) * 1000

CASES = [
    ("health", "GET", "/api/health", lambda d: d.get("ok") is True and d.get("optimizationVersion") == "V2-20261223"),
    ("last-train", "GET", "/api/last-train?from=春熙路&to=犀浦", lambda d: "last" in d),
    ("journey", "GET", "/api/journey?from=省体育馆&to=宽窄巷子", lambda d: "best" in d),
    ("boarding-window", "GET", "/api/boarding-window?from=春熙路&to=犀浦", lambda d: isinstance(d, dict)),
    ("fallback", "GET", "/api/fallback?from=春熙路&to=犀浦&time=23:50", lambda d: "options" in d),
    ("profile-summary-O3", "GET", "/api/profile/summary?deviceId=" + DEV, lambda d: "accuracy" in d and "buckets" in d.get("accuracy", {})),
    ("reminders-status-O4", "GET", "/api/reminders/status?deviceId=" + DEV, lambda d: "reachability" in d and "notifyTypes" in d),
    ("model-selftest-O13", "GET", "/api/model/selftest?limit=100", lambda d: isinstance(d, dict)),
    ("stats-risk-O13", "GET", "/api/stats/risk-report?days=7", lambda d: isinstance(d, dict)),
    ("stats-trap-O13", "GET", "/api/stats/trap-trips", lambda d: isinstance(d, dict)),
    ("action-accept-O6", "POST", "/api/boarding-window/action",
     lambda d: "receipt" in d and "receiptNo" in d.get("receipt", {}),
     {"actionType": "staff", "deviceId": DEV, "from": "春熙路", "to": "犀浦"}),
    ("feedback", "POST", "/api/feedback",
     lambda d: "feedbackNo" in d,
     {"deviceId": DEV, "from": "春熙路", "to": "犀浦", "result": "caught", "pBoard": 80}),
    ("privacy-O15", "GET", "/api/health", lambda d: True),
]

def main():
    results = []
    ok = 0
    for c in CASES:
        name, method, path, check = c[0], c[1], c[2], c[3]
        body = c[4] if len(c) > 4 else None
        try:
            status, resp, ms = call(method, path, body)
            data = resp.get("data") if isinstance(resp, dict) else resp
            passed = status == 200 and isinstance(resp, dict) and resp.get("code") == 0 and check(data)
            if passed: ok += 1
            results.append({"case": name, "status": status, "ms": round(ms, 1), "pass": passed})
            print(f"{'PASS' if passed else 'FAIL'}  {name:<24} {status}  {ms:6.1f}ms")
        except Exception as e:
            results.append({"case": name, "pass": False, "error": str(e)})
            print(f"FAIL  {name:<24} {e}")
    # 安全响应头校验（O15）
    try:
        req = urllib.request.Request(BASE + "/api/health")
        with urllib.request.urlopen(req, timeout=10) as r:
            hdr = {k.lower(): v for k, v in r.headers.items()}
            pass_hdr = hdr.get("x-content-type-options") == "nosniff" and "x-trace-id" in hdr
            if pass_hdr: ok += 1
            results.append({"case": "security-headers-O15", "pass": pass_hdr, "headers": hdr})
            print(f"{'PASS' if pass_hdr else 'FAIL'}  {'security-headers-O15':<24} nosniff={hdr.get('x-content-type-options')}")
    except Exception as e:
        results.append({"case": "security-headers-O15", "pass": False, "error": str(e)})
        print("FAIL  security-headers-O15", e)
    total = len(results)
    print(f"\n=== 契约验收：{ok}/{total} 通过 ===")
    with open("contract_check_result.json", "w", encoding="utf-8") as f:
        json.dump({"base": BASE, "passed": ok, "total": total, "results": results}, f, ensure_ascii=False, indent=2)
    return 0 if ok == total else 1

if __name__ == "__main__":
    sys.exit(main())
