package ai.antigem.data.webpreview

/**
 * Zero-dependency ES2020 JavaScript runtime injected into the in-app Dev Preview WebView.
 *
 * Provides:
 * - Idempotent ring-buffered capture of console logs, uncaught errors, and fetch/XHR traffic.
 * - Compact interactive accessibility/DOM snapshot with ephemeral `@eN` refs.
 * - React-controlled-input-safe `click`, `type`, `scroll`, and `reload` actions.
 * - Touch-friendly Element Picker overlay with shortest CSS selector + safe React Fiber probe.
 * - On-demand Eruda DevTools loader/toggle and Desktop viewport meta helper.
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
  const refToEl = new Map();
  const elToRef = new WeakMap();
  let nextRefId = 1;
  let pickerActive = false;
  let pickerOverlay = null;
  let pickerCleanup = null;
  let erudaActive = false;

  function trunc(str, max) {
    if (typeof str !== 'string') str = String(str == null ? '' : str);
    return str.length > max ? str.slice(0, max) + '…' : str;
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

  if (typeof window.fetch === 'function') {
    const origFetch = window.fetch;
    window.fetch = function (input, init) {
      const start = performance.now();
      const url = typeof input === 'string' ? input : (input instanceof URL ? input.href : (input && input.url) || '');
      const method = ((init && init.method) || (input && typeof input === 'object' && input.method) || 'GET').toUpperCase();
      return origFetch.apply(this, arguments).then((res) => {
        try {
          const entry = {
            ts: Date.now(),
            method,
            url: trunc(url, 300),
            status: res.status,
            ok: res.ok,
            ms: Math.round(performance.now() - start),
          };
          pushCapped(networkLogs, entry, MAX_NET);
          if (!res.ok) {
            const ct = (res.headers && res.headers.get('content-type')) || '';
            if (res.body && !res.bodyUsed && res.type !== 'opaque' && /json|text|xml|javascript/i.test(ct) && !/event-stream/i.test(ct)) {
              res.clone().text().then((t) => { entry.body = trunc(t, 512); }).catch(() => {});
            }
            notifyHost({ type: 'stats', consoleErrors: countErrors(), networkErrors: countNetErrors() });
          }
        } catch (_) {}
        return res;
      }, (err) => {
        try {
          pushCapped(networkLogs, {
            ts: Date.now(),
            method,
            url: trunc(url, 300),
            status: 0,
            ok: false,
            error: err && err.name === 'AbortError' ? 'AbortError' : trunc(String(err), 200),
            ms: Math.round(performance.now() - start),
          }, MAX_NET);
          notifyHost({ type: 'stats', consoleErrors: countErrors(), networkErrors: countNetErrors() });
        } catch (_) {}
        throw err;
      });
    };
  }

  if (typeof XMLHttpRequest !== 'undefined') {
    const xhrMeta = new WeakMap();
    const origOpen = XMLHttpRequest.prototype.open;
    const origSend = XMLHttpRequest.prototype.send;
    XMLHttpRequest.prototype.open = function (method, url) {
      try {
        xhrMeta.set(this, { method: String(method || 'GET').toUpperCase(), url: trunc(String(url || ''), 300) });
      } catch (_) {}
      return origOpen.apply(this, arguments);
    };
    XMLHttpRequest.prototype.send = function () {
      const start = performance.now();
      this.addEventListener('loadend', () => {
        try {
          const m = xhrMeta.get(this) || { method: 'GET', url: '' };
          const status = this.status || 0;
          const entry = {
            ts: Date.now(),
            method: m.method,
            url: m.url,
            status,
            ok: status >= 200 && status < 400,
            ms: Math.round(performance.now() - start),
          };
          if (!entry.ok && (this.responseType === '' || this.responseType === 'text')) {
            entry.body = trunc(this.responseText || '', 512);
          }
          pushCapped(networkLogs, entry, MAX_NET);
          if (!entry.ok) {
            notifyHost({ type: 'stats', consoleErrors: countErrors(), networkErrors: countNetErrors() });
          }
        } catch (_) {}
      }, { once: true });
      return origSend.apply(this, arguments);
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
      if (hit && hit !== el && !el.contains(hit) && !hit.contains(el)) return false;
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
      url: location.href,
      title: document.title || '',
      viewport: { width: window.innerWidth, height: window.innerHeight, scrollY: Math.round(window.scrollY) },
      consoleErrors: countErrors(),
      networkErrors: countNetErrors(),
      elementCount: lines.length,
      elements: lines.join('\n'),
    };
  }

  function act(op, ref, value, deltaY) {
    if (op === 'reload') {
      location.reload();
      return { ok: true, op: 'reload' };
    }
    if (op === 'scroll') {
      window.scrollBy({ top: typeof deltaY === 'number' ? deltaY : 400, behavior: 'instant' });
      return { ok: true, op: 'scroll', scrollY: Math.round(window.scrollY) };
    }
    const el = refToEl.get(ref);
    if (!el || !el.isConnected) {
      return { ok: false, error: 'Element ref ' + ref + ' not found or detached. Run web_preview_snapshot again.' };
    }
    el.scrollIntoView({ block: 'center', behavior: 'instant' });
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

  function probeReact(el) {
    try {
      const key = Object.keys(el).find((k) => k.startsWith('__reactFiber$') || k.startsWith('__reactInternalInstance$'));
      if (!key) return null;
      let f = el[key];
      const chain = [];
      let source = null;
      while (f && chain.length < 5) {
        if (!source && f._debugSource && f._debugSource.fileName) {
          source = f._debugSource.fileName + ':' + f._debugSource.lineNumber;
        }
        const t = f.type;
        const name = (typeof t === 'function' || (t && typeof t === 'object'))
          ? (t.displayName || t.name || (t.render && (t.render.displayName || t.render.name))) : null;
        if (name && !chain.includes(name)) chain.push(name);
        f = f._debugOwner || f.return;
      }
      if (!chain.length && !source) return null;
      return { component: chain[0] || null, chain, source };
    } catch (_) {
      return null;
    }
  }

  function setPicker(enabled) {
    if (pickerCleanup) { pickerCleanup(); pickerCleanup = null; }
    if (pickerOverlay) { pickerOverlay.remove(); pickerOverlay = null; }
    pickerActive = !!enabled;
    if (!pickerActive) return { ok: true, active: false };

    pickerOverlay = document.createElement('div');
    pickerOverlay.setAttribute('data-agclio-picker', '1');
    Object.assign(pickerOverlay.style, {
      position: 'fixed', pointerEvents: 'none', zIndex: '2147483646',
      boxSizing: 'border-box', border: '2px solid #2563eb',
      background: 'rgba(37,99,235,0.14)', borderRadius: '4px',
      display: 'none', transition: 'all 60ms ease',
    });
    (document.body || document.documentElement).appendChild(pickerOverlay);

    function highlight(el) {
      if (!pickerOverlay || !el || el.nodeType !== 1) return;
      const r = el.getBoundingClientRect();
      Object.assign(pickerOverlay.style, {
        display: 'block', top: r.top + 'px', left: r.left + 'px',
        width: r.width + 'px', height: r.height + 'px',
      });
    }

    function onDown(e) {
      const target = e.target;
      if (!target || target.closest?.('[data-agclio-picker], .eruda-container')) return;
      e.preventDefault();
      e.stopPropagation();
      e.stopImmediatePropagation();
      highlight(target);
      const cs = getComputedStyle(target);
      const r = target.getBoundingClientRect();
      const picked = {
        type: 'picked',
        url: location.href,
        tag: target.tagName.toLowerCase(),
        selector: shortestSelector(target),
        text: trunc((target.innerText || target.textContent || '').trim().replace(/\s+/g, ' '), 160),
        rect: { x: Math.round(r.left), y: Math.round(r.top), w: Math.round(r.width), h: Math.round(r.height) },
        styles: {
          display: cs.display, color: cs.color, backgroundColor: cs.backgroundColor,
          fontSize: cs.fontSize, margin: cs.margin, padding: cs.padding,
        },
        react: probeReact(target),
      };
      const swallowClick = (ce) => { ce.preventDefault(); ce.stopPropagation(); ce.stopImmediatePropagation(); };
      document.addEventListener('click', swallowClick, { capture: true, once: true });
      setTimeout(() => setPicker(false), 180);
      notifyHost(picked);
    }

    document.addEventListener('pointerdown', onDown, { capture: true, passive: false });
    pickerCleanup = () => {
      document.removeEventListener('pointerdown', onDown, { capture: true });
    };
    return { ok: true, active: true };
  }

  function setDesktopViewport(desktop) {
    try {
      let meta = document.querySelector('meta[name="viewport"]');
      if (!meta) {
        meta = document.createElement('meta');
        meta.name = 'viewport';
        (document.head || document.documentElement).appendChild(meta);
      }
      if (desktop) {
        if (!meta.hasAttribute('data-agclio-orig')) {
          meta.setAttribute('data-agclio-orig', meta.getAttribute('content') || 'width=device-width, initial-scale=1');
        }
        meta.setAttribute('content', 'width=1280');
      } else if (meta.hasAttribute('data-agclio-orig')) {
        meta.setAttribute('content', meta.getAttribute('data-agclio-orig') || 'width=device-width, initial-scale=1');
      }
    } catch (_) {}
  }

  function toggleEruda(show) {
    try {
      if (!show) {
        if (window.eruda && erudaActive) { window.eruda.destroy(); erudaActive = false; }
        return { ok: true, active: false };
      }
      const initEruda = () => {
        if (!window.eruda) return;
        if (!erudaActive) {
          window.eruda.init({ useShadowDom: true, autoScale: true, tool: ['console', 'elements', 'network', 'resources', 'info'] });
          window.eruda.get('console')?.config?.set('displayIfErr', false);
          erudaActive = true;
        }
        window.eruda.show();
      };
      if (window.eruda) { initEruda(); return { ok: true, active: true }; }
      const s = document.createElement('script');
      s.src = 'https://cdn.jsdelivr.net/npm/eruda';
      s.onload = initEruda;
      (document.head || document.documentElement).appendChild(s);
      return { ok: true, active: true, loading: true };
    } catch (e) {
      return { ok: false, error: String(e) };
    }
  }

  window.__agclioPreview = {
    __installed: true,
    status: () => ({
      url: location.href,
      title: document.title || '',
      viewport: { width: window.innerWidth, height: window.innerHeight, scrollY: Math.round(window.scrollY) },
      consoleErrors: countErrors(),
      networkErrors: countNetErrors(),
      pickerActive,
      erudaActive,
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
    setPicker,
    setDesktopViewport,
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
