#!/usr/bin/env python3
"""
手机触摸板 · 集成测试
启动 dry-run 服务端, 用真实 WebSocket 客户端验证:
  1. HTTP 端点 (/, /status, /config, /connect, 静态资源)
  2. 配对码错误被拒绝 / 正确配对码通过
  3. move / button / scroll / key / text / ping 全部正确路由到鼠标后端
  4. 未鉴权时指令被拒绝

用法:  python test_client.py
"""
from __future__ import annotations

import base64
import json
import os
import socket
import struct
import subprocess
import sys
import tempfile
import time
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
SERVER = os.path.join(HERE, "server.py")
PORT = 8799
PIN = "1234"

passed = 0
failed = 0


def check(name: str, cond: bool, detail: str = "") -> None:
    global passed, failed
    if cond:
        passed += 1
        print(f"  [PASS] {name}")
    else:
        failed += 1
        print(f"  [FAIL] {name}  {detail}")


# ---------------- 最小 WebSocket 客户端 ----------------

class WSClient:
    def __init__(self, host: str, port: int, path: str = "/ws", timeout: float = 5.0):
        self.sock = socket.create_connection((host, port), timeout=timeout)
        self.sock.settimeout(timeout)
        key = base64.b64encode(os.urandom(16)).decode()
        req = (
            f"GET {path} HTTP/1.1\r\n"
            f"Host: {host}:{port}\r\n"
            "Upgrade: websocket\r\n"
            "Connection: Upgrade\r\n"
            f"Sec-WebSocket-Key: {key}\r\n"
            "Sec-WebSocket-Version: 13\r\n"
            "\r\n"
        )
        self.sock.sendall(req.encode())
        resp = b""
        while b"\r\n\r\n" not in resp:
            chunk = self.sock.recv(4096)
            if not chunk:
                raise ConnectionError("握手响应为空")
            resp += chunk
        head, _, rest = resp.partition(b"\r\n\r\n")
        self.buf = rest
        if b"101" not in head.split(b"\r\n")[0]:
            raise ConnectionError(f"握手失败: {head[:80]!r}")
        expect = base64.b64encode(
            __import__("hashlib").sha1((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()
        )
        if expect not in head:
            raise ConnectionError("Sec-WebSocket-Accept 不匹配")

    def _recv_exact(self, n: int) -> bytes:
        while len(self.buf) < n:
            chunk = self.sock.recv(4096)
            if not chunk:
                raise ConnectionError("连接已关闭")
            self.buf += chunk
        out, self.buf = self.buf[:n], self.buf[n:]
        return out

    def send(self, obj) -> None:
        payload = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        mask = os.urandom(4)
        header = bytearray([0x81])
        n = len(payload)
        if n < 126:
            header.append(0x80 | n)
        elif n < 65536:
            header.append(0x80 | 126)
            header.extend(struct.pack(">H", n))
        else:
            header.append(0x80 | 127)
            header.extend(struct.pack(">Q", n))
        header.extend(mask)
        header.extend(bytes(b ^ mask[i % 4] for i, b in enumerate(payload)))
        self.sock.sendall(bytes(header))

    def recv(self, timeout: float = 3.0):
        self.sock.settimeout(timeout)
        b1, b2 = self._recv_exact(2)
        opcode = b1 & 0x0F
        length = b2 & 0x7F
        if length == 126:
            length = struct.unpack(">H", self._recv_exact(2))[0]
        elif length == 127:
            length = struct.unpack(">Q", self._recv_exact(8))[0]
        payload = self._recv_exact(length) if length else b""
        if opcode == 0x9:  # 服务端 ping → 回 pong
            self._send_raw(0xA, payload)
            return self.recv(timeout)
        if opcode == 0x8:
            return None, "close"
        return json.loads(payload.decode("utf-8")), "msg"

    def _send_raw(self, opcode: int, payload: bytes) -> None:
        mask = os.urandom(4)
        header = bytearray([0x80 | opcode, 0x80 | len(payload)])
        header.extend(mask)
        header.extend(bytes(b ^ mask[i % 4] for i, b in enumerate(payload)))
        self.sock.sendall(bytes(header))

    def close(self) -> None:
        try:
            self._send_raw(0x8, struct.pack(">H", 1000))
        except OSError:
            pass
        self.sock.close()


# ---------------- HTTP 辅助 ----------------

def http_get(path: str, timeout: float = 3.0):
    url = f"http://127.0.0.1:{PORT}{path}"
    req = urllib.request.Request(url)
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return r.status, r.read()


# ---------------- 主流程 ----------------

def main() -> int:
    log_fd, log_path = tempfile.mkstemp(prefix="pt_events_", suffix=".jsonl")
    os.close(log_fd)
    open(log_path, "w", encoding="utf-8").close()

    env = dict(os.environ, PYTHONIOENCODING="utf-8")
    proc = subprocess.Popen(
        [sys.executable, SERVER,
         "--port", str(PORT), "--pin", PIN,
         "--dry-run", "--no-browser", "--log-file", log_path],
        cwd=HERE, env=env,
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
    )

    # 等端口就绪
    ready = False
    for _ in range(60):
        try:
            s = socket.create_connection(("127.0.0.1", PORT), timeout=0.5)
            s.close()
            ready = True
            break
        except OSError:
            time.sleep(0.15)
    if not ready:
        proc.kill()
        print("[FAIL] 服务端启动失败")
        print(proc.stdout.read().decode("utf-8", "replace"))
        return 1

    try:
        run_tests(log_path)
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=3)
        except subprocess.TimeoutExpired:
            proc.kill()

    print()
    print(f"结果: {passed} 通过, {failed} 失败")
    if os.path.exists(log_path):
        os.remove(log_path)
    return 0 if failed == 0 else 1


def run_tests(log_path: str) -> None:
    print("\n== 1. HTTP 端点 ==")
    status, body = http_get("/status")
    st = json.loads(body)
    check("/status 返回 200 且含 version", status == 200 and "version" in st)
    check("/status 标记需要配对码", st.get("pin_required") is True)

    status, body = http_get("/")
    check("/ 返回触摸板页面", status == 200 and "触摸板" in body.decode("utf-8"))

    status, body = http_get("/connect")
    check("/connect 返回连接页", status == 200 and "配对码" in body.decode("utf-8"))

    status, body = http_get("/app.js")
    check("静态资源 app.js 可访问", status == 200 and b"padTouchStart" in body)

    status, body = http_get("/config")
    cfg = json.loads(body)
    check("/config (本机) 返回配对码", cfg.get("pin") == PIN, f"got {cfg.get('pin')!r}")

    try:
        http_get("/../server.py")
        check("路径穿越被拦截", False, "居然 200 了")
    except Exception:
        check("路径穿越被拦截", True)

    print("\n== 2. 配对码鉴权 ==")
    c = WSClient("127.0.0.1", PORT)
    c.send({"type": "auth", "pin": "0000"})
    msg, _ = c.recv()
    check("错误配对码被拒绝", msg and msg.get("type") == "auth_fail", f"got {msg}")

    c.send({"type": "auth", "pin": PIN})
    msg, _ = c.recv()
    check("正确配对码通过", msg and msg.get("type") == "auth_ok", f"got {msg}")
    check("auth_ok 带版本号", bool(msg.get("version")))

    print("\n== 3. 未鉴权指令被拒绝 ==")
    c2 = WSClient("127.0.0.1", PORT)
    c2.send({"type": "move", "dx": 5, "dy": 5})
    msg, _ = c2.recv()
    check("未鉴权 move 被拒绝", msg and msg.get("type") == "error", f"got {msg}")
    c2.close()

    print("\n== 4. 指令路由 (dry-run 事件) ==")

    def events() -> list:
        if not os.path.exists(log_path):
            return []
        with open(log_path, encoding="utf-8") as f:
            return [json.loads(x) for x in f if x.strip()]

    base = len(events())

    c.send({"type": "move", "dx": 10, "dy": -4})
    c.send({"type": "move", "dx": 2.5, "dy": 2.5})
    c.send({"type": "button", "action": "click", "button": "left"})
    c.send({"type": "button", "action": "down", "button": "right"})
    c.send({"type": "button", "action": "up", "button": "right"})
    c.send({"type": "scroll", "dx": 0, "dy": -1.5})
    c.send({"type": "scroll", "dx": 1.25, "dy": -1.5})
    c.send({"type": "key", "key": "Enter"})
    c.send({"type": "key", "key": "c", "mods": ["Control"]})
    c.send({"type": "text", "text": "你好, touchpad!"})
    c.send({"type": "ping", "t": 42})
    msg, _ = c.recv()  # pong
    check("ping 得到 pong", msg and msg.get("type") == "pong" and msg.get("t") == 42, f"got {msg}")

    time.sleep(0.4)  # 等事件落盘
    ev = events()[base:]
    ops = [(e.get("op"), e) for e in ev]

    moves = [e for o, e in ops if o == "move"]
    check("move 事件数 >= 2", len(moves) >= 2, f"got {len(moves)}")
    if moves:
        total_dx = sum(m["dx"] for m in moves)
        total_dy = sum(m["dy"] for m in moves)
        # 10 + 2.5 = 12.5, -4 + 2.5 = -1.5 (整数化后累计误差 < 1.5)
        check("move 位移累加正确", abs(total_dx - 12.5) < 1.5 and abs(total_dy + 1.5) < 1.5,
              f"dx={total_dx} dy={total_dy}")

    clicks = [e for o, e in ops if o == "button" and e.get("action") == "click"]
    check("left click 已路由", any(e.get("button") == "left" for e in clicks))
    downs = [e for o, e in ops if o == "button" and e.get("action") == "down"]
    ups = [e for o, e in ops if o == "button" and e.get("action") == "up"]
    check("right down/up 已路由",
          any(e.get("button") == "right" for e in downs) and
          any(e.get("button") == "right" for e in ups))

    scrolls = [e for o, e in ops if o == "scroll"]
    # 服务端按整格累计取整, 单条会取整但总量守恒: -1.5 + -1.5 = -3, 1.25 → 累计约 1
    sy = sum(e["dy"] for e in scrolls)
    sx = sum(e["dx"] for e in scrolls)
    check("scroll 累计量守恒", len(scrolls) >= 1 and abs(sy + 3) <= 0.5 and abs(sx - 1.25) <= 0.5,
          f"sum dy={sy} dx={sx} events={scrolls}")

    keys = [e for o, e in ops if o == "key"]
    check("key Enter 已路由", any(e.get("key") == "Enter" for e in keys))
    check("key Ctrl+C 已路由",
          any(e.get("key") == "c" and "Control" in (e.get("mods") or []) for e in keys))

    texts = [e for o, e in ops if o == "text"]
    check("中文 text 已路由", any(e.get("text") == "你好, touchpad!" for e in texts),
          f"got {texts}")

    print("\n== 5. 连接状态 ==")
    status, body = http_get("/status")
    st = json.loads(body)
    check("/status 统计客户端", st.get("client_count", 0) >= 1, f"got {st.get('client_count')}")
    c.close()
    time.sleep(0.3)
    status, body = http_get("/status")
    st = json.loads(body)
    check("断开后客户端减少", st.get("client_count", 0) == 0, f"got {st.get('client_count')}")


if __name__ == "__main__":
    raise SystemExit(main())
