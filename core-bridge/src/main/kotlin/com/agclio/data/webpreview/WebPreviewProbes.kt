package com.agclio.data.webpreview

/**
 * Zero-dependency JS probes embedded into [WebPreviewScripts.PROBE_JS]:
 * 1. Multi-framework zero-plugin runtime Element-to-Source resolver
 *    (React 18 `_debugSource`, React 19 `_debugStack`, Svelte 4/5 `__svelte_meta`,
 *    Vue 3 `__vueParentComponent` + `data-v-inspector`, Solid `$$*` fallback).
 * 2. Pure-JS visual/layout/mobile health audit catching horizontal overflow,
 *    broken images, failed webfonts, zero-size or occluded controls, tiny mobile
 *    tap targets, and missing accessible names without consuming vision tokens.
 * 3. Touch-friendly visual helpers: DOM ancestor chain for Breadcrumb Stepper,
 *    box-model margin/padding overlay, and post-HMR DOM mutation flash highlight.
 */
internal object WebPreviewProbes {

    val SOURCE_RESOLVER_JS: String = """
  const NOISY_COMP_RE = /^(_|\$|motion\.|styled\.|chakra\.|ForwardRef|Memo|Provider|Consumer|Context|Fragment|Suspense|StrictMode|Router|Route|Switch|LayoutRouter|OuterLayoutRouter|InnerLayoutRouter|RenderFromTemplateContext|ScrollAndFocusHandler|RedirectBoundary|NotFoundBoundary|ErrorBoundary|HotReload|AppRouter|ServerRoot|Root)/;

  function parseDebugStack(err) {
    if (!err || typeof err.stack !== 'string') return null;
    const lines = err.stack.split('\n');
    for (let i = 0; i < lines.length; i++) {
      const line = lines[i].trim();
      if (!line || /node_modules|react-dom|react\.development|chunk-|@vite\/client/.test(line)) continue;
      const m = line.match(/(?:https?:\/\/[^/\s)]+)?(\/[^\s):?#]+\.(?:[jt]sx?|mjs|vue|svelte))(?:\?[^:)\s]*)?:(\d+)(?::(\d+))?/i);
      if (m) return m[1].replace(/^\/@fs/, '') + ':' + m[2] + (m[3] ? ':' + m[3] : '');
    }
    return null;
  }

  function probeReactSource(el) {
    try {
      let cur = el;
      let key = null;
      for (let d = 0; cur && d < 6 && !key; d++, cur = cur.parentElement) {
        key = Object.keys(cur).find((k) => k.startsWith('__reactFiber$') || k.startsWith('__reactInternalInstance$'));
      }
      if (!cur || !key) return null;
      let f = cur[key];
      const chain = [];
      let source = null;
      let steps = 0;
      while (f && steps++ < 40 && chain.length < 6) {
        if (!source) {
          if (f._debugSource && f._debugSource.fileName) {
            source = f._debugSource.fileName + ':' + f._debugSource.lineNumber + (f._debugSource.columnNumber ? ':' + f._debugSource.columnNumber : '');
          } else if (f._debugStack) {
            source = parseDebugStack(f._debugStack);
          }
        }
        const t = f.type;
        const name = (typeof t === 'function' || (t && typeof t === 'object'))
          ? (t.displayName || t.name || (t.render && (t.render.displayName || t.render.name))) : null;
        if (name && !NOISY_COMP_RE.test(name) && !chain.includes(name)) chain.push(name);
        f = f._debugOwner || f.return;
      }
      if (!chain.length && !source) return null;
      return { framework: 'react', component: chain[0] || null, chain, source };
    } catch (_) {
      return null;
    }
  }

  function probeSvelteSource(el) {
    try {
      let cur = el;
      let meta = null;
      for (let d = 0; cur && d < 8 && !meta; d++, cur = cur.parentElement) {
        if (cur.__svelte_meta) meta = cur.__svelte_meta;
      }
      if (!meta) return null;
      const chain = [];
      let source = null;
      let node = meta;
      let steps = 0;
      while (node && steps++ < 12) {
        const loc = node.loc;
        if (loc && loc.file) {
          const line = typeof loc.line === 'number' ? loc.line + 1 : 1;
          const col = typeof loc.column === 'number' ? loc.column + 1 : 1;
          const fmt = loc.file + ':' + line + ':' + col;
          if (!source) source = fmt;
          const base = loc.file.split('/').pop().replace(/\.svelte$/i, '');
          if (base && !chain.includes(base)) chain.push(base);
        }
        node = node.parent;
      }
      if (!chain.length && !source) return null;
      return { framework: 'svelte', component: chain[0] || null, chain, source };
    } catch (_) {
      return null;
    }
  }

  function probeVueSource(el) {
    try {
      const inspEl = el.closest ? el.closest('[data-v-inspector]') : null;
      let source = inspEl ? inspEl.getAttribute('data-v-inspector') : null;
      let cur = el;
      let comp = null;
      for (let d = 0; cur && d < 8 && !comp; d++, cur = cur.parentElement) {
        if (cur.__vueParentComponent) comp = cur.__vueParentComponent;
      }
      const chain = [];
      let steps = 0;
      while (comp && steps++ < 15 && chain.length < 6) {
        const t = comp.type || {};
        const file = t.__file || null;
        if (!source && file) source = file;
        const name = t.__name || t.name || (file ? file.split('/').pop().replace(/\.vue$/i, '') : null);
        if (name && !NOISY_COMP_RE.test(name) && !chain.includes(name)) chain.push(name);
        comp = comp.parent;
      }
      if (!chain.length && !source) return null;
      return { framework: 'vue', component: chain[0] || null, chain, source };
    } catch (_) {
      return null;
    }
  }

  function probeSolidSource(el) {
    try {
      let cur = el;
      for (let d = 0; cur && d < 6; d++, cur = cur.parentElement) {
        const k = Object.keys(cur).find((p) => p.startsWith('$$') && typeof cur[p] === 'function');
        if (k) {
          const fnName = cur[k].name || k.slice(2);
          return { framework: 'solid', component: fnName, chain: [fnName], source: null };
        }
      }
      return null;
    } catch (_) {
      return null;
    }
  }

  function resolveElementSource(el) {
    return probeReactSource(el) || probeSvelteSource(el) || probeVueSource(el) || probeSolidSource(el);
  }

  function buildAncestorChain(el) {
    const list = [];
    let cur = el;
    while (cur && cur.nodeType === 1 && list.length < 6) {
      const tag = cur.tagName.toLowerCase();
      if (tag === 'html') break;
      const cls = typeof cur.className === 'string'
        ? cur.className.trim().split(/\s+/).filter(Boolean).slice(0, 1).join('.')
        : '';
      const label = cur.id ? (tag + '#' + cur.id) : (cls ? (tag + '.' + trunc(cls, 18)) : tag);
      list.push({ selector: shortestSelector(cur), tag, label });
      if (tag === 'body') break;
      cur = cur.parentElement;
    }
    return list.reverse();
  }
""".trimIndent()

    val VISUAL_HELPERS_JS: String = """
  let boxModelRoot = null;
  let flashObserver = null;
  let flashTimer = null;

  function clearBoxModel() {
    if (boxModelRoot) { try { boxModelRoot.remove(); } catch (_) {} boxModelRoot = null; }
  }

  function drawBoxModel(el) {
    clearBoxModel();
    if (!el || el.nodeType !== 1) return;
    try {
      const r = el.getBoundingClientRect();
      const cs = getComputedStyle(el);
      const px = (v) => Math.max(0, parseFloat(v) || 0);
      const mt = px(cs.marginTop), mr = px(cs.marginRight), mb = px(cs.marginBottom), ml = px(cs.marginLeft);
      const pt = px(cs.paddingTop), pr = px(cs.paddingRight), pb = px(cs.paddingBottom), pl = px(cs.paddingLeft);

      const host = document.createElement('div');
      host.setAttribute('data-agclio-ignore', '1');
      Object.assign(host.style, { position: 'fixed', inset: '0', pointerEvents: 'none', zIndex: '2147483645' });
      const sr = host.attachShadow ? host.attachShadow({ mode: 'open' }) : host;

      const addRect = (top, left, width, height, bg, border) => {
        if (width <= 0 || height <= 0) return;
        const d = document.createElement('div');
        Object.assign(d.style, {
          position: 'fixed', top: top + 'px', left: left + 'px', width: width + 'px', height: height + 'px',
          background: bg, border: border || 'none', boxSizing: 'border-box',
        });
        sr.appendChild(d);
      };

      // Margin box (orange)
      addRect(r.top - mt, r.left - ml, r.width + ml + mr, r.height + mt + mb, 'rgba(249,115,22,0.18)', '1px dashed rgba(249,115,22,0.75)');
      // Padding box (green)
      addRect(r.top, r.left, r.width, r.height, 'rgba(34,197,94,0.18)', '1.5px solid rgba(37,99,235,0.9)');
      // Content box (blue)
      addRect(r.top + pt, r.left + pl, Math.max(0, r.width - pl - pr), Math.max(0, r.height - pt - pb), 'rgba(37,99,235,0.16)');

      const tag = document.createElement('div');
      tag.textContent = Math.round(r.width) + '×' + Math.round(r.height) +
        (pt || pr || pb || pl ? '  p:' + Math.round(pt) + '/' + Math.round(pr) + '/' + Math.round(pb) + '/' + Math.round(pl) : '') +
        (mt || mr || mb || ml ? '  m:' + Math.round(mt) + '/' + Math.round(mr) + '/' + Math.round(mb) + '/' + Math.round(ml) : '');
      Object.assign(tag.style, {
        position: 'fixed',
        top: Math.max(4, Math.round(r.top - mt) - 22) + 'px',
        left: Math.max(4, Math.min(window.innerWidth - 180, Math.round(r.left))) + 'px',
        background: '#111827', color: '#f9fafb', fontSize: '10px', fontFamily: 'monospace',
        padding: '2px 6px', borderRadius: '4px', whiteSpace: 'nowrap',
      });
      sr.appendChild(tag);
      (document.body || document.documentElement).appendChild(host);
      boxModelRoot = host;
    } catch (_) {}
  }

  function triggerMutationFlash(durationMs) {
    try {
      if (flashObserver) { flashObserver.disconnect(); flashObserver = null; }
      if (flashTimer) { clearTimeout(flashTimer); flashTimer = null; }
      const flashed = new Set();
      let count = 0;
      const drawFlash = (node) => {
        if (count >= 25 || !node || node.nodeType !== 1 || flashed.has(node)) return;
        if (node.closest?.('[data-agclio-ignore], .eruda-container, script, style')) return;
        const r = node.getBoundingClientRect();
        if (r.width < 4 || r.height < 4 || r.bottom < 0 || r.top > window.innerHeight) return;
        flashed.add(node);
        count++;
        const box = document.createElement('div');
        box.setAttribute('data-agclio-ignore', '1');
        Object.assign(box.style, {
          position: 'fixed', pointerEvents: 'none', zIndex: '2147483644',
          top: r.top + 'px', left: r.left + 'px', width: r.width + 'px', height: r.height + 'px',
          border: '2px solid rgba(16,185,129,0.85)', background: 'rgba(16,185,129,0.14)',
          borderRadius: '4px', opacity: '1', transition: 'opacity 600ms ease-out',
        });
        (document.body || document.documentElement).appendChild(box);
        requestAnimationFrame(() => { box.style.opacity = '0'; });
        setTimeout(() => { try { box.remove(); } catch (_) {} }, 650);
      };
      flashObserver = new MutationObserver((muts) => {
        for (let i = 0; i < muts.length && count < 25; i++) {
          const m = muts[i];
          if (m.type === 'childList' && m.addedNodes.length) {
            m.addedNodes.forEach((n) => { if (n.nodeType === 1) drawFlash(n); });
          } else if (m.target) {
            drawFlash(m.target.nodeType === 1 ? m.target : m.target.parentElement);
          }
        }
      });
      flashObserver.observe(document.body || document.documentElement, { childList: true, subtree: true, attributes: true, characterData: true });
      flashTimer = setTimeout(() => {
        if (flashObserver) { flashObserver.disconnect(); flashObserver = null; }
      }, durationMs || 1500);
    } catch (_) {}
  }
""".trimIndent()

    val LAYOUT_AUDIT_JS: String = """
  function runLayoutAudit() {
    const vw = window.innerWidth || document.documentElement.clientWidth || 0;
    const vh = window.innerHeight || document.documentElement.clientHeight || 0;
    const docSw = document.documentElement.scrollWidth || 0;
    const docCw = document.documentElement.clientWidth || vw;
    const hasOverflowX = docSw > docCw + 1;
    const overflowOffenders = [];
    if (hasOverflowX) {
      const all = document.body ? document.body.querySelectorAll('*') : [];
      for (let i = 0; i < all.length && overflowOffenders.length < 10; i++) {
        const el = all[i];
        if (el.closest?.('[data-agclio-ignore], .eruda-container')) continue;
        const r = el.getBoundingClientRect();
        if (r.width === 0 || r.height === 0) continue;
        if (r.right > vw + 1) {
          overflowOffenders.push({ sel: shortestSelector(el), right: Math.round(r.right), width: Math.round(r.width) });
        }
      }
    }

    const brokenImages = [];
    const imgs = document.querySelectorAll('img');
    for (let i = 0; i < imgs.length && brokenImages.length < 10; i++) {
      const img = imgs[i];
      if (img.closest?.('[data-agclio-ignore], .eruda-container')) continue;
      const cs = getComputedStyle(img);
      if (cs.display === 'none' || cs.visibility === 'hidden') continue;
      if (img.complete && img.naturalWidth === 0) {
        brokenImages.push({ sel: shortestSelector(img), src: trunc(img.currentSrc || img.getAttribute('src') || '', 160) });
      }
    }

    const failedFonts = [];
    try {
      if (document.fonts) {
        document.fonts.forEach((f) => {
          if (f.status === 'error' && failedFonts.length < 10) {
            failedFonts.push({ family: f.family, weight: f.weight, status: f.status });
          }
        });
      }
    } catch (_) {}

    const zeroSizeInteractive = [];
    const occludedInteractive = [];
    const smallTapTargets = [];
    const missingA11yNames = [];
    const isMobileVw = vw > 0 && vw <= 480;
    const interactive = document.querySelectorAll(INTERACTIVE_SEL);

    for (let i = 0; i < interactive.length; i++) {
      const el = interactive[i];
      if (el.closest?.('[data-agclio-ignore], .eruda-container')) continue;
      const cs = getComputedStyle(el);
      if (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse' || parseFloat(cs.opacity) === 0) continue;
      const r = el.getBoundingClientRect();
      if (r.width === 0 || r.height === 0) {
        if (zeroSizeInteractive.length < 10) {
          zeroSizeInteractive.push({ sel: shortestSelector(el), tag: el.tagName.toLowerCase() });
        }
        continue;
      }
      const name = accessibleName(el);
      if (!name && missingA11yNames.length < 10) {
        const hint = el.getAttribute('data-testid') || el.id || el.getAttribute('name') || '';
        missingA11yNames.push({ sel: shortestSelector(el), tag: el.tagName.toLowerCase(), hint: trunc(hint, 30) });
      }
      const inVp = r.top < vh && r.bottom > 0 && r.left < vw && r.right > 0;
      if (inVp) {
        if (isMobileVw && (r.width < 24 || r.height < 24) && smallTapTargets.length < 10) {
          smallTapTargets.push({ sel: shortestSelector(el), text: name, w: Math.round(r.width), h: Math.round(r.height) });
        }
        if (occludedInteractive.length < 10) {
          const cx = Math.min(Math.max(r.left + r.width / 2, 1), Math.max(vw - 1, 1));
          const cy = Math.min(Math.max(r.top + r.height / 2, 1), Math.max(vh - 1, 1));
          const hit = document.elementFromPoint(cx, cy);
          if (hit && hit !== el && !el.contains(hit) && !hit.contains(el) && !hit.closest?.('[data-agclio-ignore]')) {
            occludedInteractive.push({ sel: shortestSelector(el), text: name, blockedBy: shortestSelector(hit) });
          }
        }
      }
    }

    for (let i = 0; i < imgs.length && missingA11yNames.length < 10; i++) {
      const img = imgs[i];
      if (img.getAttribute('aria-hidden') === 'true' || img.getAttribute('role') === 'presentation') continue;
      if (!img.hasAttribute('alt')) {
        missingA11yNames.push({ sel: shortestSelector(img), tag: 'img', hint: 'missing alt' });
      }
    }

    return {
      ok: true,
      url: location.href,
      viewport: { width: vw, height: vh, dpr: window.devicePixelRatio || 1 },
      overflowX: { hasOverflow: hasOverflowX, deltaPx: Math.max(0, Math.round(docSw - docCw)), offenders: overflowOffenders },
      brokenImages,
      failedFonts,
      zeroSizeInteractive,
      occludedInteractive,
      smallTapTargets,
      missingA11yNames,
      consoleErrors: countErrors(),
      networkErrors: countNetErrors(),
    };
  }
""".trimIndent()

    /** Environment toggles (theme, motion pause, network sim, clean slate, storage, viewport, Eruda). */
    val ENV_HELPERS_JS: String = """
  // Zero-plugin color-scheme emulation (matchMedia + Tailwind .dark / data-theme)
  const origMatchMedia = typeof window.matchMedia === 'function' ? window.matchMedia.bind(window) : null;
  function setColorScheme(mode) {
    colorSchemeMode = mode || 'system';
    try {
      const root = document.documentElement;
      if (colorSchemeMode === 'dark') {
        root.classList.add('dark');
        root.setAttribute('data-theme', 'dark');
        root.style.colorScheme = 'dark';
      } else if (colorSchemeMode === 'light') {
        root.classList.remove('dark');
        root.setAttribute('data-theme', 'light');
        root.style.colorScheme = 'light';
      } else {
        root.style.colorScheme = '';
      }
      if (origMatchMedia) {
        window.matchMedia = function (q) {
          const mql = origMatchMedia(q);
          if (colorSchemeMode !== 'system' && /prefers-color-scheme\s*:\s*(dark|light)/i.test(q)) {
            const wantDark = /dark/i.test(q);
            const matches = colorSchemeMode === 'dark' ? wantDark : !wantDark;
            return Object.assign(Object.create(mql), { matches, media: q });
          }
          return mql;
        };
      }
    } catch (_) {}
    return { ok: true, colorScheme: colorSchemeMode };
  }

  function setMotionPaused(paused) {
    motionPaused = !!paused;
    try {
      let style = document.getElementById('__agclio_pause_motion');
      if (motionPaused) {
        if (!style) {
          style = document.createElement('style');
          style.id = '__agclio_pause_motion';
          style.textContent = '*, *::before, *::after { animation-play-state: paused !important; transition: none !important; scroll-behavior: auto !important; }';
          (document.head || document.documentElement).appendChild(style);
        }
        document.getAnimations?.().forEach((a) => { try { a.pause(); } catch (_) {} });
        document.querySelectorAll('video').forEach((v) => { try { v.pause(); } catch (_) {} });
      } else {
        if (style) style.remove();
        document.getAnimations?.().forEach((a) => { try { a.play(); } catch (_) {} });
      }
    } catch (_) {}
    return { ok: true, motionPaused };
  }

  function setNetworkSim(mode) {
    networkSimMode = (mode === 'slow' || mode === 'offline') ? mode : 'normal';
    return { ok: true, networkSim: networkSimMode };
  }

  function clearClientState() {
    try { localStorage.clear(); } catch (_) {}
    try { sessionStorage.clear(); } catch (_) {}
    try {
      if (navigator.serviceWorker && navigator.serviceWorker.getRegistrations) {
        navigator.serviceWorker.getRegistrations().then((regs) => regs.forEach((r) => r.unregister())).catch(() => {});
      }
    } catch (_) {}
    return { ok: true };
  }

  function getStorage() {
    const lsKeys = [];
    const ssKeys = [];
    try { for (let i = 0; i < localStorage.length && i < 60; i++) lsKeys.push(localStorage.key(i)); } catch (_) {}
    try { for (let i = 0; i < sessionStorage.length && i < 60; i++) ssKeys.push(sessionStorage.key(i)); } catch (_) {}
    const cookieNames = (document.cookie || '').split(';').map((c) => c.split('=')[0].trim()).filter(Boolean).slice(0, 40);
    const params = [];
    try { new URLSearchParams(location.search).forEach((_, k) => { if (params.length < 40) params.push(k); }); } catch (_) {}
    return {
      ok: true,
      url: redactUrl(location.href),
      origin: location.origin,
      pathname: location.pathname,
      hash: location.hash,
      searchParamKeys: params,
      localStorageKeys: lsKeys,
      sessionStorageKeys: ssKeys,
      cookieNames,
    };
  }

  function setViewportMode(mode) {
    try {
      let meta = document.querySelector('meta[name="viewport"]');
      if (!meta) {
        meta = document.createElement('meta');
        meta.name = 'viewport';
        (document.head || document.documentElement).appendChild(meta);
      }
      if (!meta.hasAttribute('data-agclio-orig')) {
        meta.setAttribute('data-agclio-orig', meta.getAttribute('content') || 'width=device-width, initial-scale=1');
      }
      if (mode === 'desktop') meta.setAttribute('content', 'width=1280');
      else if (mode === 'tablet') meta.setAttribute('content', 'width=768');
      else meta.setAttribute('content', meta.getAttribute('data-agclio-orig') || 'width=device-width, initial-scale=1');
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

""".trimIndent()

    val ACTION_DISPATCH_JS: String = """
  function normalizedKey(rawKey) {
    if (typeof rawKey !== 'string' || !rawKey || (rawKey !== ' ' && /[\s\x00-\x1f\x7f]/.test(rawKey))) return null;
    return rawKey === 'Esc' ? 'Escape' : rawKey === 'Space' ? ' ' : rawKey;
  }
  function insertEditableKey(target, key, before) {
    if (target.disabled || target.readOnly) return false;
    const text = key === 'Enter' ? '\n' : ' ';
    const multiline = target.tagName === 'TEXTAREA' || target.isContentEditable;
    if (key === 'Enter' && !multiline) return false;
    if (key !== 'Enter' && key !== ' ') return false;
    if (target.isContentEditable) {
      const selection = window.getSelection?.();
      if (!selection || !target.contains(selection.anchorNode) || !target.contains(selection.focusNode)
          || target.innerHTML !== before.html || selection.anchorNode !== before.anchor
          || selection.anchorOffset !== before.anchorOffset || selection.focusNode !== before.focus
          || selection.focusOffset !== before.focusOffset) return false;
      try {
        return typeof document.execCommand === 'function'
          && document.execCommand(key === 'Enter' ? 'insertLineBreak' : 'insertText', false, key === 'Enter' ? null : text)
          && target.innerHTML !== before.html;
      } catch (_) { return false; }
    }
    if (typeof target.setRangeText !== 'function' || !Number.isInteger(target.selectionStart)
        || target.value !== before.value || target.selectionStart !== before.start || target.selectionEnd !== before.end) return false;
    if (target.maxLength >= 0 && target.value.length - (before.end - before.start) + text.length > target.maxLength) return false;
    const init = { bubbles: true, cancelable: true, data: key === 'Enter' ? null : text, inputType: key === 'Enter' ? 'insertLineBreak' : 'insertText' };
    if (typeof InputEvent === 'function' && !target.dispatchEvent(new InputEvent('beforeinput', init))) return false;
    if (target.value !== before.value || target.selectionStart !== before.start || target.selectionEnd !== before.end) return false;
    target.setRangeText(text, before.start, before.end, 'end');
    target.dispatchEvent(typeof InputEvent === 'function' ? new InputEvent('input', Object.assign({}, init, {cancelable: false})) : new Event('input', {bubbles: true}));
    return true;
  }
  function submitEnter(target, explicit) {
    const form = target.form || (explicit && target.closest?.('form'));
    if (!form || target.disabled) return false;
    if (explicit) {
      if (typeof form.requestSubmit !== 'function') return false;
      form.requestSubmit();
      return true;
    }
    const blockingTypes = ['text','search','tel','url','email','password','date','month','week','time','datetime-local','number'];
    if (target.tagName !== 'INPUT' || !blockingTypes.includes(target.type) || target.isContentEditable) return false;
    const controls = Array.from(form.elements || []);
    const button = Array.from(document.querySelectorAll('button, input[type="submit"], input[type="image"]')).find(el => el.form === form &&
        ((el.tagName === 'BUTTON' && el.type === 'submit') || (el.tagName === 'INPUT' && (el.type === 'submit' || el.type === 'image'))));
    if (button) {
      if (button.disabled || typeof button.click !== 'function') return false;
      button.click();
      return true;
    }
    if (controls.filter(el => el.tagName === 'INPUT' && blockingTypes.includes(el.type)).length > 1
        || typeof form.requestSubmit !== 'function') return false;
    form.requestSubmit();
    return true;
  }
  function dispatchKey(target, key, explicitSubmit = false) {
    const keyMap = {
      Enter: ['Enter', 13], Escape: ['Escape', 27], Tab: ['Tab', 9], Backspace: ['Backspace', 8], Delete: ['Delete', 46],
      ' ': ['Space', 32],
      ArrowUp: ['ArrowUp', 38], ArrowDown: ['ArrowDown', 40],
      ArrowLeft: ['ArrowLeft', 37], ArrowRight: ['ArrowRight', 39],
    };
    const mapped = Object.prototype.hasOwnProperty.call(keyMap, key) ? keyMap[key] : [key.length === 1 ? 'Key' + key.toUpperCase() : key, key.length === 1 ? key.toUpperCase().charCodeAt(0) : 0];
    const init = { key, code: mapped[0], keyCode: mapped[1], which: mapped[1], bubbles: true, cancelable: true };
    const selection = target.isContentEditable ? window.getSelection?.() : null;
    const before = {value: target.value, start: target.selectionStart, end: target.selectionEnd, html: target.innerHTML,
      anchor: selection?.anchorNode, anchorOffset: selection?.anchorOffset, focus: selection?.focusNode, focusOffset: selection?.focusOffset};
    const downNotCancelled = target.dispatchEvent(new KeyboardEvent('keydown', init));
    const pressNotCancelled = (key === 'Enter' || key.length === 1) ? target.dispatchEvent(new KeyboardEvent('keypress', init)) : true;
    let edited = false, submitted = false;
    if (downNotCancelled && pressNotCancelled && refIsCurrent(target)) {
      if (key === 'Enter' && explicitSubmit) submitted = submitEnter(target, true);
      else if (key === ' ' || (key === 'Enter' && (target.tagName === 'TEXTAREA' || target.isContentEditable))) edited = insertEditableKey(target, key, before);
      else if (key === 'Enter') submitted = submitEnter(target, false);
    }
    target.dispatchEvent(new KeyboardEvent('keyup', init));
    return {key, edited, submitted};
  }
  function act(op, ref, value, deltaY, submit) {
    if (op === 'scroll') {
      window.scrollBy({ top: typeof deltaY === 'number' ? deltaY : 400, behavior: 'instant' });
      return { ok: true, op: 'scroll', scrollY: Math.round(window.scrollY) };
    }
    if (op === 'press_key') {
      const key = normalizedKey(value);
      if (key === null) return {ok: false, error: 'press_key requires a valid key value.'};
      const target = ref ? resolveRef(ref) : (document.activeElement || document.body);
      if (!refIsCurrent(target)) {
        return { ok: false, error: 'Target element not found for press_key.' };
      }
      if (ref) {
        target.scrollIntoView({ block: 'center', behavior: 'instant' });
        target.focus && target.focus();
      }
      const result = dispatchKey(target, key);
      return { ok: true, op: 'press_key', ...result, ref: ref || undefined };
    }
    const el = resolveRef(ref);
    if (!el) {
      return { ok: false, error: 'Element ref ' + ref + ' not found or detached. Run web_preview_snapshot again.' };
    }
    el.scrollIntoView({ block: 'center', behavior: 'instant' });
    emitActionVisual(op, ref, el);
    if (op === 'click') {
      if (el.disabled) return { ok: false, error: 'Element ' + ref + ' is disabled' };
      const r = el.getBoundingClientRect();
      const cx = Math.round(r.left + r.width / 2);
      const cy = Math.round(r.top + r.height / 2);
      const mouseInit = { bubbles: true, cancelable: true, view: window, clientX: cx, clientY: cy, button: 0, buttons: 1 };
      if (typeof PointerEvent === 'function') {
        el.dispatchEvent(new PointerEvent('pointerdown', Object.assign({ pointerId: 1, pointerType: 'touch', isPrimary: true }, mouseInit)));
      }
      el.dispatchEvent(new MouseEvent('mousedown', mouseInit));
      el.focus && el.focus();
      if (typeof PointerEvent === 'function') {
        el.dispatchEvent(new PointerEvent('pointerup', Object.assign({ pointerId: 1, pointerType: 'touch', isPrimary: true }, mouseInit, { buttons: 0 })));
      }
      el.dispatchEvent(new MouseEvent('mouseup', Object.assign({}, mouseInit, { buttons: 0 })));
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
      if (el.isContentEditable) {
        el.textContent = str;
        const inputEv = typeof InputEvent === 'function'
          ? new InputEvent('input', { bubbles: true, data: str, inputType: 'insertText' })
          : new Event('input', { bubbles: true });
        el.dispatchEvent(inputEv);
        el.dispatchEvent(new Event('change', { bubbles: true }));
      } else {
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
      }
      const submitted = submit === true && dispatchKey(el, 'Enter', true).submitted;
      return { ok: true, op: 'type', ref, submitted };
    }
    return { ok: false, error: 'Unsupported action: ' + op };
  }
""".trimIndent()
}
