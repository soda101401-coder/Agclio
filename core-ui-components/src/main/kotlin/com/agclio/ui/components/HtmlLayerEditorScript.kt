package com.agclio.ui.components

internal const val HTML_LAYER_BRIDGE_NAME = "AgclioLayerBridge"

internal const val HTML_LAYER_EDITOR_JS: String = """
(function() {
  if (window.__agclioStudio) return;

  var styleId = '__agclio_studio_style';
  if (!document.getElementById(styleId)) {
    var st = document.createElement('style');
    st.id = styleId;
    st.textContent = [
      'html[data-agclio-edit="true"] [data-agclio-layer] { cursor: grab; touch-action: none; user-select: none; -webkit-user-select: none; }',
      'html[data-agclio-edit="true"] [data-agclio-layer-selected="true"] { outline: 2px solid #2563EB !important; outline-offset: 3px !important; }',
      'html[data-agclio-edit="true"] [data-agclio-editing-text="true"] { outline: 2px dashed #2563EB !important; user-select: text !important; -webkit-user-select: text !important; touch-action: auto !important; cursor: text !important; }',
      'html[data-agclio-export-clean="true"] [data-agclio-layer-selected="true"] { outline: none !important; }'
    ].join('\n');
    (document.head || document.documentElement).appendChild(st);
  }

  var state = {
    editMode: false,
    selectedId: null,
    layers: [],
    map: {},
    drag: null,
    lastTapId: null,
    lastTapTs: 0
  };

  function bridge() {
    return window.AgclioLayerBridge || null;
  }

  function isTextEditable(el) {
    if (!el) return false;
    var tag = (el.tagName || '').toUpperCase();
    if (tag === 'IMG' || tag === 'SVG' || tag === 'CANVAS' || tag === 'VIDEO' || tag === 'HR') return false;
    return (el.innerText || el.textContent || '').trim().length > 0;
  }

  function makeLabel(el, idx) {
    var explicit = el.getAttribute('data-layer');
    if (explicit && explicit.trim()) return explicit.trim().slice(0, 24);
    var txt = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim();
    if (txt) return txt.slice(0, 14);
    var tag = (el.tagName || 'Layer').toLowerCase();
    return tag + ' #' + (idx + 1);
  }

  function ensureBaseState(el, idx) {
    if (el.dataset.agclioInit === '1') return;
    var cs = window.getComputedStyle(el);
    el.dataset.agclioInit = '1';
    el.dataset.agclioBaseTransform = el.style.transform || '';
    el.dataset.agclioBaseOpacity = el.style.opacity || '';
    el.dataset.agclioBaseZ = el.style.zIndex || '';
    el.dataset.agclioBaseDisplay = el.style.display || '';
    el.dataset.agclioTx = '0';
    el.dataset.agclioTy = '0';
    el.dataset.agclioOpacity = String(parseFloat(cs.opacity || '1') || 1);
    var z = parseInt(cs.zIndex, 10);
    el.dataset.agclioZ = String(isNaN(z) ? (idx + 1) : z);
    el.dataset.agclioVisible = cs.display === 'none' ? '0' : '1';
    if (cs.position === 'static') {
      el.dataset.agclioBasePosition = el.style.position || '';
      el.style.position = 'relative';
    }
  }

  function applyTransform(el) {
    var tx = parseFloat(el.dataset.agclioTx || '0') || 0;
    var ty = parseFloat(el.dataset.agclioTy || '0') || 0;
    var base = el.dataset.agclioBaseTransform || '';
    var delta = (tx === 0 && ty === 0) ? '' : ('translate3d(' + Math.round(tx) + 'px,' + Math.round(ty) + 'px,0)');
    el.style.transform = [base, delta].filter(Boolean).join(' ');
  }

  function discoverLayers() {
    var nodes = Array.prototype.slice.call(document.querySelectorAll('[data-layer]'));
    if (!nodes.length) {
      var candidates = document.querySelectorAll('section, article, header, footer, main > *, figure, svg, img, h1, h2, h3, p');
      var picked = [];
      for (var i = 0; i < candidates.length && picked.length < 12; i++) {
        var c = candidates[i];
        if (!c || c.id === styleId) continue;
        var rect = c.getBoundingClientRect();
        if (rect.width < 24 || rect.height < 16) continue;
        var nested = false;
        for (var j = 0; j < picked.length; j++) {
          if (picked[j].contains(c)) { nested = true; break; }
        }
        if (!nested) picked.push(c);
      }
      nodes = picked;
    }

    state.layers = [];
    state.map = {};
    nodes.forEach(function(el, idx) {
      var id = el.getAttribute('data-agclio-layer') || ('layer-' + (idx + 1));
      el.setAttribute('data-agclio-layer', id);
      ensureBaseState(el, idx);
      var info = {
        id: id,
        label: makeLabel(el, idx),
        visible: el.dataset.agclioVisible !== '0',
        opacity: parseFloat(el.dataset.agclioOpacity || '1') || 1,
        zIndex: parseInt(el.dataset.agclioZ || String(idx + 1), 10) || (idx + 1),
        canEditText: isTextEditable(el)
      };
      state.layers.push(info);
      state.map[id] = el;
    });

    if (!state.selectedId || !state.map[state.selectedId]) {
      state.selectedId = state.layers.length ? state.layers[0].id : null;
    }
    updateSelectionHighlight();
  }

  function updateSelectionHighlight() {
    Object.keys(state.map).forEach(function(id) {
      var el = state.map[id];
      if (!el) return;
      if (state.editMode && id === state.selectedId) {
        el.setAttribute('data-agclio-layer-selected', 'true');
      } else {
        el.removeAttribute('data-agclio-layer-selected');
      }
    });
  }

  function emitSync() {
    var b = bridge();
    if (!b || !b.onLayersChanged) return;
    b.onLayersChanged(JSON.stringify({
      selectedId: state.selectedId,
      layers: state.layers
    }));
  }

  function refreshAndEmit() {
    discoverLayers();
    emitSync();
  }

  function finishTextEdit(el) {
    if (!el) return;
    el.removeAttribute('contenteditable');
    el.removeAttribute('data-agclio-editing-text');
    refreshAndEmit();
  }

  function enterTextEdit(id) {
    var el = state.map[id];
    if (!el || !isTextEditable(el)) return;
    state.selectedId = id;
    updateSelectionHighlight();
    el.setAttribute('contenteditable', 'true');
    el.setAttribute('data-agclio-editing-text', 'true');
    el.focus();
    var onBlur = function() {
      el.removeEventListener('blur', onBlur);
      finishTextEdit(el);
    };
    el.addEventListener('blur', onBlur);
  }

  function findLayerEl(target) {
    var node = target;
    while (node && node !== document.body && node !== document.documentElement) {
      if (node.getAttribute && node.getAttribute('data-agclio-layer')) return node;
      node = node.parentNode;
    }
    return null;
  }

  document.addEventListener('pointerdown', function(e) {
    if (!state.editMode) return;
    var el = findLayerEl(e.target);
    if (!el) return;
    if (el.getAttribute('data-agclio-editing-text') === 'true') return;
    var id = el.getAttribute('data-agclio-layer');
    var now = Date.now();
    if (state.lastTapId === id && (now - state.lastTapTs) < 320 && isTextEditable(el)) {
      state.lastTapId = null;
      state.lastTapTs = 0;
      enterTextEdit(id);
      return;
    }
    state.lastTapId = id;
    state.lastTapTs = now;
    state.selectedId = id;
    updateSelectionHighlight();
    emitSync();

    state.drag = {
      id: id,
      el: el,
      pointerId: e.pointerId,
      startX: e.clientX,
      startY: e.clientY,
      baseTx: parseFloat(el.dataset.agclioTx || '0') || 0,
      baseTy: parseFloat(el.dataset.agclioTy || '0') || 0,
      moved: false
    };
    try { el.setPointerCapture(e.pointerId); } catch (_) {}
    var b = bridge();
    if (b && b.onDraggingChanged) b.onDraggingChanged(true);
    e.preventDefault();
  }, { passive: false });

  document.addEventListener('pointermove', function(e) {
    if (!state.drag || e.pointerId !== state.drag.pointerId) return;
    var dx = e.clientX - state.drag.startX;
    var dy = e.clientY - state.drag.startY;
    if (Math.abs(dx) > 2 || Math.abs(dy) > 2) state.drag.moved = true;
    state.drag.el.dataset.agclioTx = String(state.drag.baseTx + dx);
    state.drag.el.dataset.agclioTy = String(state.drag.baseTy + dy);
    applyTransform(state.drag.el);
    e.preventDefault();
  }, { passive: false });

  function endDrag(e) {
    if (!state.drag || (e && e.pointerId !== state.drag.pointerId)) return;
    try { state.drag.el.releasePointerCapture(state.drag.pointerId); } catch (_) {}
    state.drag = null;
    var b = bridge();
    if (b && b.onDraggingChanged) b.onDraggingChanged(false);
  }
  document.addEventListener('pointerup', endDrag);
  document.addEventListener('pointercancel', endDrag);

  window.__agclioStudio = {
    sync: function() {
      refreshAndEmit();
    },
    setEditMode: function(enabled) {
      state.editMode = !!enabled;
      document.documentElement.setAttribute('data-agclio-edit', state.editMode ? 'true' : 'false');
      if (!state.editMode) {
        var editing = document.querySelectorAll('[data-agclio-editing-text="true"]');
        for (var i = 0; i < editing.length; i++) finishTextEdit(editing[i]);
      }
      refreshAndEmit();
    },
    setExportClean: function(clean) {
      if (clean) {
        document.documentElement.setAttribute('data-agclio-export-clean', 'true');
      } else {
        document.documentElement.removeAttribute('data-agclio-export-clean');
      }
    },
    select: function(id) {
      if (!state.map[id]) discoverLayers();
      if (!state.map[id]) return;
      state.selectedId = id;
      updateSelectionHighlight();
      emitSync();
    },
    setOpacity: function(id, value) {
      var el = state.map[id];
      if (!el) return;
      var clamped = Math.max(0.1, Math.min(1, Number(value) || 1));
      el.dataset.agclioOpacity = String(clamped);
      el.style.opacity = String(clamped);
      for (var i = 0; i < state.layers.length; i++) {
        if (state.layers[i].id === id) state.layers[i].opacity = clamped;
      }
    },
    nudgeZ: function(id, delta) {
      var el = state.map[id];
      if (!el) return;
      var next = Math.max(0, (parseInt(el.dataset.agclioZ || '1', 10) || 1) + (Number(delta) || 0));
      el.dataset.agclioZ = String(next);
      el.style.zIndex = String(next);
      refreshAndEmit();
    },
    toggleVisible: function(id) {
      var el = state.map[id];
      if (!el) return;
      var visible = el.dataset.agclioVisible !== '0';
      el.dataset.agclioVisible = visible ? '0' : '1';
      el.style.display = visible ? 'none' : (el.dataset.agclioBaseDisplay || '');
      refreshAndEmit();
    },
    editText: function(id) {
      enterTextEdit(id);
    },
    reset: function(id) {
      var el = state.map[id];
      if (!el) return;
      el.dataset.agclioTx = '0';
      el.dataset.agclioTy = '0';
      el.style.transform = el.dataset.agclioBaseTransform || '';
      el.style.opacity = el.dataset.agclioBaseOpacity || '';
      el.style.zIndex = el.dataset.agclioBaseZ || '';
      el.style.display = el.dataset.agclioBaseDisplay || '';
      el.dataset.agclioOpacity = '1';
      el.dataset.agclioVisible = '1';
      el.dataset.agclioZ = el.dataset.agclioBaseZ || '1';
      refreshAndEmit();
    },
    exportHtml: function() {
      var clone = document.documentElement.cloneNode(true);
      clone.removeAttribute('data-agclio-edit');
      clone.removeAttribute('data-agclio-export-clean');
      var stEl = clone.querySelector('#' + styleId);
      if (stEl && stEl.parentNode) stEl.parentNode.removeChild(stEl);
      var all = clone.querySelectorAll('*');
      for (var i = 0; i < all.length; i++) {
        var n = all[i];
        n.removeAttribute('data-agclio-layer');
        n.removeAttribute('data-agclio-layer-selected');
        n.removeAttribute('data-agclio-editing-text');
        n.removeAttribute('data-agclio-init');
        n.removeAttribute('data-agclio-base-transform');
        n.removeAttribute('data-agclio-base-opacity');
        n.removeAttribute('data-agclio-base-z');
        n.removeAttribute('data-agclio-base-display');
        n.removeAttribute('data-agclio-base-position');
        n.removeAttribute('data-agclio-tx');
        n.removeAttribute('data-agclio-ty');
        n.removeAttribute('data-agclio-opacity');
        n.removeAttribute('data-agclio-z');
        n.removeAttribute('data-agclio-visible');
        if (n.getAttribute('contenteditable') === 'true') {
          n.removeAttribute('contenteditable');
        }
      }
      return '<!DOCTYPE html>\n' + clone.outerHTML;
    }
  };
})();
"""
