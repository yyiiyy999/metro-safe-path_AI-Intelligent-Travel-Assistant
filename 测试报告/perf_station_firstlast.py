# -*- coding: utf-8 -*-
"""站点首末班查询性能专项压测（索引 + 5 分钟缓存优化后）
用法: python perf_station_firstlast.py → perf_station_firstlast.json
"""
import concurrent.futures, json, time, datetime, urllib.request, urllib.error, urllib.parse

BASE = "http://127.0.0.1:3000"
PATH = "/api/station/info"
PARAMS = {"name": "省体育馆", "date": datetime.date.today().isoformat(), "calendar": "WKD"}
URL = BASE + PATH + "?" + urllib.parse.urlencode(PARAMS)
LEVELS = [(10, 60), (20, 60)]


def one():
    t0 = time.perf_counter()
    try:
        with urllib.request.urlopen(URL, timeout=30) as r:
            code = r.status
            r.read()
    except urllib.error.HTTPError as e:
        code = e.code
        e.read()
    except Exception:
        code = 0
    return time.perf_counter() - t0, code


def run(workers, total):
    t0 = time.perf_counter()
    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as ex:
        results = list(ex.map(lambda _: one(), range(total)))
    wall = time.perf_counter() - t0
    lat = sorted(x[0] for x in results)
    ok = sum(1 for _, c in results if c == 200)
    return {
        "concurrency": workers, "requests": total, "success": ok,
        "successRate": round(ok / total, 4),
        "wallSec": round(wall, 3),
        "qps": round(total / wall, 1),
        "avgMs": round(sum(lat) / len(lat) * 1000, 1),
        "p95Ms": round(lat[int(len(lat) * 0.95) - 1] * 1000, 1),
        "maxMs": round(lat[-1] * 1000, 1),
    }


def main():
    cold = one()
    out = {
        "runAt": datetime.datetime.now().isoformat(timespec="seconds"),
        "endpoint": PATH, "params": PARAMS,
        "coldCallMs": round(cold[0] * 1000, 1), "coldCallHttp": cold[1],
        "levels": [run(w, n) for w, n in LEVELS],
    }
    with open("D:/智哨/perf_station_firstlast.json", "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=2)
    print(json.dumps(out, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
