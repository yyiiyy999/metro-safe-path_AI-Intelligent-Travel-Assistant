# -*- coding: utf-8 -*-
"""
用成都地铁官方接口数据补全 schedule.json 缺失的线路首末班。

官方源：https://www.chengdurail.com/op/station-time （每站 startTime/endTime）
缺失线：l2 / l7 / l17 / l18 / l19 / s3（原 schedule.json 只覆盖 11 条 real 线）

输出：schedule_full.json（原 11 线原样保留 + 6 线按官方首末班补齐），
      格式与 schedule.json 完全一致，可直接被 metro_data.py 消费。

分钟换算：HH:MM -> h*60+m；跨天（官方 endTime 如 00:20）按 +1440 处理，
与本项目的 0-1500 分钟口径一致。
"""
import io
import json
import os
import re

BASE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC_DIR = os.path.join(BASE, "data", "source")
SCHEDULE = os.path.join(SRC_DIR, "schedule.json")
OFFICIAL = os.path.join(SRC_DIR, "official_station_time.json")
OUTPUT = os.path.join(SRC_DIR, "schedule_full.json")

# 官方线名 -> 本项目 line id
LINE_MAP = {
    "2号线": "l2",
    "7号线": "l7",
    "17号线": "l17",
    "18号线": "l18",
    "19号线": "l19",
    "S3（资阳）线": "s3",
}

# 官方站名 -> 本项目 stations.json 站名（去掉"出闸换乘/仅换乘"等后缀差异）
NAME_FIX = {
    "天府站(仅换乘)": "天府站",
    "双流机场2航站楼东（出闸换乘）": "双流机场2航站楼东",
}
# 官方新增、但本项目 stations.json 尚无拓扑的站 -> 直接剔除，保证站序对齐
DROP_NAMES = {"龙泉驿火车站（出闸换乘）", "龙泉驿火车站"}


def norm_name(name):
    if not name:
        return name
    return NAME_FIX.get(name, name)


def to_min(hhmm, is_end=False):
    """HH:MM -> 分钟；跨天末班(00:xx~04:xx)按 +1440。"""
    if not hhmm or not re.match(r"^\d{1,2}:\d{2}$", hhmm):
        return None
    h, m = [int(x) for x in hhmm.split(":")]
    val = h * 60 + m
    # 官方末班 00:00-04:59 视为次日跨天
    if is_end and h < 5:
        val += 1440
    return val


def main():
    sch = json.load(io.open(SCHEDULE, encoding="utf-8"))
    off = json.load(io.open(OFFICIAL, encoding="utf-8"))
    official_lines = {l["lineName"]: l for l in off["data"]}

    added = []
    for name, lid in LINE_MAP.items():
        ol = official_lines.get(name)
        if not ol:
            print("!! 官方无此线:", name)
            continue
        directions = {}
        for sub in ol.get("subLine", []):
            desc = sub.get("description", "")       # 如 "犀浦-龙泉驿"
            stations = sub.get("stationList", [])
            if not desc or not stations:
                continue
            term = norm_name(desc.split("-")[-1])   # 终点站名 -> 方向 key
            first = to_min(stations[0].get("startTime"), is_end=False)
            last = to_min(stations[0].get("endTime"), is_end=True)
            stops = []
            for st in stations:
                sn = norm_name(st.get("stationName") or st.get("stationNameZh"))
                if sn in DROP_NAMES:
                    continue  # 剔除原型拓扑中不存在的站，保持站序一致
                sf = to_min(st.get("startTime"), is_end=False)
                se = to_min(st.get("endTime"), is_end=True)
                stops.append([sn, sf, se])
            # 终点站的 first/last 置 null（与既有线格式一致：终点无继续方向时刻）
            if stops:
                stops[-1][1] = None
                stops[-1][2] = None
            directions[term] = {"first": first, "last": last, "stops": stops}
        if directions:
            sch[lid] = directions
            added.append((lid, name, len(directions)))

    with io.open(OUTPUT, "w", encoding="utf-8", newline="\n") as f:
        json.dump(sch, f, ensure_ascii=False, indent=1)

    note = ("成都地铁首末班车时刻表。原 11 线来自本地宝2026.06 OCR；"
            "l2/l7/l17/l18/l19/s3 由成都轨道集团官方接口 station-time 补全（2026.11）。"
            "格式：每线每方向[终点站名] = {first, last, stops:[[站名,首班分钟,末班分钟]...]}；"
            "分钟0-1500(跨天+1440)；null=无此方向时刻。")
    sch["note"] = note
    with io.open(OUTPUT, "w", encoding="utf-8", newline="\n") as f:
        json.dump(sch, f, ensure_ascii=False, indent=1)

    print("输出:", OUTPUT)
    print("补全线路:")
    for lid, name, n in added:
        print("  %-4s %-12s 方向数=%d" % (lid, name, n))


if __name__ == "__main__":
    main()
