#!/usr/bin/env python3
"""
手机触摸板 (Phone Touchpad)
让手机通过浏览器变成 PC 的无线触摸板。

- 电脑运行本程序, 手机浏览器打开同一局域网地址即可使用
- Windows 下零第三方依赖 (ctypes + SendInput), 其他平台可选 pip install pyautogui
- 默认带 4 位配对码, 也可 --no-pin 关闭

用法:
    python server.py
    python server.py --port 8765 --pin 1234
    python server.py --dry-run --no-browser     # 测试模式, 不真正移动鼠标
"""
from __future__ import annotations

import argparse
import base64
import hashlib
import json
import os
import random
import socket
import struct
import subprocess
import sys
import threading
import time
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import unquote, urlparse

VERSION = "1.0.0"
WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
HERE = os.path.dirname(os.path.abspath(__file__))
STATIC_DIR = os.path.join(HERE, "static")
MAX_FRAME = 1_000_000  # 单帧上限, 防止恶意超大帧

MIME = {
    ".html": "text/html; charset=utf-8",
    ".js": "text/javascript; charset=utf-8",
    ".css": "text/css; charset=utf-8",
    ".json": "application/json; charset=utf-8",
    ".webmanifest": "application/manifest+json; charset=utf-8",
    ".svg": "image/svg+xml",
    ".png": "image/png",
    ".ico": "image/x-icon",
    ".woff2": "font/woff2",
}


# ============================================================
# 鼠标 / 键盘后端
# ============================================================

class BaseMouse:
    """输入后端接口。action: down | up | click"""

    def move(self, dx: float, dy: float) -> None:
        raise NotImplementedError

    def button(self, action: str, button: str) -> None:
        raise NotImplementedError

    def scroll(self, dx: float, dy: float) -> None:
        raise NotImplementedError

    def key(self, key: str, mods: list | None = None) -> None:
        raise NotImplementedError

    def hold_mods(self, mods: list, down: bool) -> None:
        """按住/松开修饰键 (Ctrl+滚轮缩放等场景)。"""

    def text(self, s: str) -> None:
        raise NotImplementedError

    def zoom(self, steps: float) -> None:
        """捏合缩放: steps 正=放大, 负=缩小 (单位≈滚轮格)。
        默认退化为 Ctrl+滚轮; Windows 后端会智能判断用应用内缩放还是系统放大镜。"""
        n = int(round(float(steps)))
        if n == 0:
            return
        n = max(-40, min(40, n))
        self.hold_mods(["Control"], True)
        try:
            self.scroll(0, n)
        finally:
            self.hold_mods(["Control"], False)


class DryRunMouse(BaseMouse):
    """测试用: 只记录事件, 不操作真实鼠标。事件写入 jsonl 日志。"""

    def __init__(self, log_path: str | None = None):
        self.log_path = log_path
        self.events: list = []
        self.lock = threading.Lock()

    def _emit(self, obj: dict) -> None:
        obj = {"ts": round(time.time(), 3), **obj}
        with self.lock:
            self.events.append(obj)
            line = json.dumps(obj, ensure_ascii=False)
            print("[dry-run]", line, flush=True)
            if self.log_path:
                with open(self.log_path, "a", encoding="utf-8") as f:
                    f.write(line + "\n")

    def move(self, dx, dy):
        self._emit({"op": "move", "dx": round(dx, 2), "dy": round(dy, 2)})

    def button(self, action, button):
        self._emit({"op": "button", "action": action, "button": button})

    def scroll(self, dx, dy):
        self._emit({"op": "scroll", "dx": round(dx, 3), "dy": round(dy, 3)})

    def key(self, key, mods=None):
        self._emit({"op": "key", "key": key, "mods": mods or []})

    def hold_mods(self, mods, down):
        self._emit({"op": "hold_mods", "mods": list(mods), "down": bool(down)})

    def text(self, s):
        self._emit({"op": "text", "text": s})


# Windows VK 映射 (特殊键)
VK_MAP = {
    "Enter": 0x0D, "Backspace": 0x08, "Tab": 0x09, "Escape": 0x1B,
    "Delete": 0x2E, "Insert": 0x2D, "ArrowLeft": 0x25, "ArrowUp": 0x26,
    "ArrowRight": 0x27, "ArrowDown": 0x28, "Home": 0x24, "End": 0x23,
    "PageUp": 0x21, "PageDown": 0x22, "Space": 0x20, "CapsLock": 0x14,
    "Meta": 0x5B, "Control": 0x11, "Shift": 0x10, "Alt": 0x12,
    "F1": 0x70, "F2": 0x71, "F3": 0x72, "F4": 0x73, "F5": 0x74,
    "F6": 0x75, "F7": 0x76, "F8": 0x77, "F9": 0x78, "F10": 0x79,
    "F11": 0x7A, "F12": 0x7B,
    # 主键盘 =/+ 与 -/_ (放大镜 Win+加号/减号 用)
    "OEM_PLUS": 0xBB, "OEM_MINUS": 0xBD, "Add": 0x6B, "Subtract": 0x6D,
    # 多媒体/音量 (体感遥控器用)
    "VolumeUp": 0xA9, "VolumeDown": 0xAA, "VolumeMute": 0xAD,
    "MediaPlayPause": 0xB3, "MediaNext": 0xB0, "MediaPrev": 0xB1,
}
MOD_VK = {"Control": 0x11, "Shift": 0x10, "Alt": 0x12, "Meta": 0x5B}

MOUSEEVENTF_MOVE = 0x0001
MOUSEEVENTF_LEFTDOWN = 0x0002
MOUSEEVENTF_LEFTUP = 0x0004
MOUSEEVENTF_RIGHTDOWN = 0x0008
MOUSEEVENTF_RIGHTUP = 0x0010
MOUSEEVENTF_MIDDLEDOWN = 0x0020
MOUSEEVENTF_MIDDLEUP = 0x0040
MOUSEEVENTF_WHEEL = 0x0800
MOUSEEVENTF_HWHEEL = 0x1000
KEYEVENTF_KEYUP = 0x0002
KEYEVENTF_UNICODE = 0x0004
INPUT_MOUSE = 0
INPUT_KEYBOARD = 1
WHEEL_DELTA = 120


class WindowsMouse(BaseMouse):
    """ctypes + SendInput, 无第三方依赖。"""

    def __init__(self):
        import ctypes
        import ctypes.wintypes as wt

        self.ct = ctypes
        self.user32 = ctypes.WinDLL("user32", use_last_error=True)
        self.wt = wt

        ULONG_PTR = ctypes.c_size_t

        class MOUSEINPUT(ctypes.Structure):
            _fields_ = [
                ("dx", ctypes.c_long), ("dy", ctypes.c_long),
                ("mouseData", ctypes.c_uint32), ("dwFlags", ctypes.c_uint32),
                ("time", ctypes.c_uint32), ("dwExtraInfo", ULONG_PTR),
            ]

        class KEYBDINPUT(ctypes.Structure):
            _fields_ = [
                ("wVk", ctypes.c_uint16), ("wScan", ctypes.c_uint16),
                ("dwFlags", ctypes.c_uint32), ("time", ctypes.c_uint32),
                ("dwExtraInfo", ULONG_PTR),
            ]

        class HARDWAREINPUT(ctypes.Structure):
            _fields_ = [
                ("uMsg", ctypes.c_uint32),
                ("wParamL", ctypes.c_uint16), ("wParamH", ctypes.c_uint16),
            ]

        class INPUTUNION(ctypes.Union):
            _fields_ = [("mi", MOUSEINPUT), ("ki", KEYBDINPUT), ("hi", HARDWAREINPUT)]

        class INPUT(ctypes.Structure):
            _anonymous_ = ("u",)
            _fields_ = [("type", ctypes.c_uint32), ("u", INPUTUNION)]

        self.INPUT = INPUT
        self.UNION = INPUTUNION
        self.MOUSEINPUT = MOUSEINPUT
        self.KEYBDINPUT = KEYBDINPUT
        self.INPUT_MOUSE = INPUT_MOUSE
        self.INPUT_KEYBOARD = INPUT_KEYBOARD
        self.user32.SendInput.argtypes = [
            ctypes.c_uint, ctypes.POINTER(INPUT), ctypes.c_int
        ]
        self.user32.SendInput.restype = ctypes.c_uint
        self.user32.GetCursorPos.argtypes = [ctypes.POINTER(wt.POINT)]
        self.user32.SetCursorPos.argtypes = [ctypes.c_int, ctypes.c_int]
        # 物理像素坐标, 避免 DPI 虚拟化导致的位移比例失真
        try:
            self.user32.SetProcessDPIAware()
        except Exception:  # noqa: BLE001
            pass
        # 前台窗口类名 / 进程名 (判断应用是否支持 Ctrl+滚轮 缩放, 不支持则走系统放大镜)
        u = self.user32
        u.GetForegroundWindow.restype = wt.HWND
        u.GetClassNameW.argtypes = [wt.HWND, wt.LPWSTR, ctypes.c_int]
        u.GetClassNameW.restype = ctypes.c_int
        u.GetWindowThreadProcessId.argtypes = [wt.HWND, ctypes.POINTER(wt.DWORD)]
        u.GetWindowThreadProcessId.restype = wt.DWORD
        self.k32 = ctypes.WinDLL("kernel32", use_last_error=True)
        k = self.k32
        k.OpenProcess.argtypes = [wt.DWORD, wt.BOOL, wt.DWORD]
        k.OpenProcess.restype = wt.HANDLE
        k.QueryFullProcessImageNameW.argtypes = [wt.HANDLE, wt.DWORD, wt.LPWSTR, ctypes.POINTER(wt.DWORD)]
        k.QueryFullProcessImageNameW.restype = wt.BOOL
        k.CloseHandle.argtypes = [wt.HANDLE]
        k.CloseHandle.restype = wt.BOOL
        self._smooth_at = -1e9
        self._smooth_ok = False
        self.lock = threading.Lock()

    def _send(self, *inputs) -> None:
        arr = (self.INPUT * len(inputs))(*inputs)
        sent = self.user32.SendInput(len(inputs), arr, self.ct.sizeof(self.INPUT))
        if sent == 0:
            err = self.ct.get_last_error()
            raise OSError(f"SendInput failed, GetLastError={err}")

    def _mi(self, dx=0, dy=0, data=0, flags=0):
        return self.INPUT(type=self.INPUT_MOUSE,
                          u=self.UNION(mi=self.MOUSEINPUT(dx, dy, data, flags, 0, 0)))

    def _ki(self, vk=0, scan=0, flags=0):
        return self.INPUT(type=self.INPUT_KEYBOARD,
                          u=self.UNION(ki=self.KEYBDINPUT(vk, scan, flags, 0, 0)))

    def move(self, dx, dy):
        """绝对坐标定位移动。

        注意不能用 MOUSEEVENTF_MOVE 的相对位移: Windows 会对相对移动施加
        指针加速曲线, 导致「发 6px 实到 4px」。GetCursorPos + SetCursorPos
        是 1:1 精确的, 触摸板手感依赖这一点。
        """
        self._acc = getattr(self, "_acc", [0.0, 0.0])
        self._acc[0] += float(dx)
        self._acc[1] += float(dy)
        ix = round(self._acc[0])
        iy = round(self._acc[1])
        if ix or iy:
            self._acc[0] -= ix
            self._acc[1] -= iy
            pt = self.wt.POINT()
            with self.lock:
                if self.user32.GetCursorPos(self.ct.byref(pt)):
                    self.user32.SetCursorPos(pt.x + ix, pt.y + iy)

    def button(self, action, button):
        table = {
            ("down", "left"): MOUSEEVENTF_LEFTDOWN,
            ("up", "left"): MOUSEEVENTF_LEFTUP,
            ("down", "right"): MOUSEEVENTF_RIGHTDOWN,
            ("up", "right"): MOUSEEVENTF_RIGHTUP,
            ("down", "middle"): MOUSEEVENTF_MIDDLEDOWN,
            ("up", "middle"): MOUSEEVENTF_MIDDLEUP,
        }
        with self.lock:
            if action == "click":
                down = table[("down", button)]
                up = table[("up", button)]
                self._send(self._mi(flags=down), self._mi(flags=up))
            else:
                self._send(self._mi(flags=table[(action, button)]))

    def scroll(self, dx, dy):
        # dy/dx 单位 = 滚轮格 (notch), 正 dy = 向上滚动, 可为小数 (客户端逐帧拖动/惯性)
        self._sacc = getattr(self, "_sacc", [0.0, 0.0])
        self._sacc[0] += float(dx)
        self._sacc[1] += float(dy)
        ax, ay = self._sacc[0], self._sacc[1]
        if self._smooth_target():
            # 高分辨率滚轮: 把小数滚轮量直接换算成小 wheel 增量 (Chromium/Firefox 支持任意值),
            # 每帧只动一丝 → 丝滑跟手; 单次封顶 ±12 格 (仅防异常巨量, 正常拖动/惯性碰不到), 余量留到下一帧
            wx = int(round(ax * WHEEL_DELTA))
            wy = int(round(ay * WHEEL_DELTA))
            lim = WHEEL_DELTA * 12
            wx = max(-lim, min(lim, wx))
            wy = max(-lim, min(lim, wy))
            if not wx and not wy:
                return
            self._sacc[0] = ax - wx / WHEEL_DELTA
            self._sacc[1] = ay - wy / WHEEL_DELTA
            inputs = []
            if wy:
                inputs.append(self._mi(data=wy, flags=MOUSEEVENTF_WHEEL))
            if wx:
                inputs.append(self._mi(data=wx, flags=MOUSEEVENTF_HWHEEL))
            with self.lock:
                self._send(*inputs)
            return
        # 传统程序只认 WHEEL_DELTA(120) 的整数倍 (不足一格会丢), 累积满整格再发
        nx = int(ax)
        ny = int(ay)
        self._sacc[0] = ax - nx
        self._sacc[1] = ay - ny
        inputs = []
        if ny:
            inputs.append(self._mi(data=ny * WHEEL_DELTA, flags=MOUSEEVENTF_WHEEL))
        if nx:
            inputs.append(self._mi(data=nx * WHEEL_DELTA, flags=MOUSEEVENTF_HWHEEL))
        if inputs:
            with self.lock:
                self._send(*inputs)

    def _smooth_target(self) -> bool:
        """前台窗口是否为支持高分辨率 (小数) 滚轮的应用:
        Chromium 内核 (Chrome / Edge / Electron / CEF, 窗口类 Chrome_WidgetWin*) 与 Firefox。"""
        now = time.monotonic()
        if now - self._smooth_at < 0.35:
            return self._smooth_ok
        self._smooth_at = now
        cls, _proc = self._foreground()
        self._smooth_ok = (
            cls.startswith("Chrome_WidgetWin")
            or cls in ("Chrome_WindowWidget", "CefBrowserWindow", "MozillaWindowClass")
        )
        return self._smooth_ok

    def _tap_vk(self, vk, flags_extra=0):
        self._send(self._ki(vk=vk, flags=flags_extra),
                   self._ki(vk=vk, flags=KEYEVENTF_KEYUP | flags_extra))

    # ---- 智能缩放: 应用内 Ctrl+滚轮 / 不支持则系统放大镜 (Win + + / -) ----

    # 支持 Ctrl+滚轮 缩放 (或等效放大) 的进程
    ZOOM_PROCS = frozenset({
        "chrome.exe", "msedge.exe", "firefox.exe", "brave.exe", "opera.exe",
        "vivaldi.exe", "360chrome.exe", "360se.exe", "qqbrowser.exe", "sogouexplorer.exe",
        "code.exe", "cursor.exe", "trae.exe", "windsurf.exe",
        "winword.exe", "excel.exe", "powerpnt.exe", "onenote.exe",
        "acrobat.exe", "acrord32.exe", "sumatrapdf.exe",
        "notepad.exe", "notepad++.exe", "notepad3.exe",
        "wps.exe", "wpp.exe", "et.exe", "wpsoffice.exe",
        "obs64.exe", "devenv.exe", "idea64.exe", "pycharm64.exe", "photoshop.exe",
        "photos.exe", "microsoft.photos.exe", "explorer.exe",
    })
    # 桌面/任务栏等系统外壳窗口: 即使进程是 explorer.exe 也不算"应用内缩放"
    SHELL_CLASSES = frozenset({
        "Progman", "WorkerW", "Shell_TrayWnd", "Shell_SecondaryTrayWnd",
        "MultitaskingViewFrame", "ForegroundStaging", "Windows.UI.Core.CoreWindow",
        "XamlExplorerHostIslandWindow", "TopLevelWindowForOverflowXamlIsland",
        "ApplicationManager_DesktopShellWindow",
    })
    # 文件资源管理器窗口类 (Ctrl+滚轮 改图标大小, 算应用内缩放)
    EXPLORER_CLASSES = frozenset({"CabinetWClass", "ExploreWClass", "DirectUIHWND"})

    def _foreground(self):
        """返回 (前台窗口类名, 进程 exe 小写名)。"""
        try:
            hwnd = self.user32.GetForegroundWindow()
            if not hwnd:
                return "", ""
            buf = self.ct.create_unicode_buffer(256)
            self.user32.GetClassNameW(hwnd, buf, 256)
            cls = buf.value
            pid = self.wt.DWORD(0)
            self.user32.GetWindowThreadProcessId(hwnd, self.ct.byref(pid))
            proc = ""
            if pid.value:
                h = self.k32.OpenProcess(0x1000, False, pid.value)  # PROCESS_QUERY_LIMITED_INFORMATION
                if h:
                    try:
                        pbuf = self.ct.create_unicode_buffer(1024)
                        size = self.wt.DWORD(1024)
                        if self.k32.QueryFullProcessImageNameW(h, 0, pbuf, self.ct.byref(size)):
                            proc = os.path.basename(pbuf.value).lower()
                    finally:
                        self.k32.CloseHandle(h)
            return cls, proc
        except Exception:  # noqa: BLE001
            return "", ""

    def zoom(self, steps):
        """捏合缩放: 前台程序支持 Ctrl+滚轮 → 应用内缩放; 否则(桌面/聊天/未知程序) → 系统放大镜 Win+±。"""
        n = int(round(float(steps)))
        if n == 0:
            return
        n = max(-40, min(40, n))
        cls, proc = self._foreground()
        in_app = cls not in self.SHELL_CLASSES and (
            proc in self.ZOOM_PROCS or cls in self.EXPLORER_CLASSES
        )
        with self.lock:
            if in_app:
                self._send(self._ki(vk=MOD_VK["Control"]))
                self._send(self._mi(data=n * WHEEL_DELTA, flags=MOUSEEVENTF_WHEEL))
                self._send(self._ki(vk=MOD_VK["Control"], flags=KEYEVENTF_KEYUP))
                print(f"[zoom] {proc or cls}: 应用内 Ctrl+滚轮 {n:+d}", flush=True)
            else:
                vk = 0xBB if n > 0 else 0xBD  # VK_OEM_PLUS / VK_OEM_MINUS
                k = min(abs(n), 12)
                self._send(self._ki(vk=MOD_VK["Meta"]))
                time.sleep(0.03)
                for _ in range(k):
                    self._send(self._ki(vk=vk), self._ki(vk=vk, flags=KEYEVENTF_KEYUP))
                    time.sleep(0.05)
                self._send(self._ki(vk=MOD_VK["Meta"], flags=KEYEVENTF_KEYUP))
                print(f"[zoom] {proc or cls}: 系统放大镜 Win+{'+' if n > 0 else '-'} x{k}", flush=True)

    def hold_mods(self, mods, down):
        vks = [MOD_VK[m] for m in mods if m in MOD_VK]
        if not vks:
            return
        with self.lock:
            for vk in vks:
                flags = 0 if down else KEYEVENTF_KEYUP
                self._send(self._ki(vk=vk, flags=flags))

    def key(self, key, mods=None):
        mods = mods or []
        with self.lock:
            mod_vks = [MOD_VK[m] for m in mods if m in MOD_VK]
            for vk in mod_vks:
                self._send(self._ki(vk=vk))
            vk = VK_MAP.get(key)
            if vk is not None:
                self._tap_vk(vk)
            elif len(key) == 1:
                # 单字符也用 unicode 注入, 兼容任何键盘布局
                code = ord(key)
                self._send(self._ki(scan=code, flags=KEYEVENTF_UNICODE),
                           self._ki(scan=code, flags=KEYEVENTF_UNICODE | KEYEVENTF_KEYUP))
            for vk in reversed(mod_vks):
                self._send(self._ki(vk=vk, flags=KEYEVENTF_KEYUP))

    def text(self, s):
        with self.lock:
            for ch in s:
                code = ord(ch)
                if code > 0xFFFF:
                    # 增补平面字符: 拆成 UTF-16 代理对逐码元注入
                    raw = ch.encode("utf-16-be")
                    units = [raw[i] << 8 | raw[i + 1] for i in range(0, len(raw), 2)]
                else:
                    units = [code]
                for u in units:
                    self._send(self._ki(scan=u, flags=KEYEVENTF_UNICODE),
                               self._ki(scan=u, flags=KEYEVENTF_UNICODE | KEYEVENTF_KEYUP))


# macOS 虚拟键码 (ANSI US 布局, Carbon HIToolbox kVK_*)
MAC_KEY_LOWER = {
    "a": 0x00, "s": 0x01, "d": 0x02, "f": 0x03, "h": 0x04, "g": 0x05, "z": 0x06, "x": 0x07,
    "c": 0x08, "v": 0x09, "b": 0x0B, "q": 0x0C, "w": 0x0D, "e": 0x0E, "r": 0x0F, "y": 0x10,
    "t": 0x11, "1": 0x12, "2": 0x13, "3": 0x14, "4": 0x15, "6": 0x16, "5": 0x17, "=": 0x18,
    "9": 0x19, "7": 0x1A, "-": 0x1B, "8": 0x1C, "0": 0x1D, "]": 0x1E, "o": 0x1F, "u": 0x20,
    "[": 0x21, "i": 0x22, "p": 0x23, "l": 0x25, "j": 0x26, "'": 0x27, "k": 0x28, ";": 0x29,
    "\\": 0x2A, ",": 0x2B, "/": 0x2C, "n": 0x2D, "m": 0x2E, ".": 0x2F, " ": 0x31, "`": 0x32,
}
# 需要 Shift 的符号 → 对应无 Shift 键位
MAC_SHIFT_MAP = {
    "!": "1", "@": "2", "#": "3", "$": "4", "%": "5", "^": "6", "&": "7", "*": "8",
    "(": "9", ")": "0", "_": "-", "+": "=", "{": "[", "}": "]", "|": "\\", ":": ";",
    '"': "'", "<": ",", ">": ".", "?": "/", "~": "`",
}
MAC_NAMED = {
    "Enter": 0x24, "Backspace": 0x33, "Tab": 0x30, "Escape": 0x35, "Delete": 0x75, "Insert": 0x72,
    "ArrowLeft": 0x7B, "ArrowRight": 0x7C, "ArrowDown": 0x7D, "ArrowUp": 0x7E,
    "Home": 0x73, "End": 0x77, "PageUp": 0x74, "PageDown": 0x79, "Space": 0x31, "CapsLock": 0x39,
    "Meta": 0x37, "Control": 0x3B, "Shift": 0x38, "Alt": 0x3A,
    "F1": 0x7A, "F2": 0x78, "F3": 0x63, "F4": 0x76, "F5": 0x60, "F6": 0x61, "F7": 0x62,
    "F8": 0x64, "F9": 0x65, "F10": 0x6D, "F11": 0x67, "F12": 0x6F,
    "OEM_PLUS": 0x18, "OEM_MINUS": 0x1B, "Add": 0x45, "Subtract": 0x4E,
}


class MacMouse(BaseMouse):
    """macOS 输入后端: ctypes 直接调 CoreGraphics (Quartz) 合成事件, 零第三方依赖 (不需要 pip)。

    需要一次「辅助功能」授权: 系统设置 → 隐私与安全性 → 辅助功能 → 打开 终端 / Python 的开关。
    - 鼠标: 合成 mouseMoved / 拖拽事件 (绝对坐标, 不受系统指针加速影响)
    - 滚动: 像素级连续滚动 (kCGScrollEventUnitPixel) + 小数累积, 逐帧发出 → 高分辨率丝滑滚动;
            自动读取系统「自然滚动」设置并预先抵消, 让协议里 dy>0 始终等于页面向上滚
    - 输入文字: 剪贴板 + Cmd+V (中文/emoji/长文本完美; 会占用系统剪贴板); 失败时退回 Unicode 键盘事件
    - 缩放: Cmd+'=' / Cmd+'-' (浏览器 / Electron / 预览 / Office 等应用内缩放)
    - 音量/静音: osascript; Meta=Command, Alt=Option 并适配 Cmd+Tab / Cmd+W / Cmd+[ ] 等 Mac 习惯
    """

    SCROLL_PX_PER_NOTCH = 28.0  # 1 格滚轮 → 多少像素滚动
    MOD_FLAGS = {"Control": 0x40000, "Shift": 0x20000, "Alt": 0x80000, "Meta": 0x100000}
    MOD_KEYS = {"Control": (0x3B, 0x40000), "Shift": (0x38, 0x20000),
                "Alt": (0x3A, 0x80000), "Meta": (0x37, 0x100000)}
    _DOWN = {"left": (1, 0), "right": (3, 1), "middle": (25, 2)}   # kCGEventLeft/Right/OtherMouseDown
    _UP = {"left": (2, 0), "right": (4, 1), "middle": (26, 2)}
    _DRAG = {"left": (6, 0), "right": (7, 1), "middle": (27, 2)}

    def __init__(self, invert_scroll: bool = False):
        import ctypes

        class CGPoint(ctypes.Structure):
            _fields_ = [("x", ctypes.c_double), ("y", ctypes.c_double)]

        class CGSize(ctypes.Structure):
            _fields_ = [("width", ctypes.c_double), ("height", ctypes.c_double)]

        class CGRect(ctypes.Structure):
            _fields_ = [("origin", CGPoint), ("size", CGSize)]

        self.ct = ctypes
        self.CGPoint = CGPoint
        cg = ctypes.CDLL("/System/Library/Frameworks/CoreGraphics.framework/CoreGraphics")
        cf = ctypes.CDLL("/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation")
        self.cg = cg
        self.cf = cf
        cf.CFRelease.argtypes = [ctypes.c_void_p]
        cf.CFRelease.restype = None

        cg.CGEventCreateMouseEvent.argtypes = [ctypes.c_void_p, ctypes.c_uint32, CGPoint, ctypes.c_uint32]
        cg.CGEventCreateMouseEvent.restype = ctypes.c_void_p
        cg.CGEventCreateKeyboardEvent.argtypes = [ctypes.c_void_p, ctypes.c_uint16, ctypes.c_bool]
        cg.CGEventCreateKeyboardEvent.restype = ctypes.c_void_p
        cg.CGEventCreateScrollWheelEvent2.argtypes = [
            ctypes.c_void_p, ctypes.c_uint32, ctypes.c_uint32,
            ctypes.c_int32, ctypes.c_int32, ctypes.c_int32,
        ]
        cg.CGEventCreateScrollWheelEvent2.restype = ctypes.c_void_p
        cg.CGEventCreate.argtypes = [ctypes.c_void_p]
        cg.CGEventCreate.restype = ctypes.c_void_p
        cg.CGEventGetLocation.argtypes = [ctypes.c_void_p]
        cg.CGEventGetLocation.restype = CGPoint
        cg.CGEventPost.argtypes = [ctypes.c_uint32, ctypes.c_void_p]
        cg.CGEventPost.restype = None
        cg.CGEventSetFlags.argtypes = [ctypes.c_void_p, ctypes.c_uint64]
        cg.CGEventSetFlags.restype = None
        cg.CGEventSetIntegerValueField.argtypes = [ctypes.c_void_p, ctypes.c_uint32, ctypes.c_int64]
        cg.CGEventSetIntegerValueField.restype = None
        cg.CGWarpMouseCursorPosition.argtypes = [CGPoint]
        cg.CGWarpMouseCursorPosition.restype = ctypes.c_int32
        cg.CGMainDisplayID.argtypes = []
        cg.CGMainDisplayID.restype = ctypes.c_uint32
        cg.CGDisplayBounds.argtypes = [ctypes.c_uint32]
        cg.CGDisplayBounds.restype = CGRect
        try:
            cg.CGEventKeyboardSetUnicodeString.argtypes = [
                ctypes.c_void_p, ctypes.c_ulong, ctypes.POINTER(ctypes.c_uint16),
            ]
            cg.CGEventKeyboardSetUnicodeString.restype = None
        except AttributeError:
            pass

        self.lock = threading.Lock()
        self.down: set = set()
        self._held_flags = 0
        self._sacc = [0.0, 0.0]
        self.invert_scroll = bool(invert_scroll)
        self._nat_at = -1e9
        self._nat_on = True
        self._bounds_at = -1e9
        self._bounds = (0.0, 0.0, 1920.0, 1080.0)

        # 当前指针位置 + 主屏范围
        ev = cg.CGEventCreate(None)
        p = cg.CGEventGetLocation(ev)
        cf.CFRelease(ev)
        self.x, self.y = float(p.x), float(p.y)

        # 辅助功能权限检查 (没授权时合成事件会被系统丢弃)
        try:
            pre = getattr(cg, "CGPreflightPostEventAccess", None)
            if pre is not None:
                pre.restype = ctypes.c_bool
                if not pre():
                    print("[warn] macOS 尚未授予「辅助功能」权限: 鼠标/键盘操作不会生效。", flush=True)
                    print("       请打开: 系统设置 → 隐私与安全性 → 辅助功能, 打开 终端(或 iTerm/python3) 的开关,", flush=True)
                    print("       授权后若仍无效请重新运行本服务。", flush=True)
                    req = getattr(cg, "CGRequestPostEventAccess", None)
                    if req is not None:
                        req.restype = ctypes.c_bool
                        try:
                            req()
                        except Exception:  # noqa: BLE001
                            pass
        except Exception:  # noqa: BLE001
            pass

    # ---- 显示器范围 ----
    def _bounds_get(self):
        now = time.monotonic()
        if now - self._bounds_at < 2.0:
            return self._bounds
        self._bounds_at = now
        try:
            b = self.cg.CGDisplayBounds(self.cg.CGMainDisplayID())
            if b.size.width > 0 and b.size.height > 0:
                self._bounds = (b.origin.x, b.origin.y,
                                b.origin.x + b.size.width, b.origin.y + b.size.height)
        except Exception:  # noqa: BLE001
            pass
        return self._bounds

    # ---- 鼠标移动 ----
    def move(self, dx, dy):
        with self.lock:
            x0, y0, x1, y1 = self._bounds_get()
            self.x = min(max(self.x + dx, x0), x1 - 1)
            self.y = min(max(self.y + dy, y0), y1 - 1)
            etype, bn = 5, 0  # kCGEventMouseMoved
            for name in ("left", "right", "middle"):
                if name in self.down:
                    etype, bn = self._DRAG[name]
                    break
            pt = self.CGPoint(self.x, self.y)
            self.cg.CGWarpMouseCursorPosition(pt)
            ev = self.cg.CGEventCreateMouseEvent(None, etype, pt, bn)
            if ev:
                self.cg.CGEventSetFlags(ev, self._held_flags)
                if bn == 2:
                    self.cg.CGEventSetIntegerValueField(ev, 3, 2)  # kCGMouseEventButtonNumber
                self.cg.CGEventPost(0, ev)
                self.cf.CFRelease(ev)

    def _post_button(self, etype, bn, click=1):
        ev = self.cg.CGEventCreateMouseEvent(None, etype, self.CGPoint(self.x, self.y), bn)
        if not ev:
            return
        self.cg.CGEventSetFlags(ev, self._held_flags)
        if bn == 2:
            self.cg.CGEventSetIntegerValueField(ev, 3, 2)
        if click:
            self.cg.CGEventSetIntegerValueField(ev, 1, click)  # kCGMouseEventClickState
        self.cg.CGEventPost(0, ev)
        self.cf.CFRelease(ev)

    def button(self, action, button):
        if button not in self._DOWN:
            return
        with self.lock:
            if action == "click":
                self._post_button(*self._DOWN[button])
                time.sleep(0.012)
                self._post_button(*self._UP[button])
            elif action == "down":
                self.down.add(button)
                self._post_button(*self._DOWN[button])
            elif action == "up":
                self.down.discard(button)
                self._post_button(*self._UP[button])

    # ---- 滚动 (像素级连续) ----
    def _natural_on(self) -> bool:
        now = time.monotonic()
        if now - self._nat_at < 5.0:
            return self._nat_on
        self._nat_at = now
        on = True
        try:
            out = subprocess.run(
                ["/usr/bin/defaults", "read", "-g", "com.apple.swipescrolldirection"],
                capture_output=True, text=True, timeout=2,
            ).stdout.strip().lower()
            if out in ("0", "false", "no"):
                on = False
        except Exception:  # noqa: BLE001
            on = True
        self._nat_on = on
        return on

    def scroll(self, dx, dy):
        if not dx and not dy:
            return
        k = self.SCROLL_PX_PER_NOTCH
        with self.lock:
            self._sacc[0] += dx
            self._sacc[1] += dy
            px_y = int(round(self._sacc[1] * k))
            px_x = int(round(self._sacc[0] * k))
            if not px_x and not px_y:
                return
            self._sacc[0] -= px_x / k
            self._sacc[1] -= px_y / k
            # 合成滚动事件会被系统按「自然滚动」开关翻转 → 预先抵消, 协议 dy>0 恒定 = 页面上滚
            sgn = -1.0 if self._natural_on() else 1.0
            if self.invert_scroll:
                sgn = -sgn
            wy = max(-3000, min(3000, int(round(px_y * sgn))))
            wx = max(-3000, min(3000, int(round(px_x * sgn))))
            ev = self.cg.CGEventCreateScrollWheelEvent2(None, 0, 2, wy, wx, 0)  # 0 = kCGScrollEventUnitPixel
            if not ev:
                return
            try:
                self.cg.CGEventSetIntegerValueField(ev, 88, 1)  # kCGScrollWheelEventIsContinuous
            except Exception:  # noqa: BLE001
                pass
            self.cg.CGEventSetFlags(ev, self._held_flags)
            self.cg.CGEventPost(0, ev)
            self.cf.CFRelease(ev)

    # ---- 键盘 ----
    def _post_key(self, code, flags, down):
        ev = self.cg.CGEventCreateKeyboardEvent(None, code, down)
        if not ev:
            return
        self.cg.CGEventSetFlags(ev, flags)
        self.cg.CGEventPost(0, ev)
        self.cf.CFRelease(ev)

    def _tap_key(self, code, flags):
        self._post_key(code, flags, True)
        time.sleep(0.012)
        self._post_key(code, flags, False)

    def hold_mods(self, mods, down):
        with self.lock:
            for m in mods:
                info = self.MOD_KEYS.get(m)
                if not info:
                    continue
                code, flag = info
                if down:
                    self._held_flags |= flag
                else:
                    self._held_flags &= ~flag
                self._post_key(code, self._held_flags, bool(down))

    def _osascript(self, script):
        try:
            subprocess.run(["/usr/bin/osascript", "-e", script], capture_output=True, timeout=2)
        except Exception:  # noqa: BLE001
            pass

    def key(self, key, mods=None):
        mods = list(mods or [])
        flags = 0
        for m in mods:
            flags |= self.MOD_FLAGS.get(m, 0)
        k = key

        # ---- 媒体/音量 (网络通道连 Mac 时体感/电视页的音量键) ----
        if k == "VolumeUp":
            self._osascript(
                "set v to output volume of (get volume settings)\n"
                "set volume output volume (v + 6)")
            return
        if k == "VolumeDown":
            self._osascript(
                "set v to output volume of (get volume settings)\n"
                "set volume output volume (v - 6)")
            return
        if k == "VolumeMute":
            self._osascript(
                "set m to output muted of (get volume settings)\n"
                "set volume output muted (not m)")
            return
        if k in ("MediaPlayPause", "MediaNext", "MediaPrev"):
            print(f"[mac] 媒体键 {k} 暂未支持 (网络通道)", flush=True)
            return

        # ---- 把 Windows 习惯的快捷动作翻译成 Mac 习惯 ----
        if k in ("ArrowLeft", "ArrowRight") and "Alt" in mods and len(mods) == 1:
            # 浏览器后退/前进: Cmd+[ / Cmd+]
            k = "[" if k == "ArrowLeft" else "]"
            flags = self.MOD_FLAGS["Meta"]
        elif k in ("ArrowLeft", "ArrowRight") and "Meta" in mods and "Control" in mods:
            # 切换桌面/空间: Mac 是 Ctrl+←/→
            flags = self.MOD_FLAGS["Control"]
        elif k == "F4" and "Alt" in mods:
            # 关窗口/标签: Cmd+W
            k = "w"
            flags = self.MOD_FLAGS["Meta"] | (self.MOD_FLAGS["Shift"] if "Shift" in mods else 0)
        elif k == "Tab" and "Alt" in mods:
            # 切换应用: Cmd+Tab / Cmd+Shift+Tab
            flags = self.MOD_FLAGS["Meta"] | (self.MOD_FLAGS["Shift"] if "Shift" in mods else 0)
        elif k == "d" and mods == ["Meta"]:
            # 显示桌面: F11
            k = "F11"
            flags = 0

        code = MAC_NAMED.get(k)
        if code is None and len(k) == 1:
            ch = k
            if ch in MAC_KEY_LOWER:
                code = MAC_KEY_LOWER[ch]
            elif ch in MAC_SHIFT_MAP:
                code = MAC_KEY_LOWER[MAC_SHIFT_MAP[ch]]
                flags |= self.MOD_FLAGS["Shift"]
            elif ch.upper() in MAC_KEY_LOWER:
                code = MAC_KEY_LOWER[ch.upper()]
                flags |= self.MOD_FLAGS["Shift"]
        if code is None:
            if len(k) == 1:
                self.text(k)  # 未知字符 (中文等) 走剪贴板粘贴
            return
        with self.lock:
            self._tap_key(code, flags)

    # ---- 输入文字: 剪贴板 + Cmd+V ----
    def text(self, s):
        if not s:
            return
        ok = False
        try:
            r = subprocess.run(["/usr/bin/pbcopy"], input=s.encode("utf-8"), timeout=4)
            ok = (r.returncode == 0)
        except Exception:  # noqa: BLE001
            ok = False
        if ok:
            flags = self._held_flags | self.MOD_FLAGS["Meta"]
            with self.lock:
                self._post_key(0x09, flags, True)   # V
                time.sleep(0.015)
                self._post_key(0x09, flags, False)
            return
        self._text_unicode(s)

    def _text_unicode(self, s):
        """兜底: CGEventKeyboardSetUnicodeString 直接注入 (每段 ≤20 个 UTF-16 码元)。"""
        if not hasattr(self.cg, "CGEventKeyboardSetUnicodeString"):
            return
        raw = s.encode("utf-16-le")
        units = [raw[i] | (raw[i + 1] << 8) for i in range(0, len(raw), 2)]
        with self.lock:
            for i in range(0, len(units), 20):
                chunk = units[i:i + 20]
                buf = (self.ct.c_uint16 * len(chunk))(*chunk)
                for down in (True, False):
                    ev = self.cg.CGEventCreateKeyboardEvent(None, 0, down)
                    if not ev:
                        continue
                    self.cg.CGEventKeyboardSetUnicodeString(ev, len(chunk), buf)
                    self.cg.CGEventPost(0, ev)
                    self.cf.CFRelease(ev)
                time.sleep(0.006)

    # ---- 捏合缩放: 应用内 Cmd + '=' / '-' ----
    def zoom(self, steps):
        n = int(round(float(steps)))
        if n == 0:
            return
        n = max(-40, min(40, n))
        code = MAC_KEY_LOWER["="] if n > 0 else MAC_KEY_LOWER["-"]
        flags = self.MOD_FLAGS["Meta"]
        reps = min(abs(n), 12)
        with self.lock:
            for _ in range(reps):
                self._tap_key(code, flags)
                time.sleep(0.045)
        print(f"[zoom] Mac 应用内 Cmd+{'+' if n > 0 else '-'} x{reps}", flush=True)


class PyAutoGUIMouse(BaseMouse):
    """非 Windows 平台兜底 (pip install pyautogui)。"""

    def __init__(self):
        import pyautogui
        pyautogui.FAILSAFE = False
        self.g = pyautogui

    def move(self, dx, dy):
        self.g.moveRel(dx, dy, duration=0)

    def button(self, action, button):
        b = {"left": "left", "right": "right", "middle": "middle"}[button]
        if action == "click":
            self.g.click(button=b)
        elif action == "down":
            self.g.mouseDown(button=b)
        else:
            self.g.mouseUp(button=b)

    def scroll(self, dx, dy):
        self.g.scroll(int(round(dy)))
        if abs(dx) >= 1:
            self.g.hscroll(int(round(dx)))

    def key(self, key, mods=None):
        mods = mods or []
        names = {"Meta": "win", "Control": "ctrl", "Shift": "shift", "Alt": "alt"}
        keys = [names.get(m, m.lower()) for m in mods]
        k = names.get(key, key.lower() if len(key) == 1 else key.lower())
        keys.append(k)
        if len(keys) == 1:
            self.g.press(keys[0])
        else:
            self.g.hotkey(*keys)

    def text(self, s):
        self.g.write(s, interval=0)


def create_mouse(dry_run: bool = False, log_path: str | None = None,
                 invert_scroll: bool = False) -> BaseMouse:
    if dry_run:
        return DryRunMouse(log_path)
    if sys.platform == "win32":
        try:
            return WindowsMouse()
        except Exception as e:  # noqa: BLE001
            print(f"[warn] Windows 输入后端初始化失败: {e}", file=sys.stderr)
    if sys.platform == "darwin":
        try:
            return MacMouse(invert_scroll=invert_scroll)
        except Exception as e:  # noqa: BLE001
            print(f"[warn] macOS 输入后端初始化失败: {e}", file=sys.stderr)
    try:
        return PyAutoGUIMouse()
    except ImportError:
        print("[error] 当前平台需要 pyautogui: pip install pyautogui", file=sys.stderr)
        raise SystemExit(1)


# ============================================================
# WebSocket 帧编解码
# ============================================================

def _recv_exact(rfile, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = rfile.read(n - len(buf))
        if not chunk:
            raise EOFError("connection closed")
        buf.extend(chunk)
    return bytes(buf)


def read_frame(rfile):
    b1, b2 = _recv_exact(rfile, 2)
    fin = (b1 & 0x80) != 0
    opcode = b1 & 0x0F
    masked = (b2 & 0x80) != 0
    length = b2 & 0x7F
    if length == 126:
        length = struct.unpack(">H", _recv_exact(rfile, 2))[0]
    elif length == 127:
        length = struct.unpack(">Q", _recv_exact(rfile, 8))[0]
    if length > MAX_FRAME:
        raise ValueError("frame too large")
    mask = _recv_exact(rfile, 4) if masked else b""
    payload = _recv_exact(rfile, length) if length else b""
    if masked:
        payload = bytes(b ^ mask[i % 4] for i, b in enumerate(payload))
    return fin, opcode, payload


def encode_frame(opcode: int, payload: bytes) -> bytes:
    header = bytearray()
    header.append(0x80 | opcode)
    n = len(payload)
    if n < 126:
        header.append(n)
    elif n < 65536:
        header.append(126)
        header.extend(struct.pack(">H", n))
    else:
        header.append(127)
        header.extend(struct.pack(">Q", n))
    header.extend(payload)
    return bytes(header)


def read_message(rfile):
    """返回 (data, kind); kind: text | binary | ping | pong | close"""
    frags = []
    kind = "binary"
    while True:
        fin, opcode, payload = read_frame(rfile)
        if opcode == 0x8:
            return payload, "close"
        if opcode == 0x9:
            return payload, "ping"
        if opcode == 0xA:
            return payload, "pong"
        if opcode == 0x1:
            kind = "text"
            frags.append(payload)
        elif opcode == 0x2:
            kind = "binary"
            frags.append(payload)
        elif opcode == 0x0:
            frags.append(payload)
        else:
            raise ValueError(f"unknown opcode {opcode}")
        if fin:
            return b"".join(frags), kind


# ============================================================
# 会话协议
# ============================================================

class Session:
    def __init__(self, rfile, sock, mouse: BaseMouse, hub: "Hub"):
        self.rfile = rfile
        self.sock = sock
        self.mouse = mouse
        self.hub = hub
        self.authed = not hub.pin_required
        self.id = f"{id(self):x}"
        self.started = time.time()
        self.send_lock = threading.Lock()
        self.move_acc = [0.0, 0.0]
        self._closed = False

    # ---- 发送 ----
    def send_frame(self, opcode: int, payload: bytes) -> None:
        data = encode_frame(opcode, payload)
        with self.send_lock:
            try:
                self.sock.sendall(data)
            except OSError:
                self._closed = True
                raise

    def send_json(self, obj: dict) -> None:
        self.send_frame(0x1, json.dumps(obj, ensure_ascii=False).encode("utf-8"))

    # ---- 主循环 ----
    def run(self) -> None:
        self.hub.register(self)
        ping_stop = threading.Event()
        ping_thread = threading.Thread(target=self._ping_loop, args=(ping_stop,), daemon=True)
        ping_thread.start()
        try:
            while not self._closed:
                data, kind = read_message(self.rfile)
                if kind == "close":
                    break
                if kind == "ping":
                    self.send_frame(0xA, data)
                    continue
                if kind == "pong":
                    continue
                if kind == "text":
                    self.dispatch(data.decode("utf-8", "replace"))
        except (EOFError, ConnectionError, OSError, ValueError) as e:
            print(f"[ws] session {self.id} closed: {e}")
        finally:
            ping_stop.set()
            self.hub.unregister(self)

    def _ping_loop(self, stop: threading.Event) -> None:
        while not stop.wait(25):
            try:
                self.send_frame(0x9, b"hb")
            except OSError:
                break

    # ---- 消息处理 ----
    def dispatch(self, raw: str) -> None:
        try:
            msg = json.loads(raw)
            if not isinstance(msg, dict):
                return
        except json.JSONDecodeError:
            return

        t = msg.get("type")
        if t == "auth":
            self.handle_auth(msg)
            return
        if t == "ping":
            self.send_json({"type": "pong", "t": msg.get("t")})
            return
        if not self.authed:
            self.send_json({"type": "error", "message": "unauthorized"})
            return

        try:
            if t == "move":
                dx = float(msg.get("dx", 0))
                dy = float(msg.get("dy", 0))
                self.move_acc[0] += dx
                self.move_acc[1] += dy
                ix = round(self.move_acc[0])
                iy = round(self.move_acc[1])
                if ix or iy:
                    self.move_acc[0] -= ix
                    self.move_acc[1] -= iy
                    self.mouse.move(ix, iy)
            elif t == "button":
                action = msg.get("action", "click")
                button = msg.get("button", "left")
                if action in ("down", "up", "click") and button in ("left", "right", "middle"):
                    self.mouse.button(action, button)
            elif t == "scroll":
                dx = float(msg.get("dx", 0))
                dy = float(msg.get("dy", 0))
                # 小数原样交给后端: WindowsMouse.scroll 按前台程序决定 小数高分辨率 / 累积整格
                if dx or dy:
                    self.mouse.scroll(dx, dy)
            elif t == "key":
                key = msg.get("key", "")
                mods = msg.get("mods") or []
                if key:
                    self.mouse.key(str(key), list(mods))
            elif t == "zoom":
                # 捏合缩放 (客户端已按整格累积): 应用内 Ctrl+滚轮 或 系统放大镜
                steps = float(msg.get("steps", 0))
                if steps:
                    self.mouse.zoom(steps)
            elif t == "mods":
                mods = msg.get("mods") or []
                down = bool(msg.get("down"))
                self.mouse.hold_mods(list(mods), down)
            elif t == "text":
                s = msg.get("text", "")
                if s:
                    # 日志留痕: 方便排查"手机说发了电脑没出现" (只记长度和前 20 字)
                    print(f"[ws] {self.id} 文本 {len(str(s))} 字: {str(s)[:20]!a}", flush=True)
                    self.mouse.text(str(s))
        except (ValueError, TypeError, OSError) as e:
            self.send_json({"type": "error", "message": str(e)})

    def handle_auth(self, msg: dict) -> None:
        pin = str(msg.get("pin", ""))
        if not self.hub.pin_required or pin == self.hub.pin:
            self.authed = True
            self.send_json({"type": "auth_ok", "version": VERSION})
            print(f"[ws] session {self.id} 已配对")
        else:
            self.send_json({"type": "auth_fail", "message": "配对码错误"})
            print(f"[ws] session {self.id} 配对码错误: {pin}")


class Hub:
    """连接与配置注册表 (供 /status 与鉴权使用)。"""

    def __init__(self, mouse: BaseMouse, pin: str | None):
        self.mouse = mouse
        self.pin = pin
        self.pin_required = pin is not None
        self.urls: list[str] = []
        self.sessions: dict = {}
        self.lock = threading.Lock()

    def register(self, s: Session) -> None:
        with self.lock:
            self.sessions[s.id] = s

    def unregister(self, s: Session) -> None:
        with self.lock:
            self.sessions.pop(s.id, None)

    def status(self) -> dict:
        with self.lock:
            clients = [
                {"id": s.id, "authed": s.authed, "connected_at": round(s.started, 3)}
                for s in self.sessions.values()
            ]
        return {
            "version": VERSION,
            "platform": sys.platform,
            "pin_required": self.pin_required,
            "clients": clients,
            "client_count": len(clients),
        }


# ============================================================
# HTTP 服务
# ============================================================

class TouchpadHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = f"PhoneTouchpad/{VERSION}"
    # 关闭 Nagle: 手机逐帧发来的小 scroll 包 (60~120 帧/秒) 立刻发出, 不被攒包成一阵一阵
    disable_nagle_algorithm = True

    # 安全: 禁止路径穿越
    def _safe_path(self, rel: str) -> str | None:
        rel = unquote(rel).lstrip("/")
        if rel in ("", "/"):
            rel = "index.html"
        full = os.path.normpath(os.path.join(STATIC_DIR, rel))
        if not full.startswith(os.path.normpath(STATIC_DIR) + os.sep):
            return None
        return full if os.path.isfile(full) else None

    def log_message(self, fmt, *args):
        print(f"[http] {self.address_string()} {fmt % args}")

    def do_GET(self):
        parsed = urlparse(self.path)
        path = parsed.path

        if path == "/ws" and self.headers.get("Upgrade", "").lower() == "websocket":
            self.handle_websocket()
            self.close_connection = True
            return

        if path == "/status":
            body = json.dumps(self.server.hub.status(), ensure_ascii=False).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)
            return

        if path == "/config":
            hub = self.server.hub
            is_local = self.client_address[0] in ("127.0.0.1", "::1", "localhost")
            payload = {
                "version": VERSION,
                "urls": hub.urls,
                "pin_required": hub.pin_required,
                # 配对码只告诉本机页面 (PC 端连接页), 不暴露给局域网其他设备
                "pin": hub.pin if (is_local and hub.pin_required) else None,
            }
            body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)
            return

        if path == "/connect":
            full = self._safe_path("connect.html")
        else:
            full = self._safe_path(path)

        if not full:
            self.send_error(404, "Not Found")
            return

        with open(full, "rb") as f:
            body = f.read()
        ext = os.path.splitext(full)[1].lower()
        self.send_response(200)
        self.send_header("Content-Type", MIME.get(ext, "application/octet-stream"))
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-cache")
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        self.send_error(405, "Use WebSocket /ws")

    # ---- WebSocket 握手 ----
    def handle_websocket(self):
        key = self.headers.get("Sec-WebSocket-Key")
        if not key:
            self.send_error(400, "Missing Sec-WebSocket-Key")
            return
        accept = base64.b64encode(
            hashlib.sha1((key + WS_GUID).encode("ascii")).digest()
        ).decode("ascii")
        self.send_response(101, "Switching Protocols")
        self.send_header("Upgrade", "websocket")
        self.send_header("Connection", "Upgrade")
        self.send_header("Sec-WebSocket-Accept", accept)
        self.end_headers()

        session = Session(self.rfile, self.connection, self.server.hub.mouse, self.server.hub)
        try:
            session.run()
        except Exception as e:  # noqa: BLE001
            print(f"[ws] session error: {e}")


class TouchpadServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, addr, hub: Hub):
        super().__init__(addr, TouchpadHandler)
        self.hub = hub


# ============================================================
# 启动
# ============================================================

def get_lan_ips() -> list[str]:
    ips = []
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("223.5.5.5", 53))
        ip = s.getsockname()[0]
        s.close()
        if ip and not ip.startswith("127."):
            ips.append(ip)
    except OSError:
        pass
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if ip and not ip.startswith("127.") and ip not in ips:
                ips.append(ip)
    except OSError:
        pass
    return ips or ["127.0.0.1"]


def main(argv=None):
    ap = argparse.ArgumentParser(description="手机触摸板 — 手机浏览器变身 PC 触摸板")
    ap.add_argument("--host", default="0.0.0.0", help="监听地址 (默认 0.0.0.0)")
    ap.add_argument("--port", type=int, default=8765, help="端口 (默认 8765)")
    ap.add_argument("--pin", default=None, help="指定 4 位配对码 (默认随机)")
    ap.add_argument("--no-pin", action="store_true", help="关闭配对码 (仅建议在可信网络使用)")
    ap.add_argument("--dry-run", action="store_true", help="测试模式, 不真正移动鼠标")
    ap.add_argument("--log-file", default=None, help="dry-run 事件日志 (jsonl)")
    ap.add_argument("--no-browser", action="store_true", help="启动时不自动打开浏览器")
    ap.add_argument("--invert-scroll", action="store_true", help="反转滚动方向 (macOS 方向不合习惯时用)")
    args = ap.parse_args(argv)

    if args.no_pin:
        pin = None
    elif args.pin:
        pin = str(args.pin).strip()
        if not (pin.isdigit() and 3 <= len(pin) <= 8):
            ap.error("--pin 需为 3-8 位数字")
    else:
        # 持久化配对码: 存到 .touchpad-pin, 下次启动沿用同一个 PIN,
        # 手机端保存过 PIN 就能自动重连 (否则每次重启 PIN 变, 手机要重新配对)
        pin_file = os.path.join(HERE, ".touchpad-pin")
        pin = ""
        try:
            if os.path.exists(pin_file):
                pin = open(pin_file, encoding="utf-8").read().strip()
        except OSError:
            pin = ""
        if not (pin.isdigit() and 3 <= len(pin) <= 8):
            pin = f"{random.randint(0, 9999):04d}"
            try:
                with open(pin_file, "w", encoding="utf-8") as f:
                    f.write(pin)
            except OSError:
                pass

    # 防止重复启动: Windows 下两个 server.py 能同时监听同一端口, 但只有先启动的那个收到连接,
    # 后开的 run.bat 窗口看起来"正常"却永远收不到手机 → 直接提示并退出。
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as _probe:
            _probe.settimeout(0.4)
            if _probe.connect_ex(("127.0.0.1", args.port)) == 0:
                print("=" * 56)
                print(f"  已经有一个 server.py 在运行 (端口 {args.port})")
                print("  不需要重复启动: 手机直接连它即可, 配对码保存在 .touchpad-pin")
                print("=" * 56)
                return 0
    except OSError:
        pass

    mouse = create_mouse(dry_run=args.dry_run, log_path=args.log_file,
                         invert_scroll=args.invert_scroll)
    hub = Hub(mouse, pin)

    try:
        httpd = TouchpadServer((args.host, args.port), hub)
    except OSError as e:
        print(f"[error] 端口 {args.port} 无法监听: {e}", file=sys.stderr)
        return 1

    ips = get_lan_ips()
    urls = [f"http://{ip}:{args.port}/" for ip in ips]
    hub.urls = urls
    connect_url = f"http://127.0.0.1:{args.port}/connect"

    print("=" * 56)
    print(f"  手机触摸板 Phone Touchpad v{VERSION}")
    print("=" * 56)
    if pin:
        print(f"  配对码 (PIN):  {pin}")
    else:
        print("  配对码:  已关闭 (--no-pin)")
    print()
    print("  手机与电脑连同一 WiFi, 在手机浏览器打开:")
    for u in urls:
        print(f"    {u}" + (f"?pin={pin}" if pin else ""))
    print()
    print(f"  电脑端连接页:  {connect_url}")
    if args.dry_run:
        print("  [dry-run] 不会真正移动鼠标")
    if sys.platform == "darwin" and not args.dry_run:
        print("  [macOS] 首次使用: 系统设置→隐私与安全性→辅助功能 里打开 终端/Python 的开关;")
        print("          防火墙弹窗点「允许」; 滚动方向不合习惯可在启动命令后加 --invert-scroll")
    print("=" * 56, flush=True)

    if not args.no_browser:
        threading.Timer(0.6, lambda: webbrowser.open(connect_url)).start()

    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        print("\n[exit] 已停止")
    finally:
        httpd.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
