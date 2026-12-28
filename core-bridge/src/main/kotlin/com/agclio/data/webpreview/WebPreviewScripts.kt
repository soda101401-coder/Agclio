package com.agclio.data.webpreview

/**
 * Zero-dependency ES2020 JavaScript runtime injected into the in-app Dev Preview WebView.
 *
 * Provides:
 * - Idempotent ring-buffered capture of console logs, uncaught errors, and fetch/XHR traffic
 *   with sensitive URL/body redaction, in-flight tracking, and optional API slow/offline sim.
 * - Automatic `<vite-error-overlay>` and Next.js `<nextjs-portal>` Shadow DOM capture.
 * - Read-only Vite/Next HMR WebSocket tap for live update pulse + post-HMR DOM mutation flash.
 * - Compact interactive accessibility/DOM snapshot with `@eN` refs + modal isolation.
 * - React-controlled-input-safe `click`/`type`/`scroll` emitting target rects for
 *   native Compose agent action highlights + DOM/network wait signals.
 * - Multi-element touch Pin Mode with ancestor breadcrumb re-targeting, Shadow DOM box-model
 *   visualizer, and multi-framework source resolution.
 * - Pure-JS layout/mobile health audit, SPA route history tracking, color-scheme/motion
 *   emulators, client-state cleanup, and on-demand Eruda DevTools toggle.
 */
object WebPreviewScripts {

    const val BRIDGE_OBJECT_NAME = "agclioPreviewBridge"

    val PROBE_JS: String = """
(() => {
  if (window.__agclioPreview && window.__agclioPreview.__installed) {
    return window.__agclioPreview;
  }
  const MAX_CONSOLE = 100;
  const MAX_NET = 50;
  const consoleLogs = [];
  const networkLogs = [];
  const inFlight = new Set();
  const refToEl = new Map();
  const elToRef = new WeakMap();
  let nextRefId = 1;
  let lastMutationTs = performance.now();
  let pickerActive = false;
  let pickerOverlay = null;
  let pickerCleanup = null;
  const pinBadges = [];
  let erudaActive = false;
  let lastErrorOverlaySig = '';
  let boxModelEnabled = true;
  let hmrFlashEnabled = true;
  let colorSchemeMode = 'system';
  let motionPaused = false;
  let networkSimMode = 'normal';
  const REDACT_PARAM_RE = /^(token|access_token|auth|apikey|api_key|signature|sig|password|passwd|secret|code|jwt|session_id)$/i;
  const REDACT_BODY_RE = /"(password|passwd|secret|token|access_token|refresh_token|authorization|cookie|otp|pin|cvv|card_?number)"\s*:\s*"[^"]*"/gi;
  const IGNORE_SETTLE_RE = /hot-update|@vite|__webpack_hmr|__vite_ping|_next\/webpack-hmr|\.sse|eventsource/i;
  function trunc(str, max) {
    if (typeof str !== 'string') str = String(str == null ? '' : str);
    return str.length > max ? str.slice(0, max) + '…' : str;
  }
  function redactUrl(raw) {
    try {
      const u = new URL(raw, location.href);
      let changed = false;
      for (const [k] of u.searchParams) {
        if (REDACT_PARAM_RE.test(k)) {
          u.searchParams.set(k, '<redacted>');
          changed = true;
        }
      }
      return trunc(changed ? u.toString() : raw, 300);
    } catch (_) {
      return trunc(String(raw || ''), 300);
    }
  }
  function redactBody(raw) {
    return trunc(String(raw || '').replace(REDACT_BODY_RE, '"$1":"<redacted>"'), 768);
  }
  function safeSerialize(val, maxLen) {
    if (typeof val === 'string') return trunc(val, maxLen);
    if (val instanceof Error) return trunc(val.stack || val.message || String(val), maxLen);
    if (val && typeof val === 'object' && val.nodeType === 1) {
      const id = val.id ? '#' + val.id : '';
      return '<' + val.tagName.toLowerCase() + id + '>';
    }
    try {
      const seen = new WeakSet();
      const s = JSON.stringify(val, (_, v) => {
        if (typeof v === 'bigint') return String(v);
        if (v instanceof Error) return v.stack || v.message;
        if (v && typeof v === 'object') {
          if (seen.has(v)) return '[Circular]';
          seen.add(v);
        }
        return v;
      });
      return trunc(s === undefined ? String(val) : s, maxLen);
    } catch (_) {
      return trunc(String(val), maxLen);
    }
  }
  function pushCapped(arr, item, max) {
    arr.push(item);
    if (arr.length > max) arr.shift();
  }
  function notifyHost(payload) {
    try {
      const b = window.$BRIDGE_OBJECT_NAME;
      if (b && typeof b.postMessage === 'function') {
        b.postMessage(JSON.stringify(payload));
      }
    } catch (_) {}
  }
  // Arm one notification per outstanding check. Idle pages send no mutation traffic.
  let domWaitUntil = 0;
  let networkWaitUntil = 0;
  function wakeWait(network) {
    if (performance.now() >= (network ? networkWaitUntil : domWaitUntil)) return;
    if (network) networkWaitUntil = 0;
    else domWaitUntil = 0;
    notifyHost({ type: 'waitChanged' });
  }
  function pushConsole(level, text) {
    const entry = { ts: Date.now(), level, text: trunc(text, 512) };
    pushCapped(consoleLogs, entry, MAX_CONSOLE);
    if (level === 'error') {
      notifyHost({ type: 'stats', consoleErrors: countErrors(), networkErrors: countNetErrors() });
    }
  }
  function countErrors() {
    let n = 0;
    for (let i = 0; i < consoleLogs.length; i++) if (consoleLogs[i].level === 'error') n++;
    return n;
  }
  function countNetErrors() {
    let n = 0;
    for (let i = 0; i < networkLogs.length; i++) {
      const s = networkLogs[i].status;
      if (s === 0 || s >= 400) n++;
    }
    return n;
  }
  ['log', 'warn', 'error', 'info'].forEach((level) => {
    const orig = console[level];
    if (typeof orig !== 'function') return;
    console[level] = function (...args) {
      try {
        const msg = args.map((a) => safeSerialize(a, 512)).join(' ');
        pushConsole(level, msg);
      } catch (_) {}
      return orig.apply(this, args);
    };
  });
  window.addEventListener('error', (e) => {
    try {
      if (e instanceof ErrorEvent) {
        const loc = e.filename ? (' (' + e.filename + ':' + e.lineno + ':' + e.colno + ')') : '';
        pushConsole('error', (e.error && e.error.stack) || ((e.message || 'Uncaught error') + loc));
      } else if (e.target && (e.target.src || e.target.href)) {
        pushConsole('error', 'Resource load failed: ' + (e.target.src || e.target.href));
      }
    } catch (_) {}
  }, true);
  window.addEventListener('unhandledrejection', (e) => {
    try {
      pushConsole('error', 'UnhandledRejection: ' + safeSerialize(e.reason, 512));
    } catch (_) {}
  });
  // Read-only Vite / Next.js HMR WebSocket tap for live pulse + mutation flash
  if (typeof window.WebSocket === 'function' && !window.WebSocket.__agclioTapped) {
    const OrigWS = window.WebSocket;
    const WrappedWS = function (url, protocols) {
      const ws = protocols !== undefined ? new OrigWS(url, protocols) : new OrigWS(url);
      try {
        const urlStr = String(url || '');
        const protoStr = Array.isArray(protocols) ? protocols.join(',') : String(protocols || '');
        if (/vite-hmr/i.test(protoStr) || /_next\/webpack-hmr|__webpack_hmr/i.test(urlStr)) {
          ws.addEventListener('message', (ev) => {
            try {
              const d = typeof ev.data === 'string' ? JSON.parse(ev.data) : null;
              const t = d && (d.type || d.action);
              if (t === 'update' || t === 'full-reload' || t === 'built' || t === 'sync') {
                notifyHost({ type: 'hmr', event: 'updated', ts: Date.now() });
                if (hmrFlashEnabled) triggerMutationFlash(1500);
              } else if (t === 'connected') {
                notifyHost({ type: 'hmr', event: 'connected', ts: Date.now() });
              }
            } catch (_) {}
          });
          ws.addEventListener('close', () => {
            notifyHost({ type: 'hmr', event: 'disconnected', ts: Date.now() });
          });
        }
      } catch (_) {}
      return ws;
    };
    WrappedWS.prototype = OrigWS.prototype;
    Object.assign(WrappedWS, OrigWS);
    WrappedWS.__agclioTapped = true;
    window.WebSocket = WrappedWS;
  }
  // SPA route history tracking
  let lastRouteReported = '';
  function reportRoute() {
    try {
      const p = (location.pathname || '/') + (location.search || '') + (location.hash || '');
      if (p && p !== lastRouteReported) {
        lastRouteReported = p;
        notifyHost({ type: 'route', path: trunc(p, 160) });
      }
    } catch (_) {}
  }
  try {
    const origPush = history.pushState;
    const origReplace = history.replaceState;
    history.pushState = function () {
      const r = origPush.apply(this, arguments);
      reportRoute();
      return r;
    };
    history.replaceState = function () {
      const r = origReplace.apply(this, arguments);
      reportRoute();
      return r;
    };
    window.addEventListener('popstate', reportRoute);
    window.addEventListener('hashchange', reportRoute);
    reportRoute();
  } catch (_) {}
  // Watch <vite-error-overlay> and Next.js <nextjs-portal> open Shadow DOM
  function inspectErrorOverlays() {
    try {
      const viteOv = document.querySelector('vite-error-overlay');
      if (viteOv && viteOv.shadowRoot) {
        const sr = viteOv.shadowRoot;
        const msg = (sr.querySelector('.message-body')?.textContent || '').trim();
        const plugin = (sr.querySelector('.plugin')?.textContent || '').trim();
        const file = (sr.querySelector('.file')?.textContent || '').trim();
        const frame = (sr.querySelector('.frame')?.textContent || '').trim();
        const stack = (sr.querySelector('.stack')?.textContent || '').trim();
        const sig = 'vite|' + msg + '|' + file;
        if (msg && sig !== lastErrorOverlaySig) {
          lastErrorOverlaySig = sig;
          notifyHost({
            type: 'viteOverlay', url: location.href,
            plugin: trunc(plugin, 120), message: trunc(msg, 400),
            file: trunc(file, 200), frame: trunc(frame, 600), stack: trunc(stack, 800),
          });
        }
        return;
      }
      const nextPortal = document.querySelector('nextjs-portal');
      if (nextPortal && nextPortal.shadowRoot) {
        const sr = nextPortal.shadowRoot;
        const dlg = sr.querySelector('[data-nextjs-dialog-overlay], [data-nextjs-toast], [role="dialog"]');
        const rawText = (dlg ? dlg.textContent : sr.textContent || '').trim().replace(/\s+/g, ' ');
        if (rawText && /error|unhandled|hydration|failed|exception/i.test(rawText)) {
          const sig = 'next|' + rawText.slice(0, 120);
          if (sig !== lastErrorOverlaySig) {
            lastErrorOverlaySig = sig;
            notifyHost({
              type: 'viteOverlay', url: location.href,
              plugin: 'Next.js', message: trunc(rawText, 400),
              file: '', frame: '', stack: trunc(rawText, 800),
            });
          }
          return;
        }
      }
      if (lastErrorOverlaySig) {
        lastErrorOverlaySig = '';
        notifyHost({ type: 'viteOverlayCleared' });
      }
    } catch (_) {}
  }
  try {
    const domObserver = new MutationObserver(() => {
      lastMutationTs = performance.now();
      wakeWait(false);
      inspectErrorOverlays();
    });
    domObserver.observe(document.documentElement, { childList: true, subtree: true, attributes: true, characterData: true });
    inspectErrorOverlays();
  } catch (_) {}
  if (typeof window.fetch === 'function') {
    const origFetch = window.fetch;
    window.fetch = function (input, init) {
      const start = performance.now();
      const rawUrl = typeof input === 'string' ? input : (input instanceof URL ? input.href : (input && input.url) || '');
      const url = redactUrl(rawUrl);
      const method = ((init && init.method) || (input && typeof input === 'object' && input.method) || 'GET').toUpperCase();
      const bypassSim = IGNORE_SETTLE_RE.test(rawUrl);
      if (!bypassSim && networkSimMode === 'offline') {
        pushCapped(networkLogs, { ts: Date.now(), method, url, status: 0, ok: false, error: 'Simulated Offline', ms: 0 }, MAX_NET);
        notifyHost({ type: 'stats', consoleErrors: countErrors(), networkErrors: countNetErrors() });
        return Promise.reject(new TypeError('Failed to fetch (Simulated Offline)'));
      }
      const runFetch = () => {
        const tracker = { url, t0: start };
        inFlight.add(tracker);
        return origFetch.apply(this, arguments).then((res) => {
          inFlight.delete(tracker);
          wakeWait(true);
          try {
            const entry = {
              ts: Date.now(), method, url, status: res.status, ok: res.ok,
              ms: Math.round(performance.now() - start),
            };
            pushCapped(networkLogs, entry, MAX_NET);
            if (!res.ok) {
              const ct = (res.headers && res.headers.get('content-type')) || '';
              if (res.body && !res.bodyUsed && res.type !== 'opaque' && /json|text|xml|javascript/i.test(ct) && !/event-stream/i.test(ct)) {
                res.clone().text().then((t) => { entry.body = redactBody(t); }).catch(() => {});
              }
              notifyHost({ type: 'stats', consoleErrors: countErrors(), networkErrors: countNetErrors() });
            }
          } catch (_) {}
          return res;
        }, (err) => {
          inFlight.delete(tracker);
          wakeWait(true);
          try {
            pushCapped(networkLogs, {
              ts: Date.now(), method, url, status: 0, ok: false,
              error: err && err.name === 'AbortError' ? 'AbortError' : trunc(String(err), 200),
              ms: Math.round(performance.now() - start),
            }, MAX_NET);
            notifyHost({ type: 'stats', consoleErrors: countErrors(), networkErrors: countNetErrors() });
          } catch (_) {}
          throw err;
        });
      };
      if (!bypassSim && networkSimMode === 'slow') {
        return new Promise((resolve, reject) => setTimeout(() => runFetch().then(resolve, reject), 1400));
      }
      return runFetch();
    };
  }
  if (typeof XMLHttpRequest !== 'undefined') {
    const xhrMeta = new WeakMap();
    const origOpen = XMLHttpRequest.prototype.open;
    const origSend = XMLHttpRequest.prototype.send;
    XMLHttpRequest.prototype.open = function (method, url) {
      try {
        xhrMeta.set(this, { method: String(method || 'GET').toUpperCase(), rawUrl: String(url || ''), url: redactUrl(String(url || '')) });
      } catch (_) {}
      return origOpen.apply(this, arguments);
    };
    XMLHttpRequest.prototype.send = function () {
      const start = performance.now();
      const m = xhrMeta.get(this) || { method: 'GET', rawUrl: '', url: '' };
      const bypassSim = IGNORE_SETTLE_RE.test(m.rawUrl);
      if (!bypassSim && networkSimMode === 'offline') {
        pushCapped(networkLogs, { ts: Date.now(), method: m.method, url: m.url, status: 0, ok: false, error: 'Simulated Offline', ms: 0 }, MAX_NET);
        notifyHost({ type: 'stats', consoleErrors: countErrors(), networkErrors: countNetErrors() });
        setTimeout(() => { try { this.dispatchEvent(new Event('error')); this.dispatchEvent(new Event('loadend')); } catch (_) {} }, 10);
        return;
      }
      const tracker = { url: m.url, t0: start };
      inFlight.add(tracker);
      this.addEventListener('loadend', () => {
        inFlight.delete(tracker);
        wakeWait(true);
        try {
          const status = this.status || 0;
          const entry = {
            ts: Date.now(), method: m.method, url: m.url, status,
            ok: status >= 200 && status < 400, ms: Math.round(performance.now() - start),
          };
          if (!entry.ok && (this.responseType === '' || this.responseType === 'text')) {
            entry.body = redactBody(this.responseText || '');
          }
          pushCapped(networkLogs, entry, MAX_NET);
          if (!entry.ok) {
            notifyHost({ type: 'stats', consoleErrors: countErrors(), networkErrors: countNetErrors() });
          }
        } catch (_) {}
      }, { once: true });
      const args = arguments;
      if (!bypassSim && networkSimMode === 'slow') {
        setTimeout(() => { try { origSend.apply(this, args); } catch (_) {} }, 1400);
        return;
      }
      return origSend.apply(this, args);
    };
  }
  const INTERACTIVE_SEL = [
    'a[href]', 'button', 'input:not([type="hidden"])', 'select', 'textarea', 'summary',
    '[role="button"]', '[role="link"]', '[role="checkbox"]', '[role="radio"]',
    '[role="switch"]', '[role="tab"]', '[role="textbox"]', '[role="combobox"]',
    '[role="menuitem"]', '[role="option"]', '[onclick]', '[contenteditable="true"]',
    '[tabindex]:not([tabindex="-1"])'
  ].join(',');
  function isVisible(el, inViewportOnly) {
    if (el.closest?.('[data-agclio-ignore], .eruda-container')) return false;
    const r = el.getBoundingClientRect();
    if (r.width === 0 || r.height === 0) return false;
    if (inViewportOnly && (r.bottom < 0 || r.right < 0 || r.top > window.innerHeight || r.left > window.innerWidth)) {
      return false;
    }
    if (typeof el.checkVisibility === 'function') {
      if (!el.checkVisibility({ opacityProperty: true, visibilityProperty: true, contentVisibilityAuto: true })) {
        return false;
      }
    } else {
      const cs = getComputedStyle(el);
      if (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse' || parseFloat(cs.opacity) === 0) {
        return false;
      }
    }
    if (r.top < window.innerHeight && r.bottom > 0 && r.left < window.innerWidth && r.right > 0) {
      const cx = Math.min(Math.max(r.left + r.width / 2, 1), window.innerWidth - 1);
      const cy = Math.min(Math.max(r.top + r.height / 2, 1), window.innerHeight - 1);
      const hit = document.elementFromPoint(cx, cy);
      if (hit && hit !== el && !el.contains(hit) && !hit.contains(el) && !hit.closest?.('[data-agclio-ignore]')) return false;
    }
    return true;
  }
  function accessibleName(el) {
    const aria = el.getAttribute('aria-label');
    if (aria && aria.trim()) return trunc(aria.trim().replace(/\s+/g, ' '), 60);
    const labelledBy = el.getAttribute('aria-labelledby');
    if (labelledBy) {
      const t = labelledBy.split(/\s+/).map((id) => document.getElementById(id)?.textContent || '').join(' ').trim();
      if (t) return trunc(t.replace(/\s+/g, ' '), 60);
    }
    if (el.id) {
      const lbl = document.querySelector('label[for="' + CSS.escape(el.id) + '"]');
      if (lbl && lbl.textContent) return trunc(lbl.textContent.trim().replace(/\s+/g, ' '), 60);
    }
    const img = el.querySelector('img[alt]');
    if (img && img.getAttribute('alt')) return trunc(img.getAttribute('alt').trim(), 60);
    const txt = (el.innerText || el.textContent || '').trim().replace(/\s+/g, ' ');
    if (txt) return trunc(txt, 60);
    return trunc((el.getAttribute('placeholder') || el.getAttribute('title') || el.getAttribute('name') || '').trim(), 60);
  }
  function refFor(el) {
    let ref = elToRef.get(el);
    if (!ref) {
      ref = '@e' + (nextRefId++);
      elToRef.set(el, ref);
    }
    refToEl.set(ref, el);
    return ref;
  }
  function snapshot(opts) {
    const inViewportOnly = !!(opts && opts.inViewportOnly);
    const maxElements = Math.min(Math.max((opts && opts.maxElements) || 80, 10), 250);
    const modals = Array.from(document.querySelectorAll('[aria-modal="true"]')).filter((m) => isVisible(m, false));
    const root = modals.length ? modals[modals.length - 1] : document;
    const nodes = root.querySelectorAll(INTERACTIVE_SEL);
    const lines = [];
    for (let i = 0; i < nodes.length && lines.length < maxElements; i++) {
      const el = nodes[i];
      if (!isVisible(el, inViewportOnly)) continue;
      const ref = refFor(el);
      const tag = el.tagName.toLowerCase();
      const role = el.getAttribute('role') || (tag === 'a' ? 'link' : tag);
      const typeAttr = tag === 'input' ? (' type="' + (el.type || 'text') + '"') : '';
      const name = accessibleName(el);
      const extra = [];
      if (tag === 'input' || tag === 'textarea' || tag === 'select') {
        if (el.type === 'checkbox' || el.type === 'radio') extra.push('checked=' + !!el.checked);
        else if (el.value) extra.push('value="' + trunc(String(el.value), 40) + '"');
      }
      if (el.disabled) extra.push('disabled');
      const hint = !name ? (el.getAttribute('data-testid') || el.id || el.getAttribute('name') || '') : '';
      if (hint) extra.push('hint="' + trunc(hint, 30) + '"');
      lines.push(ref + ' [' + role + typeAttr + ']' + (name ? ' "' + name + '"' : '') + (extra.length ? ' ' + extra.join(' ') : ''));
    }
    return {
      ok: true,
      url: location.href,
      title: document.title || '',
      modalScoped: modals.length > 0,
      viewport: { width: window.innerWidth, height: window.innerHeight, scrollY: Math.round(window.scrollY) },
      consoleErrors: countErrors(),
      networkErrors: countNetErrors(),
      elementCount: lines.length,
      elements: lines.join('\n'),
    };
  }
  function pollSettle(quietMs) {
    const now = performance.now();
    const pending = [];
    inFlight.forEach((r) => {
      if (!IGNORE_SETTLE_RE.test(r.url) && (now - r.t0) < 5000) pending.push(r.url);
    });
    const quietFor = Math.round(now - lastMutationTs);
    return {
      ok: true,
      settled: pending.length === 0 && quietFor >= (quietMs || 200),
      quietForMs: quietFor,
      pending: pending.slice(0, 8),
      consoleErrors: countErrors(),
      networkErrors: countNetErrors(),
    };
  }
  function checkWait(kind, target) {
    if (kind === 'wait_text') {
      const needle = String(target || '');
      const bodyText = (document.body && (document.body.innerText || document.body.textContent)) || '';
      const matched = !!needle && bodyText.includes(needle);
      if (!matched) domWaitUntil = performance.now() + 250;
      return { ok: true, matched };
    }
    if (kind === 'wait_selector') {
      try {
        const el = target ? document.querySelector(target) : null;
        const matched = !!(el && isVisible(el, false));
        if (!matched) domWaitUntil = performance.now() + 250;
        return { ok: true, matched };
      } catch (e) {
        return { ok: false, error: 'Invalid selector: ' + String(e) };
      }
    }
    const result = pollSettle(200);
    if (result.pending.length) networkWaitUntil = performance.now() + 250;
    return result;
  }
  function emitActionVisual(op, ref, el) {
    try {
      const r = el.getBoundingClientRect();
      notifyHost({
        type: 'agentAction',
        op,
        ref: ref || '',
        label: accessibleName(el) || el.tagName.toLowerCase(),
        rect: { x: r.left, y: r.top, w: r.width, h: r.height },
        vw: window.innerWidth || 1,
        vh: window.innerHeight || 1,
      });
    } catch (_) {}
  }
  function act(op, ref, value, deltaY) {
    if (op === 'scroll') {
      window.scrollBy({ top: typeof deltaY === 'number' ? deltaY : 400, behavior: 'instant' });
      return { ok: true, op: 'scroll', scrollY: Math.round(window.scrollY) };
    }
    const el = refToEl.get(ref);
    if (!el || !el.isConnected) {
      return { ok: false, error: 'Element ref ' + ref + ' not found or detached. Run web_preview_snapshot again.' };
    }
    el.scrollIntoView({ block: 'center', behavior: 'instant' });
    emitActionVisual(op, ref, el);
    if (op === 'click') {
      if (el.disabled) return { ok: false, error: 'Element ' + ref + ' is disabled' };
      el.focus && el.focus();
      el.click();
      return { ok: true, op: 'click', ref };
    }
    if (op === 'type') {
      const str = value == null ? '' : String(value);
      el.focus && el.focus();
      if (el.tagName === 'INPUT' && (el.type === 'checkbox' || el.type === 'radio')) {
        el.click();
        return { ok: true, op: 'type', ref, checked: !!el.checked };
      }
      const proto = el.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype
        : el.tagName === 'SELECT' ? HTMLSelectElement.prototype : HTMLInputElement.prototype;
      const setter = Object.getOwnPropertyDescriptor(proto, 'value')?.set;
      const prev = el.value;
      if (setter) setter.call(el, str); else el.value = str;
      if (el._valueTracker && typeof el._valueTracker.setValue === 'function') {
        el._valueTracker.setValue(prev);
      }
      el.dispatchEvent(new Event('input', { bubbles: true }));
      el.dispatchEvent(new Event('change', { bubbles: true }));
      return { ok: true, op: 'type', ref };
    }
    return { ok: false, error: 'Unsupported action: ' + op };
  }
  function highlightSelector(sel) {
    try {
      const el = sel ? document.querySelector(sel) : null;
      if (!el) return { ok: false, error: 'Selector not found' };
      el.scrollIntoView({ block: 'center', behavior: 'smooth' });
      setTimeout(() => emitActionVisual('inspect', sel, el), 180);
      return { ok: true };
    } catch (e) {
      return { ok: false, error: String(e) };
    }
  }
  function shortestSelector(el) {
    if (el.id && document.querySelectorAll('#' + CSS.escape(el.id)).length === 1) {
      return '#' + CSS.escape(el.id);
    }
    const tid = el.getAttribute('data-testid');
    if (tid && document.querySelectorAll('[data-testid="' + CSS.escape(tid) + '"]').length === 1) {
      return '[data-testid="' + tid + '"]';
    }
    const parts = [];
    let cur = el;
    while (cur && cur.nodeType === 1 && parts.length < 5) {
      let part = cur.tagName.toLowerCase();
      if (cur.id) {
        parts.unshift('#' + CSS.escape(cur.id));
        break;
      }
      const parent = cur.parentElement;
      if (parent) {
        const same = Array.from(parent.children).filter((c) => c.tagName === cur.tagName);
        if (same.length > 1) part += ':nth-of-type(' + (same.indexOf(cur) + 1) + ')';
      }
      parts.unshift(part);
      cur = parent;
    }
    return parts.join(' > ');
  }
${WebPreviewProbes.SOURCE_RESOLVER_JS}
${WebPreviewProbes.VISUAL_HELPERS_JS}
${WebPreviewProbes.LAYOUT_AUDIT_JS}
  function buildPickedPayload(type, target) {
    const cs = getComputedStyle(target);
    const r = target.getBoundingClientRect();
    return {
      type,
      url: location.href,
      tag: target.tagName.toLowerCase(),
      selector: shortestSelector(target),
      text: trunc((target.innerText || target.textContent || '').trim().replace(/\s+/g, ' '), 160),
      rect: { x: Math.round(r.left), y: Math.round(r.top), w: Math.round(r.width), h: Math.round(r.height) },
      styles: {
        display: cs.display, color: cs.color, backgroundColor: cs.backgroundColor,
        fontSize: cs.fontSize, margin: cs.margin, padding: cs.padding,
      },
      sourceInfo: resolveElementSource(target),
      ancestors: buildAncestorChain(target),
    };
  }
  function clearPins() {
    clearBoxModel();
    while (pinBadges.length) {
      const b = pinBadges.pop();
      try { b.remove(); } catch (_) {}
    }
    return { ok: true };
  }
  function addPinBadge(rect, index) {
    const badge = document.createElement('div');
    badge.setAttribute('data-agclio-ignore', '1');
    badge.textContent = '#' + index;
    Object.assign(badge.style, {
      position: 'fixed', pointerEvents: 'none', zIndex: '2147483647',
      top: Math.max(2, Math.round(rect.top) - 10) + 'px',
      left: Math.max(2, Math.round(rect.left) - 4) + 'px',
      background: '#2563eb', color: '#ffffff', fontSize: '11px',
      fontWeight: '700', fontFamily: 'monospace', padding: '1px 5px',
      borderRadius: '999px', boxShadow: '0 2px 6px rgba(0,0,0,0.35)',
    });
    (document.body || document.documentElement).appendChild(badge);
    pinBadges.push(badge);
  }
  function retargetPin(selector) {
    try {
      const target = selector ? document.querySelector(selector) : null;
      if (!target) return { ok: false };
      if (boxModelEnabled) drawBoxModel(target);
      else if (pickerOverlay) {
        const r = target.getBoundingClientRect();
        Object.assign(pickerOverlay.style, { display: 'block', top: r.top + 'px', left: r.left + 'px', width: r.width + 'px', height: r.height + 'px' });
      }
      if (pinBadges.length) {
        const r = target.getBoundingClientRect();
        const b = pinBadges[pinBadges.length - 1];
        b.style.top = Math.max(2, Math.round(r.top) - 10) + 'px';
        b.style.left = Math.max(2, Math.round(r.left) - 4) + 'px';
      }
      notifyHost(buildPickedPayload('retarget', target));
      return { ok: true };
    } catch (_) {
      return { ok: false };
    }
  }
  function setPicker(enabled) {
    if (pickerCleanup) { pickerCleanup(); pickerCleanup = null; }
    if (pickerOverlay) { pickerOverlay.remove(); pickerOverlay = null; }
    clearBoxModel();
    pickerActive = !!enabled;
    if (!pickerActive) return { ok: true, active: false };
    pickerOverlay = document.createElement('div');
    pickerOverlay.setAttribute('data-agclio-ignore', '1');
    Object.assign(pickerOverlay.style, {
      position: 'fixed', pointerEvents: 'none', zIndex: '2147483646',
      boxSizing: 'border-box', border: '2px solid #2563eb',
      background: 'rgba(37,99,235,0.14)', borderRadius: '4px',
      display: 'none', transition: 'all 60ms ease',
    });
    (document.body || document.documentElement).appendChild(pickerOverlay);
    function highlight(el) {
      if (boxModelEnabled) {
        drawBoxModel(el);
        return;
      }
      if (!pickerOverlay || !el || el.nodeType !== 1) return;
      const r = el.getBoundingClientRect();
      Object.assign(pickerOverlay.style, {
        display: 'block', top: r.top + 'px', left: r.left + 'px',
        width: r.width + 'px', height: r.height + 'px',
      });
    }
    function onDown(e) {
      const target = e.target;
      if (!target || target.closest?.('[data-agclio-ignore], .eruda-container')) return;
      e.preventDefault();
      e.stopPropagation();
      e.stopImmediatePropagation();
      highlight(target);
      const r = target.getBoundingClientRect();
      addPinBadge(r, pinBadges.length + 1);
      const swallowClick = (ce) => { ce.preventDefault(); ce.stopPropagation(); ce.stopImmediatePropagation(); };
      document.addEventListener('click', swallowClick, { capture: true, once: true });
      notifyHost(buildPickedPayload('picked', target));
    }
    document.addEventListener('pointerdown', onDown, { capture: true, passive: false });
    pickerCleanup = () => {
      document.removeEventListener('pointerdown', onDown, { capture: true });
    };
    return { ok: true, active: true };
  }
${WebPreviewProbes.ENV_HELPERS_JS}
  window.__agclioPreview = {
    __installed: true,
    setFlags: (opts) => {
      if (opts && typeof opts.boxModel === 'boolean') boxModelEnabled = opts.boxModel;
      if (opts && typeof opts.hmrFlash === 'boolean') hmrFlashEnabled = opts.hmrFlash;
      return { ok: true };
    },
    status: () => ({
      url: redactUrl(location.href),
      title: document.title || '',
      viewport: { width: window.innerWidth, height: window.innerHeight, scrollY: Math.round(window.scrollY) },
      consoleErrors: countErrors(),
      networkErrors: countNetErrors(),
      pickerActive,
      erudaActive,
      colorSchemeMode,
      motionPaused,
      networkSimMode,
    }),
    getConsole: (level, limit) => {
      const lim = Math.min(Math.max(limit || 50, 1), MAX_CONSOLE);
      const filtered = level ? consoleLogs.filter((l) => l.level === level) : consoleLogs;
      return filtered.slice(-lim);
    },
    getNetwork: (failedOnly, limit) => {
      const lim = Math.min(Math.max(limit || 30, 1), MAX_NET);
      const filtered = failedOnly ? networkLogs.filter((n) => n.status === 0 || n.status >= 400) : networkLogs;
      return filtered.slice(-lim);
    },
    snapshot,
    act,
    pollSettle,
    checkWait,
    audit: runLayoutAudit,
    getStorage,
    setPicker,
    retargetPin,
    clearPins,
    highlightSelector,
    triggerMutationFlash,
    setColorScheme,
    setMotionPaused,
    setNetworkSim,
    clearClientState,
    setViewportMode,
    setDesktopViewport: (desktop) => setViewportMode(desktop ? 'desktop' : 'mobile'),
    toggleEruda,
    evalExpr: (expr) => {
      try {
        const res = (0, eval)(expr);
        return { ok: true, value: safeSerialize(res, 4000) };
      } catch (e) {
        return { ok: false, error: trunc(e && e.stack ? e.stack : String(e), 1000) };
      }
    },
  };
  return window.__agclioPreview;
})();
""".trimIndent()
}
