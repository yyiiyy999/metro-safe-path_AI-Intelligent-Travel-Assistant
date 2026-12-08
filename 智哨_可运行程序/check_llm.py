# -*- coding: utf-8 -*-
"""
智哨 · 大模型配置自检
读取同目录 llm.env.cmd 的接口地址与模型名，用与后端完全相同的请求体做一次真实调用。

Key 的取值顺序：llm.env.cmd 里的值 → 系统环境变量 METRO_LLM_API_KEY → 现场输入（不落盘）
若服务商返回「模型不存在」，会自动探测几个常见模型名并报告哪个可用。

用法：双击「验证大模型配置.cmd」，或命令行 python check_llm.py
退出码：0 通过 / 1 未配置 / 2 调用失败
"""
import io
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
ENV = os.path.join(HERE, "llm.env.cmd")

# 与 LlmIntentModel.SYSTEM_PROMPT 保持一致，保证测的是同一条链路
SYSTEM_PROMPT = (
    "你是城市轨道交通出行问答的意图解析器。只做一件事：把用户提问解析为 JSON，"
    "字段为 kind(from/to/date/calendar/time/tripId)。"
    "kind 取值：LAST_TRAIN(末班车)、JOURNEY(换乘)、TRAP(坑人车次)、"
    "TRIP_DETAIL(车次明细)、RISK_REPORT(运营风险周报)、MODEL_INFO(模型指标)、HELP、UNKNOWN。"
    "date 用 yyyy-MM-dd；calendar 取 auto/weekday/weekend/holiday；"
    "time 用 HH:MM。不要输出任何解释文字，不要编造车次或时刻，不要判断是否可达。"
    "只输出 JSON。"
)
QUESTION = "我十点半从火车站那边想去大学城还赶得上不"

HINTS = {
    401: "key 无效或已失效。去服务商控制台重新复制（注意是「API Key」不是其他密钥）。",
    403: "key 有效但无权限：可能账号未开通该模型，或子账号被限制。",
    404: "接口地址不对，或该模型名不存在。endpoint 必须写到 /chat/completions 结尾。",
    429: "触发限流或额度用尽。",
}

# 模型名猜错时依次尝试（只在报错指向 model 时触发）
CANDIDATES = {
    "open.bigmodel.cn": ["glm-5.3", "glm-5.3-flash", "glm-4.6", "glm-4.5", "glm-4-flash"],
    "dashscope": ["qwen-plus", "qwen-turbo", "qwen-max"],
    "deepseek": ["deepseek-chat"],
}


def parse_env(path):
    text = io.open(path, encoding="gbk", errors="replace").read()
    out = {}
    for key in ("METRO_LLM_ENDPOINT", "METRO_LLM_MODEL", "METRO_LLM_API_KEY"):
        m = re.search(r'^\s*set\s+"%s=([^"]*)"' % key, text, re.M)
        out[key] = (m.group(1).strip() if m else "")
    return out


def call_api(ep, model, key, timeout=45):
    """返回 (True, dict) 或 (False, (status, message))"""
    body = {
        "model": model,
        "messages": [
            {"role": "system", "content": SYSTEM_PROMPT},
            {"role": "user", "content": QUESTION},
        ],
        "temperature": 0,
        "response_format": {"type": "json_object"},
    }
    req = urllib.request.Request(
        ep,
        data=json.dumps(body, ensure_ascii=False).encode("utf-8"),
        headers={"Content-Type": "application/json", "Authorization": "Bearer " + key},
    )
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        raw = opener.open(req, timeout=timeout).read().decode("utf-8", "replace")
        return True, json.loads(raw)
    except urllib.error.HTTPError as e:
        detail = e.read().decode("utf-8", "replace")
        try:
            detail = json.loads(detail).get("error", {}).get("message", detail)
        except Exception:
            pass
        return False, (e.code, str(detail))
    except Exception as e:
        return False, (0, "%s %s" % (type(e).__name__, str(e)[:120]))


def _has_console():
    """stdin 是否真的接在控制台上。

    不能用 sys.stdin.isatty()：本机实测发现 stdin 指向 NUL 设备时它仍返回 True，
    一旦据此进入掩码输入就会永久等待按键，被脚本/CI 调用时表现为假死。
    """
    if os.name != "nt":
        return sys.stdin.isatty()
    try:
        import ctypes
        k32 = ctypes.windll.kernel32
        handle = k32.GetStdHandle(-10)  # STD_INPUT_HANDLE
        mode = ctypes.c_uint()
        return bool(k32.GetConsoleMode(handle, ctypes.byref(mode)))
    except Exception:
        return False


def read_secret(prompt):
    """掩码读一行。非交互环境返回 None，绝不阻塞。"""
    if not _has_console():
        return None
    if os.name == "nt":
        try:
            import msvcrt
            sys.stdout.write(prompt)
            sys.stdout.flush()
            buf = []
            while True:
                ch = msvcrt.getwch()
                if ch in ("\r", "\n"):
                    break
                if ch == "\x03":
                    raise KeyboardInterrupt
                if ch == "\x08":
                    if buf:
                        buf.pop()
                        sys.stdout.write("\b \b")
                        sys.stdout.flush()
                elif ch in ("\x00", "\xe0"):
                    msvcrt.getwch()  # 吞掉方向键等双字节键的第二个字节
                else:
                    buf.append(ch)
                    sys.stdout.write("*")
                    sys.stdout.flush()
            sys.stdout.write("\n")
            return "".join(buf).strip()
        except Exception:
            pass  # 落到下面的 input
    try:
        return input(prompt).strip()
    except EOFError:
        return None


def main():
    print("=" * 58)
    print(" 智哨 · 大模型配置自检")
    print("=" * 58)

    env = parse_env(ENV) if os.path.exists(ENV) else {}
    ep = env.get("METRO_LLM_ENDPOINT", "")
    model = env.get("METRO_LLM_MODEL", "")
    key = env.get("METRO_LLM_API_KEY", "")

    src = "llm.env.cmd"
    if not key:
        key = (os.environ.get("METRO_LLM_API_KEY") or "").strip()
        src = "系统环境变量"
    if not key:
        got = read_secret("请粘贴 Key 后回车（不落盘，仅本次使用；直接回车放弃）\n  Key: ")
        if got is None:
            print("当前不是交互式窗口，无法现场输入 Key。")
            print("请在资源管理器中双击「验证大模型配置.cmd」，或先 setx METRO_LLM_API_KEY 你的key")
        else:
            key = got
        src = "现场输入"

    print("接口地址 : %s" % (ep or "(空)"))
    print("模型名称 : %s" % (model or "(空)"))
    print("API Key  : %s" % (("%s...%s（%d 位，来源：%s）" % (key[:8], key[-4:], len(key), src))
                             if key else "(未提供)"))
    print("-" * 58)

    if not ep:
        print("[X] 缺接口地址 METRO_LLM_ENDPOINT。")
        return 1
    if not model:
        print("[X] 缺模型名称 METRO_LLM_MODEL。留空会让请求体里 model 为 null，服务商必报 400。")
        print("    常见值：智谱 glm-5.3 / glm-4.5，通义 qwen-plus，DeepSeek deepseek-chat")
        return 1
    if not key:
        print("[!] 未提供 Key，大模型不会启用，系统仍可用规则解析（不报错）。")
        return 1

    t0 = time.time()
    ok, res = call_api(ep, model, key)
    cost = time.time() - t0

    if not ok:
        code, msg = res
        print("[X] 调用失败 HTTP %s（%.1fs）" % (code or "-", cost))
        print("    服务商原话：%s" % msg[:220])
        if code in HINTS:
            print("    判断：%s" % HINTS[code])

        low = msg.lower()
        suspect_model = code in (400, 404) and (
            "model" in low or "不存在" in msg or "invalid" in low)
        if suspect_model:
            host = next((h for h in CANDIDATES if h in ep), None)
            if host:
                print("-" * 58)
                print("    疑似模型名不对，正在探测 %s 的可用模型名..." % host)
                for cand in CANDIDATES[host]:
                    if cand == model:
                        continue
                    ok2, res2 = call_api(ep, cand, key, timeout=30)
                    if ok2:
                        print("    [命中] model = %s" % cand)
                        print("    请把 llm.env.cmd 第 2 项改成：set \"METRO_LLM_MODEL=%s\"" % cand)
                        model, ok, res = cand, True, res2
                        break
                    print("    [未通过] %-14s %s" % (cand, str(res2[1])[:70] if isinstance(res2, tuple) else ""))
        if not ok:
            return 2

    d = res
    try:
        content = d["choices"][0]["message"]["content"]
        parsed = json.loads(content)
    except Exception as e:
        print("[X] 接口通了（HTTP 200），但返回内容不是合法 JSON：%s" % e)
        print("    原始返回前 200 字：%s" % json.dumps(d, ensure_ascii=False)[:200])
        return 2

    print("[OK] 调用成功（HTTP 200，%.1fs，model=%s）" % (cost, model))
    usage = d.get("usage") or {}
    if usage:
        print("     消耗 token：输入 %s / 输出 %s" % (usage.get("prompt_tokens"),
                                                     usage.get("completion_tokens")))
    print("     模型返回意图：")
    for k in ("kind", "from", "to", "time", "date", "calendar"):
        if parsed.get(k) not in (None, "", "null"):
            print("       %-9s = %s" % (k, parsed.get(k)))
    print("-" * 58)
    print("结论：配置可用。双击「启动智哨.cmd」，看到下面这行即已接管：")
    print("      [LLM] 已启用 %s  @  %s" % (model, ep))
    print("调用后接口返回 engine = llm-intent-parser(%s)、engineDegraded = false" % model)
    return 0


if __name__ == "__main__":
    sys.exit(main())
