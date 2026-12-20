"""MCP stdio 冒烟测试：起进程 → initialize → tools/list → tools/call。
服务默认跑 Streamable HTTP，所以这里显式传 stdio 参数走管道。
Windows 上 select 不支持 pipe，所以用读线程 + 队列做带超时的读取。
用法：python test_client.py
"""
import json
import queue
import subprocess
import sys
import threading
import time

JAR = "target/mcp-http-server.jar"
CMD = ["java", "-Dfile.encoding=UTF-8", "-jar", JAR, "stdio"]

p = subprocess.Popen(
    CMD,
    stdin=subprocess.PIPE,
    stdout=subprocess.PIPE,
    stderr=subprocess.PIPE,
)
q: queue.Queue = queue.Queue()


def _reader():
    for raw in p.stdout:
        q.put(raw.decode("utf-8", "replace").rstrip("\r\n"))


threading.Thread(target=_reader, daemon=True).start()


def send(obj):
    line = json.dumps(obj, ensure_ascii=False)
    print(f"  >> {line}")
    p.stdin.write((line + "\n").encode("utf-8"))
    p.stdin.flush()


def recv(timeout=20.0):
    try:
        return q.get(timeout=timeout)
    except queue.Empty:
        return "<超时：服务端没有回这一条>"


def call(title, obj, timeout=20.0):
    print(f"\n[{title}]")
    send(obj)
    out = recv(timeout)
    print(f"  << {out}")
    try:
        return json.loads(out)
    except Exception:
        return None


ok = 0
fail = 0


def check(name, cond, detail=""):
    global ok, fail
    if cond:
        ok += 1
        print(f"  [PASS] {name}")
    else:
        fail += 1
        print(f"  [FAIL] {name} {detail}")


r = call("1 initialize", {
    "jsonrpc": "2.0", "id": 1, "method": "initialize",
    "params": {
        "protocolVersion": "2025-06-18",
        "capabilities": {},
        "clientInfo": {"name": "probe", "version": "1.0"},
    },
})
check("initialize 有 result", bool(r and "result" in r), r)
if r and "result" in r:
    info = r["result"].get("serverInfo", {})
    print(f"   serverInfo={info}  protocolVersion={r['result'].get('protocolVersion')}")

send({"jsonrpc": "2.0", "method": "notifications/initialized"})

r = call("2 tools/list", {"jsonrpc": "2.0", "id": 2, "method": "tools/list"})
names = []
if r and "result" in r:
    names = [t["name"] for t in r["result"].get("tools", [])]
    print(f"   工具: {names}")
    for t in r["result"].get("tools", []):
        print(f"     - {t['name']}: {t.get('description','')}")
check("tools/list 返回 3 个工具", sorted(names) == ["add", "echo", "now"], names)

r = call("3 tools/call echo（中文）", {
    "jsonrpc": "2.0", "id": 3, "method": "tools/call",
    "params": {"name": "echo", "arguments": {"text": "你好，MCP！"}},
})
if r and "result" in r:
    txt = r["result"]["content"][0]["text"]
    check("echo 原样回显且中文未乱码", txt == "你好，MCP！", repr(txt))

r = call("4 tools/call add 3+4", {
    "jsonrpc": "2.0", "id": 4, "method": "tools/call",
    "params": {"name": "add", "arguments": {"a": 3, "b": 4}},
})
if r and "result" in r:
    txt = r["result"]["content"][0]["text"]
    check("add 3+4 = 7", txt == "7", txt)

r = call("5 tools/call add 非法参数", {
    "jsonrpc": "2.0", "id": 5, "method": "tools/call",
    "params": {"name": "add", "arguments": {"a": "x", "b": 4}},
})
if r and "result" in r:
    is_err = r["result"].get("isError")
    txt = r["result"]["content"][0]["text"]
    # SDK 默认在 handler 之前做 JSON Schema 校验，所以这里是 SDK 的文案而不是 handler 的
    check("非法参数被拦下（isError + 说明）", is_err is True and "valid" in txt.lower(), r["result"])

r = call("6 tools/call now", {
    "jsonrpc": "2.0", "id": 6, "method": "tools/call",
    "params": {"name": "now", "arguments": {}},
})
if r and "result" in r:
    txt = r["result"]["content"][0]["text"]
    check("now 返回形如 yyyy-MM-dd HH:mm:ss", len(txt) == 19 and txt[4] == "-", txt)

print("\n[stderr]")
time.sleep(0.3)
p.kill()
try:
    err = p.stderr.read().decode("utf-8", "replace").strip()
    print("  " + (err.replace("\n", "\n  ") if err else "(空)"))
except Exception:
    pass

print(f"\n结果: {ok} 通过, {fail} 失败")
sys.exit(0 if fail == 0 else 1)
