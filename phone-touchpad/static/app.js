'use strict';

/* ================= 手机触摸板 · 客户端 ================= */

const VERSION = '1.0.0';
const $ = (id) => document.getElementById(id);

// ---------- 设置 ----------
const settings = {
  sensitivity: 1,
  scrollSensitivity: 1,
  naturalScroll: true,
  tapToClick: true,
  haptic: true,
  wakeLock: true,
};
try {
  Object.assign(settings, JSON.parse(localStorage.getItem('pt_settings') || '{}'));
} catch (_) { /* ignore */ }

function saveSettings() {
  localStorage.setItem('pt_settings', JSON.stringify(settings));
}

// ---------- 网络 ----------
let ws = null;
let authed = false;
let reconnectDelay = 600;
let reconnectTimer = null;

const statusEl = $('status');
const statusDot = $('statusDot');
const statusLabel = $('statusLabel');
const latencyEl = $('latency');

function setStatus(state, label) {
  statusEl.classList.remove('connected', 'disconnected');
  if (state) statusEl.classList.add(state);
  statusLabel.textContent = label;
}

function send(obj) {
  if (ws && ws.readyState === WebSocket.OPEN) {
    ws.send(JSON.stringify(obj));
    return true;
  }
  return false;
}

function wsUrl() {
  const proto = location.protocol === 'https:' ? 'wss://' : 'ws://';
  return proto + location.host + '/ws';
}

function connect() {
  clearTimeout(reconnectTimer);
  try {
    ws = new WebSocket(wsUrl());
  } catch (e) {
    scheduleReconnect();
    return;
  }
  setStatus('', '连接中…');

  ws.onopen = () => {
    reconnectDelay = 600;
    const pin = currentPin();
    send({ type: 'auth', pin: pin || '' });
  };

  ws.onmessage = (ev) => {
    let msg;
    try { msg = JSON.parse(ev.data); } catch (_) { return; }
    handleServerMsg(msg);
  };

  ws.onclose = () => {
    authed = false;
    setStatus('disconnected', '连接断开');
    scheduleReconnect();
  };

  ws.onerror = () => {
    try { ws.close(); } catch (_) { /* ignore */ }
  };
}

function scheduleReconnect() {
  clearTimeout(reconnectTimer);
  reconnectTimer = setTimeout(connect, reconnectDelay);
  reconnectDelay = Math.min(reconnectDelay * 1.6, 8000);
}

function handleServerMsg(msg) {
  switch (msg.type) {
    case 'auth_ok':
      authed = true;
      reconnectDelay = 600;
      setStatus('connected', '已连接');
      $('pinOverlay').hidden = true;
      latencyEl.textContent = '';
      if (currentPin()) localStorage.setItem('pt_pin', currentPin());
      showToast('已连接到电脑', 'ok');
      requestWakeLock();
      break;
    case 'auth_fail':
      authed = false;
      $('pinError').textContent = msg.message || '配对码错误';
      $('pinOverlay').hidden = false;
      pinBuffer = '';
      renderPinDots();
      break;
    case 'pong':
      if (msg.t) latencyEl.textContent = (Date.now() - msg.t) + ' ms';
      break;
    case 'error':
      if (msg.message === 'unauthorized') {
        $('pinOverlay').hidden = false;
      }
      break;
    default:
      break;
  }
}

// ---------- 配对码 ----------
let pinBuffer = '';
let lastAuthTry = 0;

function currentPin() {
  const urlPin = new URLSearchParams(location.search).get('pin');
  if (urlPin) return urlPin.trim();
  return localStorage.getItem('pt_pin') || '';
}

function renderPinDots() {
  const dots = $('pinDots').querySelectorAll('i');
  // 支持 4-8 位: 点的数量跟随输入长度
  const n = Math.max(4, pinBuffer.length);
  const wrap = $('pinDots');
  while (wrap.children.length < n) wrap.appendChild(document.createElement('i'));
  while (wrap.children.length > Math.max(4, pinBuffer.length) && wrap.children.length > 4) {
    wrap.removeChild(wrap.lastChild);
  }
  wrap.querySelectorAll('i').forEach((el, i) => {
    el.classList.toggle('fill', i < pinBuffer.length);
  });
}

function tryAuth(pin) {
  lastAuthTry = Date.now();
  send({ type: 'auth', pin });
}

document.querySelectorAll('#pinOverlay [data-digit]').forEach((btn) => {
  btn.addEventListener('click', () => {
    const d = btn.dataset.digit;
    $('pinError').textContent = '';
    if (d === 'clear') {
      pinBuffer = '';
    } else if (d === 'del') {
      pinBuffer = pinBuffer.slice(0, -1);
    } else if (pinBuffer.length < 8) {
      pinBuffer += d;
    }
    renderPinDots();
    if (pinBuffer.length >= 4 && Date.now() - lastAuthTry > 200) {
      tryAuth(pinBuffer);
    }
    haptic(6);
  });
});

// ---------- 触摸板手势 ----------
const pad = $('pad');
const padHint = $('padHint');

const gesture = {
  touches: new Map(),
  start: 0,
  maxCount: 0,
  moved: false,
  dragging: false,
  wasDrag: false,
  longPressTimer: null,
  scrollLast: null,
  lastTapAt: 0,
  dragToggle: false,
};

const TAP_MAX_MS = 260;
const TAP_SLOP = 14;
const DOUBLE_TAP_MS = 320;
const LONG_PRESS_MS = 350;
const PX_PER_NOTCH = 58;

function haptic(ms) {
  if (settings.haptic && navigator.vibrate) {
    try { navigator.vibrate(ms); } catch (_) { /* ignore */ }
  }
}

function sendMove(dx, dy) {
  if (!authed || (!dx && !dy)) return;
  send({ type: 'move', dx: round2(dx), dy: round2(dy) });
}

function sendScroll(dxPx, dyPx) {
  if (!authed) return;
  const k = settings.scrollSensitivity / PX_PER_NOTCH;
  const sign = settings.naturalScroll ? 1 : -1;
  const ny = sign * dyPx * k;
  const nx = -sign * dxPx * k;
  if (Math.abs(ny) > 0.002 || Math.abs(nx) > 0.002) {
    send({ type: 'scroll', dx: round3(nx), dy: round3(ny) });
  }
}

const round2 = (v) => Math.round(v * 100) / 100;
const round3 = (v) => Math.round(v * 1000) / 1000;

function firstTouch() {
  return gesture.touches.values().next().value;
}

function padTouchStart(e) {
  e.preventDefault();
  hideHint();
  const now = performance.now();
  const wasEmpty = gesture.touches.size === 0;
  for (const t of e.changedTouches) {
    gesture.touches.set(t.identifier, {
      x: t.clientX, y: t.clientY,
      startX: t.clientX, startY: t.clientY,
      startTime: now,
      moved: false,
      dragging: false,
    });
  }
  gesture.maxCount = Math.max(gesture.maxCount, gesture.touches.size);

  if (wasEmpty) {
    gesture.start = now;
    gesture.moved = false;
    gesture.wasDrag = false;
    pad.classList.add('active');

    clearTimeout(gesture.longPressTimer);
    if (gesture.dragToggle) {
      startDrag(firstTouch());
    } else {
      gesture.longPressTimer = setTimeout(() => {
        const t = firstTouch();
        if (t && !t.moved && gesture.touches.size === 1) startDrag(t);
      }, LONG_PRESS_MS);
    }
  } else {
    clearTimeout(gesture.longPressTimer);
    if (gesture.dragging) endDrag();
    if (gesture.touches.size === 2) {
      const [a, b] = [...gesture.touches.values()];
      gesture.scrollLast = { x: (a.x + b.x) / 2, y: (a.y + b.y) / 2 };
    }
  }
}

function startDrag(t) {
  if (!t || gesture.dragging) return;
  t.dragging = true;
  gesture.dragging = true;
  gesture.wasDrag = true;
  send({ type: 'button', action: 'down', button: 'left' });
  haptic(18);
  pad.classList.add('active');
}

function endDrag() {
  if (!gesture.dragging) return;
  gesture.dragging = false;
  for (const t of gesture.touches.values()) t.dragging = false;
  send({ type: 'button', action: 'up', button: 'left' });
}

function padTouchMove(e) {
  e.preventDefault();
  if (gesture.touches.size === 1) {
    for (const ct of e.changedTouches) {
      const t = gesture.touches.get(ct.identifier);
      if (!t) continue;
      const dx = ct.clientX - t.x;
      const dy = ct.clientY - t.y;
      t.x = ct.clientX;
      t.y = ct.clientY;
      if (!t.moved &&
          Math.abs(ct.clientX - t.startX) + Math.abs(ct.clientY - t.startY) > TAP_SLOP) {
        t.moved = true;
        gesture.moved = true;
        clearTimeout(gesture.longPressTimer);
      }
      if (t.moved) sendMove(dx * settings.sensitivity, dy * settings.sensitivity);
    }
  } else if (gesture.touches.size >= 2) {
    for (const ct of e.changedTouches) {
      const t = gesture.touches.get(ct.identifier);
      if (!t) continue;
      t.x = ct.clientX;
      t.y = ct.clientY;
      t.moved = true;
    }
    gesture.moved = true;
    const vals = [...gesture.touches.values()].slice(0, 2);
    const cx = (vals[0].x + vals[1].x) / 2;
    const cy = (vals[0].y + vals[1].y) / 2;
    if (gesture.scrollLast) {
      sendScroll(cx - gesture.scrollLast.x, cy - gesture.scrollLast.y);
    }
    gesture.scrollLast = { x: cx, y: cy };
  }
}

function padTouchEnd(e) {
  e.preventDefault();
  const now = performance.now();
  for (const ct of e.changedTouches) {
    const t = gesture.touches.get(ct.identifier);
    if (t && t.dragging) endDrag();
    gesture.touches.delete(ct.identifier);
  }
  clearTimeout(gesture.longPressTimer);
  if (gesture.touches.size < 2) gesture.scrollLast = null;

  if (gesture.touches.size > 0) return;

  pad.classList.remove('active');
  const dur = now - gesture.start;

  if (!gesture.moved && !gesture.wasDrag && !gesture.dragging &&
      dur < TAP_MAX_MS && settings.tapToClick) {
    const n = gesture.maxCount;
    if (n === 1) {
      if (now - gesture.lastTapAt < DOUBLE_TAP_MS) {
        send({ type: 'button', action: 'click', button: 'left' });
        send({ type: 'button', action: 'click', button: 'left' });
        gesture.lastTapAt = 0;
      } else {
        send({ type: 'button', action: 'click', button: 'left' });
        gesture.lastTapAt = now;
      }
    } else if (n === 2) {
      send({ type: 'button', action: 'click', button: 'right' });
      gesture.lastTapAt = 0;
    } else if (n === 3) {
      send({ type: 'button', action: 'click', button: 'middle' });
      gesture.lastTapAt = 0;
    }
    haptic(8);
  } else {
    gesture.lastTapAt = 0;
  }

  gesture.maxCount = 0;
  gesture.moved = false;
}

function hideHint() {
  if (padHint && !padHint.classList.contains('hide')) {
    padHint.classList.add('hide');
    setTimeout(() => { if (padHint) padHint.style.display = 'none'; }, 550);
  }
}

pad.addEventListener('touchstart', padTouchStart, { passive: false });
pad.addEventListener('touchmove', padTouchMove, { passive: false });
pad.addEventListener('touchend', padTouchEnd, { passive: false });
pad.addEventListener('touchcancel', padTouchEnd, { passive: false });
pad.addEventListener('contextmenu', (e) => e.preventDefault());

// 桌面预览: 鼠标模拟单指 (自算位移, 不依赖 movementX — 合成事件常为 0)
let mouseDown = false;
let mouseLast = null;
let mouseMovedPx = 0;

pad.addEventListener('mousedown', (e) => {
  if (e.button !== 0) return;
  e.preventDefault();
  mouseDown = true;
  mouseLast = { x: e.clientX, y: e.clientY };
  mouseMovedPx = 0;
  pad.classList.add('active');
  hideHint();
});
window.addEventListener('mousemove', (e) => {
  if (!mouseDown || !mouseLast) return;
  const dx = e.clientX - mouseLast.x;
  const dy = e.clientY - mouseLast.y;
  mouseLast = { x: e.clientX, y: e.clientY };
  mouseMovedPx += Math.abs(dx) + Math.abs(dy);
  sendMove(dx * settings.sensitivity, dy * settings.sensitivity);
});
window.addEventListener('mouseup', (e) => {
  if (e.button !== 0) return;
  if (mouseDown) {
    mouseDown = false;
    mouseLast = null;
    pad.classList.remove('active');
    // 拖动过就不算单击
    if (mouseMovedPx < 8) send({ type: 'button', action: 'click', button: 'left' });
  }
});
pad.addEventListener('auxclick', (e) => {
  if (e.button === 1) send({ type: 'button', action: 'click', button: 'middle' });
  if (e.button === 2) send({ type: 'button', action: 'click', button: 'right' });
});

// ---------- 工具栏按钮 ----------
document.querySelectorAll('[data-btn]').forEach((btn) => {
  const button = btn.dataset.btn;
  const down = (e) => {
    e.preventDefault();
    btn.classList.add('pressed');
    send({ type: 'button', action: 'down', button });
    haptic(10);
  };
  const up = (e) => {
    e.preventDefault();
    btn.classList.remove('pressed');
    send({ type: 'button', action: 'up', button });
  };
  btn.addEventListener('touchstart', down, { passive: false });
  btn.addEventListener('touchend', up);
  btn.addEventListener('touchcancel', up);
  btn.addEventListener('mousedown', down);
  btn.addEventListener('mouseup', up);
});

$('btnDrag').addEventListener('click', () => {
  gesture.dragToggle = !gesture.dragToggle;
  $('btnDrag').classList.toggle('on', gesture.dragToggle);
  if (!gesture.dragToggle && gesture.dragging) endDrag();
  showToast(gesture.dragToggle ? '拖拽模式已开启：按住即拖动' : '拖拽模式已关闭', 'ok');
  haptic(12);
});

// ---------- 设置面板 ----------
const settingsPanel = $('settingsPanel');
$('btnSettings').addEventListener('click', () => {
  settingsPanel.hidden = !settingsPanel.hidden;
  $('kbdPanel').hidden = true;
});
$('btnCloseSettings').addEventListener('click', () => { settingsPanel.hidden = true; });

function bindRange(id, key, labelId) {
  const el = $(id);
  el.value = settings[key];
  $(labelId).textContent = Number(settings[key]).toFixed(1);
  el.addEventListener('input', () => {
    settings[key] = parseFloat(el.value);
    $(labelId).textContent = settings[key].toFixed(1);
    saveSettings();
  });
}
bindRange('sens', 'sensitivity', 'sensVal');
bindRange('scrollSens', 'scrollSensitivity', 'scrollSensVal');

function bindToggle(id, key, onChange) {
  const el = $(id);
  el.classList.toggle('on', !!settings[key]);
  el.setAttribute('aria-checked', String(!!settings[key]));
  el.addEventListener('click', () => {
    settings[key] = !settings[key];
    el.classList.toggle('on', settings[key]);
    el.setAttribute('aria-checked', String(settings[key]));
    saveSettings();
    if (onChange) onChange(settings[key]);
    haptic(8);
  });
}
bindToggle('tglNatural', 'naturalScroll');
bindToggle('tglTap', 'tapToClick');
bindToggle('tglHaptic', 'haptic');
bindToggle('tglWake', 'wakeLock', (on) => {
  if (on) requestWakeLock();
  else if (wakeLock) { wakeLock.release?.(); wakeLock = null; }
});

// ---------- 键盘面板 ----------
const kbdPanel = $('kbdPanel');
const kbdInput = $('kbdInput');
let composing = false;

$('btnKbd').addEventListener('click', () => {
  kbdPanel.hidden = !kbdPanel.hidden;
  settingsPanel.hidden = true;
  if (!kbdPanel.hidden) {
    setTimeout(() => kbdInput.focus(), 60);
  }
});
$('btnCloseKbd').addEventListener('click', () => {
  kbdPanel.hidden = true;
  kbdInput.blur();
});

kbdInput.addEventListener('compositionstart', () => { composing = true; });
kbdInput.addEventListener('compositionend', (e) => {
  composing = false;
  if (e.data) send({ type: 'text', text: e.data });
  kbdInput.value = '';
});
kbdInput.addEventListener('beforeinput', (e) => {
  if (composing || e.isComposing) return;
  if (e.inputType === 'insertText' && e.data) {
    e.preventDefault();
    send({ type: 'text', text: e.data });
  } else if (e.inputType === 'deleteContentBackward') {
    e.preventDefault();
    send({ type: 'key', key: 'Backspace' });
  } else if (e.inputType === 'deleteContentForward') {
    e.preventDefault();
    send({ type: 'key', key: 'Delete' });
  } else if (e.inputType === 'insertLineBreak' || e.inputType === 'insertParagraph') {
    e.preventDefault();
    send({ type: 'key', key: 'Enter' });
  }
});
kbdInput.addEventListener('keydown', (e) => {
  if (composing || e.isComposing) return;
  const handled = ['Enter', 'Tab', 'Escape', 'Backspace', 'Delete',
                   'ArrowUp', 'ArrowDown', 'ArrowLeft', 'ArrowRight'];
  if (handled.includes(e.key)) {
    e.preventDefault();
    send({ type: 'key', key: e.key });
    if (e.key === 'Backspace' || e.key === 'Delete') {
      // beforeinput 会被 preventDefault 抑制, 无需去重
    }
  }
});

document.querySelectorAll('.key').forEach((btn) => {
  btn.addEventListener('click', () => {
    if (btn.dataset.combo) {
      const [mod, key] = btn.dataset.combo.split('+');
      send({ type: 'key', key, mods: [mod] });
    } else if (btn.dataset.key) {
      send({ type: 'key', key: btn.dataset.key });
    }
    haptic(8);
    kbdInput.focus();
  });
});

// ---------- 全屏 ----------
const appEl = $('app');
$('btnFullscreen').addEventListener('click', async () => {
  try {
    if (!document.fullscreenElement) {
      await (document.documentElement.requestFullscreen?.() ||
             document.documentElement.webkitRequestFullscreen?.());
    } else {
      await (document.exitFullscreen?.() || document.webkitExitFullscreen?.());
    }
  } catch (_) { /* ignore */ }
});
$('btnExitFullscreen').addEventListener('click', async () => {
  try {
    await (document.exitFullscreen?.() || document.webkitExitFullscreen?.());
  } catch (_) { /* ignore */ }
});
document.addEventListener('fullscreenchange', () => {
  appEl.classList.toggle('fullscreen', !!document.fullscreenElement);
});

// ---------- Wake Lock ----------
let wakeLock = null;
async function requestWakeLock() {
  if (!settings.wakeLock || !('wakeLock' in navigator)) return;
  try {
    wakeLock = await navigator.wakeLock.request('screen');
  } catch (_) { /* ignore */ }
}
document.addEventListener('visibilitychange', () => {
  if (document.visibilityState === 'visible') requestWakeLock();
});

// ---------- Toast ----------
let toastTimer = null;
function showToast(text, kind) {
  const el = $('toast');
  el.textContent = text;
  el.hidden = false;
  el.style.borderColor = kind === 'ok' ? 'rgba(52,211,153,0.45)' : 'rgba(251,113,133,0.45)';
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { el.hidden = true; }, 2200);
}

// ---------- 延迟探测 ----------
setInterval(() => {
  if (authed) send({ type: 'ping', t: Date.now() });
}, 5000);

// ---------- 杂项: 禁用系统手势 ----------
document.addEventListener('gesturestart', (e) => e.preventDefault());
document.addEventListener('dblclick', (e) => e.preventDefault(), { passive: false });

// ---------- 启动 ----------
renderPinDots();
connect();
// 若 3 秒后仍未配对成功, 提示检查网络/配对码
setTimeout(() => {
  if (!authed) showToast('正在连接电脑…请确认手机与电脑在同一 WiFi', 'warn');
}, 3000);
