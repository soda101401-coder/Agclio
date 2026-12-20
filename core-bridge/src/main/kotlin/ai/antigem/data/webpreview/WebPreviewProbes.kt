package ai.antigem.data.webpreview

/**
 * Zero-dependency JS probes embedded into [WebPreviewScripts.PROBE_JS]:
 * 1. Multi-framework zero-plugin runtime Element-to-Source resolver
 *    (React 18 `_debugSource`, React 19 `_debugStack`, Svelte 4/5 `__svelte_meta`,
 *    Vue 3 `__vueParentComponent` + `data-v-inspector`, Solid `$$*` fallback).
 * 2. Pure-JS visual/layout/mobile health audit catching horizontal overflow,
 *    broken images, failed webfonts, zero-size or occluded controls, tiny mobile
 *    tap targets, and missing accessible names without consuming vision tokens.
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
}
