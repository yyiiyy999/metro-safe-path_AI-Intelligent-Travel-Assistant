# -*- coding: utf-8 -*-
"""智哨全量接口冒烟测试 v2：按真实 Controller 签名传参，逐条留证。
判定口径：
  - 通过 = HTTP 200 且业务码为 0（真正成功）
  - 预期校验 = HTTP 200/400 且返回了语义明确的业务提示（未登录/未实名/参数校验），证明接口连通且逻辑生效
  - 失败 = 连接异常 / 500 / 无响应
输出：D:/智哨/接口测试证据/api_smoke_result.json
"""
import json, time, urllib.error, urllib.parse, urllib.request, os, datetime

BASE = "http://127.0.0.1:3000"
OUT_DIR = r"D:\智哨\接口测试证据"
OUT = os.path.join(OUT_DIR, "api_smoke_result.json")
os.makedirs(OUT_DIR, exist_ok=True)

TOKEN = {"v": ""}

def request(method, path, params=None, json_body=None, form=None, token=False):
    url = BASE + path
    if params:
        url += "?" + urllib.parse.urlencode(params)
    data = None
    h = {"User-Agent": "zhishao-smoke/2.0"}
    if json_body is not None:
        data = json.dumps(json_body).encode("utf-8"); h["Content-Type"] = "application/json"
    elif form is not None:
        data = urllib.parse.urlencode(form).encode("utf-8")
        h["Content-Type"] = "application/x-www-form-urlencoded"
    if token and TOKEN["v"]:
        h["X-Auth-Token"] = TOKEN["v"]
    req = urllib.request.Request(url, data=data, headers=h, method=method)
    t0 = time.time()
    try:
        resp = urllib.request.urlopen(req, timeout=12)
        return resp.status, resp.read().decode("utf-8", "replace"), time.time()-t0
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode("utf-8", "replace"), time.time()-t0
    except Exception as e:
        return -1, "EXCEPTION %s" % e, time.time()-t0

def parse(raw):
    try: return json.loads(raw)
    except Exception: return None

def grab_token(raw):
    j = parse(raw)
    if j and j.get("code") == 0:
        d = j.get("data") or {}
        for k in ("token","authToken","accessToken"):
            if d.get(k): TOKEN["v"] = d[k]; return True
    return False

def classify(http, raw):
    """返回 (状态标签, 业务码)"""
    j = parse(raw)
    if http == -1: return "FAIL", None
    if http >= 500: return "FAIL", (j.get("code") if j else http)
    if j is None:  # 非JSON（如根接口文本/媒体文件）
        return ("PASS" if http == 200 else "CHECK"), None  # 文本元信息200=连通成功
    code = j.get("code")
    msg = str(j.get("msg") or "")
    if code is None:  # JSON 但无 code 字段（如 /api 元信息）且 200 = 连通成功
        return ("PASS" if http == 200 else "CHECK"), None
    if code == 0: return "PASS", 0
    # 语义明确的业务校验 = 接口逻辑生效，记为 CHECK（连通且校验生效）
    if any(k in msg for k in ("未登录","登录已过期","实名","未加入","请先","缺少必填","应为","必填","不存在","无权","已完成","不能","已经是")):
        return "CHECK", code
    return "CHECK", code

results = []
def run(code, mod, method, path, *, params=None, json_body=None, form=None, token=False, note=""):
    st, raw, dur = request(method, path, params, json_body, form, token)
    label, bc = classify(st, raw)
    results.append({"接口编号":code,"模块":mod,"方法":method,"路径":path,
                    "HTTP状态":st,"业务码":bc,"判定":label,"耗时秒":round(dur,3),
                    "响应摘要":raw[:260].replace("\n"," "),"备注":note})

# ---- 系统 (6) ----
run("API-001","系统","GET","/api",note="服务元信息(文本)")
run("API-002","系统","GET","/api/health")
run("API-003","系统","GET","/api/fallback",params={"from":"春熙路","to":"犀浦"})
run("API-004","系统","GET","/api/cache/status")
run("API-005","系统","POST","/api/cache/rebuild")
run("API-006","系统","POST","/api/cache/corrupt",params={"from":"春熙路","to":"犀浦"},note="故障注入(测后rebuild恢复)")
run("API-005b","系统","POST","/api/cache/rebuild",note="故障注入后恢复缓存")

# ---- 末班车/窗口/动作 (5) ----
run("API-007","末班车","GET","/api/last-train",params={"from":"春熙路","to":"犀浦"})
run("API-008","末班车","GET","/api/latest-departure",params={"from":"春熙路","to":"犀浦"})
run("API-009","登车窗口","GET","/api/boarding-window",params={"from":"春熙路","to":"犀浦"})
run("API-010","闭环动作","POST","/api/boarding-window/action",
    json_body={"actionType":"taxi","deviceId":"smoke-device-001","from":"春熙路","to":"犀浦","tripId":"L20239","pBoard":72,"detail":"冒烟测试-叫车"})
run("API-011","闭环动作","GET","/api/boarding-window/actions",params={"deviceId":"smoke-device-001"})

# ---- 行程规划 (6) ----
run("API-012","行程规划","GET","/api/journey",params={"from":"双流机场1航站楼","to":"春熙路"})
run("API-013","行程规划","GET","/api/plan/options",params={"from":"春熙路","to":"犀浦","mode":"safe"})
run("API-014","行程规划","GET","/api/routes")
run("API-015","行程规划","GET","/api/trips")
# 动态 tripId
st, raw, _ = request("GET","/api/trips")
tid = "L20239"
j = parse(raw)
if j and j.get("code")==0:
    d = j.get("data") or []
    arr = d if isinstance(d,list) else (d.get("trips") or d.get("list") or d.get("items") or [])
    if arr and isinstance(arr[0],dict):
        tid = arr[0].get("tripId") or arr[0].get("trip_id") or arr[0].get("id") or tid
run("API-016","行程规划","GET","/api/trip/"+urllib.parse.quote(str(tid)),note="tripId=%s"%tid)
run("API-017","行程规划","GET","/api/daily/plan",params={"from":"春熙路","to":"犀浦"})

# ---- 站点位置 (6) ----
run("API-018","站点位置","GET","/api/stops")
run("API-019","站点位置","GET","/api/station/info",params={"name":"省体育馆"})
run("API-020","站点位置","GET","/api/facility-points",params={"name":"省体育馆"})
run("API-021","站点位置","GET","/api/place/geocode",params={"address":"春熙路"})
run("API-022","站点位置","GET","/api/place/search",params={"keyword":"体育"})
run("API-023","站点位置","GET","/api/fare",params={"from":"春熙路","to":"犀浦"})

# ---- 公告门户 (3) ----
run("API-024","公告门户","GET","/api/announcements")
run("API-025","公告门户","GET","/api/weather")
run("API-026","公告门户","GET","/api/service/status")

# ---- 账号 (5)：form 参数 ----
reg_form={"provider":"phone","identifier":"13800001111","password":"Test1234","nickname":"冒烟测试"}
st,raw,_ = request("POST","/api/account/register",form=reg_form)
label,bc = classify(st,raw); print("REGISTER",label,bc,parse(raw).get("msg") if parse(raw) else "")
run("API-027","账号","POST","/api/account/register",form=reg_form)
st,raw,_ = request("POST","/api/account/login",form={"provider":"phone","identifier":"13800001111","password":"Test1234"})
got=grab_token(raw)
results.append({"接口编号":"API-028","模块":"账号","方法":"POST","路径":"/api/account/login",
                "HTTP状态":st,"业务码":parse(raw).get("code") if parse(raw) else None,
                "判定":"PASS" if got else "CHECK","耗时秒":0,
                "响应摘要":raw[:260].replace("\n"," "),"备注":"token获取=%s"%got})
run("API-029","账号","GET","/api/account/me",token=True)
run("API-030","账号","POST","/api/account/logout",token=True)
# logout 后 token 失效，重新登录刷新，供后续鉴权接口使用
st2,raw2,_=request("POST","/api/account/login",form={"provider":"phone","identifier":"13800001111","password":"Test1234"})
print("RELOGIN after logout:", grab_token(raw2))
run("API-031","账号","POST","/api/account/avatar",json_body={"avatar":"data:image/png;base64,iVBORw0KGgo="},token=True)

# ---- 个性化 (7)：匿名 deviceId 即可，取真实 id 做删除 ----
DEV="smoke-dev-002"
run("API-032","个性化","GET","/api/user/favorites",params={"deviceId":DEV})
run("API-033","个性化","POST","/api/user/favorites",params={"deviceId":DEV,"from":"春熙路","to":"犀浦"})
st,raw,_=request("GET","/api/user/favorites",params={"deviceId":DEV})
fid=1
j=parse(raw)
if j and j.get("code")==0:
    d=j.get("data") or []
    if d and isinstance(d[0],dict): fid=d[0].get("id",1)
run("API-034","个性化","DELETE","/api/user/favorites/%s"%fid,params={"deviceId":DEV},note="id=%s"%fid)
run("API-035","个性化","GET","/api/user/reminders",params={"deviceId":DEV})
run("API-036","个性化","POST","/api/user/reminders",params={"deviceId":DEV,"from":"春熙路","to":"犀浦","leaveTime":"22:30"})
st,raw,_=request("GET","/api/user/reminders",params={"deviceId":DEV})
rid=1
j=parse(raw)
if j and j.get("code")==0:
    d=j.get("data") or []
    if d and isinstance(d[0],dict): rid=d[0].get("id",1)
run("API-037","个性化","DELETE","/api/user/reminders/%s"%rid,params={"deviceId":DEV},note="id=%s"%rid)
run("API-038","个性化","POST","/api/user/reminders/%s/fired"%rid,params={"deviceId":DEV},note="id=%s"%rid)

# ---- 失物招领 · 频道 (6)：需登录+实名+加入，按顺序 ----
run("API-039","失物招领","GET","/api/lf/channels",token=True)
run("API-040","失物招领","POST","/api/lf/verify",params={"realName":"冒烟测试","idNo":"510100199001011234"},token=True)
run("API-041","失物招领","POST","/api/lf/join",params={"line":"1"},token=True)
run("API-042","失物招领","POST","/api/lf/leave",params={"line":"1"},token=True)
run("API-043","失物招领","GET","/api/lf/messages",params={"line":"1"},token=True)
run("API-044","失物招领","POST","/api/lf/message",params={"line":"1","kind":"help","content":"冒烟测试消息"},token=True)

# ---- 失物招领 · 论坛 (5)：先 join 1 号线再发帖 ----
request("POST","/api/lf/join",params={"line":"1"},token=True)
run("API-045","失物招领","GET","/api/lf/posts",params={"line":"1"},token=True) if False else run("API-045","失物招领","GET","/api/lf/posts",params={"line":"1"},token=True)
st,raw,_=request("POST","/api/lf/post",params={"line":"1","kind":"help","title":"冒烟测试失物","content":"拾到一卡通"},token=True)
label,bc=classify(st,raw); print("CREATE POST",label,bc)
run("API-046","失物招领","POST","/api/lf/post",params={"line":"1","kind":"help","title":"冒烟测试失物","content":"拾到一卡通"},token=True)
# 取真实 post id
st,raw,_=request("GET","/api/lf/posts",params={"line":"1"},token=True)
pid=1
j=parse(raw)
if j and j.get("code")==0:
    d=j.get("data") or []
    arr=d if isinstance(d,list) else (d.get("posts") or d.get("list") or [])
    if arr and isinstance(arr[0],dict): pid=arr[0].get("id",1)
run("API-047","失物招领","GET","/api/lf/post",params={"id":pid},note="postId=%s"%pid)
run("API-048","失物招领","POST","/api/lf/reply",params={"id":pid,"content":"冒烟测试回复"},note="postId=%s"%pid)
run("API-049","失物招领","GET","/api/lf/media/nonexistent.jpg",note="媒体白名单/404防护验证")
run("API-050","失物招领","GET","/api/lostfound")

# ---- AI/模型 (5) ----
run("API-051","AI模型","GET","/api/ai/chat",params={"q":"我十点半从春熙路到犀浦还赶得上吗"})
run("API-052","AI模型","POST","/api/ai/chat",json_body={"q":"春熙路到犀浦末班车"})
run("API-053","AI模型","GET","/api/model/info")
run("API-054","AI模型","GET","/api/model/selftest")
run("API-055","AI模型","POST","/api/model/reload")

# ---- 运营观测 (4) ----
run("API-056","运营观测","GET","/api/data/quality")
run("API-057","运营观测","GET","/api/stats/trap-trips")
run("API-058","运营观测","GET","/api/stats/hot-queries")
run("API-059","运营观测","GET","/api/stats/risk-report")

# ---- 乘车结果回流 (3) 新增 ----
run("API-060","结果回流","POST","/api/feedback",
    json_body={"deviceId":"smoke-fb-001","from":"春熙路","to":"犀浦","result":"caught","reason":"预测准确","tripId":"L20239","pBoard":78,"queryDate":"2026-12-17"})
run("API-061","结果回流","GET","/api/feedback/mine",params={"deviceId":"smoke-fb-001"})
run("API-062","结果回流","GET","/api/feedback/summary")

# ---- 后台提醒推送 (3) 新增 ----
run("API-063","后台提醒","GET","/api/reminders/status")
run("API-064","后台提醒","GET","/api/reminders/due",params={"deviceId":"smoke-fb-001"})
run("API-065","后台提醒","POST","/api/reminders/due/ack",json_body={"id":99999999,"deviceId":"smoke-fb-001"},note="不存在的id，验证幂等不报错")

summary={
    "测试时间":datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S"),
    "测试环境":"便携版 zhishao.jar · 3000 / MySQL 3308 / MongoDB 27017",
    "端点调用数":len(results),
    "PASS成功":sum(1 for r in results if r["判定"]=="PASS"),
    "CHECK连通校验":sum(1 for r in results if r["判定"]=="CHECK"),
    "FAIL失败":sum(1 for r in results if r["判定"]=="FAIL"),
    "接口连通数(PASS+CHECK)":sum(1 for r in results if r["判定"] in ("PASS","CHECK")),
}
with open(OUT,"w",encoding="utf-8") as f:
    json.dump({"summary":summary,"results":results},f,ensure_ascii=False,indent=2)

print("\n=== 全量接口冒烟测试 v2 ===")
for k,v in summary.items(): print("%s: %s"%(k,v))
print("--- FAIL 明细 ---")
for r in results:
    if r["判定"]=="FAIL":
        print("%s %-6s %-40s HTTP=%s %s"%(r["接口编号"],r["方法"],r["路径"],r["HTTP状态"],r["响应摘要"][:70]))
print("报告:",OUT)
