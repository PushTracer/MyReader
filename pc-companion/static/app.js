import { readers } from './readers.js';
import { initUiLanguage, setUiLanguage, currentUiLanguage, uiText } from './modules/ui_language.mjs';
import { openAssistantSettings } from './modules/assistant.mjs';
import { ICONS, icon } from './modules/icons.mjs';
import { openNotesCenter } from './modules/notes.mjs';
import { SKINS, READING_SURFACES, UI_SHAPES, hasOption } from './modules/skins.mjs';
import { SMART_SHELVES, applySmartShelf } from './modules/smart_shelf.mjs';
import { DESKTOP_SHORTCUTS, normalizeShortcuts, shortcutAction, workspaceSnapshot, restorePublicWorkspace } from './modules/reader_workspace.mjs';
import { esc, formatBytes, normalizeMediaType } from './modules/utils.mjs';

/**
 * MyReader Desktop · Main Application Controller
 * Full Android Feature Parity: Bookshelf, Web Novel Multi-Source, Zero-Knowledge Privacy Vault,
 * Storage Sense, 1GB PDF Compressor, Multi-Image to PDF, LAN Sync, Skin Studio & Background Tasks.
 */
(() => {

  function peerDeviceId(peer) {
    return String(peer?.deviceId || '').trim().toLowerCase();
  }

  function peerKey(peer) {
    const deviceId = peerDeviceId(peer);
    return deviceId ? `device:${deviceId}` : `address:${peer.host}:${peer.port}`;
  }

  function getActivePeer() {
    if (state.activeRepoKey === 'local') return null;
    return state.lanPeers.find(peer => state.activeRepoDeviceId
      ? peerDeviceId(peer) === state.activeRepoDeviceId
      : peerKey(peer) === state.activeRepoKey) || null;
  }

  function currentPeer(peer) {
    if (!peer) return null;
    const deviceId = peerDeviceId(peer);
    return state.lanPeers.find(candidate => deviceId
      ? peerDeviceId(candidate) === deviceId
      : candidate.host === peer.host && candidate.port === peer.port) || peer;
  }

  function peerAddress(peer) {
    const { host, port, deviceId } = currentPeer(peer);
    return deviceId ? { host, port, deviceId } : { host, port };
  }

  const state = {
    tab: 'bookshelf',
    info: null,
    catalog: [],
    folders: [],
    category: 'ALL',
    folderFilter: '',
    smartShelf: 'all',
    sortBy: 'recent',
    searchQuery: '',
    view: 'grid',
    preferredView: 'auto',
    batch: { active: false, ids: new Set(), busy: false },
    settings: {
      skinId: 'paper_light',
      fxMode: 'none', // none | particles | aurora
      accentOverride: '',
      readingSurface: 'follow',
      uiShape: 'soft',
      skinProfiles: [],
      fontScale: 1.0,
      hideCovers: false,
      videoSpeed: 1.0,
      uiLanguage: 'zh-CN',
      reader: {}
    },
    tasks: [],
    vault: {
      config: null,
      isDecoy: false,
      key: null,
      items: [],
      thumbUrls: new Map(),
      idleMin: (() => {
        try {
          const v = Number(localStorage.getItem('myreader.vaultIdleMin') || 5);
          return [1, 5, 15].includes(v) ? v : 5;
        } catch { return 5; }
      })(),
      idleTimer: null,
      activeReaderClose: null
    },
    novel: {
      sources: [],
      type: 0, sourceId: '', filter: '', query: '', searched: false, searching: false, error: '',
      results: [], detail: null, showDetail: false, reads: [], readsExpanded: new Set([0, 2])
    },
    storage: null,
    storagePath: '',
    stats: null,
    handoff: null,
    lanPeers: [],
    activeRepoKey: 'local',
    activeRepoDeviceId: '',
    remoteCatalog: [],
    remoteLoading: false,
    remoteError: null
  };

  const $ = (sel) => document.querySelector(sel);

  function toast(msg) {
    const stack = $('#toast-stack');
    while (stack.children.length >= 3) stack.lastElementChild.remove();
    const el = document.createElement('div');
    el.className = 'toast';
    const message = document.createElement('span');
    message.textContent = msg;
    el.appendChild(message);
    stack.prepend(el);
    setTimeout(() => el.remove(), 2600);
  }

  async function api(url, opts = {}) {
    const headers = Object.assign({}, opts.headers || {});
    if (opts.body && !(opts.body instanceof Blob) && !(opts.body instanceof ArrayBuffer) && !headers['Content-Type']) {
      headers['Content-Type'] = 'application/json';
    }
    const res = await fetch(url, { ...opts, headers });
    const text = await res.text();
    let json = null;
    try { json = text ? JSON.parse(text) : {}; } catch { json = { raw: text }; }
    if (!res.ok) throw Object.assign(new Error(json?.error || `HTTP ${res.status}`), { status: res.status });
    return json;
  }

  let modalReturnFocus;

  function openModal(title, bodyHtml, onMount) {
    const layer = $('#modal-overlay');
    if (layer.classList.contains('hidden')) modalReturnFocus = document.activeElement;
    layer.classList.remove('hidden');
    layer.innerHTML = `
      <div class="modal-card" tabindex="-1">
        <div class="modal-head">
          <h2 id="modal-title">${esc(title)}</h2>
          <button class="btn icon-btn" id="modal-close-btn" aria-label="关闭">${icon('x', 18)}</button>
        </div>
        <div class="modal-body">${bodyHtml}</div>
      </div>`;
    layer.setAttribute('aria-labelledby', 'modal-title');
    layer.querySelector('#modal-close-btn').onclick = closeModal;
    layer.onclick = e => { if (e.target === layer) closeModal(); };
    const card = layer.firstElementChild;
    if (onMount) onMount(card);
    (card.querySelector('input:not([type="checkbox"]):not([type="radio"]):not([type="hidden"])') || card).focus({ preventScroll: true });
  }

  function closeModal() {
    const layer = $('#modal-overlay');
    if (layer.classList.contains('hidden')) return;
    layer.classList.add('hidden');
    layer.innerHTML = '';
    modalReturnFocus?.focus({ preventScroll: true });
    modalReturnFocus = null;
  }


  /* =======================================================================
     SKIN & ZERO-ALLOCATION GPU CANVAS EFFECTS ENGINE
     ======================================================================= */
  let stopFxCanvas = () => {};
  let fxAccent = '#3d5a80';
  let fxColorKey;
  let activeFxMode;

  function applySettingsToDom() {
    const s = state.settings;
    const root = document.documentElement;
    const fontScale = String(Math.min(1.25, Math.max(.85, Number(s.fontScale) || 1)));
    const fontChanged = fontScale !== root.style.getPropertyValue('--font-scale');
    root.setAttribute('data-skin', SKINS.some(sk => sk.id === s.skinId) ? s.skinId : 'paper_light');
    root.style.setProperty('--font-scale', fontScale);
    root.dataset.readingSurface = hasOption(s.readingSurface, READING_SURFACES) ? s.readingSurface : 'follow';
    root.dataset.uiShape = hasOption(s.uiShape, UI_SHAPES) ? s.uiShape : 'soft';
    if (/^#[0-9a-f]{6}$/i.test(s.accentOverride)) {
      const luminance = hex => /^#[0-9a-f]{6}$/i.test(hex) ? hex.slice(1).match(/../g)
        .map(h => parseInt(h, 16)/255)
        .reduce((v,c,i) => v+(c <= .04045 ? c/12.92 : ((c+.055)/1.055)**2.4)*[.2126,.7152,.0722][i],0) : 1;
      const background = luminance(getComputedStyle(root).getPropertyValue('--bg').trim());
      const contrast = a => (Math.max(a,background)+.05)/(Math.min(a,background)+.05);
      let effective=s.accentOverride;
      if(contrast(luminance(effective))<4.5) {
        const toward=background>.18?0:255;
        const src=effective.slice(1).match(/../g).map(h=>parseInt(h,16));
        for(let f=.1; f<1.05; f+=.1) {
          effective='#'+src.map(c=>Math.round(c+(toward-c)*Math.min(1,f)).toString(16).padStart(2,'0')).join('');
          if(contrast(luminance(effective))>=4.5) break;
        }
      }
      root.style.setProperty('--accent', effective);
      root.style.setProperty('--accent-contrast', luminance(effective) > .179 ? '#000' : '#fff');
    } else {
      root.style.removeProperty('--accent');
      root.style.removeProperty('--accent-contrast');
    }
    const colorKey = JSON.stringify([s.skinId, s.accentOverride]);
    const colorChanged = colorKey !== fxColorKey;
    if (colorChanged) {
      fxColorKey = colorKey;
      fxAccent = getComputedStyle(root).getPropertyValue('--accent').trim() || '#3d5a80';
    }
    const mode = ['particles', 'aurora'].includes(s.fxMode) ? s.fxMode : 'none';
    if (colorChanged || mode !== activeFxMode) {
      activeFxMode = mode;
      restartFxCanvas(mode);
    }
    setUiLanguage(s.uiLanguage);
    syncNativePresentation();
    if (fontChanged) shelfWindow?.measure();
  }

  let nativePresentationKey = '';
  function syncNativePresentation() {
    const bridge = window.pywebview?.api;
    if (!bridge?.set_presentation) return;
    const theme = getComputedStyle(document.documentElement);
    const args = [
      currentUiLanguage(),
      theme.colorScheme.includes('dark'),
      theme.getPropertyValue('--bg').trim(),
      theme.getPropertyValue('--text').trim()
    ];
    const key = JSON.stringify(args);
    if (key === nativePresentationKey) return;
    nativePresentationKey = key;
    Promise.resolve(bridge.set_presentation(...args)).catch(() => { nativePresentationKey = ''; });
  }
  window.addEventListener('pywebviewready', syncNativePresentation);
  matchMedia('(forced-colors: active)').addEventListener('change', () => {
    nativePresentationKey = '';
    syncNativePresentation();
  });

  function restartFxCanvas(mode) {
    stopFxCanvas();
    stopFxCanvas = () => {};
    const canvas = $('#fx-canvas');
    const ctx = canvas.getContext('2d');
    if (!ctx) return;
    const resize = () => {
      canvas.width = window.innerWidth;
      canvas.height = window.innerHeight;
    };
    ctx.clearRect(0, 0, canvas.width, canvas.height);
    if (mode === 'none') return;
    const motion = matchMedia('(prefers-reduced-motion: reduce)');
    const reader = $('#reader-overlay');
    const online = $('#online-reader');
    const paused = () => document.hidden || motion.matches || online?.open ||
      (reader && !reader.classList.contains('hidden'));
    resize();

    let fxParticles = [];
    if (mode === 'particles') {
      fxParticles = Array.from({ length: 34 }, () => ({
        x: Math.random() * canvas.width,
        y: Math.random() * canvas.height,
        vx: (Math.random() - 0.5) * 0.35,
        vy: -0.15 - Math.random() * 0.35,
        r: 1.5 + Math.random() * 2.8,
        a: 0.14 + Math.random() * 0.24
      }));
    }

    let t = 0;
    let raf = 0;
    let resizeTimer;
    let lastFrame = 0;
    const scheduleFrame = () => {
      if (!paused() && !raf) raf = requestAnimationFrame(frame);
    };
    const visibilityChanged = () => {
      if (paused()) {
        lastFrame = 0;
        ctx.clearRect(0, 0, canvas.width, canvas.height);
        cancelAnimationFrame(raf);
        raf = 0;
      } else {
        scheduleFrame();
      }
    };
    const resizeLater = () => {
      clearTimeout(resizeTimer);
      resizeTimer = setTimeout(resize, 120);
    };
    function frame(now) {
      raf = 0;
      if (paused()) return;
      if (lastFrame && now - lastFrame < 32) { scheduleFrame(); return; }
      const step = lastFrame ? Math.min(3, (now - lastFrame) * .06) : 1;
      lastFrame = now;
      t += 0.008 * step;
      ctx.clearRect(0, 0, canvas.width, canvas.height);

      if (mode === 'particles') {
        ctx.fillStyle = fxAccent;
        for (let i = 0; i < fxParticles.length; i++) {
          const p = fxParticles[i];
          p.x += p.vx * step;
          p.y += p.vy * step;
          if (p.y < -10) { p.y = canvas.height + 10; p.x = Math.random() * canvas.width; }
          if (p.x < -10) p.x = canvas.width + 10;
          if (p.x > canvas.width + 10) p.x = -10;
          ctx.globalAlpha = p.a;
          ctx.beginPath();
          ctx.arc(p.x, p.y, p.r, 0, Math.PI * 2);
          ctx.fill();
        }
        ctx.globalAlpha = 1;
      } else if (mode === 'aurora') {
        const w = canvas.width, h = canvas.height;
        const g1 = ctx.createRadialGradient(
          w * (0.28 + 0.12 * Math.sin(t)), h * (0.22 + 0.08 * Math.cos(t * 0.8)), 20,
          w * 0.3, h * 0.25, w * 0.55
        );
        g1.addColorStop(0, fxAccent);
        g1.addColorStop(1, 'transparent');
        ctx.fillStyle = g1;
        ctx.globalAlpha = 0.15;
        ctx.fillRect(0, 0, w, h);
        ctx.globalAlpha = 1;
      }
      scheduleFrame();
    }
    const observer = new MutationObserver(visibilityChanged);
    if (reader) observer.observe(reader, { attributes: true, attributeFilter: ['class'] });
    if (online) observer.observe(online, { attributes: true, attributeFilter: ['open'] });
    motion.addEventListener('change', visibilityChanged);
    document.addEventListener('visibilitychange', visibilityChanged);
    window.addEventListener('resize', resizeLater, { passive: true });
    stopFxCanvas = () => {
      cancelAnimationFrame(raf);
      clearTimeout(resizeTimer);
      observer.disconnect();
      motion.removeEventListener('change', visibilityChanged);
      document.removeEventListener('visibilitychange', visibilityChanged);
      window.removeEventListener('resize', resizeLater);
    };
    scheduleFrame();
  }

  let settingsSave = null;
  let pendingSettings = null;

  async function flushSettings() {
    try {
      while (pendingSettings) {
        const patch = pendingSettings;
        pendingSettings = null;
        try {
          await api('/api/settings', { method: 'POST', body: JSON.stringify(patch) });
        } catch {
          toast('设置保存失败，请重试');
        }
      }
    } finally {
      settingsSave = null;
    }
  }

  function updateSettings(patch) {
    state.settings = Object.assign({}, state.settings, patch);
    applySettingsToDom();
    // Keep the latest value per field while a previous slider change is saving.
    pendingSettings = Object.assign(pendingSettings || {}, patch);
    if (!settingsSave) settingsSave = Promise.resolve().then(flushSettings);
    return settingsSave;
  }

  const COVER_PREFERENCE = 'myreader.hideCovers';
  let coverPreferenceReady = false;
  let coverPreferenceChanged = false;
  let coverSave = Promise.resolve();

  function setCoverPreference(hidden) {
    state.settings.hideCovers = hidden;
    try { localStorage.setItem(COVER_PREFERENCE, String(hidden)); } catch {}
    $('#tab-bookshelf').toggleAttribute('data-hide-covers', hidden);
    $('#tab-vault').toggleAttribute('data-hide-covers', hidden);
    if ($('#tab-novel').firstElementChild) renderNovelTab();
    if (state.vault.key) renderVaultTab();
  }

  /* =======================================================================
     READER LAUNCHER CONTEXT
     ======================================================================= */
  const progressWrites = new Map();
  const documentTabs = new Map();
  let activeDocument = null;
  let documentRequest = 0;
  const workspaceKey = 'myreader.readerWorkspace.v1';
  const workspaceEnabledKey = 'myreader.rememberWorkspace';
  const shortcutKey = 'myreader.desktopShortcuts.v1';

  function readJsonPreference(key) {
    try { return JSON.parse(readLocal(key) || 'null'); } catch { return null; }
  }

  let desktopShortcuts = normalizeShortcuts(readJsonPreference(shortcutKey));
  let rememberWorkspace = readLocal(workspaceEnabledKey) === 'true';
  let mostRecentWorkspaceDocument = null;

  function saveReaderWorkspace() {
    if (!rememberWorkspace) return;
    const snapshot = workspaceSnapshot([...documentTabs.values()], mostRecentWorkspaceDocument);
    mostRecentWorkspaceDocument = snapshot.active;
    writeLocal(workspaceKey, JSON.stringify(snapshot));
  }

  function restoreReaderWorkspace() {
    if (!rememberWorkspace || !window.pywebview?.api) return false;
    const { items, active } = restorePublicWorkspace(readJsonPreference(workspaceKey), localItemsById);
    if (!active) { toast('没有可在当前书库恢复的本地标签页'); return false; }
    for (const item of items) {
      if (documentTabs.size >= 12) break;
      const key = JSON.stringify(['local', item.id]);
      if (!documentTabs.has(key)) documentTabs.set(key, { key, item, peer: null });
    }
    const tab = documentTabs.get(JSON.stringify(['local', active.id]));
    renderDocumentTabs();
    if (tab) switchDocument(tab);
    return Boolean(tab);
  }

  function renderDocumentTabs() {
    const strip = $('#document-tabs');
    strip.classList.toggle('hidden', !documentTabs.size);
    strip.classList.toggle('document-tabs-active', activeDocument !== null);
    const focused = document.activeElement?.closest?.('#document-tabs button');
    const focusData = focused ? { ...focused.dataset } : null;
    strip.innerHTML = `
      <button type="button" class="document-library" data-reader-action="library" aria-label="返回书库">${icon('chevron-left', 15)}<span>书库</span></button>
      <div class="document-tab-list">${[...documentTabs.values()].map((tab, i) => `<span class="document-tab ${tab === activeDocument ? 'selected' : ''}">
        <button type="button" class="document-tab-label" data-reader-index="${i}" aria-current="${tab === activeDocument ? 'page' : 'false'}"
          dir="auto" title="${esc(tab.item.title)}">${esc(tab.item.title)}</button>
        <button type="button" class="document-tab-close" data-reader-close="${i}" aria-label="${esc(uiText('关闭'))} ${esc(tab.item.title)}">
          ${icon('x', 14)}</button>
      </span>`).join('')}</div>
      <button type="button" class="document-open" data-reader-action="open" aria-label="打开文件" title="${esc(uiText('打开文件'))}${desktopShortcuts.open ? ' (' + esc(desktopShortcuts.open) + ')' : ''}">
        ${icon('plus', 16)}</button>`;
    if (focusData) {
      const control = [...strip.querySelectorAll('button')].find(el => Object.entries(focusData)
        .every(([key, value]) => el.dataset[key] === value));
      (control || strip.querySelector('[data-reader-action="library"]'))?.focus({ preventScroll: true });
    }
    const current = strip.querySelector('[aria-current="page"]');
    current?.closest('.document-tab')?.scrollIntoView({ block: 'nearest', inline: 'nearest' });
  }

  function switchDocument(tab) {
    if (tab && tab === activeDocument) return;
    const request = ++documentRequest;
    if (activeDocument) {
      activeDocument.keep = true;
      activeDocument.close();
    }
    if (!tab) return;
    Promise.resolve(tab.saved).then(() => {
      if (request === documentRequest && documentTabs.has(tab.key) &&
          $('#reader-overlay').classList.contains('hidden') && !$('#online-reader').open) {
        launchItem(tab.item, null, null, tab.peer, tab);
      }
    });
  }

  function closeDocument(tab) {
    if (tab === activeDocument) {
      const others = [...documentTabs.values()].filter(other => other !== tab);
      tab.close();
      if (others.length) switchDocument(others.at(-1));
    } else {
      documentTabs.delete(tab.key);
      renderDocumentTabs();
      saveReaderWorkspace();
    }
  }

  function openItem(item, overrideUrl = null, onCloseExtra = null, remotePeer = null) {
    if (item.vaulted || overrideUrl || onCloseExtra || !window.pywebview?.api) {
      return launchItem(item, overrideUrl, onCloseExtra, remotePeer);
    }
    const key = JSON.stringify([remotePeer ? peerKey(remotePeer) : 'local', item.id]);
    if (!documentTabs.has(key)) {
      if (documentTabs.size >= 12) { toast('最多同时打开 12 个文档'); return; }
      documentTabs.set(key, { key, item, peer: remotePeer });
      renderDocumentTabs();
    }
    switchDocument(documentTabs.get(key));
  }

  function readerContext(item, onClose, remotePeer = null, overlay = $('#reader-overlay'), referenceOnly = false) {
    let progressSaved = Promise.resolve(true);
    let progressQueuedNotice = false;
    return {
      overlay,
      get remotePeer() { return currentPeer(remotePeer); },
      vaultPreviewSessionId: item.vaultPreviewSessionId || null,
      api,
      icon,
      toast,
      formatBytes,
      openModal,
      closeModal,
      getSettings: () => state.settings,
      updateSettings,
      saveProgress: (itemId, lastPosition, totalUnits, progress) => {
        if (item.vaulted || referenceOnly) return Promise.resolve(true);
        const endpoint = remotePeer ? '/api/lan/proxy/progress' : '/api/progress';
        const body = {
          itemId,
          lastPosition: Math.floor(lastPosition),
          totalUnits: Math.floor(totalUnits),
          progress: Math.max(0, Math.min(1, progress)),
          lastOpenedAt: Math.max(Date.now(), item.lastOpenedAt || 0),
          title: item.title, mediaType: item.mediaType, fileSizeBytes: item.fileSizeBytes,
          contentFingerprint: item.contentFingerprint
        };
        const key = JSON.stringify([remotePeer ? peerKey(remotePeer) : 'local', itemId]);
        const send = async () => {
          const target = remotePeer ? peerAddress(remotePeer) : {};
          const result = await api(endpoint, {
            method: 'POST',
            keepalive: true,
            body: JSON.stringify({ ...target, ...body })
          });
          if (result?.queued && !progressQueuedNotice) {
            progressQueuedNotice = true;
            toast('进度已保存在电脑，设备重新在线后会自动同步。');
          }
          if (result?.updated !== true && !result?.queued) return false;
          const { lastPosition, totalUnits, progress, lastOpenedAt } = body;
          const patch = { lastPosition, totalUnits, progress, lastOpenedAt };
          if (item.id === itemId) Object.assign(item, patch);
          if (remotePeer) {
            if (state.activeRepoKey === peerKey(currentPeer(remotePeer))) {
              const selected = state.remoteCatalog.find(entry => entry.id === itemId);
              if (selected) Object.assign(selected, patch);
            }
          } else {
            applyShelfProgress({ id: itemId, ...patch });
          }
          return true;
        };
        const pending = (progressWrites.get(key) || Promise.resolve()).then(send).catch(() => false);
        progressWrites.set(key, pending);
        pending.then(() => {
          if (progressWrites.get(key) === pending) progressWrites.delete(key);
        });
        progressSaved = pending;
        return pending;
      },
      onClose: () => onClose(progressSaved)
    };
  }

  function launchItem(item, overrideUrl = null, onCloseExtra = null, remotePeer = null, tab = null, referenceOnly = false) {
    remotePeer = currentPeer(remotePeer);
    const shell = $('#reader-overlay');
    const overlay = tab ? document.createElement('div') : shell;
    if (tab) {
      overlay.className = 'overlay document-reader';
      shell.replaceChildren($('#document-tabs'), overlay);
      shell.classList.remove('hidden');
      shell.classList.add('has-document-tabs');
      tab.keep = false;
      activeDocument = tab;
      if (!tab.peer && !tab.item.vaulted) mostRecentWorkspaceDocument = tab.item.id;
      renderDocumentTabs();
      saveReaderWorkspace();
    }
    const type = normalizeMediaType(item.mediaType);
    const openedAt = Date.now();
    const opener = document.activeElement;
    const shelf = $('#tab-bookshelf');
    const scrollTop = shelf.scrollTop;
    const background = document.querySelectorAll('#nav-rail, #topbar, #shelf-location, .tab-panel, #task-capsule');
    const ctx = readerContext(item, progressSaved => {
      if (tab) {
        overlay.remove();
        $('#document-tabs-home').after($('#document-tabs'));
        shell.classList.add('hidden');
        shell.classList.remove('has-document-tabs');
        tab.saved = progressSaved;
        if (!tab.keep) documentTabs.delete(tab.key);
        tab.keep = false;
        activeDocument = null;
        renderDocumentTabs();
        saveReaderWorkspace();
      }
      background.forEach(el => { el.inert = false; });
      if (state.tab === 'bookshelf') {
        if (shelfRenderPending) {
          shelf.scrollTop = scrollTop;
          renderBookshelf();
        } else if (state.activeRepoKey === 'local') {
          updateShelfResume();
        }
      }
      shelf.scrollTop = scrollTop;
      if (opener?.isConnected) opener.focus({ preventScroll: true });
      else if (opener?.dataset.itemAction) {
        const card = shelf.querySelector(`[data-item-id="${CSS.escape(String(item.id))}"]`);
        card?.querySelector(`[data-item-action="${opener.dataset.itemAction}"]`)?.focus({ preventScroll: true });
      }
      const elapsedSec = Math.floor((Date.now() - openedAt) / 1000);
      if (!overrideUrl && !referenceOnly && elapsedSec >= 5) {
        api('/api/stats/session', {
          method: 'POST',
          body: JSON.stringify({
            itemId: item.id,
            title: item.title,
            mediaType: type,
            seconds: elapsedSec,
            units: 1
          })
        }).catch(() => {});
      }
      if (onCloseExtra) onCloseExtra();
      else progressSaved.then(saved => {
        if (!saved) toast('阅读进度暂未保存');
        if (remotePeer && state.activeRepoKey === peerKey(currentPeer(remotePeer))) {
          return loadActiveRemoteCatalog(remotePeer, { retainItems: true });
        }
        if (remotePeer) return refreshHandoff();
        if (state.tab === 'bookshelf' && state.activeRepoKey === 'local' && !shelf.inert) updateShelfResume();
        return pollLibraryVersion();
      });
    }, remotePeer, overlay, referenceOnly);
    const R = readers;
    if (type === 'PDF') R.openPdfReader(item, ctx, overrideUrl);
    else if (type === 'TEXT' || type === 'EPUB') R.openTextReader(item, ctx);
    else if (type === 'IMAGE') {
      const pool = remotePeer ? (peerKey(remotePeer) === state.activeRepoKey ? state.remoteCatalog : [item]) : state.catalog;
      const album = pool.some(x => x.id === item.id) ? pool.filter(x => normalizeMediaType(x.mediaType) === 'IMAGE') : [item];
      R.openImageReader(item, album, ctx, overrideUrl);
    } else if (type === 'COMIC') R.openComicReader(item, ctx);
    else if (type === 'PPTX') R.openPptxReader(item, ctx);
    else if (type === 'DOCX') R.openDocxReader(item, ctx);
    else if (type === 'VIDEO') R.openVideoPlayer(item, ctx, overrideUrl);
    else if (type === 'AUDIO') R.openAudioPlayer(item, ctx, overrideUrl);
    else {
      toast(`暂不支持直接预览该类型：${type}`);
      if (tab) ctx.onClose();
      return;
    }
    if (tab) tab.close = () => ctx.closeReader();
    background.forEach(el => { el.inert = true; });
    const first = tab ? $('#document-tabs [aria-current="page"]') : ctx.overlay.querySelector('button');
    first?.focus({ preventScroll: true });
  }

  let remoteRequest = 0;
  const remoteCounts = new Map();
  const remoteAvailability = new Map();

  function peerAvailability(peer) {
    return remoteAvailability.get(peerKey(peer)) ?? (peer.online === true ? true : undefined);
  }

  async function loadActiveRemoteCatalog(peer, { retainItems = false } = {}) {
    peer = currentPeer(peer);
    if (!peer || state.activeRepoKey !== peerKey(peer)) return;
    const key = peerKey(peer);
    const request = ++remoteRequest;
    state.remoteLoading = true;
    state.remoteError = null;
    if (state.tab === 'bookshelf' && !state.remoteCatalog.length) renderBookshelf();
    try {
      const data = await api(`/api/lan/peer-catalog?${new URLSearchParams(peerAddress(peer))}`);
      if (request !== remoteRequest) return;
      const items = Array.isArray(data) ? data : (data.items || []);
      state.remoteCatalog = items.map(it => ({ ...it, mediaType: normalizeMediaType(it.mediaType) }));
      remoteCounts.set(key, items.length);
      remoteAvailability.set(key, true);
    } catch (e) {
      if (request !== remoteRequest) return;
      remoteAvailability.set(key, false);
      if (!retainItems || !state.remoteCatalog.length) {
        state.remoteCatalog = [];
        state.remoteError = e.message || '无法连接到该仓库';
      }
    } finally {
      if (request === remoteRequest) {
        state.remoteLoading = false;
        renderWorkspace();
        if (state.tab === 'bookshelf') renderBookshelf();
      }
    }
  }

  const repositoryViews = new Map();
  let restoreScroll = null;
  function selectRepository(repoKey) {
    if (repoKey !== state.activeRepoKey) {
      remoteRequest++;
      const { category, folderFilter, sortBy, searchQuery, smartShelf } = state;
      repositoryViews.set(state.activeRepoKey, {
        category, folderFilter, sortBy, searchQuery, smartShelf,
        scroll: restoreScroll ?? $('#tab-bookshelf').scrollTop
      });
      state.activeRepoKey = repoKey;
      state.activeRepoDeviceId = peerDeviceId(state.lanPeers.find(peer => peerKey(peer) === repoKey));
      state.batch = { active: false, ids: new Set(), busy: false };
      const { scroll, ...filters } = repositoryViews.get(repoKey) ||
        { scroll: 0, category: 'ALL', folderFilter: '', sortBy: 'recent', searchQuery: '', smartShelf: 'all' };
      Object.assign(state, filters);
      $('#global-search').value = state.searchQuery;
      restoreScroll = scroll;
      state.remoteCatalog = [];
      state.remoteError = null;
      state.remoteLoading = repoKey !== 'local';
      $('#tab-bookshelf').scrollTop = 0;
    }
    switchTab('bookshelf');
    const peer = getActivePeer();
    if (peer) loadActiveRemoteCatalog(peer, { retainItems: true });
  }

  async function syncPeer(peer) {
    try {
      const res = await api('/api/lan/sync-progress', {
        method: 'POST',
        body: JSON.stringify(peerAddress(peer))
      });
      toast(`同步完成 · 进度 ${res.updatedCount ?? res.updated ?? 0} 项 · 资料 ${res.metadataUpdated ?? 0} 项`);
      await Promise.all([pollLibraryVersion(), loadActiveRemoteCatalog(peer, { retainItems: true })]);
    } catch (e) {
      toast(`同步失败：${e.message}`);
    }
  }

  async function saveRemoteItem(item, peer) {
    try {
      await api('/api/lan/pull', {
        method: 'POST',
        body: JSON.stringify({ ...peerAddress(peer), itemId: item.id })
      });
      closeModal();
      toast(`《${item.title}》已加入下载队列`);
      pollTasks();
    } catch (e) {
      toast(`下载失败：${e.message}`);
    }
  }

  async function openPhonePush(itemIds, onSent) {
    try {
      const { peers } = await api('/api/lan/peers');
      const phones = (peers || []).filter(peer => peer.online && !peer.isPcHost);
      openModal('推送到手机', phones.length ? `<form class="discovery-form">
        <label>接收设备 <select class="text-input" name="phone">${phones.map((peer, i) =>
          `<option value="${i}">${esc(peer.deviceName || peer.host)} · ${esc(peer.host)}:${peer.port}</option>`).join('')}</select></label>
        <p class="discovery-form-status" role="status"></p>
        <button class="btn primary" type="submit">${icon('upload', 16)} 推送 ${itemIds.length} 项</button>
      </form>` : '<p class="muted">开启手机上的 MyReader 局域网共享，再连接手机仓库。</p>', card => {
        const form = card.querySelector('form');
        if (!form) return;
        form.onsubmit = async e => {
          e.preventDefault();
          const phone = phones[Number(form.elements.phone.value)];
          const button = form.querySelector('button');
          const status = form.querySelector('[role="status"]');
          button.disabled = true;
          status.textContent = '正在通知手机接收…';
          try {
            const response = await api('/api/lan/push-to-peer', {
              method: 'POST', body: JSON.stringify({ ...peerAddress(phone), itemIds })
            });
            const sent = response.results.filter(result => result.ok).map(result => result.itemId);
            onSent?.(sent);
            itemIds = response.results.filter(result => !result.ok).map(result => result.itemId);
            if (!itemIds.length) {
              if (card.isConnected) closeModal();
              toast(`已发送 ${sent.length} 项，手机将下载到书库`);
            } else {
              status.textContent = `已发送 ${sent.length} 项，${itemIds.length} 项失败。${response.results.find(result => !result.ok).error || ''}`;
              button.textContent = `重试 ${itemIds.length} 项`;
            }
          } catch (err) {
            status.textContent = err.message;
          } finally {
            button.disabled = false;
          }
        };
      });
    } catch (err) {
      toast(`无法读取手机列表：${err.message}`);
    }
  }


  function interconnectStatus(peer) {
    if (peer.linkMode === 'direct') return { label: '双向直连', tone: 'direct' };
    if (peer.linkMode === 'bridge' && peer.bridgeActive) return { label: '反向桥接直通 · 免防火墙', tone: 'bridge' };
    return { label: '仅单向', tone: 'unknown', hint: peer.linkMode === 'bridge' ? '反向桥接正在重连' : '' };
  }

  function lanDiagnosticsCard() {
    return `<section class="lan-diagnostics" aria-label="本机局域网访问地址">
      <h3 class="inline-icon">${icon('wifi', 17)} 本机局域网访问地址</h3>
      <div class="lan-address" data-lan-pairing>
        <span>配对码：<strong data-pairing-code>------</strong></span>
        <button type="button" class="btn sm" data-copy-pairing disabled>${icon('copy', 15)} 复制配对码</button>
        <button type="button" class="btn sm" data-rotate-pairing disabled>${icon('sync', 15)} 刷新</button>
        <button type="button" class="btn sm" data-show-pairing-qr>显示配对二维码</button>
      </div>
      <div data-pairing-qr hidden>
        <img width="224" height="224" alt="MyReader 局域网配对二维码" />
        <p class="muted" role="status">用 MyReader 扫码配对。二维码仅可使用一次，有效期 2 分钟。</p>
      </div>
      <div data-lan-addresses class="lan-addresses"><span class="muted">正在读取本机地址…</span></div>
      <p class="muted" data-lan-bridge role="status"></p>
      <p class="muted" data-lan-firewall role="status"></p>
      <div class="filter-actions">
        <button class="btn sm" data-fix-firewall disabled>${icon('shield', 16)} 放行防火墙端口</button>
        <button class="btn sm" data-sync-settings>同步设置与冲突记录</button>
        <span class="muted" data-firewall-hint></span>
      </div>
    </section>`;
  }

  function openLanSyncSettings() {
    const rules = { latest: '按最新修改时间', furthest: '优先保留最远阅读位置', desktop: '优先使用电脑资料', peer: '优先使用对端资料' };
    const kinds = { progress: '阅读进度', metadata: '书签与资料', folder: '文件夹' };
    openModal('局域网同步设置', `
      <form class="vault-form">
        <label><input type="checkbox" name="auto" checked /> 自动同步已配对设备</label>
        <label>冲突处理
          <select name="rule" class="select-input">${Object.entries(rules).map(([id, label]) =>
            `<option value="${id}">${label}</option>`).join('')}</select>
        </label>
        <button class="btn primary" type="submit" disabled>保存设置</button>
      </form>
      <h3>冲突记录</h3><div data-sync-log></div>
      <h3>同步前的阅读位置</h3><div data-position-undo class="list-table"></div>
      <p class="muted" role="status"></p>`, async modal => {
      const form = modal.querySelector('form');
      const status = modal.querySelector('[role="status"]');
      try {
        const [settings, log] = await Promise.all([api('/api/lan/sync-settings'), api('/api/lan/conflicts')]);
        form.elements.auto.checked = settings.lanAutoSync;
        form.elements.rule.value = settings.lanConflictRule;
        modal.querySelector('[data-sync-log]').innerHTML = log.items.map(event => `
          <div class="list-row"><strong>${esc(event.title)}</strong>
            <span>${esc(kinds[event.kind] || event.kind)} · ${event.chosen === 'desktop' ? '采用电脑记录' : '采用对端记录'}</span>
            <span class="muted">${new Date(Math.max(event.desktopAt, event.peerAt)).toLocaleString()}</span></div>`).join('') ||
            '<p class="muted">暂无冲突记录</p>';
        const history = modal.querySelector('[data-position-undo]');
        if (!log.restore?.length) history.textContent = '暂无可恢复的位置';
        for (const entry of log.restore || []) {
          const row = document.createElement('div');
          row.className = 'list-row';
          const details = document.createElement('span');
          details.textContent = entry.title + ' · 同步前 ' + percent(entry.before) + '% / 同步后 ' + percent(entry.after) + '%';
          const undo = document.createElement('button');
          undo.type = 'button';
          undo.className = 'btn sm';
          undo.disabled = !entry.canRestore;
          undo.textContent = entry.canRestore ? '还原同步前位置' : '此后已更新';
          undo.onclick = async () => {
            undo.disabled = true;
            try {
              await api('/api/lan/restore-position', { method: 'POST', body: JSON.stringify({ id: entry.id }) });
              row.remove();
              status.textContent = '已恢复本机位置。下次同步仍按当前规则处理。';
              refreshCatalog().catch(() => {});
            } catch (error) { status.textContent = error.message; }
          };
          row.append(details, undo);
          history.append(row);
        }
        form.querySelector('button').disabled = false;
      } catch (err) { status.textContent = err.message; }
      form.onsubmit = async event => {
        event.preventDefault();
        try {
          await api('/api/lan/sync-settings', { method: 'POST', body: JSON.stringify({
            lanAutoSync: form.elements.auto.checked, lanConflictRule: form.elements.rule.value
          }) });
          status.textContent = '已保存同步设置';
        } catch (err) { status.textContent = err.message; }
      };
    });
  }

  function mountLanDiagnostics(modal) {
    const addresses = modal.querySelector('[data-lan-addresses]');
    const pairingCodeEl = modal.querySelector('[data-pairing-code]');
    const copyPairingBtn = modal.querySelector('[data-copy-pairing]');
    const rotatePairingBtn = modal.querySelector('[data-rotate-pairing]');
    const qrPanel = modal.querySelector('[data-pairing-qr]');
    const qrButton = modal.querySelector('[data-show-pairing-qr]');
    const firewall = modal.querySelector('[data-lan-firewall]');
    const hint = modal.querySelector('[data-firewall-hint]');
    const fix = modal.querySelector('[data-fix-firewall]');
    const localDesktop = ['localhost', '127.0.0.1', '[::1]'].includes(location.hostname);
    modal.querySelector('[data-sync-settings]').onclick = openLanSyncSettings;
    qrButton.disabled = !localDesktop;
    qrButton.onclick = () => {
      const img = qrPanel.querySelector('img');
      const status = qrPanel.querySelector('[role="status"]');
      img.onload = () => { status.textContent = '用 MyReader 扫码配对。二维码仅可使用一次，有效期 2 分钟。'; };
      img.onerror = () => { status.textContent = '暂时无法生成二维码，请检查局域网连接。'; };
      img.src = `/api/lan/pairing-qr?t=${Date.now()}`;
      qrPanel.hidden = false;
      qrButton.textContent = '更新配对二维码';
    };

    async function load() {
      try {
        const data = await api('/api/lan/diagnostics');
        const bridges = data.activeBridges || [];
        const bridgeStatus = modal.querySelector('[data-lan-bridge]');
        bridgeStatus.textContent = bridges.flatMap(bridge => (bridge.streams || []).map(stream =>
          `${bridge.host} · 已传输 ${formatBytes(stream.bytesSent)} / ${formatBytes(stream.totalBytes)}`)).join(' · ');
        if (pairingCodeEl) {
          pairingCodeEl.textContent = data.pairingCode || '------';
          if (copyPairingBtn) copyPairingBtn.disabled = !data.pairingCode;
          if (rotatePairingBtn) rotatePairingBtn.disabled = !localDesktop;
        }
        addresses.innerHTML = (data.localUrls || []).map(url => `<div class="lan-address">
          <code>${esc(url)}</code><button class="btn sm" data-copy-lan="${esc(url)}" aria-label="复制 ${esc(url)}">${icon('copy', 15)} 复制</button>
        </div>`).join('') || '<span class="muted">未找到可用的局域网 IPv4 地址</span>';
        const status = data.firewall || {};
        const profiles = { Public: '公用', Private: '专用', DomainAuthenticated: '域' };
        const network = (status.profiles || []).map(profile => profiles[profile] || profile).join(' / ');
        const rules = typeof status.tcpAllowed === 'boolean'
          ? `TCP ${data.port} ${status.tcpAllowed ? '已放行' : '待放行'} · UDP 18924 ${status.udpAllowed ? '已放行' : '待放行'}`
          : '防火墙规则状态暂不可用';
        firewall.textContent = status.supported ? [network && `Windows ${network}网络`, rules].filter(Boolean).join(' · ') : '';
        hint.textContent = !status.supported ? '从电脑连接手机可自动启用反向桥接'
          : localDesktop ? data.firewallHint : '请在本机桌面界面放行端口';
        fix.classList.toggle('hidden', !status.supported);
        fix.disabled = !localDesktop;
      } catch (err) {
        addresses.textContent = `读取局域网诊断失败：${err.message}`;
      }
    }

    if (copyPairingBtn) {
      copyPairingBtn.onclick = async () => {
        const code = pairingCodeEl?.textContent?.trim();
        if (!code || code === '------') return;
        try {
          await navigator.clipboard.writeText(code);
          toast('已复制 6 位配对码');
        } catch {
          toast(`本机配对码：${code}`);
        }
      };
    }
    if (rotatePairingBtn) {
      rotatePairingBtn.onclick = async () => {
        rotatePairingBtn.disabled = true;
        try {
          const res = await api('/api/lan/pairing-code/rotate', { method: 'POST', body: '{}' });
          if (pairingCodeEl && res.pairingCode) pairingCodeEl.textContent = res.pairingCode;
          qrPanel.hidden = true;
          toast('已刷新配对码');
        } catch (err) {
          toast(`刷新失败：${err.message}`);
        } finally {
          if (modal.isConnected) rotatePairingBtn.disabled = !localDesktop;
        }
      };
    }

    addresses.onclick = async e => {
      const button = e.target.closest('[data-copy-lan]');
      if (!button) return;
      try {
        await navigator.clipboard.writeText(button.dataset.copyLan);
        toast('已复制局域网地址');
      } catch {
        const selection = window.getSelection();
        const range = document.createRange();
        range.selectNodeContents(button.previousElementSibling);
        selection.removeAllRanges();
        selection.addRange(range);
        if (document.execCommand('copy')) {
          selection.removeAllRanges();
          toast('已复制局域网地址');
        } else {
          toast('地址已选中，请按 Ctrl+C 复制');
        }
      }
    };
    fix.onclick = async () => {
      fix.disabled = true;
      try {
        const result = await api('/api/lan/fix-firewall', { method: 'POST', body: '{}' });
        toast(result.message);
      } catch (err) {
        toast(`放行失败：${err.message}`);
      } finally {
        if (modal.isConnected) {
          await load();
          fix.disabled = !localDesktop;
        }
      }
    };
    load();
  }

  const pendingInterconnect = new Set();

  function renderInterconnectPeers() {
    const list = $('[data-interconnect-peers]');
    if (!list) return;
    const manage = list.dataset.interconnectPeers === 'manage';
    const markup = state.lanPeers.map(peer => {
      const key = esc(peerKey(peer));
      const status = interconnectStatus(peer);
      const disabled = pendingInterconnect.has(peerKey(peer)) ? 'disabled' : '';
      return `<div class="list-row lan-peer-row">
        <div><strong class="inline-icon">${icon(peer.isPcHost ? 'laptop' : 'smartphone', 17)} ${esc(peer.deviceName || peer.host)}</strong>
          <div class="muted">${esc(peer.host)}:${peer.port} · ${peer.itemCount || 0} 项 · ${peerAvailability(peer) === false ? '离线' : peerAvailability(peer) ? '在线' : '待连接'}</div>
          ${peer.paired ? `<span class="tag-pill interconnect-pill ${status.tone}" title="${status.hint || status.label}">${status.label}</span>` : ''}
        </div>
        <div class="filter-actions lan-peer-actions">
          <button class="btn sm" data-lan-action="open" data-lan-peer="${key}" ${disabled}>${manage ? '浏览书库' : '打开仓库'} ${icon('chevron-right', 14)}</button>
          ${manage ? `<button class="btn sm" data-lan-action="sync" data-lan-peer="${key}" ${disabled}>同步进度</button>` : ''}
          ${peer.paired ? `<button class="btn sm" data-lan-action="handshake" data-lan-peer="${key}" ${disabled}>${icon('sync', 14)} 重新双向握手</button>` : ''}
        </div>
      </div>`;
    }).join('') || '<p class="muted">尚未发现其他设备。请在对方设备开启局域网同步。</p>';
    if (markup === list.dataset.markup) return;
    const focused = list.contains(document.activeElement) ? document.activeElement.dataset : null;
    list.innerHTML = markup;
    list.dataset.markup = markup;
    if (focused) Array.from(list.querySelectorAll('[data-lan-action]')).find(button =>
      button.dataset.lanPeer === focused.lanPeer && button.dataset.lanAction === focused.lanAction)?.focus({ preventScroll: true });
  }

  const DEFAULT_LAN_PORT = 18923;

  function isValidIpv4Address(host) {
    if (host === '0.0.0.0') return false;
    const parts = host.split('.');
    if (parts.length !== 4) return false;
    return parts.every(part => /^(?:0|[1-9][0-9]{0,2})$/.test(part) && Number(part) <= 255);
  }

  function isValidLanHostname(host) {
    if (!host || host.length > 253) return false;
    if (host.startsWith('.') || host.endsWith('.')) return false;
    const labels = host.split('.');
    if (labels.some(label => !/^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$/i.test(label))) return false;
    return !/^[0-9]+$/.test(labels[labels.length - 1]);
  }

  function parseLanPeerAddress(raw) {
    const text = String(raw ?? '').trim();
    const fail = (summary, kind = 'address') => ({
      ok: false, diagnostic: { kind, summary, detail: '请复制对方显示的地址，例如 http://192.168.1.5:18923/' }
    });
    if (!text || /[\s\u0000-\u001F\u007F]/.test(text)) return fail('请输入有效的设备地址');
    const parts = text.match(/^(?:http:\/\/)?([a-z0-9.-]+)(?::([0-9]+))?\/?$/i);
    if (!parts) return fail('请输入 IP、主机名或完整的 HTTP 地址，不含路径和账号');
    const host = parts[1].toLowerCase();
    const port = parts[2] === undefined ? DEFAULT_LAN_PORT : Number(parts[2]);
    if (port < 1 || port > 65535 || parts[2]?.length > 5) return fail('端口应为 1 到 65535', 'port');
    const validHost = /^[0-9.]+$/.test(host) ? isValidIpv4Address(host) : isValidLanHostname(host);
    if (!validHost) {
      return {
        ok: false,
        diagnostic: {
          kind: 'address',
          summary: '设备 IP 或主机名格式无效',
          detail: '请输入有效的 IPv4 地址（如 192.168.0.5）或局域网主机名（如 my-pc.local）。'
        }
      };
    }

    return { ok: true, host, port };
  }

  function validateLanPairingCode(raw) {
    const value = String(raw ?? '').trim();
    if (!value) return { ok: true, value: '' };
    if (!/^[0-9]{6}$/.test(value)) {
      return {
        ok: false,
        diagnostic: {
          kind: 'pairing',
          summary: '配对码须为 6 位数字',
          detail: '填写配对码时必须为 6 位纯数字（0–9）；若与对方已配对成功，可将配对码留空。'
        }
      };
    }
    return { ok: true, value };
  }

  function isLanPairingRequiredError(err) {
    const raw = `${String(err?.code || '')} ${String(err?.message || '')}`.toLowerCase();
    return /pairing[_-]?(?:code[_-]?)?required|pairing required|need pairing|需要配对/.test(raw);
  }

  function diagnoseLanConnectError(err, action = 'connect') {
    const verb = action === 'handshake' ? '重新握手' : '连接仓库';
    const status = Number(err?.status || err?.statusCode || 0);
    const name = String(err?.name || '').toLowerCase();
    const raw = `${String(err?.code || '')} ${String(err?.message || '')}`.toLowerCase();

    if (/must be on the local network|could not be resolved/i.test(raw)) {
      return { kind: 'host', summary: '无法访问此地址', detail: '请输入同一局域网内的设备地址，确认两端可以互访。' };
    }
    if (status === 429) return { kind: 'limited', summary: '配对请求过于频繁', detail: '请稍后再试。' };
    if (isLanPairingRequiredError(err)) {
      return {
        kind: 'pairing',
        summary: `${verb}需要验证 6 位配对码`,
        detail: '对方设备要求配对验证，或原有配对已失效。请查看对方显示的 6 位配对码并填写后重试。'
      };
    }

    if (
      status === 401 ||
      status === 403 ||
      /(?:^|[^:0-9])(?:401|403)(?:$|[^0-9])/.test(raw) ||
      /pairing[_-]?(?:code[_-]?)?(?:invalid|expired|mismatch|failed|rejected|error|wrong)|(?:invalid|wrong|expired|bad)[_-]?pairing|invalid[_-]?token|token[_-]?expired|unauthorized|forbidden|unpaired|auth[_-]?fail/.test(raw) ||
      raw.includes('配对') ||
      raw.includes('未授权') ||
      raw.includes('令牌')
    ) {
      return {
        kind: 'pairing',
        summary: '配对已失效或配对码不正确',
        detail: '对方设备拒绝了当前配对凭证。请核对对方最新显示的 6 位配对码（若对方刷新过配对码请重新输入）后再试。'
      };
    }

    if (
      status === 408 ||
      status === 504 ||
      name === 'aborterror' ||
      name === 'timeouterror' ||
      /(?:^|[^:0-9])(?:408|504)(?:$|[^0-9])/.test(raw) ||
      /timed?\s*out|timeout|etimedout|econnaborted|10060|deadline|超时/.test(raw)
    ) {
      return {
        kind: 'timeout',
        summary: `${verb}超时`,
        detail: '未能在规定时间内联系到目标设备。请确认两台设备在同一局域网、对方已开启 MyReader 局域网共享，且防火墙或代理未拦截该端口。'
      };
    }

    if (
      /econnrefused|connection\s*refused|actively\s*refused|10061|errno\s*(?:111|61)(?:[^0-9]|$)|econnreset|connection\s*reset|10054|badstatusline|bad\s*status\s*line|remotedisconnected|remote\s*disconnected|wrong[_-]?port|invalid[_-]?port|not\s*http|invalid\s*http|unexpected\s*eof|ssl|tls|拒绝连接|积极拒绝|端口错误|端口无效|无效端口/.test(raw)
    ) {
      return {
        kind: 'port',
        summary: '端口错误或目标服务未响应',
        detail: '目标端口拒绝了连接或返回了非同步服务响应。请核对对方 MyReader 显示的端口号（默认 18923），并确认对方已开启局域网共享。'
      };
    }

    if (
      status === 404 ||
      /(?:^|[^:0-9])404(?:$|[^0-9])/.test(raw) ||
      /not[\s_-]?found|接口不存在|路径不存在/.test(raw)
    ) {
      return {
        kind: 'not_found',
        summary: '目标地址返回 404（未找到同步接口）',
        detail: '该端口正在运行其他 HTTP 服务，或对方 MyReader 版本不兼容。请核对对方设备显示的局域网地址与端口。'
      };
    }

    if (/self|loopback|本机/.test(raw)) {
      return {
        kind: 'host',
        summary: '无法连接本机地址',
        detail: '请填写另一台设备的局域网地址，不能将本机添加为远程同步仓库。'
      };
    }

    if (
      /enotfound|getaddrinfo|11001|name or service not known|nodename nor servname|ehostunreach|enetunreach|10065|10051|no route to host|unreachable|无法解析|主机不可达|网络不可达/.test(raw)
    ) {
      return {
        kind: 'host',
        summary: '无法解析或访问目标主机',
        detail: '请检查 IP 地址或主机名是否拼写正确，并确认两台设备处于同一局域网。'
      };
    }

    return {
      kind: 'unknown',
      summary: `${verb}失败`,
      detail: '未能与目标设备建立同步连接。请检查设备地址、端口号、6 位配对码以及局域网和防火墙设置后重试。'
    };
  }

  function ensureLanConnectFeedback(modal) {
    if (!modal) return null;
    let box = modal.querySelector('[data-lan-connect-error]');
    if (!box) {
      box = document.createElement('div');
      box.dataset.lanConnectError = '1';
      box.setAttribute('role', 'alert');
      box.setAttribute('aria-live', 'polite');
      box.hidden = true;
      box.style.cssText = 'margin:10px 0;padding:10px 12px;border-radius:10px;border:1px solid rgba(220,38,38,0.35);background:rgba(220,38,38,0.10);color:inherit;font-size:13px;line-height:1.5;';
      const form = modal.querySelector('#repo-connect-form');
      const list = modal.querySelector('[data-interconnect-peers]');
      if (form && form.parentNode) form.parentNode.insertBefore(box, form);
      else if (list && list.parentNode) list.parentNode.insertBefore(box, list);
      else modal.appendChild(box);
    }
    return box;
  }

  function clearLanConnectFeedback(modal) {
    const box = modal?.querySelector('[data-lan-connect-error]');
    if (!box) return;
    box.hidden = true;
    box.innerHTML = '';
    delete box.dataset.errorKind;
  }

  function showLanConnectFeedback(modal, diagnostic) {
    const box = ensureLanConnectFeedback(modal);
    if (!box || !diagnostic) return;
    const summary = String(diagnostic.summary || '连接失败');
    const detail = String(diagnostic.detail || '请检查地址、端口、配对码与局域网状态后重试。');
    box.dataset.errorKind = String(diagnostic.kind || 'unknown');
    box.innerHTML = `<strong style="display:block;margin-bottom:2px;">${esc(summary)}</strong><div style="opacity:0.9;">${esc(detail)}</div>`;
    box.hidden = false;
  }

  function mountInterconnect(modal) {
    mountLanDiagnostics(modal);
    const list = modal.querySelector('[data-interconnect-peers]');
    list.onclick = async e => {
      const button = e.target.closest('[data-lan-action]');
      if (!button) return;
      const key = button.dataset.lanPeer;
      const peer = state.lanPeers.find(p => peerKey(p) === key);
      if (!peer || pendingInterconnect.has(key)) return;
      const action = button.dataset.lanAction;
      if (action === 'sync') return syncPeer(peer);
      clearLanConnectFeedback(modal);
      const pairingInput = modal.querySelector('#connect-repo-pairing');
      let validatedCode = '';
      if (!peer.paired || action === 'handshake') {
        const pairingCheck = validateLanPairingCode(pairingInput?.value ?? '');
        if (!pairingCheck.ok) {
          if (modal.isConnected) {
            showLanConnectFeedback(modal, pairingCheck.diagnostic);
            pairingInput?.focus();
          }
          toast(pairingCheck.diagnostic.summary);
          return;
        }
        validatedCode = pairingCheck.value;
      }
      pendingInterconnect.add(key);
      renderInterconnectPeers();
      try {
        if (!peer.paired || action === 'handshake') {
          const route = action === 'handshake' ? 'handshake-peer' : 'peers/add';
          const reqPayload = { ...peerAddress(peer) };
          if (validatedCode) reqPayload.pairingCode = validatedCode;
          let result;
          try {
            result = await api(`/api/lan/${route}`, {
              method: 'POST', body: JSON.stringify(reqPayload)
            });
          } catch (firstErr) {
            if (modal.isConnected && !pairingInput && !reqPayload.pairingCode && isLanPairingRequiredError(firstErr)) {
              const entered = window.prompt('该设备首次连接需要验证 6 位配对码，请输入对端显示的配对码：', '');
              if (entered === null) {
                const cancelled = {
                  kind: 'pairing',
                  summary: '需要验证 6 位配对码',
                  detail: '已取消输入配对码。请查看对方显示的 6 位配对码后再试。'
                };
                if (modal.isConnected) {
                  showLanConnectFeedback(modal, cancelled);
                  pairingInput?.focus();
                }
                toast(cancelled.summary);
                return;
              }
              const promptCheck = validateLanPairingCode(entered);
              if (!promptCheck.ok || !promptCheck.value) {
                const invalid = promptCheck.ok
                  ? {
                      kind: 'pairing',
                      summary: '配对码须为 6 位数字',
                      detail: '请输入对方显示的 6 位纯数字配对码后重试。'
                    }
                  : promptCheck.diagnostic;
                if (modal.isConnected) {
                  showLanConnectFeedback(modal, invalid);
                  pairingInput?.focus();
                }
                toast(invalid.summary);
                return;
              }
              result = await api(`/api/lan/${route}`, {
                method: 'POST', body: JSON.stringify({ ...reqPayload, pairingCode: promptCheck.value })
              });
            } else {
              throw firstErr;
            }
          }
          if (action === 'handshake') {
            const current = result.peer;
            toast(current.linkMode === 'bridge' && !current.bridgeActive ? '正在建立反向桥接' : interconnectStatus(current).label);
          }
          await refreshPeers();
        }
        if (action === 'open' && modal.isConnected) {
          closeModal();
          selectRepository(peerKey(currentPeer(peer)));
        }
      } catch (err) {
        const diagnostic = diagnoseLanConnectError(err, action);
        if (modal.isConnected) {
          showLanConnectFeedback(modal, diagnostic);
          if (diagnostic.kind === 'pairing') pairingInput?.focus();
        }
        toast(diagnostic.summary);
      } finally {
        pendingInterconnect.delete(key);
        renderInterconnectPeers();
      }
    };
    renderInterconnectPeers();
    refreshPeers();
  }

  function openConnectRepoModal() {
    openModal('连接同步仓库', `
      ${lanDiagnosticsCard()}
      <p class="muted">打开另一台设备的 MyReader 局域网共享，输入其 6 位配对码后选择设备或输入地址连接。</p>
      <div class="list-table" data-interconnect-peers="connect"></div>
      <div data-lan-connect-error="1" role="alert" aria-live="polite" hidden style="margin:10px 0;padding:10px 12px;border-radius:10px;border:1px solid rgba(220,38,38,0.35);background:rgba(220,38,38,0.10);color:inherit;font-size:13px;line-height:1.5;"></div>
      <form class="inline-form" id="repo-connect-form" novalidate>
        <input id="connect-repo-addr" class="text-input" aria-label="设备 IP 与端口" placeholder="IP、主机名或 http://地址:端口（默认 18923）" required />
        <input id="connect-repo-pairing" autocomplete="off" class="text-input" style="max-width:160px;" inputmode="numeric" aria-label="6 位配对码" placeholder="6 位配对码" />
        <button class="btn primary" type="submit">${icon('plus', 17)} 连接仓库</button>
      </form>`, m => {
      mountInterconnect(m);
      const form = m.querySelector('#repo-connect-form');
      const addrInput = form.querySelector('#connect-repo-addr');
      const pairingInput = form.querySelector('#connect-repo-pairing');
      addrInput.oninput = () => clearLanConnectFeedback(m);
      pairingInput.oninput = () => clearLanConnectFeedback(m);
      form.onsubmit = async e => {
        e.preventDefault();
        clearLanConnectFeedback(m);
        const parsed = parseLanPeerAddress(addrInput.value);
        if (!parsed.ok) {
          showLanConnectFeedback(m, parsed.diagnostic);
          addrInput.focus();
          return;
        }
        const pairingCheck = validateLanPairingCode(pairingInput.value);
        if (!pairingCheck.ok) {
          showLanConnectFeedback(m, pairingCheck.diagnostic);
          pairingInput.focus();
          return;
        }
        const button = form.querySelector('button[type="submit"]');
        button.disabled = true;
        try {
          const payload = { host: parsed.host, port: parsed.port };
          if (pairingCheck.value) payload.pairingCode = pairingCheck.value;
          const res = await api('/api/lan/peers/add', { method: 'POST', body: JSON.stringify(payload) });
          await refreshPeers();
          if (m.isConnected) {
            closeModal();
            selectRepository(peerKey(res.peer || res));
          }
          toast('已配对并连接仓库');
        } catch (err) {
          const diagnostic = diagnoseLanConnectError(err, 'connect');
          if (m.isConnected) {
            showLanConnectFeedback(m, diagnostic);
            if (diagnostic.kind === 'pairing') pairingInput.focus();
          }
          toast(diagnostic.summary);
        } finally {
          if (button) button.disabled = false;
        }
      };
    });
  }


  /* =======================================================================
     UPLOAD / DRAG-DROP IMPORT (64KB STREAMING VIA /api/upload)
     ======================================================================= */
  async function nativeImportResult(result, open = false) {
    if (!result?.items?.length && !result?.errors?.length) return;
    if (result.errors.length) toast(result.errors.slice(0, 3).join(' · '));
    if (!result.items.length) return;
    await refreshCatalog();
    if (!open) {
      toast(`已导入 ${result.items.length} 项`);
      return;
    }
    const direct = result.items.filter(item => item.direct);
    if (!direct.length && !activeDocument && $('#reader-overlay').classList.contains('hidden')) {
      selectRepository('local');
      switchTab('bookshelf');
    }
    for (const { id } of direct) {
      // An imported item can sit outside the current shelf page or filter.
      const item = state.catalog.find(entry => entry.id === id)
        || await api(`/api/catalog?itemId=${encodeURIComponent(id)}`).then(items =>
          Array.isArray(items) ? items.find(entry => entry.id === id) : null);
      if (item) openItem(item);
    }
  }

  window.myreaderNativeOpen = result => { nativeImportResult(result, true).catch(err => toast(err.message)); };
  window.myreaderNativeDrop = ({ token, names }) => {
    openModal('导入文件或文件夹', `<p>${esc(names.slice(0, 4).join('、'))}${names.length > 4 ? ` 等 ${names.length} 项` : ''}</p>
      <p>添加会建立硬链接，保留原位置。移动会更改文件位置。两种方式都需要来源与书库位于同一卷。</p>
      <div class="item-menu-actions">
        <button type="button" class="btn primary" data-native-mode="add">${icon('plus', 16)} 添加</button>
        <button type="button" class="btn" data-native-mode="move">${icon('folder', 16)} 移动到书库</button>
      </div>`, card => {
      card.querySelectorAll('[data-native-mode]').forEach(button => {
        button.onclick = async () => {
          card.querySelectorAll('button').forEach(control => { control.disabled = true; });
          try {
            const result = await window.pywebview.api.import_drop(token, button.dataset.nativeMode);
            if (card.isConnected) closeModal();
            await nativeImportResult(result);
          } catch (err) { toast(err.message); }
        };
      });
    });
  };

  function chooseDesktopPaths(folder = false) {
    if (!window.pywebview?.api) { $('#file-upload-input').click(); return; }
    window.pywebview.api.choose_paths(folder).then(result => nativeImportResult(result, true)).catch(err => toast(err.message));
  }

  async function refreshWorkspace() {
    const peer = getActivePeer();
    if (state.tab === 'bookshelf' && peer) await loadActiveRemoteCatalog(peer);
    else if (state.tab === 'novel') await Promise.all([loadNovelTab(), loadOnlineReads()]);
    else if (state.tab === 'vault') await loadVaultTab();
    else if (state.tab === 'tools') await loadToolsTab();
    else {
      await api('/api/library/rescan', { method: 'POST' });
      await refreshCatalog();
    }
  }

  function openReaderWorkspaceSettings() {
    openModal('快捷键与阅读工作区', `<form class="vault-form">
      <label><input type="checkbox" name="workspace" ${rememberWorkspace ? 'checked' : ''}> 记住本机阅读标签页</label>
      <p class="muted">只在本机保存书目标识，不保存私密或远程标签页。下次可在书库菜单主动恢复。</p>
      ${DESKTOP_SHORTCUTS.map(([id, label, normal, alt]) => `<label>${esc(label)}
        <select name="${id}" aria-label="${esc(label)}">
          ${[normal, alt, ''].map(value => `<option value="${esc(value)}" ${desktopShortcuts[id] === value ? 'selected' : ''}>${esc(value || '关闭')}</option>`).join('')}
        </select></label>`).join('')}
      <button type="submit" class="btn primary">保存设置</button>
    </form>`, card => {
      const form = card.querySelector('form');
      form.onsubmit = event => {
        event.preventDefault();
        desktopShortcuts = normalizeShortcuts(Object.fromEntries(DESKTOP_SHORTCUTS.map(([id]) => [id, form.elements[id].value])));
        writeLocal(shortcutKey, JSON.stringify(desktopShortcuts));
        const previouslyEnabled = rememberWorkspace;
        rememberWorkspace = form.elements.workspace.checked;
        writeLocal(workspaceEnabledKey, String(rememberWorkspace));
        if (!rememberWorkspace) writeLocal(workspaceKey, 'null');
        else if (!previouslyEnabled || documentTabs.size) saveReaderWorkspace();
        renderDocumentTabs();
        closeModal();
        toast('已保存设置');
      };
    });
  }

  function openDesktopSettings() {
    openModal('设置', `<div class="modal-action-stack">
      <label class="language-setting" for="ui-language"><span>界面语言</span>
        <select id="ui-language" class="select-input" aria-label="界面语言">
          <option value="zh-CN" ${currentUiLanguage() === 'zh-CN' ? 'selected' : ''}>简体中文</option>
          <option value="en" ${currentUiLanguage() === 'en' ? 'selected' : ''}>English</option>
        </select>
      </label>
      <button class="btn" data-desktop-setting="workspace">${icon('list')} 快捷键与阅读工作区</button>
      <button class="btn" data-desktop-setting="skin">${icon('palette')} 皮肤与阅读设置</button>
      <button class="btn" data-desktop-setting="assistant">${icon('book')} 阅读助手</button>
      <button class="btn" data-desktop-setting="sync">${icon('sliders')} 局域网同步</button>
      <button class="btn" data-desktop-setting="storage">${icon('folder')} 仓库位置</button>
    </div>`, card => {
      card.querySelector('#ui-language').onchange = async event => {
        const select = event.currentTarget;
        const previous = state.settings.uiLanguage;
        select.disabled = true;
        const next = select.value;
        state.settings.uiLanguage = next;
        applySettingsToDom();
        renderDocumentTabs();
        try {
          await api('/api/settings', { method: 'POST', body: JSON.stringify({ uiLanguage: next }) });
          toast('已保存设置');
        } catch {
          state.settings.uiLanguage = previous;
          select.value = currentUiLanguage() === 'en' && previous !== 'en' ? 'zh-CN' : previous;
          applySettingsToDom();
          renderDocumentTabs();
          toast('未能保存界面语言');
        } finally {
          select.disabled = false;
        }
      };
      const actions = { skin: openSkinStudioModal, workspace: openReaderWorkspaceSettings,
        assistant: () => openAssistantSettings({ api, openModal, toast }), sync: openLanSyncSettings, storage: openStorageLocation };
      card.querySelectorAll('[data-desktop-setting]').forEach(button => {
        button.onclick = () => { closeModal(); actions[button.dataset.desktopSetting](); };
      });
    });
  }

  async function uploadFiles(fileList, folderTag = '电脑导入') {
    const files = Array.from(fileList || []);
    if (!files.length) return;
    toast(`正在高速导入 ${files.length} 个文件…`);
    let okCount = 0;
    for (const file of files) {
      try {
        const res = await fetch('/api/upload', {
          method: 'POST',
          headers: {
            'X-File-Name': encodeURIComponent(file.name),
            'X-Title': encodeURIComponent(file.name.replace(/\.[^.]+$/, '')),
            'X-Folder-Tag': encodeURIComponent(folderTag),
            'X-MyReader-Local-Import': '1',
            'Content-Type': 'application/octet-stream'
          },
          body: file
        });
        if (res.ok) okCount++;
      } catch {}
    }
    toast(`导入完成：成功 ${okCount} / ${files.length} 个文件`);
    await refreshCatalog();
  }

  /* =======================================================================
     TAB 1 · BOOKSHELF
     ======================================================================= */
  const CATEGORIES = [
    ['ALL', '全部'], ['PDF', 'PDF'], ['VIDEO', '视频'], ['AUDIO', '有声书'], ['DOCX', 'Word'],
    ['NOVEL', '小说'], ['COMIC', '漫画'], ['PPTX', 'PPT'], ['IMAGE', '图片']
  ];
  const COVER_TYPES = {
    PDF: ['PDF', 'file', 'pdf'], DOCX: ['DOCX', 'file', 'word'],
    TEXT: ['TXT', 'book', 'novel'], EPUB: ['EPUB', 'book', 'novel'],
    COMIC: ['CBZ', 'images', 'comic'], VIDEO: ['VIDEO', 'film', 'video'],
    AUDIO: ['AUDIO', 'play', 'video'],
    PPTX: ['PPTX', 'slides', 'slides'], IMAGE: ['IMAGE', 'images', 'image']
  };
  const percent = value => Math.min(100, Math.max(0, Math.round((Number(value) || 0) * 100)));
  const folderName = item => item.folderTag || '默认书库';

  function coverType(item) {
    return COVER_TYPES[normalizeMediaType(item.mediaType)] || ['FILE', 'file', 'word'];
  }

  function coverArt(item, thumbUrl = '', eager = false) {
    const [label, symbol, tone] = coverType(item);
    if (!coverPreferenceReady || state.settings.hideCovers) {
      return `<span class="cover-art cover-${tone}" aria-hidden="true"><span class="cover-design">
        <span class="cover-symbol">${icon(symbol, 38)}</span></span></span>`;
    }
    if (label === 'TXT' && item.title && !item.hasCover && !item.hasThumb) {
      const title = String(item.title).replace(/\.txt$/i, '').trim() || item.title;
      let seed = 0;
      for (const char of title) seed = (Math.imul(seed, 31) + char.codePointAt(0)) >>> 0;
      const hue = [158, 210, 340, 25, 264, 183, 74][seed % 7];
      return `<span class="cover-art type-cover" style="--hue:${hue}" aria-hidden="true">
        <span class="type-title ${title.length > 12 ? 'long' : ''}">${esc(title)}</span>
        <span class="type-mark">${icon('book', 17)}</span></span>`;
    }
    return `<span class="cover-art cover-${tone}" aria-hidden="true">
      <span class="cover-design">
        <span class="cover-orbit"></span>
        <span class="cover-symbol">${icon(symbol, 38)}</span>
        <span class="cover-imprint">${label}</span>
      </span>
      ${thumbUrl ? `<img src="${esc(thumbUrl)}" ${eager ? '' : 'loading="lazy"'} decoding="async" alt="" />` : ''}
    </span>`;
  }

  function thumbnailUrl(item, peer) {
    if (!coverPreferenceReady || state.settings.hideCovers) return '';
    const id = encodeURIComponent(item.id);
    if (peer) return `/api/lan/proxy/thumb?${new URLSearchParams({ ...peerAddress(peer), itemId: item.id })}`;
    return item.hasCover ? `/api/thumb/${id}` : '';
  }

  function progressBar(pct, label = '阅读进度') {
    return `<div class="progress-bar" role="progressbar" aria-label="${label}" aria-valuemin="0" aria-valuemax="100" aria-valuenow="${pct}">
      <div class="progress-fill" style="width:${pct}%"></div>
    </div>`;
  }

  function formatBadge(item, peer) {
    return `<span class="format-badge">${coverType(item)[0]}${peer ? '<span class="live-mark">实时</span>' : ''}</span>`;
  }

  function renderGalleryItem(item, index, view, options = {}) {
    const { peer, vaulted, selected, thumb = thumbnailUrl(item, peer) } = options;
    const pct = percent(item.progress);
    const openLabel = selected !== undefined ? '选择' : vaulted ? '解密查看' : peer ? '实时预览' : '打开';
    const title = esc(item.title);
    const selection = selected !== undefined ? `aria-pressed="${selected}"` : '';
    const openAttrs = `type="button" data-item-action="open" aria-label="${openLabel}：${title}" ${selection}`;
    const more = selected === undefined
      ? `<button class="item-more" type="button" data-item-action="more" aria-label="管理：${title}">${icon('more', 17)}</button>`
      : `<span class="shelf-check" aria-hidden="true">${icon('check', 14)}</span>`;
    const cardAttrs = `data-index="${index}" data-item-id="${esc(item.id)}" ${selected === undefined ? '' : `data-selected="${selected}"`}`;
    if (view === 'list') {
      return `<article class="shelf-row" ${cardAttrs}>
        <button class="row-book" ${openAttrs}>
          <span class="mini-cover">${coverArt(item, thumb)}</span>
          <span class="book-title" title="${title}">${title}</span>
        </button>
        <span class="row-folder" title="${esc(folderName(item))}">${esc(folderName(item))}</span>
        ${formatBadge(item, peer)}
        <span class="row-size">${formatBytes(item.fileSizeBytes)}</span>
        <div class="row-progress">${progressBar(pct)}<span>${pct}%</span></div>
        ${more}
      </article>`;
    }
    return `<article class="gallery-card" ${cardAttrs}>
      <div class="poster">
        <button class="poster-open" ${openAttrs}>
          ${coverArt(item, thumb)}
          <span class="poster-cta">${icon(vaulted ? 'unlock' : 'play', 15)} ${openLabel}</span>
        </button>
        ${formatBadge(item, peer)}
        ${more}
        ${vaulted ? '' : progressBar(pct)}
      </div>
      <div class="poster-caption">
        <button class="book-title title-button" ${openAttrs} title="${title}">${title}</button>
        <div class="book-meta">${formatBytes(item.fileSizeBytes)} · <span>${vaulted ? '已加密' : pct ? `${pct}%` : esc(folderName(item))}</span></div>
      </div>
    </article>`;
  }

  function shelfEmpty(title, description, symbol, action = '') {
    return `<div class="shelf-empty">
      <div class="empty-art" aria-hidden="true"><i></i><i></i><span>${icon(symbol, 34)}</span></div>
      <h2>${title}</h2><p>${description}</p>${action}
    </div>`;
  }

  function openNewFolderModal() {
    openModal('新建文件夹', `
      <form class="inline-form" id="create-folder-form">
        <input id="new-folder-name" class="text-input" aria-label="文件夹名称" placeholder="文件夹名称" required />
        <button class="btn primary" type="submit">创建</button>
      </form>`, m => {
      m.querySelector('form').onsubmit = async e => {
        e.preventDefault();
        const name = m.querySelector('input').value.trim();
        if (!name) return;
        try {
          await api('/api/library/folders', { method: 'POST', body: JSON.stringify({ name }) });
          closeModal();
          await refreshCatalog();
          toast(`已创建文件夹：${name}`);
        } catch (err) {
          toast(`无法创建文件夹：${err.message}`);
        }
      };
    });
  }

  function clearBatchItems(batch, ids) {
    for (const id of ids) batch.ids.delete(id);
    if (state.batch === batch && state.tab === 'bookshelf') renderBookshelf();
  }

  function openBatchFolder(batch, ids) {
    openModal('批量移动文件夹', `<form class="discovery-form">
      <label>目标文件夹 <input name="folder" class="text-input" list="batch-folders" required></label>
      <datalist id="batch-folders">${state.folders.map(folder => `<option value="${esc(folder)}"></option>`).join('')}</datalist>
      <p class="discovery-form-status" role="status"></p>
      <button class="btn primary" type="submit">移动 ${ids.length} 项</button>
    </form>`, card => {
      const form = card.querySelector('form');
      form.onsubmit = async e => {
        e.preventDefault();
        const folderTag = form.elements.folder.value.trim();
        if (!folderTag) return;
        const button = form.querySelector('button');
        button.disabled = true;
        try {
          await api('/api/library/folder', { method: 'POST', body: JSON.stringify({ itemIds: ids, folderTag }) });
          clearBatchItems(batch, ids);
          if (card.isConnected) closeModal();
          await refreshLocalShelf();
          toast(`已将 ${ids.length} 项移入「${folderTag}」`);
        } catch (err) {
          form.querySelector('[role="status"]').textContent = err.message;
        } finally {
          button.disabled = false;
        }
      };
    });
  }

  async function runShelfBatch(batch, action, ids, peer) {
    if (batch.busy || !ids.length) return;
    if (action === 'delete' && !confirm(`确认从电脑磁盘永久删除选中的 ${ids.length} 项？`)) return;
    batch.busy = true;
    renderBookshelf();
    try {
      if (action === 'download') {
        await api('/api/lan/pull', { method: 'POST', body: JSON.stringify({ ...peerAddress(peer), itemIds: ids }) });
        clearBatchItems(batch, ids);
        toast(`${ids.length} 项已加入下载队列`);
        pollTasks();
      } else {
        const removed = [];
        const failures = [];
        for (const id of ids) {
          try {
            await api(`/api/file/${encodeURIComponent(id)}`, { method: 'DELETE' });
            removed.push(id);
          } catch (err) { failures.push(err.message); }
        }
        clearBatchItems(batch, removed);
        await refreshLocalShelf();
        toast(`已删除 ${removed.length} / ${ids.length} 项${failures.length ? ` · ${failures[0]}` : ''}`);
      }
    } catch (err) { toast(err.message); }
    finally {
      batch.busy = false;
      if (state.batch === batch && state.tab === 'bookshelf') renderBookshelf();
    }
  }

  function shelfResume() {
    if (state.batch.active || state.activeRepoKey !== 'local' || state.searchQuery.trim() || state.category !== 'ALL' || state.folderFilter || state.smartShelf !== 'all') {
      return {};
    }
    const handoff = state.handoff?.available ? state.handoff : null;
    const reads = [];
    for (const item of state.catalog) {
      if (!(item.progress > 0 || item.lastOpenedAt > (item.createdAt || 0))) continue;
      const i = reads.findIndex(other => item.lastOpenedAt > other.lastOpenedAt);
      if (i < 0) {
        if (reads.length < 6) reads.push(item);
      } else {
        reads.splice(i, 0, item);
        if (reads.length > 6) reads.pop();
      }
    }
    const online = state.novel.reads.reduce((latest, read) => (
      read.lastChapterUrl && (!latest || (read.lastReadAt || read.updatedAt) > (latest.lastReadAt || latest.updatedAt)) ? read : latest
    ), null);
    return { recent: reads[0], reads, handoff, online };
  }

  function updateProgressBar(container, pct) {
    const bar = container?.querySelector('[role="progressbar"]');
    if (!bar || Number(bar.getAttribute('aria-valuenow')) === pct) return;
    bar.setAttribute('aria-valuenow', pct);
    bar.firstElementChild.style.width = `${pct}%`;
  }

  function updateShelfResume() {
    const host = $('#tab-bookshelf');
    const strip = host.querySelector('.resume-strip:not(.online-resume-strip)');
    const onlineStrip = host.querySelector('.online-resume-strip');
    const { recent, handoff, reads, online } = shelfResume();
    if (!online && onlineStrip) {
      onlineStrip.remove();
      shelfWindow?.refresh();
    } else if (online) {
      const onlineKey = JSON.stringify([online.key, online.lastChapterUrl, online.lastChapterTitle, online.title, online.lastOffset]);
      if (onlineStrip?.dataset.key !== onlineKey) {
        const card = document.createElement('div');
        card.className = 'resume-strip online-resume-strip';
        card.dataset.key = onlineKey;
        card.innerHTML = `<div class="resume-copy">
          <span class="resume-label">发现续读</span>
          <strong>${esc(online.title)} · ${esc(online.lastChapterTitle || '上次位置')}</strong></div>
          <button class="btn primary resume-open" type="button">继续阅读</button>`;
        card.querySelector('button').onclick = () => {
          switchTab('novel');
          openSavedRead(online);
        };
        if (onlineStrip) onlineStrip.replaceWith(card);
        else host.prepend(card);
        shelfWindow?.refresh();
      }
    }
    const resume = recent || handoff?.item;
    if (!resume) {
      if (strip) {
        strip.remove();
        shelfWindow?.refresh();
      }
      return;
    }
    const thumb = thumbnailUrl(resume, recent ? null : handoff.peer);
    const key = JSON.stringify([reads.length, recent?.id, resume.id, resume.title, thumb, handoff?.item?.id, handoff?.peer?.deviceName]);
    const pct = percent(resume.progress);
    const handoffTitle = handoff ? `${handoff.item?.title || ''} · ${percent(handoff.item?.progress)}%` : '';
    if (strip?.dataset.key === key) {
      updateProgressBar(strip, pct);
      strip.querySelector('.resume-progress > span').textContent = `${pct}%`;
      const pill = strip.querySelector('.handoff-pill');
      if (pill) pill.title = handoffTitle;
      return;
    }
    const focusedAction = strip?.contains(document.activeElement) ? document.activeElement.dataset.shelfAction : null;
    const next = document.createElement('div');
    next.className = 'resume-strip';
    next.dataset.key = key;
    next.innerHTML = `
      <div class="resume-cover">${coverArt(resume, thumb, true)}</div>
      <div class="resume-copy">
        <span class="resume-label">${recent ? '最近阅读' : '跨设备接力'}</span>
        <strong title="${esc(resume.title)}">${esc(resume.title)}</strong>
        <div class="resume-progress">${progressBar(pct)} <span>${pct}%</span></div>
      </div>
      ${handoff && recent ? `<button class="handoff-pill" data-shelf-action="handoff" title="${esc(handoffTitle)}">
        ${icon('smartphone', 15)} <span>${esc(handoff.peer?.deviceName || '手机')} · 接力</span>
      </button>` : ''}
      ${reads.length > 1 ? `<button class="btn sm" data-shelf-action="history">最近 ${reads.length} 本</button>` : ''}
      <button class="btn primary resume-open" data-shelf-action="${recent ? 'resume' : 'handoff'}">${icon('play', 14)} 继续阅读</button>`;
    if (strip) strip.replaceWith(next);
    else host.prepend(next);
    if (focusedAction) next.querySelector(`[data-shelf-action="${focusedAction}"]`)?.focus({ preventScroll: true });
    shelfWindow?.refresh();
  }

  let shelfWindow;
  let shelfRenderPending = false;

  function mountShelfWindow(host, list, peer, batch, scrollTop) {
    const region = host.querySelector('.shelf-window');
    if (!region) return null;
    const cards = region.firstElementChild;
    const view = state.view;
    const renderRange = (start, end) => list.slice(start, end).map((item, offset) =>
      renderGalleryItem(item, start + offset, view, { peer, selected: batch.active ? batch.ids.has(item.id) : undefined })
    ).join('');

    let first = 0;
    let last = 1;
    let columns = 1;
    let rowStep = 1;
    let raf = 0;
    cards.innerHTML = renderRange(first, last);

    function update(targetScroll = host.scrollTop) {
      if (!host.clientHeight || host.inert) return;
      const regionTop = region.getBoundingClientRect().top - host.getBoundingClientRect().top + host.scrollTop;
      const rowCount = Math.ceil(list.length / columns);
      const viewportTop = Math.max(0, targetScroll - regionTop);
      const startRow = Math.min(rowCount - 1, Math.max(0, Math.floor(viewportTop / rowStep) - 2));
      const endRow = Math.min(rowCount, Math.ceil((viewportTop + host.clientHeight) / rowStep) + 2);
      const start = startRow * columns;
      const end = Math.min(endRow * columns, list.length);
      region.style.paddingBlockStart = `${startRow * rowStep}px`;
      region.style.paddingBlockEnd = `${(rowCount - endRow) * rowStep}px`;

      if (start === first && end === last) return;
      // Preserve overlapping cards, including a focused button or a loaded cover.
      const keepStart = Math.max(start, first);
      const keepEnd = Math.min(end, last);
      if (keepStart >= keepEnd) {
        cards.innerHTML = renderRange(start, end);
      } else {
        for (let i = first; i < keepStart; i++) cards.firstElementChild.remove();
        for (let i = last; i > keepEnd; i--) cards.lastElementChild.remove();
        if (start < keepStart) cards.insertAdjacentHTML('afterbegin', renderRange(start, keepStart));
        if (end > keepEnd) cards.insertAdjacentHTML('beforeend', renderRange(keepEnd, end));
      }
      first = start;
      last = end;
      if (!peer) localCardsById = new Map(Array.from(cards.children, card => [card.dataset.itemId, card]));
    }

    function measure(targetScroll = host.scrollTop) {
      if (!host.clientHeight || host.inert) return;
      const style = getComputedStyle(cards);
      columns = view === 'grid' ? style.gridTemplateColumns.split(' ').length : 1;
      rowStep = Math.max(1, cards.firstElementChild.getBoundingClientRect().height + (parseFloat(style.rowGap) || 0));
      update(targetScroll);
    }

    const refresh = () => {
      if (!raf) raf = requestAnimationFrame(() => {
        raf = 0;
        update();
      });
    };
    host.addEventListener('scroll', refresh, { passive: true });
    const observer = new ResizeObserver(() => measure());
    observer.observe(host);
    cards.onkeydown = e => {
      if (e.key !== 'Tab') return;
      const direction = e.shiftKey ? -1 : 1;
      const card = direction < 0 ? cards.firstElementChild : cards.lastElementChild;
      const controls = card.querySelectorAll('button');
      if (e.target !== (direction < 0 ? controls[0] : controls[controls.length - 1])) return;
      const index = direction < 0 ? first - 1 : last;
      if (index < 0 || index >= list.length) return;
      e.preventDefault();
      const top = region.getBoundingClientRect().top - host.getBoundingClientRect().top + host.scrollTop;
      host.scrollTop = top + Math.floor(index / columns) * rowStep;
      update();
      const next = cards.querySelector(`[data-index="${index}"]`).querySelectorAll('button');
      (direction < 0 ? next[next.length - 1] : next[0]).focus({ preventScroll: true });
    };
    if (!peer) localCardsById.set(list[0].id, cards.firstElementChild);
    measure(scrollTop);
    return {
      refresh,
      measure,
      close() {
        cancelAnimationFrame(raf);
        observer.disconnect();
        host.removeEventListener('scroll', refresh);
      }
    };
  }

  function setBatchCardSelected(card, selected) {
    card.dataset.selected = selected;
    card.querySelectorAll('[aria-pressed]').forEach(button => button.setAttribute('aria-pressed', String(selected)));
  }

  function updateBatchToolbar(toolbar, batch, count) {
    toolbar.querySelector('[role="status"]').textContent = `已选 ${batch.ids.size} 项`;
    const all = toolbar.querySelector('[data-shelf-action="batch-all"]');
    all.textContent = count && batch.ids.size === count ? '取消全选' : '全选';
    all.disabled = !count || batch.busy;
    toolbar.querySelectorAll('button:not([data-shelf-action="batch-all"]):not([data-shelf-action="batch-cancel"])')
      .forEach(button => { button.disabled = batch.busy || !batch.ids.size; });
  }

  let demoLoading = false;

  async function loadBundledDemo() {
    if (demoLoading || state.activeRepoKey !== 'local') return;
    demoLoading = true;
    renderBookshelf();
    try {
      const result = await api('/api/preview/demo', { method: 'POST', body: '{}' });
      if (state.tab === 'bookshelf' && state.activeRepoKey === 'local') {
        state.searchQuery = $('#global-search').value = '';
        state.category = 'ALL';
        state.smartShelf = 'all';
        state.folderFilter = result.folder;
        $('#tab-bookshelf').scrollTop = 0;
      }
      await refreshCatalog();
      toast(result.preserved
        ? '未覆盖已修改或同名的样例，可在测试样例文件夹查看'
        : result.added ? '已载入 ' + result.added + ' 个离线样例' : '测试样例已在书库');
    } catch (error) {
      toast('未能载入测试样例：' + error.message);
    } finally {
      demoLoading = false;
      if (state.tab === 'bookshelf') {
        renderBookshelf();
        document.querySelector('[data-shelf-action="load-demo"]')?.focus({ preventScroll: true });
      }
    }
  }

  function renderBookshelf() {
    const host = $('#tab-bookshelf');
    if (host.inert) {
      shelfRenderPending = true;
      return;
    }
    shelfRenderPending = false;
    const scrollTop = restoreScroll ?? host.scrollTop;
    if (!state.remoteLoading || state.remoteCatalog.length) restoreScroll = null;
    shelfWindow?.close();
    shelfWindow = null;
    const peer = getActivePeer();
    const items = peer ? state.remoteCatalog : state.catalog;
    const query = state.searchQuery.trim().toLowerCase();
    const smartShelf = peer ? 'all' : state.smartShelf;
    const unfiltered = !query && state.category === 'ALL' && !state.folderFilter && smartShelf === 'all';
    const focus = host.contains(document.activeElement) ? document.activeElement : null;
    const matched = items.filter(item => {
      const type = normalizeMediaType(item.mediaType);
      const category = type === 'TEXT' || type === 'EPUB' ? 'NOVEL' : type;
      return (state.category === 'ALL' || state.category === category)
        && (!state.folderFilter || folderName(item) === state.folderFilter)
        && (!query || [item.title, folderName(item), type, coverType(item)[0]].some(v => String(v || '').toLowerCase().includes(query)));
    });
    const list = applySmartShelf(matched, smartShelf);
    if (smartShelf !== 'series') list.sort((a, b) => {
      if (state.sortBy === 'name') return (a.title || '').localeCompare(b.title || '', 'zh-CN');
      if (state.sortBy === 'size') return (b.fileSizeBytes || 0) - (a.fileSizeBytes || 0);
      if (state.sortBy === 'progress') return (b.progress || 0) - (a.progress || 0);
      return (b.lastOpenedAt || 0) - (a.lastOpenedAt || 0);
    });
    const batch = state.batch;
    const visibleIds = new Set(list.map(item => item.id));
    for (const id of batch.ids) if (!visibleIds.has(id)) batch.ids.delete(id);
    const batchDisabled = batch.busy || !batch.ids.size ? 'disabled' : '';

    const folders = [...new Set([...(peer ? [] : state.folders), ...items.map(folderName), state.folderFilter])].filter(Boolean);
    const gridView = state.view === 'grid';
    const collection = peer && state.remoteLoading && !state.remoteCatalog.length
      ? '<div class="shelf-loading" role="status"><span class="spinner-dot"></span>正在读取仓库目录…</div>'
      : peer && state.remoteError
      ? shelfEmpty('仓库暂不可用', esc(state.remoteError), 'wifi', `<button class="btn" data-shelf-action="retry">${icon('refresh', 16)} 重新连接</button>`)
      : !list.length
      ? !unfiltered
        ? shelfEmpty('没有匹配的内容', '调整搜索或文件夹筛选，查看其他内容。', 'search', '<button class="btn" data-shelf-action="reset">清除筛选</button>')
        : peer
          ? shelfEmpty('这个仓库还是空的', '设备共享的文件会显示在这里。', 'folder')
          : shelfEmpty('添置你的第一本书', '把文件拖到窗口，或导入 PDF、小说、漫画、视频和其他文档。', 'library', `<button class="btn primary" data-shelf-action="import">${icon('plus', 16)} 导入文件</button>`)
      : gridView
        ? '<div class="shelf-window"><div class="book-grid shelf-mounted"></div></div>'
        : `<div class="book-list">
            <div class="shelf-row list-heading" aria-hidden="true"><span>名称</span><span>文件夹</span><span>格式</span><span>大小</span><span>进度</span><span></span></div>
            <div class="shelf-window"><div class="shelf-mounted"></div></div>
          </div>`;

    host.innerHTML = `
      ${!peer && !batch.active && state.info?.previewDemoAvailable ? `
        <div class="shelf-demo-preview">
          <div><strong>内置离线样例</strong><span>含 48 页高清 PDF 漫画</span></div>
          <button type="button" class="btn sm" data-shelf-action="load-demo" ${demoLoading ? 'disabled' : ''}>${demoLoading ? '载入中…' : '载入测试样例'}</button>
        </div>` : ''}
      <div class="shelf-filter">
        <div class="format-filters" role="group" aria-label="文件格式">
          ${CATEGORIES.map(([key, label]) => `<button type="button" class="format-filter" data-cat="${key}" aria-pressed="${state.category === key}">${label}</button>`).join('')}
        </div>
        <div class="filter-actions">
          <label class="filter-select">${icon('folder', 15)}
            <select id="folder-filter" aria-label="文件夹">
              <option value="">文件夹</option>
              ${folders.map(f => `<option value="${esc(f)}" ${state.folderFilter === f ? 'selected' : ''}>${esc(f)}</option>`).join('')}
            </select>${icon('chevron-down', 13)}
          </label>
          ${peer ? '' : `<label class="filter-select">
            <select id="smart-shelf" aria-label="动态书架">
              ${SMART_SHELVES.map(([key, label]) => `<option value="${key}" ${smartShelf === key ? 'selected' : ''}>${label}</option>`).join('')}
            </select>${icon('chevron-down', 13)}
          </label>`}
          <label class="filter-select">
            <select id="sort-select" aria-label="排序" ${smartShelf === 'series' ? 'disabled' : ''}>
              ${[['recent', '最近阅读'], ['name', '名称'], ['size', '文件大小'], ['progress', '阅读进度']].map(([key, label]) =>
                `<option value="${key}" ${state.sortBy === key ? 'selected' : ''}>${label}</option>`).join('')}
            </select>${icon('chevron-down', 13)}
          </label>

        </div>
      </div>
      ${batch.active ? `<div class="shelf-batch" role="group" aria-label="批量操作">
        <button class="btn sm" data-shelf-action="batch-cancel" ${batch.busy ? 'disabled' : ''}>退出多选</button>
        <span role="status">已选 ${batch.ids.size} 项</span>
        <button class="btn sm" data-shelf-action="batch-all">全选</button>
        ${peer ? `<button class="btn sm primary" data-shelf-action="batch-download" ${batchDisabled}>${icon('download', 15)} 批量下载保存到电脑</button>` : `
          <button class="btn sm" data-shelf-action="batch-folder" ${batchDisabled}>${icon('folder', 15)} 批量移动文件夹</button>
          <button class="btn sm" data-shelf-action="batch-push" ${batchDisabled}>${icon('smartphone', 15)} 批量推送到手机</button>
          <button class="btn sm danger" data-shelf-action="batch-delete" ${batchDisabled}>${icon('trash', 15)} 批量删除</button>`}
      </div>` : ''}
      ${collection}`;
    localCardsById = new Map();
    updateShelfResume();
    shelfWindow = mountShelfWindow(host, list, peer, batch, scrollTop);
    const toolbar = host.querySelector('.shelf-batch');
    if (toolbar) updateBatchToolbar(toolbar, batch, list.length);

    host.onclick = e => {
      const button = e.target.closest('button');
      const card = e.target.closest('[data-index]');
      const item = list[Number(card?.dataset.index)];
      if (batch.active && item) {
        if (batch.busy) return;
        const selected = !batch.ids.delete(item.id);
        if (selected) batch.ids.add(item.id);
        setBatchCardSelected(card, selected);
        updateBatchToolbar(toolbar, batch, list.length);
        return;
      }
      if (!button) return;
      if (button.dataset.cat) {
        state.category = button.dataset.cat;
        host.scrollTop = 0;
        renderBookshelf();
        return;
      }
      if (item) {
        if (button.dataset.itemAction === 'open') openItem(item, null, null, peer);
        if (button.dataset.itemAction === 'more') {
          if (peer) {
            openModal(item.title, `<div class="modal-action-stack">
              <button class="btn" id="remote-preview">${icon('play')} 实时预览</button>
              <button class="btn primary" id="remote-save">${icon('download')} 保存到电脑</button>
            </div>`, m => {
              m.querySelector('#remote-preview').onclick = () => { closeModal(); openItem(item, null, null, peer); };
              m.querySelector('#remote-save').onclick = () => saveRemoteItem(item, peer);
            });
          } else openItemMenuModal(item);
        }
        return;
      }
      switch (button.dataset.shelfAction) {
        case 'batch-cancel': toggleBatch(); break;
        case 'batch-all': {
          const selected = batch.ids.size !== list.length;
          batch.ids = selected ? new Set(visibleIds) : new Set();
          host.querySelectorAll('[data-selected]').forEach(card => setBatchCardSelected(card, selected));
          updateBatchToolbar(toolbar, batch, list.length);
          break;
        }
        case 'batch-folder': openBatchFolder(batch, [...batch.ids]); break;
        case 'batch-push': openPhonePush([...batch.ids], ids => clearBatchItems(batch, ids)); break;
        case 'batch-delete': runShelfBatch(batch, 'delete', [...batch.ids]); break;
        case 'batch-download': runShelfBatch(batch, 'download', [...batch.ids], peer); break;
        case 'history': {
          const { reads } = shelfResume();
          openModal('最近阅读', reads.map((book, i) => `
            <button class="btn recent-book" data-recent="${i}">
              <span class="mini-cover">${coverArt(book, thumbnailUrl(book))}</span>
              <strong>${esc(book.title)}</strong><span>${percent(book.progress)}%</span>
            </button>`).join(''), modal => {
            modal.querySelectorAll('[data-recent]').forEach(btn => {
              btn.onclick = () => { closeModal(); openItem(reads[Number(btn.dataset.recent)]); };
            });
          });
          break;
        }
        case 'resume': {
          const { recent } = shelfResume();
          if (recent) openItem(recent);
          break;
        }
        case 'handoff': {
          const { handoff } = shelfResume();
          if (handoff?.item && handoff.peer) openItem(handoff.item, null, null, handoff.peer);
          break;
        }
        case 'load-demo': void loadBundledDemo(); break;
        case 'import': $('#file-upload-input').click(); break;
        case 'retry': loadActiveRemoteCatalog(peer); break;
        case 'reset':
          state.searchQuery = $('#global-search').value = '';
          state.category = 'ALL';
          state.folderFilter = '';
          state.smartShelf = 'all';
          renderBookshelf();
          $('#global-search').focus();
          break;
      }
    };
    host.querySelector('#folder-filter').onchange = e => { state.folderFilter = e.target.value; host.scrollTop = 0; renderBookshelf(); };
    const smartControl = host.querySelector('#smart-shelf');
    if (smartControl) smartControl.onchange = e => {
      state.smartShelf = e.target.value;
      host.scrollTop = 0;
      renderBookshelf();
    };
    host.querySelector('#sort-select').onchange = e => { state.sortBy = e.target.value; host.scrollTop = 0; renderBookshelf(); };
    if (focus?.id) document.getElementById(focus.id)?.focus({ preventScroll: true });
    if (focus?.dataset.cat) host.querySelector(`[data-cat="${focus.dataset.cat}"]`)?.focus({ preventScroll: true });
    if (focus?.dataset.shelfAction) host.querySelector(`[data-shelf-action="${focus.dataset.shelfAction}"]`)?.focus({ preventScroll: true });
    const focusedItem = focus?.closest('[data-item-id]');
    if (focusedItem && focus.dataset.itemAction) {
      const card = host.querySelector(`[data-item-id="${CSS.escape(focusedItem.dataset.itemId)}"]`);
      card?.querySelector(`[data-item-action="${focus.dataset.itemAction}"]`)?.focus({ preventScroll: true });
    }
    host.scrollTop = scrollTop;
    renderWorkspace();
  }


  function isWindowsHost() {
    return (navigator.platform || '').startsWith('Win') || /\bWindows\b/i.test(navigator.userAgent || '');
  }

  function isComicFolderItem(item, revealedPath = '') {
    if (!item) return false;
    if (item.isDirectory || item.isDir || item.isFolder || item.isComicFolder) return true;
    const mime = String(item.mimeType || '').toLowerCase();
    if (mime === 'inode/directory' || mime === 'application/x-directory') return true;
    const fmt = String(item.format || item.fileType || '').toLowerCase();
    if (fmt === 'folder' || fmt === 'dir') return true;
    if (String(item.mediaType || '').toUpperCase() === 'COMIC_FOLDER') return true;
    if (normalizeMediaType(item.mediaType) !== 'COMIC') return false;
    const ext = String(item.ext ?? item.extension ?? '').trim().toLowerCase();
    if (ext) return !/^\.?(cbz|zip|cbr|rar|7z|cb7|cbt)$/.test(ext);
    const ref = String(revealedPath || item.filePath || item.path || item.relativePath || item.fileName || '').trim();
    if (ref) return ref.endsWith('/') || ref.endsWith('\\') || !/\.(cbz|zip|cbr|rar|7z|cb7|cbt)$/i.test(ref);
    return null;
  }

  async function resolveComicFolderState(item) {
    const known = isComicFolderItem(item);
    if (known !== null) return known;
    try {
      const res = await api(`/api/library/reveal/${encodeURIComponent(item.id)}`, {
        method: 'POST',
        body: JSON.stringify({ open: false })
      });
      const resolved = isComicFolderItem(item, res?.path || '');
      return resolved === null ? true : resolved;
    } catch {
      return true;
    }
  }

  async function recycleLocalFile(item, { confirmText, onSuccess } = {}) {
    const title = item?.title || '该文件';
    if (await resolveComicFolderState(item)) {
      toast('为保护文件夹内其他文件，请到资源管理器操作。');
      return false;
    }
    if (!confirm(confirmText || `将「${title}」移到 Windows 回收站？`)) return false;
    try {
      await api(`/api/file/${encodeURIComponent(item.id)}?recycle=1`, { method: 'DELETE' });
    } catch (err) {
      toast(`移到回收站失败：${err.message}（请核对原文件与回收站，未执行永久删除）`);
      return false;
    }
    if (onSuccess) await onSuccess();
    toast('已移到回收站');
    return true;
  }

  async function openPermanentDeleteModal(item, { onSuccess, onCancel } = {}) {
    if (!item?.id) return;
    if (await resolveComicFolderState(item)) {
      toast('漫画文件夹受保护，禁止永久删除，请到资源管理器操作');
      return;
    }
    const expectedTitle = String(item.title || '').trim();
    if (!expectedTitle) {
      toast('无法获取书名，已取消永久删除');
      return;
    }
    const id = encodeURIComponent(item.id);
    openModal('确认永久删除', `
      <form class="item-field" id="perm-delete-form">
        <p class="muted">此操作将从电脑磁盘彻底删除「<strong>${esc(expectedTitle)}</strong>」，不会进入回收站且无法恢复。</p>
        <label for="perm-delete-input">请输入完整书名以确认永久删除</label>
        <input id="perm-delete-input" class="text-input" autocomplete="off" spellcheck="false" placeholder="${esc(expectedTitle)}" required />
        <div class="detail-toolbar">
          <button type="button" class="btn" id="perm-delete-cancel">取消</button>
          <button type="submit" class="btn danger" id="perm-delete-confirm" disabled>${icon('trash', 16)} 确认永久删除</button>
        </div>
      </form>`, card => {
      const form = card.querySelector('#perm-delete-form');
      const input = card.querySelector('#perm-delete-input');
      const confirmBtn = card.querySelector('#perm-delete-confirm');
      const cancelBtn = card.querySelector('#perm-delete-cancel');
      const syncMatch = () => {
        confirmBtn.disabled = input.value.trim() !== expectedTitle;
      };
      input.addEventListener('input', syncMatch);
      cancelBtn.onclick = () => {
        if (onCancel) onCancel();
        else if (card.isConnected) closeModal();
      };
      form.onsubmit = async e => {
        e.preventDefault();
        if (confirmBtn.disabled || input.value.trim() !== expectedTitle) return;
        confirmBtn.disabled = true;
        cancelBtn.disabled = true;
        try {
          if (await resolveComicFolderState(item)) {
            toast('漫画文件夹受保护，禁止永久删除');
            if (card.isConnected) closeModal();
            return;
          }
          await api(`/api/file/${id}`, { method: 'DELETE' });
          if (card.isConnected) closeModal();
          if (onSuccess) await onSuccess();
          toast('已永久删除文件');
        } catch (err) {
          toast(`永久删除失败：${err.message}`);
          cancelBtn.disabled = false;
          syncMatch();
        }
      };
      input.focus();
    });
  }

  function openItemMenuModal(item) {
    const id = encodeURIComponent(item.id);
    const win = isWindowsHost();
    const comicFolder = isComicFolderItem(item);
    const folders = [...new Set([...state.folders, ...state.catalog.map(folderName)])];
    openModal(item.title, `
      <form class="item-field" id="rename-form">
        <label for="rename-input">文件标题</label>
        <div class="inline-form">
          <input id="rename-input" class="text-input" value="${esc(item.title)}" required />
          <button class="btn primary" id="rename-save">重命名</button>
        </div>
      </form>
      <form class="item-field" id="folder-form">
        <label for="folder-input">归入文件夹</label>
        <div class="inline-form">
          <input id="folder-input" class="text-input" value="${esc(folderName(item))}" list="item-folders" />
          <datalist id="item-folders">${folders.map(f => `<option value="${esc(f)}"></option>`).join('')}</datalist>
          <button class="btn" id="folder-save">移动</button>
        </div>
      </form>
      <div class="item-menu-actions">
        <button class="btn" id="reveal-btn">${icon('external-link', 16)} 在资源管理器中定位</button>
        <button class="btn" id="copy-path-btn">${icon('copy', 16)} 复制文件路径</button>
        <button class="btn" id="push-phone-btn">${icon('smartphone', 16)} 推送到手机</button>
        ${normalizeMediaType(item.mediaType) === 'PDF' ? `<button class="btn" id="menu-compress-btn">${icon('compress', 16)} PDF 高画质压缩</button>` : ''}
        ${win ? `<button class="btn primary" id="recycle-item-btn">${icon('trash', 16)} 移到回收站（推荐）</button>` : ''}
        <button class="btn ${win ? 'sm ' : ''}danger" id="delete-item-btn"${comicFolder === true ? ' disabled' : ''}>${icon('trash', 16)} ${comicFolder === true ? '永久删除（漫画文件夹受保护）' : '永久删除…'}</button>
        ${comicFolder === true ? `<div class="muted" id="comic-folder-protect-note">漫画文件夹受保护，不支持永久删除${win ? '，请到资源管理器操作' : '，请在资源管理器中手动处理'}。</div>` : '<div class="muted" id="comic-folder-protect-note" hidden></div>'}
      </div>`, m => {
      const action = (selector, handler, event = 'click') => {
        m.querySelector(selector).addEventListener(event, async e => {
          e.preventDefault();
          const trigger = event === 'submit' ? e.submitter : e.currentTarget;
          if (trigger?.disabled) return;
          if (trigger) trigger.disabled = true;
          try { await handler(); }
          catch (err) { toast(`操作失败：${err.message}`); }
          finally { if (trigger) trigger.disabled = false; }
        });
      };
      const save = async (url, fields, message) => {
        await api(url, { method: 'POST', body: JSON.stringify(fields) });
        if (m.isConnected) closeModal();
        await refreshCatalog();
        toast(message);
      };
      action('#rename-form', async () => {
        const title = m.querySelector('#rename-input').value.trim();
        if (title) await save(`/api/library/rename/${id}`, { title }, '已重命名');
      }, 'submit');
      action('#folder-form', async () => {
        const folderTag = m.querySelector('#folder-input').value.trim() || '默认书库';
        await save(`/api/library/folder/${id}`, { folderTag }, `已归入「${folderTag}」`);
      }, 'submit');
      action('#reveal-btn', async () => {
        const res = await api(`/api/library/reveal/${id}`, { method: 'POST', body: JSON.stringify({ open: true }) });
        toast(`文件位置：${res.path}`);
      });
      action('#copy-path-btn', async () => {
        const res = await api(`/api/library/reveal/${id}`, { method: 'POST', body: JSON.stringify({ open: false }) });
        try {
          await navigator.clipboard.writeText(res.path || '');
          toast('已复制文件路径');
        } catch {
          if (m.isConnected) openModal('文件路径', `<input class="text-input" aria-label="文件路径" readonly value="${esc(res.path)}" />`, card => {
            card.querySelector('input').select();
          });
        }
      });
      m.querySelector('#menu-compress-btn')?.addEventListener('click', () => openPdfCompressModal(item));
      m.querySelector('#push-phone-btn').onclick = () => openPhonePush([item.id]);
      let protectComicFolder = comicFolder === true;
      const deleteBtn = m.querySelector('#delete-item-btn');
      const protectNote = m.querySelector('#comic-folder-protect-note');
      const applyComicFolderProtection = () => {
        protectComicFolder = true;
        if (deleteBtn) {
          deleteBtn.disabled = true;
          deleteBtn.innerHTML = `${icon('trash', 16)} 永久删除（漫画文件夹受保护）`;
        }
        if (protectNote) {
          protectNote.hidden = false;
          protectNote.textContent = `漫画文件夹受保护，不支持永久删除${win ? '，请到资源管理器操作' : '，请在资源管理器中手动处理'}。`;
        }
      };
      if (comicFolder === null) {
        resolveComicFolderState(item).then(isFolder => {
          if (isFolder && m.isConnected) applyComicFolderProtection();
        });
      }
      if (m.querySelector('#recycle-item-btn')) action('#recycle-item-btn', async () => {
        await recycleLocalFile(item, {
          confirmText: `将「${item.title}」移到 Windows 回收站？`,
          onSuccess: async () => {
            if (m.isConnected) closeModal();
            await refreshCatalog();
          }
        });
      });
      if (deleteBtn) deleteBtn.addEventListener('click', async e => {
        e.preventDefault();
        if (deleteBtn.disabled || protectComicFolder) return;
        deleteBtn.disabled = true;
        try {
          if (await resolveComicFolderState(item)) {
            if (m.isConnected) applyComicFolderProtection();
            toast('漫画文件夹受保护，不支持永久删除');
            return;
          }
          await openPermanentDeleteModal(item, {
            onSuccess: refreshCatalog,
            onCancel: () => openItemMenuModal(item)
          });
        } catch (err) {
          toast(`操作失败：${err.message}`);
        } finally {
          if (deleteBtn.isConnected && !protectComicFolder) deleteBtn.disabled = false;
        }
      });
    });
  }


  // Discovery hub
  const novelPost = (action, body) => api(`/api/novel/${action}`, { method: 'POST', body: JSON.stringify(body) });
  const novelType = type => type === 2 ? '漫画' : '小说';
  let discoverySearch = 0;
  let discoverySources = 0;
  const discoveryViews = new Map();
  const discoveryPicks = {
    0: { id: 'builtin_novel_wikisource_zh', label: '维基文库', titles: ['西游记', '三国演义', '红楼梦', '水浒传'] },
    2: { id: 'builtin_comic_peppercarrot_cn', label: '全彩中文漫画', titles: ['小辣椒与胡萝卜'] }
  };

  function readingProgress(read) {
    if (!read?.lastChapterUrl) return '';
    const offset = read.sourceType === 2 ? `第 ${read.lastOffset + 1} 页` : `章内 ${Math.round(read.lastOffset * 100)}%`;
    return `${read.lastChapterTitle || '上次阅读'} · ${offset}`;
  }

  function segments(options, selected, label) {
    return `<div class="discovery-segments" role="group" aria-label="${esc(label)}">
      ${options.map(([value, title]) => `<button type="button" data-value="${value}" aria-pressed="${value === selected}">${esc(title)}</button>`).join('')}
    </div>`;
  }

  function setNovelSources(sources) {
    discoverySources++;
    const stateNovel = state.novel;
    stateNovel.sources = sources;
    const enabled = new Set(sources.filter(s => s.enabled !== false).map(s => s.id));
    for (const view of [stateNovel, ...discoveryViews.values()]) {
      view.results = view.results.filter(r => enabled.has(r.sourceId));
      if (!enabled.has(view.sourceId)) view.sourceId = '';
      if (!enabled.has(view.filter)) view.filter = '';
      if (view.detail && !enabled.has(view.detail.book.sourceId)) {
        view.detail = null;
        view.showDetail = false;
      }
    }
    renderNovelTab();
  }

  async function loadNovelTab() {
    const request = ++discoverySources;
    try {
      const data = await api('/api/novel/sources');
      if (request === discoverySources) setNovelSources(data.sources || []);
    } catch (err) {
      if (state.tab === 'novel') toast(`加载书源失败：${err.message}`);
    }
  }

  const MANGA_LANGUAGES = [['auto', '自动'], ['zh', '简中'], ['zh-hk', '繁中'], ['en', 'EN'], ['ja', '日文']];
  const MANGA_QUALITIES = [['data-saver', '省流'], ['data', '原图']];
  const readingKey = book => `${book.sourceId}|${book.bookUrl || book.url}`;
  const isMangaDex = book => book.sourceId === 'builtin_comic_mangadex' || book.bookUrl?.startsWith('https://api.mangadex.org/manga/');
  const mangaLanguageKey = book => `myreader.mangaLanguage.${readingKey(book)}`;
  const MANGA_QUALITY_KEY = 'myreader.mangaQuality';
  let onlineReadQueue = Promise.resolve();
  let onlineReadRevision = 0;

  function readLocal(key) {
    try { return localStorage.getItem(key); } catch { return null; }
  }

  function writeLocal(key, value) {
    try { localStorage.setItem(key, value); } catch {}
  }

  function mangaOption(field, label, options, value) {
    return `<label class="manga-option">${label}<select class="text-input" data-manga-${field} aria-label="${label}">
      ${options.map(([key, name]) => `<option value="${key}" ${key === value ? 'selected' : ''}>${name}</option>`).join('')}
    </select></label>`;
  }

  function mangaOptions(detail) {
    return `<div class="manga-options">
      ${mangaOption('lang', '语言', MANGA_LANGUAGES, detail.lang)}
      ${mangaOption('quality', '画质', MANGA_QUALITIES, detail.quality)}
    </div>`;
  }

  function queueOnlineRead(run) {
    onlineReadRevision++;
    const request = onlineReadQueue.then(run);
    onlineReadQueue = request.catch(() => {});
    return request;
  }

  async function loadOnlineReads() {
    const revision = onlineReadRevision;
    try {
      await onlineReadQueue;
      const { items } = await api('/api/novel/reading-list');
      if (revision !== onlineReadRevision) return;
      state.novel.reads = items;
      if (state.tab === 'novel' && !$('#online-reader').open) renderNovelTab();
      else if (state.tab === 'bookshelf') updateShelfResume();
    } catch (err) {
      if (state.tab === 'novel') toast(`加载追更书架失败：${err.message}`);
    }
  }

  function saveOnlineRead(detail, patch) {
    const { book, info } = detail;
    const body = { sourceId: book.sourceId, bookUrl: book.bookUrl || book.url, sourceName: book.sourceName || '',
      sourceType: book.sourceType, title: book.title, author: book.author || '',
      coverUrl: info?.coverUrl || book.coverUrl || '', ...patch };
    return queueOnlineRead(async () => {
      const item = await api('/api/novel/reading-list', { method: 'POST', body: JSON.stringify(body), keepalive: true });
      state.novel.reads = [item, ...state.novel.reads.filter(read => read.key !== item.key)]
        .sort((a, b) => Number(b.isFavorite) - Number(a.isFavorite) || b.updatedAt - a.updatedAt);
      if (state.tab === 'novel' && !$('#online-reader').open && !document.hidden) renderNovelTab();
      else if (state.tab === 'bookshelf') updateShelfResume();
      return item;
    });
  }

  async function runSubscription(button, book, action, lang) {
    button.disabled = true;
    try {
      await novelPost(`subscriptions/${action}`, { key: readingKey(book), lang });
      toast(action === 'check' ? '追更检查已加入队列' : '章节缓存任务已加入队列');
      await pollTasks();
    } catch (err) {
      toast(err.message);
    } finally {
      button.disabled = false;
    }
  }

  const offlineSnapshot = (book, history = null) => api('/api/novel/offline?' + new URLSearchParams(
    history == null ? { key: book.key } : { key: book.key, history }));

  function openPreparedReader(book, plan) {
    if (!plan?.chapters?.length) return false;
    openOnlineReader({ book, chapters: plan.chapters, offline: true, totalChapters: plan.total }, 0, plan.lastOffset);
    return true;
  }

  let onlineOpening = 0;

  async function openSavedRead(read, anchor = null) {
    const pending = ++onlineOpening;
    const request = anchor ? { ...read, ...anchor } : read;
    if (!request.lastChapterUrl) return openDiscoveryBook(read, request);
    try {
      const { plan } = await offlineSnapshot(read, anchor?.savedAt);
      if (pending !== onlineOpening || state.tab !== 'novel') return;
      if (plan?.chapters?.[0]?.url === request.lastChapterUrl && openPreparedReader(read, plan)) return;
    } catch { /* Without a usable local cache, use the normal online opening path. */ }
    if (pending === onlineOpening && state.tab === 'novel') openDiscoveryBook(read, request);
  }

  function openOnlinePositionHistory(read) {
    openModal('阅读位置历史', '<div data-online-anchors role="status">正在读取本机历史…</div>', async modal => {
      const list = modal.querySelector('[data-online-anchors]');
      try {
        const { anchors } = await api('/api/novel/reading-history?' + new URLSearchParams({ key: read.key }));
        if (!modal.isConnected) return;
        if (!anchors.length) {
          list.textContent = '还没有跳转前的位置';
          return;
        }
        list.className = 'list-table';
        list.replaceChildren(...anchors.map(anchor => {
          const button = document.createElement('button');
          button.className = 'btn list-row';
          button.textContent = anchor.lastChapterTitle || `第 ${anchor.lastChapterIndex + 1} 章`;
          button.onclick = () => { closeModal(); openSavedRead(read, anchor); };
          return button;
        }));
      } catch (err) {
        if (modal.isConnected) list.textContent = err.message;
      }
    });
  }

  function openOfflineChapters(book) {
    openModal('离线章节', `
      <p class="muted">${esc(book.title)} · ${esc(book.sourceName || '本机缓存')}</p>
      <p data-offline-plan class="muted" role="status"></p>
      <div data-offline-controls class="discovery-modal-actions"></div>
      <input class="text-input" type="search" placeholder="筛选已下载章节" aria-label="筛选已下载章节" />
      <div class="list-table" data-offline-items aria-live="polite">正在检查本机文件…</div>`, async modal => {
      const list = modal.querySelector('[data-offline-items]');
      const input = modal.querySelector('input');
      try {
        const { items, plan } = await offlineSnapshot(book);
        if (!modal.isConnected) return;
        const message = modal.querySelector('[data-offline-plan]');
        const controls = modal.querySelector('[data-offline-controls]');
        const unit = book.sourceType === 2 ? '话' : '章';
        if (plan) {
          if (plan.through < plan.start) message.textContent = `第 ${plan.start + 1} ${unit} 尚不能离线读`;
          else if (plan.firstGap == null) message.textContent = '从当前位置可离线读到目录末尾';
          else message.textContent = `可离线读至第 ${plan.through + 1} ${unit} · 第 ${plan.firstGap + 1} ${unit} 未缓存`;
          const addAction = (label, onClick) => {
            const button = document.createElement('button');
            button.className = 'btn sm';
            button.textContent = label;
            button.onclick = () => onClick(button);
            controls.append(button);
          };
          if (plan.missing > 0 && plan.maxPrepareMiB > 0) {
            message.textContent += ' · 本次最多 ' + plan.maxPrepareMiB + ' MiB';
          }
          if (plan.chapters.length) addAction('离线续读', () => { closeModal(); openPreparedReader(book, plan); });
          if (plan.missing > 0) addAction(`只补缺失 ${plan.missing} ${unit}`, button => {
            runSubscription(button, book, 'prepare');
          });
        } else {
          message.textContent = '没有可核对的续读目录，仍可打开下方已下载的章节';
        }
        const render = () => {
          const query = input.value.trim().toLowerCase();
          const visible = items.filter(item => item.title.toLowerCase().includes(query));
          list.replaceChildren();
          if (!visible.length) list.textContent = items.length ? '没有匹配的章节' : '还没有本机章节。联网后可在追更书架点下载按钮。';
          for (const item of visible) {
            const button = document.createElement('button');
            button.className = 'btn list-row';
            button.textContent = item.title;
            button.onclick = () => { closeModal(); openItem(item); };
            list.appendChild(button);
          }
        };
        input.oninput = render;
        render();
      } catch {
        list.textContent = '无法加载已下载章节，请刷新本机书库';
      }
    });
  }

  function renderOnlineReads(reads, expanded, updateCount) {
    return `<details class="online-reads" ${expanded ? 'open' : ''}>
      <summary><strong>追更书架 / 最近在看</strong><span class="muted">${reads.length} 本</span></summary>
      <button type="button" class="source-chip" data-action="tracking-updates"
        aria-pressed="${Boolean(state.novel.trackingUpdatesOnly)}">只看有更新 · ${updateCount}</button>
      ${reads.length ? `<div class="online-reads-strip">${reads.map((book, index) => `
        <article class="online-reads-card">
          ${discoveryCover({ ...book, referer: book.bookUrl })}
          <div class="online-reads-copy">
            <strong title="${esc(book.title)}">${esc(book.title)}</strong>
            <small class="muted">${esc(book.sourceName || '直连站点')}</small>
            <small class="muted" title="${esc(readingProgress(book))}">${esc(readingProgress(book) || '尚未开始阅读')}</small>
            ${book.isFavorite ? `<span class="online-favorite-badge">${icon('star', 12)} 已追更${book.checkedAt && !book.checkError ? ` · ${book.uncachedChapters} 章未缓存` : ''}</span>` : ''}
            ${book.isFavorite && book.checkError ? `<small class="muted" title="${esc(book.checkError)}">检查失败</small>` : ''}
          </div>
          ${book.isFavorite ? `<button class="btn sm" data-read-index="${index}" data-read-action="offline" aria-label="查看离线章节">离线</button>` : ''}
          <button class="btn sm" data-read-index="${index}" data-read-action="resume">${book.lastChapterUrl ? '继续阅读' : '查看目录'}</button>
          ${book.lastChapterUrl ? `<button class="btn sm" data-read-index="${index}" data-read-action="positions">位置历史</button>` : ''}
          ${book.isFavorite ? `<button class="btn icon-btn" data-read-index="${index}" data-read-action="check"
            title="检查更新" aria-label="检查更新">${icon('refresh', 14)}</button>
          <button class="btn icon-btn" data-read-index="${index}" data-read-action="cache"
            title="缓存未下载章节" aria-label="缓存未下载章节">${icon('download', 14)}</button>` : ''}
          <button class="btn icon-btn online-remove-read" data-read-index="${index}" data-read-action="remove" aria-label="移除 ${esc(book.title)}">${icon('x', 14)}</button>
        </article>`).join('')}</div>` : '<p class="muted">追更作品和阅读过的章节会显示在这里。</p>'}
    </details>`;
  }

  function novelImageUrl(url, referer, sourceId) {
    const query = new URLSearchParams({ url });
    if (referer) query.set('referer', referer);
    if (sourceId) query.set('sourceId', sourceId);
    return `/api/novel/image-proxy?${query}`;
  }

  function discoveryCover(book) {
    const hidden = !coverPreferenceReady || state.settings.hideCovers;
    const image = !hidden && book.coverUrl ? `<img src="${esc(novelImageUrl(book.coverUrl, book.referer, book.sourceId))}"
      alt="" loading="lazy" decoding="async">` : '';
    return `<span class="discovery-cover ${book.sourceType === 2 ? 'comic-cover' : ''} ${hidden ? 'cover-hidden' : ''}" aria-hidden="true">
      ${icon(book.sourceType === 2 ? 'images' : 'book', 24)}${image}</span>`;
  }

  function discoveryAttribution(book) {
    return `<span class="source-chip discovery-attribution">来源：${esc(book.sourceName)} · ${novelType(book.sourceType)}</span>`;
  }

  function renderDiscoveryDetail(detail) {
    if (!detail) return '';
    const { book, chapters, loading, error, info } = detail;
    const cover = info?.coverUrl ? { ...book, coverUrl: info.coverUrl, referer: info.referer } : book;
    const intro = info?.intro || book.intro;
    const read = state.novel.reads.find(item => item.key === readingKey(book));
    const following = read?.isFavorite;
    const current = chapters.findIndex(entry => entry.url === read?.lastChapterUrl);
    const unit = book.sourceType === 2 ? '话' : '章';
    return `<button class="btn discovery-back" data-action="back">${icon('chevron-right', 16)} 返回结果</button>
      <div class="discovery-editorial">
        ${discoveryCover(cover)}
        <div class="discovery-book-copy">
          ${discoveryAttribution(book)}
          <h2>${esc(book.title)}</h2>
          ${book.author ? `<p class="discovery-author">${esc(book.author)}</p>` : ''}
          ${intro ? `<p class="discovery-intro">${esc(intro)}</p>` : ''}
          ${read?.lastChapterUrl ? `<small class="muted">上次读到 ${esc(readingProgress(read))}</small>` : ''}
          <div class="discovery-book-actions">
            <button class="btn primary" data-action="start" ${chapters.length ? '' : 'disabled'}>
              ${icon('book', 16)} ${current >= 0 ? '继续阅读' : '开始阅读'}
            </button>
            <button class="btn" data-action="favorite" aria-pressed="${!!following}">${icon('star', 16)} ${following ? '已追更' : '加入追更'}</button>
            ${following ? `<button class="btn" data-action="cache-subscription">${icon('download', 16)} 缓存未下载章节</button>` : ''}
            <button class="btn" data-action="save" ${chapters.length ? '' : 'disabled'}>
              ${icon('download', 16)} 下载 ${book.sourceType === 2 ? 'CBZ' : 'TXT'} 到书库
            </button>
          </div>
          ${isMangaDex(book) ? mangaOptions(detail) : ''}
        </div>
      </div>
      <div class="discovery-chapters">
        <div class="discovery-directory">
          <h3>章节目录 ${chapters.length ? `<span>${chapters.length} ${unit}</span>` : ''}</h3>
          ${chapters.length > 1 ? `<input class="text-input" type="search" data-find-chapter value="${esc(detail.find || '')}" placeholder="序号或章节名" aria-label="筛选章节">
            <button class="btn sm" data-action="reverse">${detail.reverse ? '倒序' : '正序'}</button>` : ''}
        </div>
        ${loading ? '<p class="shelf-loading" role="status"><span class="spinner-dot"></span>正在加载目录…</p>'
          : error ? `<div class="discovery-empty"><p role="alert">${esc(error)}</p>
            <button class="btn" data-action="retry">${icon('refresh', 16)} 重试</button></div>`
          : chapters.length ? `<div class="discovery-chapter-grid">${chapters.map((chapter, i) => `
            <button class="btn discovery-chapter" data-chapter="${i}" ${i === current ? 'aria-current="true"' : ''} title="${esc(chapter.title)}">${esc(chapter.title)}</button>`).join('')}</div>
            <p hidden data-no-chapter class="muted">没有匹配章节，请换个序号或章节名。</p>`
          : '<p class="muted">这个书源没有返回可阅读的章节。 <button class="btn sm" data-action="retry">重新加载</button></p>'}
      </div>`;
  }

  function discoveryShelf(type, pick) {
    const comic = type === 2;
    const titles = comic ? [pick.titles[0], '飞行魔药', '彩虹魔药', '秘方'] : pick.titles;
    const captions = comic ? ['全话目录', '第 1 话', '第 2 话', '第 3 话'] : ['吴承恩', '罗贯中', '曹雪芹', '施耐庵'];
    return `<div class="discovery-shelf ${comic ? 'episodes' : ''}">
      <div class="discovery-shelf-label"><strong>${comic ? '小辣椒与胡萝卜' : '四大名著'}</strong>
        <span>${comic ? 'David Revoy · 中文全彩' : '维基文库 · 中文原文'}</span></div>
      <div class="discovery-picks">${titles.map((title, index) => `
        <button type="button" data-direct data-keyword="${esc(title)}" aria-label="打开${esc(title)}">
          <span class="discovery-jacket" aria-hidden="true">${comic ? icon(index ? 'images' : 'book', 32) : esc(title)}</span>
          <span class="discovery-pick-label"><strong>${esc(title)}</strong><small>${captions[index]}</small></span>
          ${icon('chevron-right', 16)}
        </button>`).join('')}</div>
    </div>`;
  }

  function renderNovelTab(restore = null) {
    const host = $('#tab-novel');
    const ns = state.novel;
    const sources = ns.sources.filter(s => (s.sourceType ?? 0) === ns.type && s.enabled !== false);
    const resultSources = new Map(ns.results.map(r => [r.sourceId, r.sourceName]));
    const shown = ns.filter ? ns.results.filter(r => r.sourceId === ns.filter) : ns.results;
    const tracking = ns.reads.filter(read => read.sourceType === ns.type);
    const recentUpdates = tracking.filter(read => read.isFavorite && !read.checkError && read.recentUpdates > 0);
    const reads = ns.trackingUpdatesOnly ? recentUpdates : tracking;
    const oldStrip = host.querySelector('.online-reads-strip');
    const readsScroll = restore?.readsScroll ?? oldStrip?.scrollLeft ?? 0;
    const expanded = ns.readsExpanded.has(ns.type);
    const resultScroll = restore?.resultScroll ?? host.querySelector('.discovery-results')?.scrollTop ?? 0;
    const detailScroll = restore?.detailScroll ?? host.querySelector('.discovery-detail')?.scrollTop ?? 0;
    const pick = discoveryPicks[ns.type];
    const hasPick = sources.some(s => s.id === pick.id);
    const progress = new Map(reads.map(read => [read.key, readingProgress(read)]));
    const queryFocused = document.activeElement?.id === 'novel-query';
    const focusedKeyword = host.contains(document.activeElement) && document.activeElement.dataset.keyword;
    const keywords = ns.type === 2
      ? ['一拳超人', '孤独摇滚', '四叶妹妹', '辉夜大小姐']
      : ['剑来', '雪中悍刀行', '异世界', '穿书'];
    host.innerHTML = `<div class="discovery-shell">
      <div class="discovery-toolbar">
        ${segments([[0, '小说'], [2, '漫画']], ns.type, '发现类型')}
        <form class="novel-search-form">
          ${icon('search', 20)}
          <input id="novel-query" type="search" aria-label="书名或作者" value="${esc(ns.query)}"
            placeholder="搜索${novelType(ns.type)}书名或作者" autocomplete="off" required>
          <button type="submit" class="btn primary" ${sources.length ? '' : 'disabled'}>搜索</button>
        </form>
        <div class="discovery-actions">
          <button class="btn" data-action="import">${icon('plus', 16)} 导入 Legado 书源</button>
          <button class="btn" data-action="sources">${icon('sliders', 16)} 书源仓库 (${ns.sources.length})</button>
        </div>
        <div class="discovery-keywords" role="group" aria-label="推荐搜索词">
          ${sources.length ? `<span>全源搜索</span>${keywords.map(word => `<button type="button" class="source-chip" data-keyword="${esc(word)}">${esc(word)}</button>`).join('')}` : ''}
        </div>
      </div>
      ${tracking.length ? renderOnlineReads(reads, expanded, recentUpdates.length) : ''}
      <div class="discovery-panes ${ns.showDetail ? 'show-detail' : ''} ${!shown.length ? 'no-results' : ''}">
        <section class="discovery-master" aria-labelledby="discovery-results-title">
          <div class="discovery-master-head">
            <h2 id="discovery-results-title">${ns.searched || ns.searching ? '搜索结果' : '搜索范围'} <span>${ns.searched ? shown.length + ' 本' : sources.length + ' 个已启用源'}</span></h2>
            ${sources.length ? `<select class="text-input discovery-source-select" aria-label="搜索书源">
              <option value="">所有已启用书源</option>
              ${sources.map(s => `<option value="${esc(s.id)}" ${ns.sourceId === s.id ? 'selected' : ''}>${esc(s.name)}</option>`).join('')}
            </select>` : ''}
            ${resultSources.size > 1 ? `<div class="discovery-filter-chips" role="group" aria-label="筛选搜索结果">
              <button class="source-chip" data-filter="" aria-pressed="${!ns.filter}">全部</button>
              ${[...resultSources].map(([id, name]) => `<button class="source-chip" data-filter="${esc(id)}"
                aria-pressed="${ns.filter === id}">${esc(name)}</button>`).join('')}
            </div>` : ''}
          </div>
          <div class="discovery-results" aria-busy="${ns.searching}">
            ${ns.searching ? '<p class="shelf-loading" role="status"><span class="spinner-dot"></span>正在搜索书源…</p>'
              : ns.error ? `<div class="discovery-empty" role="alert">${esc(ns.error)}<button class="btn" data-action="search-again">重试</button></div>`
              : shown.length ? shown.map((book, i) => `<button class="discovery-result" data-result="${i}" aria-pressed="${!!ns.detail && readingKey(ns.detail.book) === readingKey(book)}">
                  ${discoveryCover(book)}
                  <span class="discovery-result-copy">
                    <strong>${esc(book.title)}</strong>
                    ${progress.get(readingKey(book)) ? `<small class="online-favorite-badge">读到 ${esc(progress.get(readingKey(book)))}</small>` : ''}
                    ${book.author ? `<span class="discovery-author">${esc(book.author)}</span>` : ''}
                    ${book.intro ? `<span class="discovery-result-intro">${esc(book.intro)}</span>` : ''}
                    ${discoveryAttribution(book)}
                  </span>
                  ${icon('chevron-right', 16)}
                </button>`).join('')
              : !ns.searched && hasPick ? discoveryShelf(ns.type, pick)
              : `<div class="discovery-empty">${icon(sources.length ? 'search' : 'book', 25)}
                <strong>${ns.searched ? '未找到匹配结果' : sources.length ? `搜索${novelType(ns.type)}` : `暂无已启用的${novelType(ns.type)}源`}</strong>
                <p>${ns.searched ? '书源可能暂时无响应，请换个关键词或在书源仓库诊断。'
                  : sources.length ? '可输入书名、作者，或点击上方关键词搜索。' : '导入 Legado 书源，或在书源仓库启用已有书源。'}</p>
                ${ns.searched ? `<button class="btn" data-action="search-again">${ns.sourceId ? '搜索全部书源' : '重新搜索'}</button>` : ''}
                ${!sources.length ? '<button class="btn" data-action="sources">管理书源</button>' : ''}
              </div>`}
          </div>
        </section>
        <section class="discovery-detail" aria-label="作品详情">${renderDiscoveryDetail(ns.detail)}</section>
      </div>
    </div>`;
    const chapterSearch = host.querySelector('[data-find-chapter]');
    if (chapterSearch) {
      const grid = host.querySelector('.discovery-chapter-grid');
      if (ns.detail.reverse) grid.replaceChildren(...Array.from(grid.children).reverse());
      chapterSearch.oninput = () => {
        ns.detail.find = chapterSearch.value;
        const key = chapterSearch.value.trim().toLowerCase();
        let matches = 0;
        for (const button of grid.children) {
          button.hidden = !button.title.toLowerCase().includes(key) && Number(button.dataset.chapter) + 1 !== Number(key);
          if (!button.hidden) matches++;
        }
        host.querySelector('[data-no-chapter]').hidden = matches > 0;
      };
      if (chapterSearch.value) chapterSearch.oninput();
    }
    host.querySelector('.discovery-results').scrollTop = resultScroll;
    host.querySelector('.discovery-detail').scrollTop = detailScroll;
    const strip = host.querySelector('.online-reads-strip');
    if (strip) strip.scrollLeft = readsScroll;
    const readsToggle = host.querySelector('.online-reads');
    const type = ns.type;
    if (readsToggle) readsToggle.ontoggle = () => {
      if (!readsToggle.isConnected) return;
      if (readsToggle.open) ns.readsExpanded.add(type);
      else ns.readsExpanded.delete(type);
    };
    const input = host.querySelector('#novel-query');
    if (queryFocused) input.focus({ preventScroll: true });
    if (focusedKeyword) {
      host.querySelector(`[data-keyword="${CSS.escape(focusedKeyword)}"]`)?.focus({ preventScroll: true });
    }
    input.oninput = () => { ns.query = input.value; };
    host.querySelector('form').onsubmit = e => { e.preventDefault(); searchNovel(input.value); };
    const selector = host.querySelector('.discovery-source-select');
    if (selector) selector.onchange = () => {
      ns.sourceId = selector.value;
      if (ns.query.trim()) searchNovel(ns.query);
    };
    host.querySelectorAll('.discovery-cover img').forEach(img => {
      img.onerror = () => { img.hidden = true; };
      if (img.complete && !img.naturalWidth) img.hidden = true;
    });
    const language = host.querySelector('[data-manga-lang]');
    if (language) language.onchange = () => {
      writeLocal(mangaLanguageKey(ns.detail.book), language.value);
      openDiscoveryBook(ns.detail.book, null, language.value);
    };
    const quality = host.querySelector('[data-manga-quality]');
    if (quality) quality.onchange = () => {
      ns.detail.quality = quality.value;
      writeLocal(MANGA_QUALITY_KEY, quality.value);
    };
    host.onclick = e => {
      const button = e.target.closest('button');
      if (!button) return;
      if (button.dataset.action === 'tracking-updates') {
        ns.trackingUpdatesOnly = !ns.trackingUpdatesOnly;
        renderNovelTab();
        return;
      }
      if (button.dataset.readAction) {
        const read = reads[Number(button.dataset.readIndex)];
        const action = button.dataset.readAction;
        if (action === 'offline') openOfflineChapters(read);
        else if (action === 'resume') openSavedRead(read);
        else if (action === 'positions') openOnlinePositionHistory(read);
        else if (action === 'check' || action === 'cache') runSubscription(button, read, action);
        else {
          button.disabled = true;
          queueOnlineRead(async () => {
            await api(`/api/novel/reading-list?key=${encodeURIComponent(read.key)}`, { method: 'DELETE' });
            ns.reads = ns.reads.filter(item => item.key !== read.key);
            renderNovelTab();
          }).catch(err => { button.disabled = false; toast(err.message); });
        }
      } else if (button.dataset.value !== undefined) {
        const type = Number(button.dataset.value);
        if (type === ns.type) return;
        discoverySearch++;
        discoveryViews.set(ns.type, {
          query: ns.query, sourceId: ns.sourceId, filter: ns.filter, results: ns.results, searched: ns.searched,
          error: ns.error, detail: ns.detail?.loading ? null : ns.detail, showDetail: ns.showDetail && !ns.detail?.loading,
          resultScroll: host.querySelector('.discovery-results').scrollTop,
          detailScroll: host.querySelector('.discovery-detail').scrollTop, readsScroll: strip?.scrollLeft || 0
        });
        const view = discoveryViews.get(type) || { sourceId: '', filter: '', query: '', results: [], detail: null,
          showDetail: false, searched: false, error: '', resultScroll: 0, detailScroll: 0, readsScroll: 0 };
        discoveryViews.delete(type);
        Object.assign(ns, view, { type, searching: false });
        renderNovelTab(view);
        host.querySelector('.discovery-segments [aria-pressed="true"]').focus();
      } else if (button.dataset.keyword !== undefined) {
        const direct = button.hasAttribute('data-direct');
        ns.sourceId = '';
        searchNovel(button.dataset.keyword, direct);
      } else if (button.dataset.filter !== undefined) {
        ns.filter = button.dataset.filter;
        if (ns.filter && ns.detail?.book.sourceId !== ns.filter) {
          ns.detail = null;
          ns.showDetail = false;
        }
        renderNovelTab();
        host.querySelector('.discovery-filter-chips [aria-pressed="true"]')?.focus({ preventScroll: true });
      } else if (button.dataset.result !== undefined) {
        openDiscoveryBook(shown[Number(button.dataset.result)]);
      } else if (button.dataset.chapter !== undefined) {
        const index = Number(button.dataset.chapter);
        const read = reads.find(item => item.key === readingKey(ns.detail.book));
        openOnlineReader(ns.detail, index, read?.lastChapterUrl === ns.detail.chapters[index].url ? read.lastOffset : 0);
      } else {
        const action = button.dataset.action;
        if (action === 'import') openLegadoImporter();
        if (action === 'sources') openNovelSourcesModal();
        if (action === 'save') openDiscoverySave(ns.detail);
        if (action === 'start') {
          const read = reads.find(item => item.key === readingKey(ns.detail.book));
          const index = ns.detail.chapters.findIndex(entry => entry.url === read?.lastChapterUrl);
          openOnlineReader(ns.detail, Math.max(0, index), index < 0 ? 0 : read.lastOffset);
        }
        if (action === 'reverse') {
          ns.detail.reverse = !ns.detail.reverse;
          renderNovelTab();
          host.querySelector('[data-action="reverse"]').focus({ preventScroll: true });
        }
        if (action === 'search-again') {
          if (!ns.error) ns.sourceId = '';
          searchNovel(ns.query);
        }
        if (action === 'cache-subscription') runSubscription(button, ns.detail.book, 'cache', ns.detail.lang);
        if (action === 'favorite') {
          button.disabled = true;
          saveOnlineRead(ns.detail, { isFavorite: button.getAttribute('aria-pressed') !== 'true', lang: ns.detail.lang })
            .then(() => host.querySelector('[data-action="favorite"]')?.focus({ preventScroll: true }))
            .catch(err => { button.disabled = false; toast(err.message); });
        }
        if (action === 'retry') openDiscoveryBook(ns.detail.book, ns.detail.resume, ns.detail.lang);
        if (action === 'back') navigateBack();
      }
    };
  }

  async function searchNovel(value, direct = false) {
    const ns = state.novel;
    const query = value.trim();
    if (!query) return;
    const request = ++discoverySearch;
    const sourceId = direct ? discoveryPicks[ns.type].id : ns.sourceId;
    let match;
    Object.assign(ns, { query, searching: true, searched: false, error: '', results: [], filter: '', detail: null, showDetail: false });
    renderNovelTab();
    try {
      const response = await novelPost('search', { query, sourceType: ns.type, sourceId: sourceId || undefined });
      if (request !== discoverySearch) return;
      const enabled = new Set(ns.sources.filter(s => s.enabled !== false).map(s => s.id));
      ns.results = (response.results || []).filter(result => enabled.has(result.sourceId));
      ns.searched = true;
      if (direct && state.tab === 'novel' && !ns.detail && ns.query === query) {
        match = ns.results.find(book => book.title === query) || (ns.results.length === 1 && ns.results[0]);
      }
    } catch (err) {
      if (request === discoverySearch) ns.error = err.message;
    } finally {
      if (request === discoverySearch) {
        ns.searching = false;
        if (match) openDiscoveryBook(match);
        else renderNovelTab();
      }
    }
  }

  function onlineCatalog(book, lang, signal) {
    return api('/api/novel/chapters', { method: 'POST', signal,
      body: JSON.stringify({ bookUrl: book.bookUrl || book.url, sourceId: book.sourceId, lang }) });
  }

  async function openDiscoveryBook(book, resume = null, lang = readLocal(mangaLanguageKey(book))) {
    const ns = state.novel;
    const savedQuality = readLocal(MANGA_QUALITY_KEY);
    const detail = { book, resume, chapters: [], loading: true, error: '', info: null,
      lang: MANGA_LANGUAGES.some(([key]) => key === lang) ? lang : 'auto',
      quality: savedQuality === 'data' ? 'data' : 'data-saver' };
    function focusSelection() {
      const back = $('.discovery-back');
      if (back?.getClientRects().length) back.focus({ preventScroll: true });
      else $('.discovery-result[aria-pressed="true"]')?.focus({ preventScroll: true });
    }
    ns.detail = detail;
    ns.showDetail = true;
    renderNovelTab();
    $('.discovery-detail').scrollTop = 0;
    focusSelection();
    try {
      detail.info = await onlineCatalog(book, detail.lang);
      detail.chapters = detail.info.chapters || [];
    } catch (err) {
      detail.error = `获取目录失败：${err.message}`;
    } finally {
      detail.loading = false;
      if (ns.detail === detail && state.tab === 'novel') {
        const restore = document.activeElement?.closest('.discovery-panes');
        renderNovelTab();
        if (restore && ns.showDetail) focusSelection();
      }
    }
    if (ns.detail !== detail || !ns.showDetail || state.tab !== 'novel' || !resume?.lastChapterUrl) return;
    let chapter = detail.chapters.findIndex(chapter => chapter.url === resume.lastChapterUrl);
    let readerDetail = detail;
    if (chapter === -1) {
      // A different language or a feed limit can omit the saved release. Read it by its original URL.
      const chapters = [...detail.chapters];
      const savedIndex = Number.isInteger(resume.lastChapterIndex) ? resume.lastChapterIndex : 0;
      chapter = Math.max(0, Math.min(chapters.length, savedIndex));
      chapters.splice(chapter, 0, { url: resume.lastChapterUrl, title: resume.lastChapterTitle || '上次阅读' });
      readerDetail = { ...detail, chapters };
    }
    openOnlineReader(readerDetail, chapter, resume.lastOffset);
  }

  // Discovery dialogs
  function openLegadoImporter() {
    const tabs = [['url', '网络链接导入'], ['json', '粘贴 JSON 导入'], ['file', '本地 .json 文件导入']];
    openModal('导入 Legado 书源', `${segments(tabs, 'url', '导入方式')}
      <form class="discovery-form">
        <label data-import-panel="url">Legado JSON 链接
          <input class="text-input" name="url" type="url" placeholder="https://…/sources/yck-novel.json" autocomplete="off">
        </label>
        <label data-import-panel="json" hidden>Legado JSON
          <textarea class="text-input" name="json" rows="8" spellcheck="false" placeholder='[{"bookSourceName": "…"}]'></textarea>
        </label>
        <label data-import-panel="file" hidden>选择书源文件
          <input class="text-input" name="file" type="file" accept=".json,application/json">
        </label>
        <p class="muted">支持 Legado 3.0 小说和漫画源，单次最多 15 MB。</p>
        <p class="discovery-form-status" role="status"></p>
        <div class="discovery-modal-actions"><button class="btn primary" type="submit">${icon('upload', 16)} 导入书源</button></div>
      </form>`, card => {
      let mode = 'url';
      const form = card.querySelector('form');
      const status = form.querySelector('[role="status"]');
      const submit = form.querySelector('button');
      const tabButtons = [...card.querySelectorAll('[data-value]')];
      const panels = [...form.querySelectorAll('[data-import-panel]')];
      form.elements.json.disabled = form.elements.file.disabled = true;
      tabButtons.forEach(tab => {
        tab.onclick = () => {
          mode = tab.dataset.value;
          tabButtons.forEach(item => item.setAttribute('aria-pressed', String(item === tab)));
          panels.forEach(panel => {
            panel.hidden = panel.dataset.importPanel !== mode;
            panel.firstElementChild.disabled = panel.hidden;
          });
          form.elements[mode].focus();
          status.textContent = '';
        };
      });
      form.onsubmit = async e => {
        e.preventDefault();
        submit.disabled = true;
        tabButtons.forEach(tab => { tab.disabled = true; });
        status.textContent = '正在解析书源…';
        try {
          const limit = 15 * 1024 * 1024;
          let body;
          if (mode === 'url') {
            const url = form.elements.url.value.trim();
            if (!/^https?:\/\//i.test(url)) throw new Error('请输入 HTTP 或 HTTPS 链接');
            body = { url };
          } else {
            const file = mode === 'file' ? form.elements.file.files[0] : null;
            if (mode === 'file' && !file) throw new Error('请选择 .json 文件');
            if (file?.size > limit) throw new Error('JSON 文件超过 15 MB');
            const jsonText = file ? await file.text() : form.elements.json.value.trim();
            if (!jsonText) throw new Error('请提供 Legado JSON');
            if (new TextEncoder().encode(jsonText).length > limit) throw new Error('JSON 超过 15 MB');
            body = { jsonText };
          }
          const result = await novelPost('import-legado', body);
          setNovelSources(result.sources || []);
          if (card.isConnected) {
            closeModal();
            $('#tab-novel [data-action="import"]')?.focus();
          }
          toast(`已新增或更新 ${result.imported} 条 · 小说 ${result.novelCount} · 漫画 ${result.comicCount} · 含 JS ${result.jsScriptedCount}`);
        } catch (err) {
          status.textContent = err.message;
        } finally {
          submit.disabled = false;
          tabButtons.forEach(tab => { tab.disabled = false; });
        }
      };
    });
  }

  function openNovelSourcesModal() {
    const types = [['all', '全部'], [0, '小说源'], [2, '漫画源']];
    openModal('书源仓库', `<div class="discovery-source-toolbar">
        ${segments(types, 'all', '书源类型')}
        <input class="text-input" type="search" id="source-name-filter" aria-label="查找书源" placeholder="搜索名称或分组">
      </div>
      <div class="source-manager-summary">
        <span class="muted" id="source-manager-count"></span>
        <div class="source-manager-actions">
          <button class="btn" id="source-restore">${icon('refresh', 16)} 恢复内置推荐源 (6)</button>
          <button class="btn danger" id="source-clear">${icon('trash', 16)} 清空当前类型</button>
        </div>
      </div>
      <div class="source-health-toolbar">
        <input class="text-input" id="source-health-keyword" aria-label="诊断关键词" placeholder="诊断关键词" value="${state.novel.type === 2 ? '一拳超人' : '剑来'}" maxlength="200">
        <button class="btn" id="source-health-check">${icon('activity', 16)} 批量测活诊断</button>
        <button class="btn danger" id="source-health-disable">停用全部失效源</button>
      </div>
      <div class="source-manager-list"></div>
      <p class="discovery-form-status" role="status"></p>
      <details class="discovery-custom-source">
        <summary>添加自定义正则小说源</summary>
        <form class="discovery-form">
          <input class="text-input" name="name" placeholder="书源名称" aria-label="书源名称" required>
          <input class="text-input" name="url" placeholder="搜索 URL 模板（{query}）" aria-label="搜索 URL 模板" required>
          <input class="text-input" name="pattern" placeholder="结果链接正则" aria-label="结果链接正则">
          <button class="btn primary" type="submit">保存书源</button>
        </form>
      </details>`, card => {
      card.classList.add('source-manager-card');
      const list = card.querySelector('.source-manager-list');
      const search = card.querySelector('#source-name-filter');
      const clear = card.querySelector('#source-clear');
      const restoreBuiltins = card.querySelector('#source-restore');
      const healthKeyword = card.querySelector('#source-health-keyword');
      const healthCheck = card.querySelector('#source-health-check');
      const healthDisable = card.querySelector('#source-health-disable');
      const status = card.querySelector('[role="status"]');
      const types = [...card.querySelectorAll('[data-value]')];
      const healthResults = new Map();
      let type = 'all';
      let busy = false;

      function shownSources() {
        const term = search.value.trim().toLocaleLowerCase();
        const typed = state.novel.sources.filter(s => type === 'all' || Number(type) === (s.sourceType ?? 0));
        const shown = typed.filter(s => `${s.name} ${s.bookSourceGroup || ''}`.toLocaleLowerCase().includes(term));
        return { typed, shown };
      }

      function invalidSources() {
        return state.novel.sources.filter(source => {
          const result = healthResults.get(source.id);
          return source.enabled !== false && result && (['timeout', 'error'].includes(result.status)
            || (result.status === 'empty' && result.stage !== 'search'));
        }).map(source => source.id);
      }

      function healthBadge(source) {
        const result = healthResults.get(source.id);
        if (!result) return '';
        const stage = { search: '搜索', toc: '目录', content: '内容' }[result.stage];
        const label = { pending: '待诊断', running: '诊断中', ok: `可用 ${result.latencyMs}ms`,
          timeout: '超时', empty: result.stage === 'search' ? '无匹配作品' : `${stage}空`, error: `${stage}失败` }[result.status];
        const tone = result.status === 'empty' && result.stage === 'search' ? 'no-match' : result.status;
        return `<span class="source-chip health-${tone}" title="${esc(result.detail || label)}">${esc(label)}</span>`;
      }

      function render() {
        const { typed, shown } = shownSources();
        card.querySelector('#source-manager-count').textContent = `显示 ${shown.length} / ${typed.length} 条书源`;
        clear.disabled = busy || !typed.length;
        restoreBuiltins.disabled = busy;
        healthCheck.disabled = busy || !shown.length;
        healthDisable.disabled = busy || !invalidSources().length;
        healthKeyword.disabled = busy;
        list.innerHTML = shown.length ? shown.map(source => `<div class="source-manager-row" data-id="${esc(source.id)}">
          <div class="source-manager-copy">
            <strong>${esc(source.name)}</strong>
            <div class="source-manager-meta">
              <span class="source-chip">${novelType(source.sourceType)}源</span>
              <span class="source-chip ${source.usesJs ? 'scripted-source' : ''}">${source.usesJs ? '含 JS 脚本（受限执行）' : '原生兼容'}</span>
              ${healthBadge(source)}
              ${source.bookSourceGroup ? `<span class="muted">${esc(source.bookSourceGroup)}</span>` : ''}
            </div>
          </div>
          <label class="source-enabled"><input type="checkbox" aria-label="启用 ${esc(source.name)}" ${source.enabled !== false ? 'checked' : ''} ${busy ? 'disabled' : ''}> 启用</label>
          <button class="btn icon-btn danger" data-source-delete aria-label="删除 ${esc(source.name)}" ${busy ? 'disabled' : ''}>${icon('trash', 17)}</button>
        </div>`).join('') : '<p class="muted">没有匹配的书源。</p>';
      }

      async function update(run, message, restore) {
        if (busy) return;
        busy = true;
        const scroll = list.scrollTop;
        render();
        status.textContent = '';
        try {
          await run();
          status.textContent = typeof message === 'function' ? message() : message;
        } catch (err) {
          status.textContent = err.message;
        } finally {
          busy = false;
          if (card.isConnected) {
            render();
            list.scrollTop = scroll;
            restore?.()?.focus({ preventScroll: true });
          }
        }
      }

      search.oninput = render;
      types.forEach(button => {
        button.onclick = () => {
          type = button.dataset.value;
          types.forEach(item => item.setAttribute('aria-pressed', String(item === button)));
          list.scrollTop = 0;
          render();
        };
      });
      healthCheck.onclick = () => {
        const keyword = healthKeyword.value.trim();
        if (!keyword) {
          status.textContent = '请输入诊断关键词';
          healthKeyword.focus();
          return;
        }
        const ids = shownSources().shown.map(source => source.id);
        let current = 0;
        update(async () => {
          ids.forEach(id => healthResults.set(id, { status: 'pending' }));
          try {
            while (current < ids.length && card.isConnected) {
              const group = ids.slice(current, current + 8);
              group.forEach(id => healthResults.set(id, { status: 'running' }));
              const scroll = list.scrollTop;
              render();
              list.scrollTop = scroll;
              status.textContent = `已诊断 ${current} / ${ids.length} 条书源`;
              const { results } = await novelPost('health-check', { sourceIds: group, keyword });
              results.forEach(result => healthResults.set(result.id, result));
              current += group.length;
            }
          } finally {
            for (const id of ids.slice(current)) healthResults.delete(id);
          }
        }, () => `已诊断 ${current} 条书源，其中 ${ids.filter(id => healthResults.get(id)?.status === 'ok').length} 条可用`, () => healthCheck);
      };
      healthDisable.onclick = () => {
        const sourceIds = invalidSources();
        update(async () => {
          const result = await novelPost('sources/disable', { sourceIds });
          setNovelSources(result.sources);
        }, `已停用 ${sourceIds.length} 条失效书源`, () => healthCheck);
      };
      list.onchange = e => {
        const id = e.target.closest('[data-id]')?.dataset.id;
        if (!id) return;
        const enabled = e.target.checked;
        update(async () => {
          const updated = await novelPost('sources/toggle', { id, enabled });
          setNovelSources(state.novel.sources.map(source => source.id === id ? updated : source));
        }, enabled ? '已启用书源' : '已停用书源', () => list.querySelector(`[data-id="${CSS.escape(id)}"] input`));
      };
      list.onclick = e => {
        const id = e.target.closest('[data-source-delete]')?.closest('[data-id]').dataset.id;
        if (!id || !confirm('删除这个书源？')) return;
        update(async () => {
          await api(`/api/novel/sources/${encodeURIComponent(id)}`, { method: 'DELETE' });
          setNovelSources(state.novel.sources.filter(source => source.id !== id));
        }, '已删除书源', () => search);
      };
      clear.onclick = () => {
        const sourceType = type === 'all' ? null : Number(type);
        const label = sourceType === null ? '全部书源' : `全部${novelType(sourceType)}源`;
        if (!confirm(`清空${label}？${search.value ? '当前筛选隐藏的书源也会被清空。' : ''}`)) return;
        update(async () => {
          const result = await novelPost('sources/clear', { sourceType });
          setNovelSources(result.sources || []);
        }, `已清空${label}`, () => search);
      };
      restoreBuiltins.onclick = () => {
        update(async () => {
          const result = await novelPost('restore-builtins', {});
          setNovelSources(result.sources);
        }, '6 个内置推荐源已启用', () => restoreBuiltins);
      };
      card.querySelector('form').onsubmit = e => {
        e.preventDefault();
        const form = e.currentTarget;
        const fields = form.elements;
        update(async () => {
          const source = await novelPost('sources', {
            name: fields.name.value.trim(), searchUrlTemplate: fields.url.value.trim(),
            resultPattern: fields.pattern.value.trim(), enabled: true
          });
          setNovelSources([...state.novel.sources, { ...source, sourceType: 0 }]);
          form.reset();
        }, '已保存小说源');
      };
      render();
    });
  }

  function openDiscoverySave(detail) {
    const { book, chapters } = detail;
    const comic = book.sourceType === 2;
    const unit = comic ? '话' : '章';
    const read = state.novel.reads.find(item => item.key === readingKey(book));
    const current = Math.max(0, chapters.findIndex(entry => entry.url === read?.lastChapterUrl));
    openModal(comic ? '下载 CBZ 到书库' : '下载 TXT 到书库', `<form class="discovery-form">
      <div class="source-manager-summary">
        <strong>${esc(book.title)}</strong>
        <label class="source-enabled"><input type="checkbox" id="save-all-chapters"> 全选</label>
      </div>
      <div class="discovery-range">
        <label>从 <input class="text-input" type="number" min="1" max="${chapters.length}" value="${current + 1}" name="first"></label>
        <label>至 <input class="text-input" type="number" min="1" max="${chapters.length}" value="${comic ? current + 1 : Math.min(current + 20, chapters.length)}" name="last"> ${unit}</label>
        <button type="button" class="btn sm" data-range>选中区间</button>
        <button type="button" class="btn sm" data-current>仅当前${unit}</button>
      </div>
      <div class="discovery-save-list">
        ${chapters.map((chapter, i) => `<label class="discovery-save-row">
          <input type="checkbox" name="chapter" value="${i}"> ${i + 1}. ${esc(chapter.title)}
        </label>`).join('')}
      </div>
      <p class="discovery-form-status" role="status"></p>
      <div class="discovery-modal-actions">
        <button class="btn primary" type="submit">${icon('download', 16)} ${comic ? '开始打包' : '保存 TXT'}</button>
      </div>
    </form>`, card => {
      const form = card.querySelector('form');
      const all = card.querySelector('#save-all-chapters');
      const boxes = [...form.querySelectorAll('[name="chapter"]')];
      const status = form.querySelector('[role="status"]');
      const submit = form.querySelector('[type="submit"]');
      const { first, last } = form.elements;
      function renderCount() {
        const count = boxes.filter(box => box.checked).length;
        status.textContent = `已选 ${count} / ${boxes.length} ${unit}${comic ? ' · 后台打包到「漫画订阅」' : ' · 获取正文时请保持窗口打开'}`;
        all.checked = count === boxes.length;
        all.indeterminate = count > 0 && !all.checked;
        submit.disabled = count === 0;
      }
      all.onchange = () => {
        boxes.forEach(box => { box.checked = all.checked; });
        renderCount();
      };
      form.querySelector('.discovery-save-list').onchange = renderCount;
      function selectRange() {
        const start = first.valueAsNumber, end = last.valueAsNumber;
        if (!Number.isInteger(start) || !Number.isInteger(end) || start < 1 || end > boxes.length || start > end) {
          status.textContent = `请输入 1 至 ${boxes.length} 之间的有效区间`;
          return;
        }
        boxes.forEach((box, i) => { box.checked = i + 1 >= start && i + 1 <= end; });
        renderCount();
        boxes[start - 1].scrollIntoView({ block: 'nearest' });
      }
      form.querySelector('[data-range]').onclick = selectRange;
      form.querySelector('[data-current]').onclick = () => {
        first.value = last.value = current + 1;
        selectRange();
      };
      selectRange();
      form.onsubmit = async e => {
        e.preventDefault();
        const chosen = boxes.filter(box => box.checked).map(box => chapters[Number(box.value)]);
        if (!chosen.length) return;
        const controls = Array.from(form.elements);
        controls.forEach(control => { control.disabled = true; });
        try {
          if (comic) {
            await novelPost('save-comic', { title: book.title, sourceId: book.sourceId, chapters: chosen });
            toast('漫画已加入后台任务');
            pollTasks();
          } else {
            const batch = [];
            for (const chapter of chosen) {
              if (!card.isConnected) return;
              status.textContent = `正在下载 ${batch.length + 1} / ${chosen.length} · ${chapter.title}`;
              const data = await novelPost('chapter-content', { chapterUrl: chapter.url, sourceId: book.sourceId });
              if (!data.content?.trim()) throw new Error(`「${chapter.title}」没有返回正文`);
              batch.push({ title: chapter.title, content: data.content });
            }
            if (!card.isConnected) return;
            await novelPost('save-book', { title: book.title, chapters: batch });
            refreshCatalog();
            toast(`已缓存《${book.title}》到书库`);
          }
          if (card.isConnected) closeModal();
        } catch (err) {
          status.textContent = err.message;
          controls.forEach(control => { control.disabled = false; });
        }
      };
    });
  }

  // Online reader
  function openOnlineReader(detail, initialChapter, initialOffset = 0) {
    const dialog = $('#online-reader');
    const { book } = detail;
    const comic = book.sourceType === 2;
    const mangaDex = isMangaDex(book);
    const originalFocus = document.activeElement;
    const comicModeKey = mangaDex ? 'myreader.mangaMode' : 'myreader.comicMode';
    const savedMode = readLocal(comicModeKey);
    let scroll = savedMode ? savedMode === 'scroll' : !mangaDex;
    let rtl = readLocal('myreader.onlineComicRtl') !== 'false';
    let fontSize = Math.min(30, Math.max(14, Number(readLocal('myreader.onlineFontSize')) || 18));
    const lineHeights = [1.5, 1.75, 1.95, 2.2, 2.5];
    const savedSpacing = Number(readLocal('myreader.onlineLineHeight'));
    let lineHeight = lineHeights.includes(savedSpacing) ? savedSpacing : 1.95;
    let chapters = detail.chapters;
    let chapter = initialChapter;
    let requestedOffset = initialOffset;
    let imageUrls = [];
    let frames = [];
    let preloaded = new Map();
    let position = 0;
    let ready = false;
    let saveTimer;
    let lastSaved = '';
    let saveFailed = false;
    let changed = false;
    let request;
    let languageRequest;
    let pointerStart;

    dialog.classList.toggle('online-comic', comic);
    dialog.innerHTML = `<header class="online-reader-toolbar">
      <div class="online-reader-heading"><small>${esc(book.title)}</small><h2 id="online-reader-title" tabindex="-1"></h2></div>
      <div class="online-chapter-nav">
        <button class="btn" type="button" data-step="-1">上一${comic ? '话' : '章'}</button>
        <span class="online-position"></span>
        <button class="btn" type="button" data-step="1">下一${comic ? '话' : '章'}</button>
        <button class="btn" type="button" data-reader-toc aria-expanded="false" aria-controls="online-reader-toc">${icon('list', 16)} 目录</button>
      </div>
      <button class="btn icon-btn online-reader-close" type="button" aria-label="关闭在线阅读">${icon('x', 20)}</button>
      ${comic ? `<div class="online-reading-modes">${segments([['scroll', '条漫竖滑'], ['pages', '左右翻页']],
          scroll ? 'scroll' : 'pages', '漫画阅读模式')}
        <button class="btn" id="online-rtl" type="button" aria-pressed="${rtl}">日漫右向左翻页</button>
        </div>${mangaDex && !detail.offline ? mangaOptions(detail) : ''}` : `<div class="online-typography">
          <button class="btn" type="button" data-font="-1" aria-label="缩小字号">A-</button>
          <button class="btn" type="button" data-font="1" aria-label="放大字号">A+</button>
          <label class="manga-option">行距<select class="text-input" data-line-height>
            ${lineHeights.map(value => `<option value="${value}" ${value === lineHeight ? 'selected' : ''}>${value}</option>`).join('')}
          </select></label>
        </div>`}
    </header>
    <div class="online-reader-main">
      <div class="online-reader-body" tabindex="0" aria-label="${comic ? '漫画页面' : '小说正文'}"></div>
      <aside id="online-reader-toc" class="online-toc" aria-label="章节目录" hidden></aside>
    </div>
    <footer class="online-page-nav" hidden>
      <button class="btn" type="button" data-page="-1">${comic ? '上一页' : '上一章'}</button>
      <span role="status"></span>
      <button class="btn" type="button" data-page="1">${comic ? '下一页' : '下一章'}</button>
      <button class="btn" type="button" data-download-current></button>
    </footer>`;
    const body = dialog.querySelector('.online-reader-body');
    const heading = dialog.querySelector('h2');
    const drawer = dialog.querySelector('.online-toc');
    const tocToggle = dialog.querySelector('[data-reader-toc]');
    const pageNav = dialog.querySelector('.online-page-nav');
    const rtlButton = dialog.querySelector('#online-rtl');

    function flushProgress() {
      clearTimeout(saveTimer);
      if (!ready) return;
      const entry = chapters[chapter];
      const sourceIndex = detail.offline ? entry.index : chapter;
      const sourceTotal = detail.offline ? detail.totalChapters : chapters.length;
      const signature = JSON.stringify([entry.url, sourceIndex, position, sourceTotal]);
      if (signature === lastSaved) return;
      lastSaved = signature;
      changed = true;
      saveOnlineRead(detail, { lastChapterUrl: entry.url, lastChapterTitle: entry.title,
        lastChapterIndex: sourceIndex, lastOffset: position, totalChapters: sourceTotal, lang: detail.lang }).then(() => {
        saveFailed = false;
      }).catch(err => {
        if (lastSaved === signature) lastSaved = '';
        if (!saveFailed) toast(`保存在线阅读进度失败：${err.message}`);
        saveFailed = true;
      });
    }

    function recordPosition(offset) {
      position = offset;
      if (!comic) updatePageNav();
      clearTimeout(saveTimer);
      saveTimer = setTimeout(flushProgress, 240);
    }

    function applyTypography() {
      body.style.setProperty('--online-font-size', `${fontSize}px`);
      body.style.setProperty('--online-line-height', lineHeight);
      dialog.querySelector('[data-font="-1"]').disabled = fontSize === 14;
      dialog.querySelector('[data-font="1"]').disabled = fontSize === 30;
      if (ready) body.scrollTop = position * (body.scrollHeight - body.clientHeight);
    }

    function updatePageNav() {
      pageNav.hidden = false;
      if (!comic) {
        const pct = body.scrollHeight <= body.clientHeight ? 100 : Math.round(position * 100);
        pageNav.querySelector('[role="status"]').textContent = `本章 ${pct}%`;
        pageNav.querySelector('[data-page="-1"]').disabled = chapter === 0;
        pageNav.querySelector('[data-page="1"]').disabled = chapter + 1 === chapters.length;
        return;
      }
      pageNav.classList.toggle('online-rtl', !scroll && rtl);
      pageNav.querySelector('[role="status"]').textContent = `${position + 1} / ${imageUrls.length}`;
      pageNav.querySelector('[data-page="-1"]').disabled = position === 0;
      pageNav.querySelector('[data-page="1"]').disabled = position + 1 >= imageUrls.length;
      const next = imageUrls.slice(position + 1, position + 3);
      for (const key of preloaded.keys()) if (!next.includes(key)) preloaded.delete(key);
      for (const url of next) {
        if (preloaded.has(url)) continue;
        const image = new Image();
        image.src = url;
        preloaded.set(url, image);
      }
    }

    function scrollToPage() {
      const frame = frames[position];
      if (frame) body.scrollTop += frame.getBoundingClientRect().top - body.getBoundingClientRect().top;
    }

    function renderPages() {
      body.classList.toggle('online-comic-scroll', scroll);
      body.classList.toggle('online-comic-pages', !scroll);
      rtlButton.setAttribute('aria-pressed', String(rtl));
      dialog.querySelectorAll('.online-reading-modes [data-value]').forEach(button => {
        button.setAttribute('aria-pressed', String(button.dataset.value === (scroll ? 'scroll' : 'pages')));
      });
      if (!imageUrls.length) return;
      const indexes = scroll ? imageUrls.map((_, i) => i) : [position];
      body.innerHTML = indexes.map(i => `<div class="online-page-frame" data-image="${i}">
        <img src="${esc(imageUrls[i])}" alt="第 ${i + 1} 页" ${scroll && i !== position ? 'loading="lazy"' : ''} decoding="async" draggable="false">
        <button class="btn online-page-retry" type="button" hidden>第 ${i + 1} 页加载失败，重试</button>
      </div>`).join('');
      frames = Array.from(body.querySelectorAll('[data-image]'));
      if (scroll) scrollToPage();
      else body.scrollTop = 0;
      updatePageNav();
    }

    function turn(step) {
      const next = position + step;
      if (!ready || next < 0 || next >= imageUrls.length) return;
      recordPosition(next);
      if (scroll) {
        scrollToPage();
        updatePageNav();
      } else renderPages();
    }

    function setDrawer(open) {
      drawer.hidden = !open;
      tocToggle.setAttribute('aria-expanded', String(open));
      if (open) {
        drawer.innerHTML = chapters.map((entry, i) => `<button type="button" class="btn discovery-chapter" data-reader-chapter="${i}"
          ${i === chapter ? 'aria-current="true"' : ''} title="${esc(entry.title)}">${esc(entry.title)}</button>`).join('');
        const current = drawer.querySelector('[aria-current]');
        current?.scrollIntoView({ block: 'nearest' });
        current?.focus({ preventScroll: true });
      } else tocToggle.focus({ preventScroll: true });
    }

    async function load(nextChapter, startOffset = 0, commit = true) {
      if (nextChapter < 0 || nextChapter >= chapters.length) return;
      if (commit) flushProgress();
      request?.abort();
      const current = new AbortController();
      request = current;
      ready = false;
      chapter = nextChapter;
      requestedOffset = Number.isFinite(startOffset) ? startOffset : 0;
      position = 0;
      imageUrls = [];
      frames = [];
      preloaded.clear();
      pageNav.hidden = true;
      const download = pageNav.querySelector('[data-download-current]');
      download.disabled = false;
      download.title = '';
      download.hidden = Boolean(detail.offline);
      download.innerHTML = `${icon('download', 15)} 下载本${comic ? '话' : '章'}`;
      heading.textContent = chapters[chapter].title;
      dialog.querySelector('.online-position').textContent = detail.offline
        ? `离线 · ${chapters[chapter].index + 1} / ${detail.totalChapters}` : `${chapter + 1} / ${chapters.length}`;
      dialog.querySelector('[data-step="-1"]').disabled = chapter === 0;
      dialog.querySelector('[data-step="1"]').disabled = chapter + 1 === chapters.length;
      body.innerHTML = '<p class="shelf-loading" role="status"><span class="spinner-dot"></span>正在加载章节…</p>';
      body.setAttribute('aria-busy', 'true');
      body.scrollTop = 0;
      try {
        const data = detail.offline
          ? await api('/api/novel/offline-content?' + new URLSearchParams({ key: book.key, chapter: chapters[chapter].url }),
            { signal: current.signal })
          : await api('/api/novel/chapter-content', {
            method: 'POST', signal: current.signal,
            body: JSON.stringify({ chapterUrl: chapters[chapter].url, sourceId: book.sourceId, quality: detail.quality })
          });
        if (current.signal.aborted || !dialog.open) return;
        if (comic) {
          imageUrls = detail.offline ? (data.pageUrls || [])
            : (data.images || []).map(url => novelImageUrl(url, data.referer, book.sourceId));
          if (!imageUrls.length) throw new Error('这个章节没有返回可显示的图片');
          position = Math.max(0, Math.min(imageUrls.length - 1, Math.trunc(requestedOffset)));
          pageNav.hidden = false;
          renderPages();
        } else {
          if (!data.content?.trim()) throw new Error('这个章节没有返回正文');
          body.innerHTML = `<article class="online-novel-prose">${esc(data.content)}</article>`;
          position = Math.max(0, Math.min(1, requestedOffset));
          updatePageNav();
          body.scrollTop = position * (body.scrollHeight - body.clientHeight);
        }
        ready = true;
        flushProgress();
      } catch (err) {
        if (!current.signal.aborted) body.innerHTML = `<div class="discovery-empty" role="alert">
          <p>${esc(err.message)}</p><button class="btn" data-reader-retry>${icon('refresh', 16)} 重试</button></div>`;
      } finally {
        if (!current.signal.aborted) body.setAttribute('aria-busy', 'false');
      }
    }

    body.onscroll = () => {
      if (!ready || !dialog.open) return;
      if (!comic) {
        const h = body.scrollHeight - body.clientHeight;
        if (h > 0) recordPosition(Math.max(0, Math.min(1, body.scrollTop / h)));
      } else if (scroll) {
        const top = body.getBoundingClientRect().top;
        let lo = 0, hi = frames.length - 1;
        while (lo < hi) {
          const mid = Math.floor((lo + hi) / 2);
          if (frames[mid].getBoundingClientRect().bottom > top + 1) hi = mid;
          else lo = mid + 1;
        }
        if (lo !== position) {
          recordPosition(lo);
          updatePageNav();
        }
      }
    };
    body.addEventListener('error', e => {
      if (!(e.target instanceof HTMLImageElement)) return;
      e.target.hidden = true;
      e.target.nextElementSibling.hidden = false;
    }, true);
    body.onpointerdown = e => { pointerStart = e.isPrimary && e.button === 0 ? [e.clientX, e.clientY] : null; };
    body.onpointercancel = () => { pointerStart = null; };
    body.onpointerup = e => {
      const start = pointerStart;
      pointerStart = null;
      if (!start || (comic && scroll) || (!comic && String(getSelection()))) return;
      const dx = e.clientX - start[0];
      const dy = e.clientY - start[1];
      if (Math.abs(dx) <= 35 || Math.abs(dx) <= Math.abs(dy) * 1.4) return;
      if (comic) turn(Math.sign(dx) * (rtl ? 1 : -1));
      else load(chapter - Math.sign(dx));
    };

    dialog.onclick = e => {
      const button = e.target.closest('button');
      if (!button) return;
      if (button.classList.contains('online-reader-close')) dialog.close();
      else if ('readerToc' in button.dataset) setDrawer(drawer.hidden);
      else if ('readerChapter' in button.dataset) {
        setDrawer(false);
        load(Number(button.dataset.readerChapter));
      } else if (button.dataset.step) {
        if (!drawer.hidden) setDrawer(false);
        load(chapter + Number(button.dataset.step));
      } else if (button.dataset.page) {
        if (comic) turn(Number(button.dataset.page));
        else load(chapter + Number(button.dataset.page));
      } else if ('downloadCurrent' in button.dataset) {
        const entry = chapters[chapter];
        const active = request;
        const title = `${book.title} - ${entry.title}`.slice(0, 500);
        const pending = comic ? novelPost('save-comic', { title, sourceId: book.sourceId, chapters: [entry] })
          : novelPost('save-book', { title, chapters: [{ title: entry.title, content: body.querySelector('article').textContent }] });
        button.disabled = true;
        button.textContent = '提交中…';
        pending.then(() => {
          if (request === active) button.textContent = comic ? '已加入后台任务' : '已保存到书库';
          if (comic) pollTasks();
          else refreshCatalog();
        }).catch(err => {
          if (request !== active) return;
          button.textContent = '下载失败，重试';
          button.title = err.message;
          button.disabled = false;
        });
      } else if ('readerRetry' in button.dataset) load(chapter, requestedOffset);
      else if (button.classList.contains('online-page-retry')) {
        const image = button.previousElementSibling;
        button.hidden = true;
        image.hidden = false;
        image.src = imageUrls[Number(button.parentElement.dataset.image)];
      } else if (button.dataset.font) {
        fontSize += Number(button.dataset.font);
        writeLocal('myreader.onlineFontSize', fontSize);
        applyTypography();
      } else if (button.dataset.value) {
        scroll = button.dataset.value === 'scroll';
        writeLocal(comicModeKey, button.dataset.value);
        renderPages();
      } else if (button === rtlButton) {
        rtl = !rtl;
        writeLocal('myreader.onlineComicRtl', rtl);
        renderPages();
      }
    };
    dialog.onkeydown = e => {
      if ((e.key !== 'ArrowLeft' && e.key !== 'ArrowRight') || e.altKey || e.ctrlKey || e.metaKey
          || e.target.closest('select,input') || !drawer.hidden || (comic && scroll)) return;
      e.preventDefault();
      const step = e.key === 'ArrowRight' ? 1 : -1;
      if (comic) turn(step * (rtl ? -1 : 1));
      else load(chapter + step);
    };
    dialog.oncancel = e => {
      if (drawer.hidden) return;
      e.preventDefault();
      setDrawer(false);
    };
    dialog.onchange = async e => {
      const control = e.target;
      if ('lineHeight' in control.dataset) {
        lineHeight = Number(control.value);
        writeLocal('myreader.onlineLineHeight', lineHeight);
        applyTypography();
      } else if ('mangaQuality' in control.dataset) {
        detail.quality = control.value;
        writeLocal(MANGA_QUALITY_KEY, detail.quality);
        const current = state.novel.detail;
        if (current && readingKey(current.book) === readingKey(book)) current.quality = detail.quality;
        load(chapter, ready ? position : requestedOffset);
      } else if ('mangaLang' in control.dataset) {
        languageRequest = new AbortController();
        control.disabled = true;
        try {
          const lang = control.value;
          const info = await onlineCatalog(book, lang, languageRequest.signal);
          if (!dialog.open || languageRequest.signal.aborted) return;
          if (!info.chapters?.length) throw new Error('所选语言暂无章节');
          const active = chapters[chapter];
          const number = active.title.match(/第 ([\d.]+) 话/)?.[1];
          const exact = info.chapters.findIndex(entry => entry.url === active.url);
          const sameNumber = number === undefined ? -1 : info.chapters.findIndex(entry => {
            const candidate = entry.title.match(/第 ([\d.]+) 话/)?.[1];
            return candidate !== undefined && Number(candidate) === Number(number);
          });
          const offset = ready ? position : requestedOffset;
          flushProgress();
          detail.lang = lang;
          writeLocal(mangaLanguageKey(book), lang);
          const current = state.novel.detail;
          if (current && readingKey(current.book) === readingKey(book)) Object.assign(current, { lang, info, chapters: info.chapters, error: '' });
          chapters = info.chapters;
          if (!drawer.hidden) setDrawer(false);
          load(exact >= 0 ? exact : Math.max(0, sameNumber), exact >= 0 ? offset : 0, false);
        } catch (err) {
          if (!languageRequest.signal.aborted) toast(err.message);
        } finally {
          control.value = detail.lang;
          control.disabled = false;
        }
      }
    };

    const flushHidden = () => { if (document.hidden) flushProgress(); };
    window.addEventListener('pagehide', flushProgress);
    document.addEventListener('visibilitychange', flushHidden);
    dialog.onclose = () => {
      flushProgress();
      request?.abort();
      languageRequest?.abort();
      window.removeEventListener('pagehide', flushProgress);
      document.removeEventListener('visibilitychange', flushHidden);
      dialog.innerHTML = '';
      dialog.onclick = dialog.onkeydown = dialog.onchange = dialog.oncancel = dialog.onclose = null;
      if (changed && state.tab === 'novel') renderNovelTab();
      if (originalFocus?.isConnected) originalFocus.focus();
      else if (state.tab === 'novel') {
        const detailChapter = `.discovery-detail [data-chapter="${chapter}"]`;
        $(detailChapter)?.focus({ preventScroll: true });
      }
    };
    dialog.showModal();
    if (!comic) applyTypography();
    load(chapter, initialOffset);
    heading.focus({ preventScroll: true });
  }

  /* =======================================================================
     TAB 3 · ZERO-KNOWLEDGE PRIVACY VAULT (WebCrypto MRV2/MRV1 AES-256-GCM)
     ======================================================================= */
  function postVaultSwMessage(msg) {
    if (!navigator.serviceWorker) return Promise.resolve();
    return navigator.serviceWorker.getRegistration('/').then(reg => {
      const target = reg?.active || navigator.serviceWorker.controller;
      if (!target) return;
      return new Promise(resolve => {
        const ch = new MessageChannel();
        ch.port1.onmessage = () => resolve();
        setTimeout(resolve, 600);
        target.postMessage(msg, [ch.port2]);
      });
    }).catch(() => {});
  }

  async function ensureVaultServiceWorker() {
    if (!navigator.serviceWorker) return null;
    const reg = await navigator.serviceWorker.register('/vault-sw.js', { scope: '/' });
    await navigator.serviceWorker.ready;
    return reg.active || navigator.serviceWorker.controller;
  }

  function clearVaultIdleTimer() {
    if (state.vault.idleTimer) {
      clearTimeout(state.vault.idleTimer);
      state.vault.idleTimer = null;
    }
  }

  function resetVaultIdleTimer() {
    clearVaultIdleTimer();
    if (!state.vault.key && !state.vault.activeReaderClose) return;
    const ms = Math.max(1, Number(state.vault.idleMin || 5)) * 60 * 1000;
    state.vault.idleTimer = setTimeout(() => {
      if (!state.vault.key && !state.vault.activeReaderClose) return;
      if (typeof state.vault.activeReaderClose === 'function') {
        try { state.vault.activeReaderClose(); } catch {}
      }
      clearVaultSession();
      if (state.tab === 'vault') renderVaultTab();
      toast('私密空间已超时自动锁定');
    }, ms);
  }

  let vaultActivityLast = 0;
  function onVaultUserActivity() {
    if (!state.vault.key && !state.vault.activeReaderClose) return;
    const now = Date.now();
    if (now - vaultActivityLast < 2000) return;
    vaultActivityLast = now;
    resetVaultIdleTimer();
  }
  window.addEventListener('pointerdown', onVaultUserActivity, { passive: true });
  window.addEventListener('keydown', onVaultUserActivity, { passive: true });
  window.addEventListener('wheel', onVaultUserActivity, { passive: true });

  async function loadVaultTab() {
    try {
      state.vault.config = await api('/api/vault/config');
      const key = state.vault.key;
      if (key) {
        const C = window.MyReaderVaultCrypto;
        const list = await api(`/api/vault/items?decoy=${state.vault.isDecoy ? 1 : 0}`);
        if (key === state.vault.key) {
          const rawItems = list.items || [];
          const resolvedItems = [];
          const migrations = [];
          for (const it of rawItems) {
            if (it.encMeta) {
              try {
                const meta = await C.decryptMetadata(it.encMeta, key);
                resolvedItems.push({
                  ...it,
                  title: meta.title || it.title || '加密文件',
                  fileName: meta.fileName || '',
                  lastPosition: meta.lastPosition || 0, totalUnits: meta.totalUnits || 0, progress: meta.progress || 0,
                  mediaType: meta.mediaType || 'PDF',
                  originalSize: Number(meta.originalSize ?? it.encryptedSizeBytes ?? 0),
                  fileSizeBytes: Number(meta.originalSize ?? it.encryptedSizeBytes ?? 0)
                });
              } catch {
                resolvedItems.push({ ...it, title: '元数据解密失败' });
              }
            } else {
              resolvedItems.push(it);
              try {
                const encMeta = await C.encryptMetadata({
                  title: it.title || '加密文件',
                  fileName: it.fileName || '',
                  mediaType: it.mediaType || 'PDF',
                  originalSize: Number(it.originalSize ?? it.fileSizeBytes ?? it.encryptedSizeBytes ?? 0)
                }, key);
                migrations.push({ id: it.id, encMeta });
              } catch {}
            }
          }
          if (migrations.length && key === state.vault.key) {
            api('/api/vault/migrate-meta', {
              method: 'POST',
              body: JSON.stringify({ items: migrations })
            }).catch(() => {});
          }
          if (key !== state.vault.key) return;
          state.vault.items = resolvedItems;
          resetVaultIdleTimer();
          const ids = new Set(state.vault.items.map(it => it.id));
          for (const [id, url] of state.vault.thumbUrls) {
            if (ids.has(id)) continue;
            URL.revokeObjectURL(url);
            state.vault.thumbUrls.delete(id);
          }
        }
      }
      renderVaultTab();
    } catch (err) {
      if (!state.vault.config) $('#tab-vault').innerHTML = shelfEmpty('无法加载私密空间', esc(err.message), 'shield');
      toast(`私密空间加载失败：${err.message}`);
    }
  }

  let vaultThumbObserver;
  function clearVaultSession() {
    clearVaultIdleTimer();
    if ($('#portable-vault-form')) closeModal();
    state.vault.activeReaderClose = null;
    Object.assign(state.vault, { key: null, items: [] });
    state.vault.thumbUrls.forEach(url => URL.revokeObjectURL(url));
    state.vault.thumbUrls.clear();
    postVaultSwMessage({ type: 'VAULT_LOCK' });
    api('/api/vault/lock', { method: 'POST', body: '{}' }).catch(() => {});
  }

  function portableVaultDialog(key, item = null) {
    if (!key || key !== state.vault.key || state.vault.isDecoy) return;
    const exporting = Boolean(item);
    const limit = 512 * 1024 * 1024;
    if (exporting && item.originalSize > limit) return toast('桌面端单个备份支持到 512 MiB');
    openModal(exporting ? '创建口令加密备份' : '从加密备份恢复', `
      <form class="vault-form" id="portable-vault-form">
        <p class="muted">${exporting ? '设置至少 10 个字符的独立口令。请妥善保存，遗忘后无法找回。' : '选择 MyReader .mrb 文件，恢复后生成新的加密副本。'} 桌面端原件上限 512 MiB。</p>
        ${exporting ? '' : '<input type="file" accept=".mrb" aria-label="加密备份文件" required />'}
        <label>备份口令<input type="password" class="text-input" maxlength="256" required autocomplete="off" /></label>
        ${exporting ? '<label>再次输入<input type="password" class="text-input" maxlength="256" required autocomplete="off" /></label>' : ''}
        <div role="status"></div>
        <button type="submit" class="btn primary">${exporting ? '下载备份' : '恢复副本'}</button>
      </form>`, m => {
        const form = m.querySelector('form');
        const status = form.querySelector('[role=status]');
        const button = form.querySelector('button');
        const check = () => {
          if (!m.isConnected || key !== state.vault.key || state.vault.isDecoy) throw new Error('locked');
        };
        form.onsubmit = async event => {
          event.preventDefault();
          if (button.disabled) return;
          const [password, again] = form.querySelectorAll('[type=password]');
          const secret = password.value;
          if (!secret.trim() || (exporting && (secret.length < 10 || secret !== again.value))) {
            status.textContent = '请输入有效口令，创建备份时两次输入需一致且至少 10 个字符';
            return;
          }
          const file = form.querySelector('[type=file]')?.files[0];
          if (!exporting && (!file || file.size > limit + 1024 * 1024)) {
            status.textContent = '请选择有效备份，原件不能超过 512 MiB';
            return;
          }
          password.value = '';
          if (again) again.value = '';
          button.disabled = true;
          resetVaultIdleTimer();
          status.textContent = '正在逐块验证，请保持解锁…';
          const C = window.MyReaderVaultCrypto;
          try {
            check();
            if (exporting) {
              const blob = await C.exportPortable('/api/vault/blob/' + encodeURIComponent(item.id), key, secret, item, check);
              check();
              const link = document.createElement('a');
              link.download = 'MyReader-' + Date.now() + '.mrb';
              link.href = URL.createObjectURL(blob);
              link.click();
              setTimeout(() => URL.revokeObjectURL(link.href), 60000);
            } else {
              const { blob, meta } = await C.restorePortable(file, key, secret, check);
              const ext = { TEXT: 'txt', PDF: 'pdf', VIDEO: 'mp4', AUDIO: 'mp3', COMIC: 'cbz',
                EPUB: 'epub', PPT: 'pptx', WORD: 'docx', IMAGE: 'jpg' }[meta.mediaType];
              if (typeof ext !== 'string') throw new Error('invalid type');
              const encrypted = await C.encryptMetadata({ ...meta, fileName: 'restored.' + ext }, key);
              check();
              const result = await fetch('/api/vault/upload', { method: 'POST', body: blob,
                headers: { 'Content-Type': 'application/octet-stream', 'X-Encrypted-Meta': encrypted, 'X-Is-Decoy': '0' } });
              if (!result.ok) throw new Error('upload');
            }
            check();
            closeModal();
            toast(exporting ? '已发起加密备份下载，请检查下载目录' : '已恢复到私密空间');
            if (!exporting) await loadVaultTab();
          } catch {
            status.textContent = exporting ? '备份失败，请确认原件完整且空间足够' : '恢复失败，请检查口令、文件完整性和可用空间';
          } finally {
            button.disabled = false;
          }
        };
      });
  }

  function renderVaultTab() {
    const host = $('#tab-vault');
    const { config: cfg, key, items, thumbUrls, isDecoy } = state.vault;
    host.onclick = null;
    vaultThumbObserver?.disconnect();
    if (!key) {
      const setup = !cfg?.initialized;
      host.innerHTML = `
        <div class="vault-gate">
          <div class="vault-emblem">${icon('shield', 44)}</div>
          <h2>${setup ? '创建私密空间' : '私密空间已锁定'}</h2>
          <p>${setup ? '设置密码，在本机加密保存文件。' : '输入密码以访问你的加密文件。'}</p>
          <form class="vault-form">
            <label>${setup ? '主密码' : '密码'}<input type="password" id="vault-pin" class="text-input"
              placeholder="${setup ? '至少 4 位' : '输入密码'}" autocomplete="${setup ? 'new-password' : 'current-password'}" required ${setup ? 'minlength="4"' : ''} /></label>
            ${setup ? `<label>确认主密码<input type="password" id="vault-confirm" class="text-input" placeholder="再次输入主密码" autocomplete="new-password" required /></label>
              <details class="vault-extra"><summary>独立空间（可选）</summary>
                <label>诱饵密码<input type="password" id="vault-decoy" class="text-input" placeholder="至少 4 位，须与主密码不同" autocomplete="new-password" /></label>
              </details>` : ''}
            <button type="submit" class="btn primary">${icon(setup ? 'lock' : 'unlock', 17)} ${setup ? '创建加密空间' : '解锁'}</button>
            <span class="vault-technology">${icon('shield', 13)} 本机加密 · AES-256-GCM</span>
          </form>
          <button class="btn sm" data-lan-vault>打开已配对设备的私密空间</button>
        </div>`;
      host.querySelector('[data-lan-vault]').onclick = openLanVaultModal;
      host.querySelector('form').onsubmit = async e => {
        e.preventDefault();
        const form = e.currentTarget;
        const pinInput = form.querySelector('#vault-pin');
        const pin = pinInput.value.trim();
        if (!pin || (setup && pin.length < 4)) { toast('主密码至少需要 4 位'); return; }
        const submit = form.querySelector('button');
        if (submit.disabled) return;
        submit.disabled = true;
        const C = window.MyReaderVaultCrypto;
        try {
          let verified;
          let decoyMode = false;
          if (setup) {
            const decoy = form.querySelector('#vault-decoy').value.trim();
            const confirm = form.querySelector('#vault-confirm');
            if (pin !== confirm.value.trim()) {
              toast('两次输入的主密码不一致');
              confirm.select();
              return;
            }
            if (decoy && (decoy.length < 4 || decoy === pin)) {
              form.querySelector('details').open = true;
              toast('诱饵密码至少 4 位，且不能与主密码相同');
              form.querySelector('#vault-decoy').select();
              return;
            }
            const salt = C.randomBytes(16);
            verified = await C.deriveKey(pin, salt);
            const payload = {
              initialized: true, hasDecoy: false, saltB64: C.toBase64(salt),
              verifierB64: await C.computeVerifier(verified, salt)
            };
            if (decoy.length >= 4 && decoy !== pin) {
              const dSalt = C.randomBytes(16);
              const dKey = await C.deriveKey(decoy, dSalt);
              payload.hasDecoy = true;
              payload.decoySaltB64 = C.toBase64(dSalt);
              payload.decoyVerifierB64 = await C.computeVerifier(dKey, dSalt);
            }
            await api('/api/vault/config', { method: 'POST', body: JSON.stringify(payload) });
            state.vault.config = payload;
          } else {
            verified = await C.verifyPassphrase(pin, cfg.saltB64, cfg.verifierB64);
            if (!verified && cfg.hasDecoy && cfg.decoySaltB64 && cfg.decoyVerifierB64) {
              verified = await C.verifyPassphrase(pin, cfg.decoySaltB64, cfg.decoyVerifierB64);
              decoyMode = Boolean(verified);
            }
          }
          if (state.tab !== 'vault' || !form.isConnected) return;
          if (!verified) { toast('密码错误'); pinInput.select(); return; }
          Object.assign(state.vault, { key: verified, isDecoy: decoyMode });
          await loadVaultTab();
        } catch (err) {
          toast(`操作失败：${err.message}`);
        } finally {
          submit.disabled = false;
        }
      };
      return;
    }

    host.innerHTML = `
      <div class="vault-toolbar">
        <span class="vault-status">${icon('shield', 20)} <strong>已解锁</strong><span>${items.length} 项加密内容</span></span>
        <div class="filter-actions">
          <label class="muted" style="display:inline-flex;align-items:center;gap:6px;">自动锁定
            <select id="vault-idle-sel" class="select-input" aria-label="空闲自动锁定时间">
              ${[1, 5, 15].map(m => `<option value="${m}" ${state.vault.idleMin === m ? 'selected' : ''}>${m} 分钟</option>`).join('')}
            </select>
          </label>
          <button class="btn primary" id="vault-add-btn">${icon('plus', 17)} 加密导入</button>
          ${isDecoy ? '' : '<button class="btn" id="vault-restore">恢复备份</button>'}
          <input id="vault-file-input" type="file" multiple hidden />
          <button class="btn" id="vault-lock-btn">${icon('lock', 16)} 锁定</button>
          <button class="btn sm" data-lan-vault>对端私密空间</button>
        </div>
      </div>
      ${items.length ? `<div class="book-grid">${items.map((it, i) =>
        renderGalleryItem(it, i, 'grid', { vaulted: true, thumb: thumbUrls.get(it.id) || '' })).join('')}</div>`
        : shelfEmpty('私密空间还是空的', '导入需要在本机加密保存的文件。', 'shield')}`;

    host.querySelector('#vault-idle-sel').onchange = (e) => {
      state.vault.idleMin = Number(e.target.value) || 5;
      try { localStorage.setItem('myreader.vaultIdleMin', String(state.vault.idleMin)); } catch {}
      resetVaultIdleTimer();
      toast(`已设置空闲 ${state.vault.idleMin} 分钟自动锁定`);
    };
    host.querySelector('[data-lan-vault]').onclick = openLanVaultModal;

    host.querySelector('#vault-restore')?.addEventListener('click', () => portableVaultDialog(key));
    host.querySelector('#vault-lock-btn').onclick = () => {
      clearVaultSession();
      renderVaultTab();
      toast('私密空间已锁定');
    };

    const fileInput = host.querySelector('#vault-file-input');
    host.querySelector('#vault-add-btn').onclick = () => fileInput.click();
    fileInput.onchange = async () => {
      const files = Array.from(fileInput.files || []);
      if (!files.length) return;
      const C = window.MyReaderVaultCrypto;
      let count = 0;
      toast(`正在加密 ${files.length} 个文件…`);
      try {
        for (const f of files) {
          if (key !== state.vault.key) break;
          resetVaultIdleTimer();
          const ext = (f.name.split('.').pop() || '').toLowerCase();
          const mediaType = ['mp4', 'mkv', 'webm', 'mov', 'm4v', 'avi'].includes(ext) ? 'VIDEO'
            : ['mp3', 'm4b', 'm4a', 'ogg', 'wav', 'flac', 'aac'].includes(ext) ? 'AUDIO'
            : ['jpg', 'jpeg', 'png', 'webp', 'gif', 'bmp', 'avif'].includes(ext) ? 'IMAGE'
            : ext === 'epub' ? 'EPUB'
            : ext === 'docx' ? 'WORD'
            : ext === 'pptx' ? 'PPT'
            : ['cbz', 'cbr', 'cb7', 'zip'].includes(ext) ? 'COMIC'
            : ['txt', 'md', 'log', 'json', 'csv'].includes(ext) ? 'TEXT'
            : 'PDF';
          const encBlob = await C.encryptBlob(f, key);
          if (key !== state.vault.key) break;
          const encMeta = await C.encryptMetadata({
            title: f.name.replace(/\.[^.]+$/, '') || f.name,
            fileName: f.name,
            mediaType,
            originalSize: f.size
          }, key);
          const res = await fetch('/api/vault/upload', {
            method: 'POST',
            headers: {
              'X-Encrypted-Meta': encMeta,
              'X-Is-Decoy': isDecoy ? '1' : '0',
              'Content-Type': 'application/octet-stream'
            },
            body: encBlob
          });
          if (!res.ok) throw new Error(`HTTP ${res.status}`);
          const created = await res.json();
          count++;
          if (created?.id && key === state.vault.key) {
            const encThumb = await C.makeEncryptedThumbnail(f, mediaType, key);
            if (encThumb && key === state.vault.key) {
              await fetch(`/api/vault/thumb/${encodeURIComponent(created.id)}`, { method: 'POST', body: encThumb });
            }
          }
        }
        if (key === state.vault.key) toast(`已加密导入 ${count} 个文件`);
      } catch (err) {
        toast(`已导入 ${count} 个文件 · ${err.message}`);
      } finally {
        fileInput.value = '';
        if (key === state.vault.key) await loadVaultTab();
      }
    };

    vaultThumbObserver = new IntersectionObserver((entries, observer) => {
      for (const entry of entries) {
        if (!entry.isIntersecting) continue;
        observer.unobserve(entry.target);
        loadVaultThumbnail(items[Number(entry.target.dataset.index)], entry.target, key);
      }
    }, { root: host, rootMargin: '160px' });
    host.querySelectorAll('[data-index]').forEach(card => {
      const item = items[Number(card.dataset.index)];
      if (coverPreferenceReady && !state.settings.hideCovers && item.hasThumb && !thumbUrls.has(item.id)) vaultThumbObserver.observe(card);
    });

    host.onclick = e => {
      const btn = e.target.closest('[data-item-action]');
      const item = items[Number(btn?.closest('[data-index]')?.dataset.index)];
      if (!item) return;
      if (btn.dataset.itemAction === 'open') openVaultItem(item, key);
      else openModal(item.title, `${isDecoy ? '' : '<button class="btn" id="vault-portable">创建口令加密备份</button>'}
        <button class="btn danger" id="vault-delete">${icon('trash')} 删除加密文件</button>`, m => {
        m.querySelector('#vault-portable')?.addEventListener('click', () => portableVaultDialog(key, item));
        m.querySelector('#vault-delete').onclick = async () => {
          if (key !== state.vault.key || !confirm(`确认彻底销毁加密文件「${item.title}」？`)) return;
          try {
            await api(`/api/vault/item/${encodeURIComponent(item.id)}`, { method: 'DELETE' });
            closeModal();
            await loadVaultTab();
            toast('已销毁');
          } catch (err) { toast(`删除失败：${err.message}`); }
        };
      });
    };
  }

  async function loadVaultThumbnail(item, card, key) {
    try {
      const res = await fetch(`/api/vault/thumb/${encodeURIComponent(item.id)}`);
      if (!res.ok || key !== state.vault.key) return;
      const plain = await window.MyReaderVaultCrypto.decryptArrayBuffer(await res.arrayBuffer(), key, 'image/jpeg');
      if (state.settings.hideCovers || key !== state.vault.key || !card.isConnected) return;
      const url = URL.createObjectURL(plain);
      state.vault.thumbUrls.set(item.id, url);
      const img = document.createElement('img');
      img.src = url;
      img.alt = '';
      card.querySelector('.cover-art').append(img);
    } catch {}
  }

  function vaultPreviewApiType(mediaType) {
    const norm = normalizeMediaType(mediaType);
    if (norm === 'DOCX') return 'WORD';
    if (norm === 'PPTX') return 'PPT';
    return norm;
  }

  function guessVaultVideoMime(fileName = '') {
    const ext = String(fileName).split('.').pop()?.toLowerCase();
    if (ext === 'webm') return 'video/webm';
    if (ext === 'mkv') return 'video/x-matroska';
    if (ext === 'mov') return 'video/quicktime';
    if (ext === 'mp3') return 'audio/mpeg';
    if (ext === 'm4b' || ext === 'm4a') return 'audio/mp4';
    if (ext === 'ogg') return 'audio/ogg';
    if (ext === 'wav') return 'audio/wav';
    if (ext === 'flac') return 'audio/flac';
    return 'video/mp4';
  }

  function bindVaultReaderClose(item) {
    state.vault.activeReaderClose = () => {
      const overlay = $('#reader-overlay');
      const backBtn = overlay?.querySelector('[id$="-back"]');
      if (backBtn) backBtn.click();
      else if (overlay && !overlay.classList.contains('hidden')) {
        overlay.classList.add('hidden');
        overlay.innerHTML = '';
      }
    };
    return { ...item, vaulted: true };
  }

  async function openVaultItem(item, key) {
    const C = window.MyReaderVaultCrypto;
    const type = normalizeMediaType(item.mediaType);
    const blobUrl = `/api/vault/blob/${encodeURIComponent(item.id)}`;
    resetVaultIdleTimer();

    try {
      if (type === 'VIDEO' || type === 'AUDIO') {
        let swWorker = null;
        try {
          swWorker = await ensureVaultServiceWorker();
        } catch {}
        if (swWorker) {
          const header = await C.fetchHeader(blobUrl);
          if (key !== state.vault.key) return;
          const mimeType = guessVaultVideoMime(item.fileName || item.title);
          await postVaultSwMessage({
            type: 'REGISTER_STREAM',
            itemId: item.id,
            key,
            blobUrl,
            header,
            mimeType
          });
          if (key !== state.vault.key) {
            postVaultSwMessage({ type: 'UNREGISTER_STREAM', itemId: item.id });
            return;
          }
          const vItem = bindVaultReaderClose(item);
          openItem(vItem, `/vault-stream/${encodeURIComponent(item.id)}`, () => {
            state.vault.activeReaderClose = null;
            postVaultSwMessage({ type: 'UNREGISTER_STREAM', itemId: item.id });
          });
          return;
        }
        const rawSize = Number(item.fileSizeBytes || item.encryptedSizeBytes || 0);
        if (rawSize > 64 * 1024 * 1024) {
          toast('当前浏览器不支持 Service Worker 流式解密，无法播放超大加密视频');
          return;
        }
      }

      if (type === 'EPUB' || type === 'DOCX' || type === 'PPTX' || type === 'COMIC' || type === 'TEXT') {
        toast('正在流式解密文档…');
        const previewType = vaultPreviewApiType(item.mediaType);
        const fallbackExt = { EPUB: '.epub', WORD: '.docx', PPT: '.pptx', COMIC: '.cbz', TEXT: '.txt' }[previewType] || '.txt';
        const fileName = item.fileName || `${item.title || 'preview'}${fallbackExt}`;
        const chunkCap = 900 * 1024;
        let sessionId = null;
        let bufferParts = [];
        let bufferBytes = 0;
        let sentOffset = 0;

        const flushPreviewBuffer = async (totalSize) => {
          if (!bufferBytes && sessionId) return;
          const combined = new Uint8Array(bufferBytes);
          let pos = 0;
          for (const part of bufferParts) {
            combined.set(part, pos);
            pos += part.length;
          }
          bufferParts = [];
          bufferBytes = 0;
          if (!sessionId) {
            const res = await fetch('/api/vault/preview-session', {
              method: 'POST',
              headers: {
                'X-Media-Type': previewType,
                'X-File-Name': encodeURIComponent(fileName),
                'X-Total-Size': String(totalSize),
                'Content-Type': 'application/octet-stream'
              },
              body: combined
            });
            if (!res.ok) throw new Error(`HTTP ${res.status}`);
            const data = await res.json();
            sessionId = data.sessionId;
          } else {
            const res = await fetch(`/api/vault/preview-session/${encodeURIComponent(sessionId)}`, {
              method: 'POST',
              headers: {
                'X-Offset': String(sentOffset),
                'Content-Type': 'application/octet-stream'
              },
              body: combined
            });
            if (!res.ok) throw new Error(`HTTP ${res.status}`);
          }
          sentOffset += combined.length;
        };

        try {
          await C.decryptChunkedToCallback(blobUrl, key, async (plain, _offset, totalSize) => {
            if (key !== state.vault.key) throw new Error('私密空间已锁定');
            bufferParts.push(plain);
            bufferBytes += plain.length;
            if (bufferBytes >= chunkCap) {
              await flushPreviewBuffer(totalSize);
            }
          });
          if (key !== state.vault.key) {
            if (sessionId) api(`/api/vault/preview-session/${encodeURIComponent(sessionId)}`, { method: 'DELETE' }).catch(() => {});
            return;
          }
          const hdrTotal = sentOffset + bufferBytes;
          await flushPreviewBuffer(hdrTotal);
        } catch (err) {
          if (sessionId) api(`/api/vault/preview-session/${encodeURIComponent(sessionId)}`, { method: 'DELETE' }).catch(() => {});
          throw err;
        }

        const vItem = bindVaultReaderClose({ ...item, vaultPreviewSessionId: sessionId });
        openItem(vItem, null, () => {
          state.vault.activeReaderClose = null;
          api(`/api/vault/preview-session/${encodeURIComponent(sessionId)}`, { method: 'DELETE' }).catch(() => {});
        });
        return;
      }

      toast('正在解密文件…');
      const parts = [];
      await C.decryptChunkedToCallback(blobUrl, key, (plain) => {
        if (key !== state.vault.key) throw new Error('私密空间已锁定');
        parts.push(plain);
      });
      if (key !== state.vault.key) return;
      const mime = { VIDEO: 'video/mp4', PDF: 'application/pdf', IMAGE: 'image/jpeg' };
      const blob = new Blob(parts, { type: mime[type] || 'application/octet-stream' });
      const url = URL.createObjectURL(blob);
      const vItem = bindVaultReaderClose(item);
      openItem(vItem, url, () => {
        state.vault.activeReaderClose = null;
        URL.revokeObjectURL(url);
      });
    } catch (err) {
      toast(`解密失败：${err.message}`);
    }
  }

  function openLanVaultModal() {
    const peers = state.lanPeers.filter(peer => peer.paired && !peer.isPcHost);
    if (!peers.length) { toast('请先配对手机，并在手机上开启私密空间局域网共享。'); return; }
    openModal('对端私密空间', `
      <form class="vault-form"><label>设备<select name="peer" class="select-input">
        ${peers.map((peer, i) => `<option value="${i}">${esc(peer.deviceName || peer.host)}</option>`).join('')}
        </select></label>
        <label>共享口令<input type="password" class="text-input" name="passphrase" required minlength="4" autocomplete="off" /></label>
        <button class="btn primary" type="submit">读取目录</button></form>
      <p class="muted" role="status"></p><div data-remote-vault-items></div>`, modal => {
      const form = modal.querySelector('form');
      const status = modal.querySelector('[role="status"]');
      const list = modal.querySelector('[data-remote-vault-items]');
      const C = window.MyReaderVaultCrypto;
      let session, expiry;
      function lockCatalog() {
        session = null;
        list.replaceChildren();
      }
      form.elements.peer.onchange = lockCatalog;
      form.onsubmit = async event => {
        event.preventDefault();
        const submit = form.querySelector('button');
        const address = peerAddress(peers[Number(form.elements.peer.value)]);
        const passphrase = form.elements.passphrase.value;
        form.elements.passphrase.value = '';
        lockCatalog();
        submit.disabled = true;
        form.elements.peer.disabled = true;
        status.textContent = '正在读取加密共享目录…';
        try {
          const keys = await C.deriveLanKeys(passphrase);
          const headers = await C.lanAuthHeaders(keys.authKey, '/api/vault/catalog');
          const items = await api(`/api/lan/vault/catalog?${new URLSearchParams(address)}`, { headers });
          if (!Array.isArray(items)) throw new Error('无效的设备目录');
          if (!modal.isConnected) return;
          session = { keys, address, items };
          clearTimeout(expiry);
          expiry = setTimeout(lockCatalog, 5 * 60 * 1000);
          status.textContent = items.length ? '' : '没有共享的文件';
          const supported = new Set(['VIDEO', 'PDF', 'IMAGE']);
          list.innerHTML = items.map((item, i) => `<div class="list-row">
            <strong>${esc(item.title)}</strong><button type="button" class="btn sm" data-remote-vault="${i}"
              ${supported.has(normalizeMediaType(item.mediaType)) ? '' : 'disabled'}>
              ${supported.has(normalizeMediaType(item.mediaType)) ? '解密预览' : '此格式暂不可预览'}</button></div>`).join('');
        } catch (err) { status.textContent = err.message; }
        finally { submit.disabled = false; form.elements.peer.disabled = false; }
      };
      list.onclick = async event => {
        const button = event.target.closest('[data-remote-vault]');
        if (!button || !session) return;
        const active = session;
        const item = active.items[Number(button.dataset.remoteVault)];
        const { address, keys } = active;
        const type = normalizeMediaType(item.mediaType);
        const itemId = crypto.randomUUID();
        const lanAuth = { authKey: keys.authKey, path: `/api/vault/file/${encodeURIComponent(item.id)}` };
        const blobUrl = `/api/lan/vault/file?${new URLSearchParams({ ...address, itemId: item.id })}`;
        button.disabled = true;
        status.textContent = '正在解密…';
        try {
          const header = await C.fetchHeader(blobUrl, lanAuth);
          if (type === 'VIDEO' || type === 'AUDIO') {
            if (!await ensureVaultServiceWorker()) throw new Error('当前浏览器无法流式解密');
            if (!modal.isConnected || session !== active) return;
            const mimeType = guessVaultVideoMime(item.title);
            await postVaultSwMessage({ type: 'REGISTER_STREAM', itemId, key: keys.key,
              blobUrl, header, mimeType, lanAuth });
            if (!modal.isConnected || session !== active) {
              postVaultSwMessage({ type: 'UNREGISTER_STREAM', itemId });
              return;
            }
            lockCatalog();
            clearTimeout(expiry);
            closeModal();
            const streamItem = bindVaultReaderClose({ ...item, id: itemId });
            resetVaultIdleTimer();
            openItem(streamItem, `/vault-stream/${itemId}`, () => {
              state.vault.activeReaderClose = null;
              resetVaultIdleTimer();
              postVaultSwMessage({ type: 'UNREGISTER_STREAM', itemId });
            });
            return;
          }
          if (header.plaintextLength > 128 * 1024 * 1024) throw new Error('此文件超过 128 MiB 内存预览限制');
          const parts = [];
          await C.decryptChunkedToCallback(blobUrl, keys.key, plain => {
            if (!modal.isConnected || session !== active) throw new Error('预览已关闭');
            parts.push(plain);
          }, null, lanAuth);
          if (!modal.isConnected || session !== active) return;
          const mime = type === 'PDF' ? 'application/pdf' : 'image/jpeg';
          const url = URL.createObjectURL(new Blob(parts, { type: mime }));
          lockCatalog();
          clearTimeout(expiry);
          closeModal();
          const privateItem = bindVaultReaderClose({ ...item, id: itemId });
          resetVaultIdleTimer();
          openItem(privateItem, url, () => {
            state.vault.activeReaderClose = null;
            resetVaultIdleTimer();
            URL.revokeObjectURL(url);
          });
        } catch (err) { status.textContent = err.message; }
        finally { button.disabled = false; }
      };
    });
  }


  /* =======================================================================
     TAB 4 · TOOLS HUB (Storage Sense, PDF Compressor, Img->PDF, LAN Sync)
     ======================================================================= */
  async function loadToolsTab() {
    const [storage, stats] = await Promise.all([
      api('/api/storage/analyze').catch(() => null),
      api('/api/stats').catch(() => null),
      refreshPeers()
    ]);
    if (storage) state.storage = storage;
    if (stats) state.stats = stats;
    renderRailStorage();
    renderToolsTab();
  }

  function formatDuration(sec) {
    const s = Math.max(0, Number(sec || 0));
    if (s < 60) return `${s} 秒`;
    const m = Math.floor(s / 60);
    if (m < 60) return `${m} 分钟`;
    const h = Math.floor(m / 60);
    const rem = m % 60;
    return rem ? `${h} 小时 ${rem} 分` : `${h} 小时`;
  }

  function storageSegments(storage) {
    const buckets = (storage?.buckets || []).filter(b => b.bytes > 0);
    return `<div class="segmented-bar" aria-label="MyReader 存储占用构成">
      ${buckets.map(b => `<span title="${esc(b.label)} · ${formatBytes(b.bytes)}"
        style="flex-grow:${Math.max(1, Number(b.bytes) || 0)};background:${storageColor(b.color)}"></span>`).join('')}
    </div>`;
  }

  function storageColor(color) {
    return /^#[0-9a-f]{6}$/i.test(color) ? color : 'var(--accent)';
  }

  function openRemoteLibrariesModal() {
    openModal('WebDAV 与 OPDS 书库', `
      <div class="filter-actions"><select class="select-input" data-remote-source aria-label="远程书库"></select>
        <button class="btn sm" data-remote-browse>浏览</button>
        <button class="btn sm" data-remote-cache>已缓存</button>
        <button class="btn sm" data-remote-remove>移除</button></div>
      <details><summary>添加或编辑书库</summary>
        <form class="vault-form">
          <label>协议<select name="type" class="select-input"><option value="webdav">WebDAV</option><option value="opds">OPDS</option></select></label>
          <label>名称<input class="text-input" name="name" /></label>
          <label>地址<input class="text-input" type="url" name="url" placeholder="https://…" required /></label>
          <label>用户名<input class="text-input" name="username" autocomplete="username" /></label>
          <label>密码<input class="text-input" type="password" name="password" autocomplete="current-password" /></label>
          <div class="filter-actions"><button class="btn sm" type="button" data-remote-edit>编辑所选书库</button>
            <button class="btn sm" type="button" data-remote-new>新建</button>
            <button class="btn primary" type="submit">保存书库</button></div>
        </form>
      </details>
      <div class="filter-actions"><button class="btn sm" data-remote-back hidden>返回上一级</button><span class="muted" role="status"></span></div>
      <div data-remote-entries></div>`, modal => {
      const select = modal.querySelector('[data-remote-source]');
      const list = modal.querySelector('[data-remote-entries]');
      const status = modal.querySelector('[role="status"]');
      const browseButton = modal.querySelector('[data-remote-browse]');
      const removeButton = modal.querySelector('[data-remote-remove]');
      const back = modal.querySelector('[data-remote-back]');
      const form = modal.querySelector('form');
      const details = modal.querySelector('details');
      let sources = [], history = [], editId = null, generation = 0;
      const request = (action, body) => api(`/api/remote-libraries/${action}`, { method: 'POST', body: JSON.stringify(body) });

      async function loadSources(current = select.value) {
        const data = await api('/api/remote-libraries');
        sources = data.sources;
        select.innerHTML = sources.map(source => `<option value="${esc(source.id)}">${esc(source.name)}</option>`).join('');
        if (sources.some(source => source.id === current)) select.value = current;
        browseButton.disabled = removeButton.disabled = !sources.length;
        if (!sources.length) details.open = true;
        return data.cached;
      }

      async function browse(url, remember = false) {
        const current = ++generation;
        list.replaceChildren();
        status.textContent = '正在读取书库…';
        try {
          const result = await request('browse', { id: select.value, url });
          if (current !== generation || !modal.isConnected) return;
          if (remember) history.push(result.location);
          back.hidden = history.length < 2;
          status.textContent = result.items.length ? '' : '当前目录没有可打开的文件';
          list.innerHTML = result.items.map((entry, i) => `<div class="list-row">
            <strong>${esc(entry.title)}</strong><button type="button" class="btn sm" data-entry="${i}">
            ${entry.kind === 'folder' ? '打开目录' : '缓存并阅读'}</button></div>`).join('');
          list.onclick = async event => {
            const button = event.target.closest('[data-entry]');
            if (!button) return;
            const entry = result.items[Number(button.dataset.entry)];
            if (entry.kind === 'folder') return browse(entry.url, true);
            button.disabled = true;
            status.textContent = '正在下载到本机书库…';
            try {
              const item = await request('cache', { id: select.value, url: entry.url, title: entry.title });
              if (!modal.isConnected || current !== generation) return;
              closeModal();
              openItem(item);
            } catch (err) { status.textContent = err.message; }
            finally { button.disabled = false; }
          };
        } catch (err) {
          if (current === generation) status.textContent = err.message;
        }
      }

      function resetBrowse() {
        ++generation;
        history = [];
        back.hidden = true;
        list.replaceChildren();
      }
      select.onchange = () => { resetBrowse(); status.textContent = ''; };
      browseButton.onclick = () => { resetBrowse(); browse(undefined, true); };
      back.onclick = () => { history.pop(); browse(history.at(-1)); };
      modal.querySelector('[data-remote-edit]').onclick = () => {
        const source = sources.find(entry => entry.id === select.value);
        if (!source) return;
        editId = source.id;
        for (const field of ['type', 'name', 'url', 'username']) form.elements[field].value = source[field];
        form.elements.password.value = '';
        status.textContent = `正在编辑 ${source.name}`;
      };
      modal.querySelector('[data-remote-new]').onclick = () => { form.reset(); editId = null; status.textContent = ''; };
      removeButton.onclick = async () => {
        if (!select.value || !confirm('移除这个远程书库配置？已缓存的文件仍可从本机书库打开。')) return;
        try {
          await request('remove', { id: select.value });
          if (editId === select.value) { editId = null; form.reset(); }
          resetBrowse();
          await loadSources();
          status.textContent = '已移除书库配置';
        } catch (err) { status.textContent = err.message; }
      };
      modal.querySelector('[data-remote-cache]').onclick = async () => {
        resetBrowse();
        const current = generation;
        try {
          const items = await loadSources();
          if (current !== generation || !modal.isConnected) return;
          status.textContent = items.length ? '可离线阅读' : '还没有缓存的文件';
          list.innerHTML = items.map((item, i) => `<div class="list-row">
            <strong>${esc(item.title)}</strong><button class="btn sm" data-cached="${i}">阅读</button></div>`).join('');
          list.onclick = event => {
            const button = event.target.closest('[data-cached]');
            if (button) { closeModal(); openItem(items[Number(button.dataset.cached)]); }
          };
        } catch (err) { status.textContent = err.message; }
      };
      form.onsubmit = async event => {
        event.preventDefault();
        try {
          const source = await request('save', { ...Object.fromEntries(new FormData(form)), id: editId || '' });
          await loadSources(source.id);
          editId = null;
          form.reset();
          details.open = false;
          resetBrowse();
          await browse(undefined, true);
        } catch (err) { status.textContent = err.message; }
      };
      loadSources().catch(err => { status.textContent = err.message; });
    });
  }

  function renderToolsTab() {
    const host = $('#tab-tools');
    const st = state.storage;
    const stats = state.stats;
    const tools = [
      ['compress', 'PDF 高画质压缩', '缩小扫描版和图片型 PDF 的体积', () => openPdfCompressModal(null)],
      ['images', '多图流式拼合 PDF', '从书库选择图片并排列页面', openImageToPdfModal],
      ['bookmark', '书签笔记与 Markdown 导出', '集中查找摘录、书签和阅读笔记', openNotesCenterModal],
      ['book', 'WebDAV 与 OPDS 书库', '浏览远程目录并缓存离线阅读', openRemoteLibrariesModal],
      ['wifi', '局域网主机状态与配对', '连接设备并同步阅读进度', openLanModal]
    ];
    const activity = stats?.heatmap28?.length ? stats.heatmap28 : Array.from({ length: 28 }, () => ({}));
    host.innerHTML = `
      <div class="studio-highlights">
        <section class="bento-card insight-card">
          <div class="bento-heading">
            <span class="feature-icon">${icon('activity', 20)}</span><h2>阅读洞察</h2>
            <span class="streak-pill">${icon('flame', 14)} 连续 ${stats?.streakDays || 0} 天</span>
          </div>
          <div class="insight-metrics">
            <div><span>今日阅读</span><strong>${stats ? formatDuration(stats.todaySeconds) : '—'}</strong></div>
            <div><span>累计阅读</span><strong>${stats ? formatDuration(stats.totalSeconds) : '—'}</strong></div>
          </div>
          <div class="heatmap-grid" aria-label="过去 28 天阅读活动">
            ${activity.map(d => `<span class="hm-cell l${Math.min(4, Math.max(0, Number(d.level) || 0))}"
              title="${d.date ? `${esc(d.date)} · ${formatDuration(d.seconds)}` : '暂无记录'}"></span>`).join('')}
          </div>
          <div class="heatmap-legend"><span>28 天前</span><span>今天</span></div>
          ${Object.keys(stats?.byMediaType || {}).length ? `<div class="insight-types">
            ${Object.entries(stats.byMediaType).map(([type, seconds]) => `<span>${esc(type)} · ${formatDuration(seconds)}</span>`).join('')}
          </div>` : ''}
        </section>
        <section class="bento-card storage-card">
          <div class="bento-heading">
            <span class="feature-icon">${icon('hard-drive', 20)}</span><h2>存储与仓库位置</h2>
            <button class="btn sm subtle" id="st-details">详情 ${icon('chevron-right', 14)}</button>
          </div>
          <div class="storage-metric"><strong>${st ? formatBytes(st.freeBytes) : '—'}</strong><span>磁盘可用</span></div>
          ${storageSegments(st)}
          <div class="storage-summary"><span>书库占用 ${st ? formatBytes(st.appUsedBytes) : '—'}</span><span>磁盘容量 ${st ? formatBytes(st.totalBytes) : '—'}</span></div>
          <div class="storage-card-actions">
            <button class="btn sm" id="st-location">${icon('folder', 15)} 修改仓库位置</button>
            <button class="btn sm" id="st-clean" ${st ? '' : 'disabled'}>${icon('trash', 15)} 清理缓存 ${st?.reclaimableBytes ? `· ${formatBytes(st.reclaimableBytes)}` : ''}</button>
          </div>
        </section>
      </div>
      <div class="studio-actions">${tools.map(([symbol, title, description], i) => `
        <button class="studio-tile" data-tool="${i}">
          <span class="feature-icon tone-${i}">${icon(symbol, 21)}</span>
          <span class="tile-copy"><strong>${title}</strong><small>${description}</small></span>
          ${icon('chevron-right', 17)}
        </button>`).join('')}</div>
      <div class="chip-row studio-shortcuts">
        <button class="btn sm subtle" data-appearance>${icon('palette', 16)} 皮肤与动效</button>
        <button class="btn sm subtle" data-tasks>${icon('activity', 16)} 后台任务</button>
      </div>`;

    host.querySelector('[data-appearance]').onclick = openSkinStudioModal;
    host.querySelector('[data-tasks]').onclick = openTasksModal;
    host.querySelector('#st-details').onclick = openStorageDetails;
    host.querySelector('#st-location').onclick = openStorageLocation;
    host.querySelector('#st-clean').onclick = async e => {
      const button = e.currentTarget;
      button.disabled = true;
      try {
        const res = await api('/api/storage/clean-cache', { method: 'POST' });
        toast(`已清理 ${res.deletedCount || 0} 个缓存文件 · 释放 ${formatBytes(res.freedBytes || 0)}`);
        await loadToolsTab();
      } catch (err) {
        toast(`清理失败：${err.message}`);
      } finally { button.disabled = false; }
    };
    host.querySelectorAll('[data-tool]').forEach(btn => { btn.onclick = tools[Number(btn.dataset.tool)][3]; });
  }

  let storageMoveId = null;

  function setStoragePath(path) {
    if (!path || path === state.storagePath) return;
    state.storagePath = path;
    const button = $('#btn-storage-location');
    button.title = `修改仓库位置 · ${path}`;
    button.querySelector('span:not(.icon)').textContent = path.split(/[\\/]/).filter(Boolean).at(-1) || path;
  }

  function showStorageLocation(location) {
    setStoragePath(location.primaryDir);
    const details = $('#storage-location-details');
    if (!details) return;
    details.querySelector('[data-location-path]').textContent = location.primaryDir;
    details.querySelector('[data-location-metrics]').textContent = `${location.itemCount} 个文件 · ${formatBytes(location.totalBytes)} · 磁盘可用 ${formatBytes(location.freeSpaceBytes)}`;
  }

  function renderStorageMove(task) {
    const form = $('#storage-relocate-form');
    if (!form) return;
    form.querySelector('fieldset').disabled = Boolean(storageMoveId);
    const status = form.querySelector('[data-storage-status]');
    const progress = form.querySelector('progress');
    progress.hidden = !storageMoveId;
    progress.value = Math.max(task?.progress || 0, 0);
    if (task || storageMoveId) {
      status.textContent = task?.status && task.status !== 'RUNNING'
        ? task.resultMessage || TASK_STATUS[task.status] : task?.detail || '正在准备搬运…';
    }
  }

  async function openStorageLocation() {
    try {
      const location = await api('/api/storage/location');
      openModal('修改本机书库仓库位置', `
        <div id="storage-location-details" class="storage-location-details">
          <span class="muted">当前位置</span>
          <strong data-location-path></strong>
          <span class="muted" data-location-metrics></span>
        </div>
        <form id="storage-relocate-form" class="storage-relocate-form">
          <fieldset>
            <label for="storage-target">新仓库位置</label>
            <div class="storage-target-row">
              <input type="text" id="storage-target" class="text-input" autocomplete="off" spellcheck="false" required />
              <button class="btn" type="button" id="storage-pick" ${location.canPickFolder ? '' : 'disabled'}>${icon('folder', 16)} 选择文件夹</button>
            </div>
            <label class="storage-migrate-choice">
              <input type="checkbox" id="storage-migrate" checked />
              <span>自动将现有文件搬运到新位置（含阅读进度、书签与私密保险箱）</span>
            </label>
            <p class="muted">不勾选则保留原位置文件不动，仅将新位置设为当前书库</p>
            <button class="btn primary" type="submit">确认修改</button>
          </fieldset>
          <progress aria-label="仓库搬运进度" max="1" hidden></progress>
          <div class="muted" role="status" data-storage-status></div>
        </form>`, modal => {
        showStorageLocation(location);
        const form = modal.querySelector('form');
        const fields = form.querySelector('fieldset');
        const input = form.querySelector('#storage-target');
        const pick = form.querySelector('#storage-pick');
        const status = form.querySelector('[data-storage-status]');
        renderStorageMove(state.tasks.find(task => task.id === storageMoveId));
        pick.onclick = async () => {
          pick.disabled = true;
          status.textContent = '';
          try {
            const result = await api('/api/storage/pick-folder', { method: 'POST' });
            if (!result.cancelled) input.value = result.path;
          } catch (error) {
            status.textContent = error.message;
          } finally { pick.disabled = false; }
        };
        form.onsubmit = async event => {
          event.preventDefault();
          if (storageMoveId) return;
          const targetDir = input.value.trim();
          if (!targetDir) { input.focus(); return; }
          fields.disabled = true;
          status.textContent = '正在验证目标文件夹…';
          try {
            const result = await api('/api/storage/relocate', {
              method: 'POST', body: JSON.stringify({ targetDir, migrateFiles: form.querySelector('#storage-migrate').checked })
            });
            storageMoveId = result.taskId;
            renderStorageMove();
            await pollTasks();
          } catch (error) {
            status.textContent = error.message;
            fields.disabled = false;
          }
        };
      });
    } catch (error) { toast(`无法读取仓库位置：${error.message}`); }
  }

  function openStorageDetails() {
    const st = state.storage;
    const win = isWindowsHost();
    openModal('存储详情', `
      <div class="detail-toolbar">
        <span class="muted">${st ? `磁盘可用 ${formatBytes(st.freeBytes)} / ${formatBytes(st.totalBytes)}${win ? ' · 清理默认移到回收站' : ''}` : '暂无存储数据'}</span>
        <button class="btn sm" id="st-refresh">${icon('refresh', 15)} 重新测量</button>
      </div>
      ${st ? `
        ${storageSegments(st)}
        <div class="chip-row">${st.buckets.map(b => `<span class="tag-pill"><i class="bucket-dot" style="background:${storageColor(b.color)}"></i>
          ${esc(b.label)} · ${formatBytes(b.bytes)} · ${b.count} 项</span>`).join('')}</div>
        <h3>重复文件</h3>
        ${st.duplicatesVerified ? (st.duplicates.length ? '<p class="muted">已通过 SHA-256 核对，请按标题与分类在书库中选择保留项。</p>' :
          '<p class="muted">未检出相同内容。</p>') :
          '<button class="btn" id="verify-files">核对相同大小的文件内容</button>'}
        ${st.duplicatesVerified ? st.duplicates.map(g =>
          `<div class="list-row"><strong>${esc(g.mediaType)} · ${formatBytes(g.sizeBytes)}</strong>
           <div class="muted">${g.items.map(x => esc(x.title) + ' · ' + esc(folderName(x))).join('<br>')}</div></div>`
        ).join('') : ''}
        <h3>大文件</h3>
        <div class="list-table">${st.largestFiles.slice(0, 8).map(f => `
          <div class="list-row">
            <div><strong>${esc(f.title)}</strong><div class="muted">${esc(f.mediaType)} · ${formatBytes(f.sizeBytes)} · ${esc(folderName(f))}</div></div>
            <div class="filter-actions">
              ${f.mediaType === 'PDF' ? `<button class="btn sm storage-compress" data-id="${esc(f.id)}">压缩</button>` : ''}
              <button class="btn sm ${win ? 'primary' : 'danger'} storage-delete" data-id="${esc(f.id)}" data-title="${esc(f.title)}" data-media-type="${esc(f.mediaType)}">${win ? '移到回收站' : '删除'}</button>
            </div>
          </div>`).join('') || '<span class="muted">暂无文件</span>'}</div>` : ''}`, m => {
      m.querySelector('#verify-files')?.addEventListener('click', async e => {
        const btn = e.currentTarget;
        btn.disabled = true;
        btn.textContent = '正在逐个核对内容…';
        try {
          const report = await api('/api/storage/analyze?verify=1');
          if (!m.isConnected) return;
          state.storage = report;
          openStorageDetails();
        } catch (err) {
          toast('检查未完成，请稍后重试');
          btn.disabled = false;
          btn.textContent = '重新检查';
        }
      });
      m.querySelector('#st-refresh').onclick = async e => {
        e.currentTarget.disabled = true;
        await loadToolsTab();
        if (m.isConnected) openStorageDetails();
      };
      m.querySelectorAll('.storage-compress').forEach(b => {
        b.onclick = () => openPdfCompressModal(state.catalog.find(x => x.id === b.dataset.id));
      });
      m.querySelectorAll('.storage-delete').forEach(b => {
        b.onclick = async () => {
          if (b.disabled) return;
          const item = state.catalog.find(x => x.id === b.dataset.id) || {
            id: b.dataset.id,
            title: b.dataset.title || '该文件',
            mediaType: b.dataset.mediaType || ''
          };
          b.disabled = true;
          try {
            if (win) {
              await recycleLocalFile(item, {
                confirmText: `将「${item.title}」移到 Windows 回收站？清空系统回收站后才会释放空间。`,
                onSuccess: async () => {
                  await refreshCatalog();
                  await loadToolsTab();
                  if (m.isConnected) openStorageDetails();
                }
              });
            } else {
              await openPermanentDeleteModal(item, {
                onSuccess: async () => {
                  await refreshCatalog();
                  await loadToolsTab();
                  openStorageDetails();
                },
                onCancel: () => openStorageDetails()
              });
            }
          } finally {
            if (b.isConnected) b.disabled = false;
          }
        };
      });
    });
  }

  function openLanModal() {
    openModal('局域网互联', `
      <div class="detail-toolbar">
        <div><strong>${esc(state.info?.deviceName || '本机')}</strong>
          <div class="muted">${state.info ? `HTTP 端口 ${state.info.port} · ${state.catalog.length} 项共享内容` : '正在读取主机信息'}</div>
        </div>
        <button class="btn primary" id="lan-pair">${icon('plus', 17)} 连接新仓库</button>
      </div>
      ${lanDiagnosticsCard()}
      <div class="list-table" data-interconnect-peers="manage"></div>`, m => {
      m.querySelector('#lan-pair').onclick = openConnectRepoModal;
      mountInterconnect(m);
    });
  }


  function openPdfCompressModal(preselected) {
    const pdfs = state.catalog.filter(x => x.mediaType === 'PDF');
    if (!pdfs.length) { toast('书库中暂无 PDF 文件'); return; }
    openModal('大体积 PDF 高画质压缩', `
      <label>目标 PDF 文件
        <select id="cmp-pdf-sel" class="select-input" style="width:100%;margin-top:6px;">
          ${pdfs.map(p => `<option value="${esc(p.id)}" ${preselected?.id === p.id ? 'selected' : ''}>${esc(p.title)} (${formatBytes(p.fileSizeBytes)})</option>`).join('')}
        </select>
      </label>
      <div class="chip-row" id="cmp-presets">
        <button class="chip" data-p="high_quality" data-d="2200" data-q="84" data-g="0">高清保真</button>
        <button class="chip active" data-p="balanced" data-d="1600" data-q="72" data-g="0">均衡推荐</button>
        <button class="chip" data-p="compact" data-d="1200" data-q="56" data-g="0">极致瘦身</button>
        <button class="chip" data-p="grayscale_doc" data-d="1500" data-q="64" data-g="1">黑白文档</button>
      </div>
      <label>最大边长：<strong id="cmp-dim-v">1600px</strong>
        <input id="cmp-dim" type="range" min="900" max="2800" step="100" value="1600" style="width:100%;" />
      </label>
      <label>JPEG 画质：<strong id="cmp-q-v">72%</strong>
        <input id="cmp-q" type="range" min="35" max="92" value="72" style="width:100%;" />
      </label>
      <label style="display:flex;align-items:center;gap:8px;"><input id="cmp-gray" type="checkbox" /> 转为灰度黑白（适合扫描讲义/教材）</label>
      <label style="display:flex;align-items:center;gap:8px;"><input id="cmp-replace" type="checkbox" /> 压缩完成后原子覆盖原文件释放空间</label>
      <button class="btn primary" id="cmp-start">加入后台任务并开始压缩</button>
    `, (m) => {
      let preset = 'balanced';
      const dim = m.querySelector('#cmp-dim'), q = m.querySelector('#cmp-q'), gray = m.querySelector('#cmp-gray');
      dim.oninput = () => { m.querySelector('#cmp-dim-v').textContent = `${dim.value}px`; };
      q.oninput = () => { m.querySelector('#cmp-q-v').textContent = `${q.value}%`; };
      m.querySelectorAll('#cmp-presets .chip').forEach(c => {
        c.onclick = () => {
          preset = c.dataset.p;
          dim.value = c.dataset.d; q.value = c.dataset.q; gray.checked = c.dataset.g === '1';
          dim.oninput(); q.oninput();
          m.querySelectorAll('#cmp-presets .chip').forEach(x => x.classList.toggle('active', x === c));
        };
      });
      m.querySelector('#cmp-start').onclick = async () => {
        await api('/api/tools/pdf-compress', {
          method: 'POST',
          body: JSON.stringify({
            itemId: m.querySelector('#cmp-pdf-sel').value,
            preset,
            maxDim: Number(dim.value),
            jpegQuality: Number(q.value),
            grayscale: gray.checked,
            replaceOriginal: m.querySelector('#cmp-replace').checked
          })
        });
        closeModal();
        toast('已提交至后台任务中心，切页不中断');
        pollTasks();
      };
    });
  }

  function openImageToPdfModal() {
    const imgs = state.catalog.filter(x => x.mediaType === 'IMAGE');
    if (!imgs.length) { toast('书库中暂无图片，请先拖拽导入图片'); return; }
    openModal('多图流式拼合 PDF', `
      <input id="i2p-title" class="text-input" value="图集_${new Date().toISOString().slice(0, 10)}" placeholder="输出 PDF 书名" />
      <div class="list-table" style="max-height:300px;overflow-y:auto;">
        ${imgs.map(im => `
          <label class="list-row" style="cursor:pointer;">
            <span><input type="checkbox" class="i2p-chk" value="${esc(im.id)}" checked /> ${esc(im.title)}</span>
            <span class="muted">${formatBytes(im.fileSizeBytes)}</span>
          </label>
        `).join('')}
      </div>
      <button class="btn primary" id="i2p-go">后台拼合生成 PDF</button>
    `, (m) => {
      m.querySelector('#i2p-go').onclick = async () => {
        const ids = Array.from(m.querySelectorAll('.i2p-chk:checked')).map(x => x.value);
        if (!ids.length) { toast('请至少选择 1 张图片'); return; }
        await api('/api/tools/images-to-pdf', {
          method: 'POST',
          body: JSON.stringify({ itemIds: ids, outputTitle: m.querySelector('#i2p-title').value.trim() || '图集', jpegQuality: 86 })
        });
        closeModal();
        toast('已加入后台任务：正在流式拼合 PDF');
        pollTasks();
      };
    });
  }

  /* =======================================================================
     SKIN STUDIO & BACKGROUND TASK CENTER MODALS
     ======================================================================= */
  const SKIN_FORMAT = 'myreader-desktop-skin-v2';
  const SKIN_DEFAULT = { skinId: 'paper_light', fxMode: 'none', fontScale: 1, accentOverride: '',
    readingSurface: 'follow', uiShape: 'soft' };
  function desktopSkin(value) {
    const legacy = value?.format === 'myreader-desktop-skin-v1';
    if ((!legacy && value?.format !== SKIN_FORMAT) || !SKINS.some(sk => sk.id === value.skinId) ||
        !['none', 'particles', 'aurora'].includes(value.fxMode) ||
        typeof value.accentOverride !== 'string' ||
        (value.accentOverride !== '' && !/^#[0-9a-f]{6}$/i.test(value.accentOverride)) ||
        !Number.isFinite(value.fontScale) || value.fontScale < .85 || value.fontScale > 1.25 ||
        (!legacy && (!hasOption(value.readingSurface, READING_SURFACES) || !hasOption(value.uiShape, UI_SHAPES)))) {
      throw new Error('无效的桌面皮肤');
    }
    return { skinId: value.skinId, fxMode: value.fxMode, accentOverride: value.accentOverride,
      fontScale: value.fontScale, readingSurface: legacy ? 'follow' : value.readingSurface,
      uiShape: legacy ? 'soft' : value.uiShape };
  }
  function appearanceProfiles(prefs) {
    const profiles = Array.isArray(prefs) ? prefs.slice(0,8) : [];
    return profiles.flatMap(row => {
      if(typeof row?.name !== 'string' || !row.name.trim() || row.name.length > 28) return [];
      try {return [{name:row.name, preset:desktopSkin({format:SKIN_FORMAT,...row.preset})}];}
      catch {return [];}
    });
  }

  function openSkinStudioModal() {
    const s = state.settings;
    let profiles = appearanceProfiles(s.skinProfiles);
    const copy = uiText;
    const optionList = (values, selected) => Object.entries(values).map(([key,label]) =>
      `<option value="${key}" ${key === selected ? 'selected' : ''}>${copy(label)}</option>`).join('');
    function snapshot() {
      const now=state.settings;
      return desktopSkin({format:SKIN_FORMAT, ...Object.fromEntries(Object.entries(SKIN_DEFAULT)
        .map(([k,v])=>[k,now[k] ?? v]))});
    }
    const accent = s.accentOverride || getComputedStyle(document.documentElement).getPropertyValue('--accent').trim();
    openModal(copy('皮肤与动效工坊'), `
      <section class="skin-section" aria-label="${copy('应用外观')}">
        <div class="skin-section-title"><strong>${copy('应用外观')}</strong> <span class="muted">${copy('书库、导航与标题栏')}</span></div>
        <div class="skin-grid">
          ${SKINS.map(sk => `
            <button class="skin-choice" data-skin="${sk.id}" data-skin-pick="${sk.id}" aria-pressed="${s.skinId === sk.id}">
              <span class="skin-sample"><span></span>${s.skinId === sk.id ? icon('check', 14) : ''}</span>
              <strong>${copy(sk.name)}</strong>
              <span class="muted">${copy(sk.desc)}</span>
            </button>
          `).join('')}
        </div>
        <div class="skin-controls">
          <label>${copy('强调色')} <input id="skin-accent" type="color" value="${esc(accent)}" /></label>
          <button class="btn sm" id="skin-accent-reset">${copy('使用预设色')}</button>
          <label>${copy('界面缩放')} <strong id="skin-fs-lbl">${Math.round((s.fontScale || 1) * 100)}%</strong>
            <input id="skin-fs" type="range" min="0.85" max="1.25" step="0.05" value="${s.fontScale || 1}" />
          </label>
          <label>${copy('界面圆角')} <select id="skin-shape" class="select-input">${optionList(UI_SHAPES,s.uiShape)}</select></label>
        </div>
        <div class="chip-row">
          <span class="muted">${copy('动态背景')}</span>
          ${Object.entries({none:'静谧无动效',particles:'流光微粒',aurora:'极光柔晕'}).map(([id,label]) =>
            `<button class="chip ${s.fxMode===id?'active':''}" data-fx="${id}">${copy(label)}</button>`).join('')}
        </div>
      </section>
      <section class="skin-section" aria-label="${copy('独立阅读背景')}">
        <div class="skin-section-title"><strong>${copy('独立阅读背景')}</strong></div>
        <label class="skin-reading-controls">${copy('阅读纸色')}
          <select id="skin-reading" class="select-input">${optionList(READING_SURFACES,s.readingSurface)}</select>
        </label>
        <div class="skin-reading-preview" data-user-content><strong>Aa　沿河图记</strong><span>石阶上的风，从傍晚吹到河面。 Read at your pace.</span></div>
        <span class="muted">${copy('阅读背景不更改图片 PDF、漫画和视频的原色。')}</span>
      </section>
      <section class="skin-section" aria-label="${copy('我的搭配')}">
        <div class="skin-section-title"><strong>${copy('我的搭配')}</strong> <span class="muted">${copy('保存当前外观和阅读纸色')}</span></div>
        <div class="skin-custom">
          <input id="skin-custom-name" class="text-input" maxlength="28" placeholder="${copy('例如：深夜阅读')}" aria-label="${copy('搭配名称')}">
          <button class="btn sm" id="skin-save-custom">${copy('保存搭配')}</button>
        </div>
        <div id="skin-custom-list" class="skin-custom-list"></div>
        <div class="filter-actions">
          <button class="btn sm" id="skin-export">${copy('导出桌面皮肤')}</button>
          <button class="btn sm" id="skin-import">${copy('导入桌面皮肤')}</button>
          <button class="btn sm" id="skin-default">${copy('恢复默认外观')}</button>
          <input id="skin-file" type="file" accept=".json" hidden />
        </div>
        <div class="muted" role="status" id="skin-status">${copy('改动即时预览。视频和阅读时暂停背景动效。')}</div>
      </section>
    `, (m) => {
      m.classList.add('skin-workbench');
      const fileInput = m.querySelector('#skin-file'), status=m.querySelector('#skin-status');
      const btnGrid=m.querySelector('.skin-grid');
      function setOptions() {
        const s=state.settings;
        for(const b of btnGrid.querySelectorAll('[data-skin-pick]')) {
          const selected=b.dataset.skinPick===s.skinId;
          b.setAttribute('aria-pressed',String(selected));
          b.querySelector('.skin-sample .icon')?.remove();
          if(selected) b.querySelector('.skin-sample').insertAdjacentHTML('beforeend',icon('check',14));
        }
        for(const b of m.querySelectorAll('[data-fx]')) b.classList.toggle('active',b.dataset.fx===s.fxMode);
        m.querySelector('#skin-accent').value=s.accentOverride||getComputedStyle(document.documentElement).getPropertyValue('--accent').trim();
        m.querySelector('#skin-fs').value=s.fontScale;
        m.querySelector('#skin-fs-lbl').textContent=Math.round(s.fontScale*100)+'%';
        m.querySelector('#skin-shape').value=s.uiShape;
        m.querySelector('#skin-reading').value=s.readingSurface;
      }
      function modify(values) { const request=updateSettings(values); setOptions(); return request; }
      function renderProfiles() {
        m.querySelector('#skin-custom-list').innerHTML=profiles.map((p,i)=>`<span class="skin-custom-row">
          <button class="chip" type="button" data-skin-apply="${i}"><span data-user-content>${esc(p.name)}</span></button>
          <button class="btn sm" type="button" data-skin-remove="${i}" aria-label="${copy('移除此搭配')}">${icon('x',14)}</button>
        </span>`).join('');
      }
      renderProfiles();
      m.querySelector('#skin-custom-list').onclick=e=>{
        const apply=e.target.closest('[data-skin-apply]'), remove=e.target.closest('[data-skin-remove]');
        if(apply) modify(profiles[Number(apply.dataset.skinApply)].preset);
        if(remove) { profiles=profiles.filter((_,i)=>i!==Number(remove.dataset.skinRemove)); updateSettings({skinProfiles:profiles}); renderProfiles(); }
      };
      const field=m.querySelector('#skin-custom-name');
      m.querySelector('#skin-save-custom').onclick=()=>{
        const name=field.value.trim();
        if(!name) {status.textContent=copy('请填写搭配名称。');field.focus();return;}
        if(profiles.some(p=>p.name===name)) {status.textContent=copy('已有同名搭配。');return;}
        if(profiles.length>=8) {status.textContent=copy('最多保存八套搭配。');return;}
        profiles=[...profiles,{name,preset:snapshot()}];
        field.value='';
        updateSettings({skinProfiles:profiles});
        renderProfiles();
        status.textContent=copy('已保存搭配。');
      };
      m.querySelector('#skin-export').onclick = () => {
        try {
          const preset = snapshot();
          const link = document.createElement('a');
          link.href = URL.createObjectURL(new Blob([JSON.stringify({ format:SKIN_FORMAT, ...preset }, null, 2)], { type: 'application/json' }));
          link.download = 'MyReader-' + preset.skinId + '.json';
          link.click();
          setTimeout(() => URL.revokeObjectURL(link.href), 30000);
        } catch { status.textContent = copy('外观参数异常，请恢复默认外观后再试。'); }
      };
      m.querySelector('#skin-import').onclick = () => fileInput.click();
      fileInput.onchange = async () => {
        const file=fileInput.files?.[0];
        fileInput.value='';
        if(!file)return;
        try {
          if(file.size>16384)throw new Error('size');
          const preset=desktopSkin(JSON.parse(await file.text()));
          const name=copy(SKINS.find(sk=>sk.id===preset.skinId).name);
          if(m.isConnected && confirm(copy('应用桌面皮肤？')+' '+name)) modify(preset);
        } catch {status.textContent=copy('无法识别此桌面皮肤，请使用 MyReader 导出的 JSON 文件。');}
      };
      m.querySelector('#skin-default').onclick=()=>modify(SKIN_DEFAULT);
      btnGrid.onclick=e=>{const b=e.target.closest('[data-skin-pick]');if(b) modify({skinId:b.dataset.skinPick});};
      m.querySelectorAll('[data-fx]').forEach(b=>{b.onclick=()=>modify({fxMode:b.dataset.fx});});
      m.querySelector('#skin-accent').oninput=e=>updateSettings({accentOverride:e.target.value});
      m.querySelector('#skin-accent-reset').onclick=()=>modify({accentOverride:''});
      m.querySelector('#skin-fs').oninput=e=>{
        const v=Number(e.target.value);
        m.querySelector('#skin-fs-lbl').textContent=Math.round(v*100)+'%';
        updateSettings({fontScale:v});
      };
      m.querySelector('#skin-reading').onchange=e=>modify({readingSurface:e.target.value});
      m.querySelector('#skin-shape').onchange=e=>modify({uiShape:e.target.value});
    });
  }

  const TASK_NAMES = { PDF_COMPRESS: '压缩 PDF', PDF_STITCH: '图片拼合 PDF', LAN_DOWNLOAD: '保存远程文件', COMIC_DOWNLOAD: '打包漫画' };
  const TASK_STATUS = { RUNNING: '运行中', COMPLETED: '已完成', CANCELLED: '已取消', FAILED: '失败' };
  const taskName = task => TASK_NAMES[task.kind] || task.title;

  function openTasksModal() {
    openModal('后台任务中心', `
      <div style="display:flex;justify-content:space-between;align-items:center;">
        <span class="muted">任务在独立线程池运行，切换页面或阅读书籍均不会中断</span>
        <button class="btn sm" id="tasks-clear-btn">清空已完成</button>
      </div>
      <div class="list-table" id="tasks-modal-list">
        ${state.tasks.length === 0 ? '<div class="muted">当前暂无后台任务</div>' : state.tasks.map(t => `
          <div class="list-row" style="flex-direction:column;align-items:stretch;gap:6px;">
            <div style="display:flex;justify-content:space-between;align-items:center;">
              <strong>${esc(taskName(t))} <span class="tag-pill">${esc(TASK_STATUS[t.status] || t.status)}</span></strong>
              ${t.status === 'RUNNING' ? `<button class="btn sm danger task-cancel-btn" data-tid="${esc(t.id)}">取消</button>` : ''}
            </div>
            <div class="muted">${esc(t.detail || t.resultMessage || t.subtitle || '')}</div>
            ${progressBar(percent(t.progress), '任务进度')}
          </div>
        `).join('')}
      </div>
    `, (m) => {
      m.querySelector('#tasks-clear-btn').onclick = async () => {
        await api('/api/tasks/clear', { method: 'POST' });
        await pollTasks();
        openTasksModal();
      };
      m.querySelectorAll('.task-cancel-btn').forEach(b => {
        b.onclick = async () => {
          await api(`/api/tasks/${encodeURIComponent(b.dataset.tid)}/cancel`, { method: 'POST' });
          await pollTasks();
          openTasksModal();
        };
      });
    });
  }

  let taskRequest = 0;
  let tasksLoaded = false;
  async function pollTasks() {
    const request = ++taskRequest;
    try {
      const data = await api('/api/tasks');
      if (request !== taskRequest) return;
      const previous = new Map(state.tasks.map(task => [task.id, task.status]));
      state.tasks = data.tasks || [];
      const running = state.tasks.filter(t => t.status === 'RUNNING');
      const capsule = $('#task-capsule');
      const badge = $('#rail-task-badge');
      if (storageMoveId) {
        const move = state.tasks.find(task => task.id === storageMoveId);
        if (move?.status !== 'RUNNING') {
          storageMoveId = null;
          renderStorageMove(move);
          if (move?.status === 'COMPLETED' || !move) {
            pollLibraryVersion();
          }
          if (move) toast(move.resultMessage || TASK_STATUS[move.status]);
        } else renderStorageMove(move);
      }

      if (running.length > 0) {
        const avg = Math.round((running.reduce((a, b) => a + Math.max(0, b.progress || 0), 0) / running.length) * 100);
        capsule.classList.remove('hidden');
        $('#task-capsule-text').textContent = running.length === 1 ? taskName(running[0]) : `${running.length} 个后台任务运行中`;
        $('#task-capsule-pct').textContent = `${avg}%`;
        badge.classList.remove('hidden');
        badge.title = `${running.length} 个任务运行中`;
      } else {
        capsule.classList.add('hidden');
        badge.classList.add('hidden');
      }
      if (tasksLoaded && state.tasks.some(t => t.kind !== 'STORAGE_RELOCATE' && t.status !== 'RUNNING' && previous.get(t.id) !== t.status)) {
        refreshCatalog();
        if (state.tab === 'tools') loadToolsTab();
        for (const task of state.tasks) {
          if (task.kind !== 'COMIC_DOWNLOAD' || task.status === 'RUNNING' || previous.get(task.id) === task.status) continue;
          toast(task.status === 'COMPLETED' ? `《${task.subtitle}》已打包到书库`
            : `《${task.subtitle}》${TASK_STATUS[task.status]}：${task.resultMessage}`);
        }
      }
      tasksLoaded = true;
    } catch {}
  }

  /* =======================================================================
     NAVIGATION, GLOBAL DRAG-DROP & BOOTSTRAP
     ======================================================================= */
  const TAB_TITLES = { bookshelf: '本机书库', novel: '发现', vault: '私密空间', tools: '工坊与洞察' };

  function renderRepositories() {
    const host = $('#repo-list');
    const current = state.tab === 'bookshelf' ? state.activeRepoKey : '';
    const local = { name: '本机书库', count: state.catalog.length, key: 'local', symbol: 'laptop' };
    const peers = state.lanPeers.map(p => ({
      name: p.deviceName || p.host,
      count: (p.manual ? remoteCounts.get(peerKey(p)) : null) ?? p.itemCount ?? remoteCounts.get(peerKey(p)),
      key: peerKey(p),
      symbol: p.isPcHost ? 'laptop' : 'smartphone',
      online: peerAvailability(p),
      link: p.paired ? interconnectStatus(p).label : ''
    }));
    const markup = [local, ...peers].map(repo => {
      const status = repo.online === undefined ? '' : repo.online ? '在线' : '离线';
      return `<button class="repo-button" data-repo="${esc(repo.key)}" aria-current="${current === repo.key ? 'page' : 'false'}"
          title="${esc([repo.name, status, repo.link].filter(Boolean).join(' · '))}">
        ${icon(repo.symbol, 17)}<span class="repo-name">${esc(repo.name)}</span>
        ${status ? `<span class="repo-dot ${repo.online ? 'online' : ''}" role="img" aria-label="${status}"></span>` : ''}
        <span class="repo-count">${repo.count ?? '–'}</span>
      </button>`;
    }).join('');
    if (host.dataset.markup === markup) return;
    const focused = document.activeElement?.dataset.repo;
    const locationButton = $('#btn-storage-location');
    const locationFocused = document.activeElement === locationButton;
    host.innerHTML = markup;
    host.firstElementChild.after(locationButton);
    host.dataset.markup = markup;
    if (focused) Array.from(host.children).find(b => b.dataset.repo === focused)?.focus({ preventScroll: true });
    if (locationFocused) locationButton.focus({ preventScroll: true });
  }

  function renderRailStorage() {
    const free = state.storage?.freeBytes ?? state.info?.freeSpaceBytes;
    const total = state.storage?.totalBytes ?? state.info?.totalSpaceBytes;
    $('#rail-storage-text').textContent = free >= 0 ? `本机剩余 ${formatBytes(free)}` : '本机存储';
    const used = total > 0 && free >= 0 ? percent(1 - free / total) : 0;
    const bar = $('#rail-storage-bar');
    bar.setAttribute('role', 'progressbar');
    bar.setAttribute('aria-label', '本机存储已用');
    bar.setAttribute('aria-valuenow', used);
    bar.firstElementChild.style.width = `${used}%`;
  }

  function renderShelfLocation(shelf, peer) {
    $('#shelf-location').classList.toggle('hidden', !shelf || (!peer && !state.folderFilter && state.category === 'ALL' && state.smartShelf === 'all'));
    if (!shelf) return;
    $('#location-local').classList.toggle('hidden', !peer);
    const path = $('#location-path');
    const segments = [['repo', peer ? peer.deviceName || peer.host : TAB_TITLES.bookshelf]];
    if (state.folderFilter) segments.push(['folder', state.folderFilter]);
    if (state.category !== 'ALL') segments.push(['format', CATEGORIES.find(([id]) => id === state.category)?.[1] || state.category]);
    if (!peer && state.smartShelf !== 'all') segments.push(['smart', SMART_SHELVES.find(([id]) => id === state.smartShelf)?.[1] || '动态书架']);
    const key = JSON.stringify(segments);
    if (path.dataset.key === key) return;
    path.dataset.key = key;
    path.innerHTML = segments.map(([level, label], index) => `<li>
      ${index ? icon('chevron-right', 12) : ''}
      <button type="button" data-level="${level}" title="${esc(label)}" ${index === segments.length - 1 ? 'aria-current="location"' : ''}>${esc(label)}</button>
    </li>`).join('');
  }

  function renderWorkspace() {
    const shelf = state.tab === 'bookshelf';
    const peer = shelf ? getActivePeer() : null;
    $('#page-title').textContent = peer ? peer.deviceName || peer.host : TAB_TITLES[state.tab];
    const tag = $('#page-subtitle');
    tag.classList.toggle('hidden', !peer);
    tag.textContent = peer ? '远程实时仓库' : '';
    const actions = $('#topbar-actions');
    actions.classList.toggle('hidden', !shelf);
    const primary = $('#btn-workspace-primary');
    const label = peer ? state.remoteError ? '重新连接' : '同步进度' : '导入';
    if (primary.dataset.label !== label) {
      primary.dataset.label = label;
      primary.innerHTML = `${icon(peer ? state.remoteError ? 'refresh' : 'sync' : 'plus', 17)}<span>${label}</span>`;
    }
    $('#workspace-back').classList.toggle('hidden', shelf && !peer && !state.batch.active &&
      !state.searchQuery && !state.folderFilter && state.category === 'ALL' && state.smartShelf === 'all');
    renderShelfLocation(shelf, peer);
    renderRepositories();
  }

  function openWorkspaceMenu() {
    const peer = getActivePeer();
    openModal(peer ? peer.deviceName || peer.host : '本机书库操作', `<div class="modal-action-stack">
      <div class="view-toggle" aria-label="书库视图" role="group">
        ${[['auto', '自适应', 'laptop'], ['grid', '封面', 'grid'], ['list', '列表', 'list']].map(([view, label, glyph]) =>
          `<button data-view="${view}" aria-pressed="${state.preferredView === view}">${icon(glyph, 16)} ${label}</button>`).join('')}
      </div>
      <button class="btn" id="btn-cover-visibility" aria-pressed="${state.settings.hideCovers}">${icon(state.settings.hideCovers ? 'eye' : 'eye-off')} ${state.settings.hideCovers ? '显示封面' : '隐藏封面'}</button>
      <button class="btn" id="btn-batch-select" ${state.batch.busy ? 'disabled' : ''}>${icon('select')} ${state.batch.active ? '退出多选' : '批量选择'}</button>
      ${!peer ? `<button class="btn" id="workspace-folder">${icon('folder-plus')} 新建文件夹</button>` : ''}
      ${!peer && window.pywebview?.api ? `<button class="btn" id="workspace-open-folder">${icon('folder')} 添加文件夹</button>` : ''}
      ${!peer && window.pywebview?.api && rememberWorkspace ? `<button class="btn" id="workspace-resume-tabs">${icon('book')} 恢复上次阅读工作区</button>` : ''}
      ${!peer ? `<button class="btn" id="workspace-subscriptions">${icon('star')} 追更书架</button>` : ''}
      <button class="btn" id="workspace-refresh">${icon('refresh')} ${peer ? '刷新目录' : '重新扫描文件'}</button>
      ${peer ? `<button class="btn danger" id="workspace-remove">${icon('x')} 移除仓库</button>` : ''}
    </div>`, m => {
      m.querySelector('#workspace-folder')?.addEventListener('click', () => { closeModal(); openNewFolderModal(); });
      m.querySelector('#btn-batch-select').onclick = () => { closeModal(); toggleBatch(); };
      m.querySelector('#btn-cover-visibility').onclick = () => { closeModal(); toggleCovers(); };
      m.querySelectorAll('[data-view]').forEach(btn => {
        btn.onclick = () => {
          state.preferredView = btn.dataset.view;
          writeLocal('myreader.shelfView', state.preferredView);
          closeModal();
          applyShelfView();
        };
      });
      m.querySelector('#workspace-open-folder')?.addEventListener('click', () => { closeModal(); chooseDesktopPaths(true); });
      m.querySelector('#workspace-resume-tabs')?.addEventListener('click', () => { closeModal(); restoreReaderWorkspace(); });
      m.querySelector('#workspace-subscriptions')?.addEventListener('click', () => {
        closeModal();
        state.novel.readsExpanded.add(state.novel.type);
        switchTab('novel');
        $('#tab-novel .online-reads summary')?.focus({ preventScroll: true });
      });
      m.querySelector('#workspace-refresh').onclick = async () => {
        closeModal();
        try {
          if (peer) await loadActiveRemoteCatalog(peer);
          else {
            await api('/api/library/rescan', { method: 'POST' });
            await refreshCatalog();
            toast('书库已重新扫描');
          }
        } catch (e) { toast(`刷新失败：${e.message}`); }
      };
      m.querySelector('#workspace-remove')?.addEventListener('click', async () => {
        try {
          await api('/api/lan/peers/remove', { method: 'POST', body: JSON.stringify(peerAddress(peer)) });
          closeModal();
          selectRepository('local');
          await refreshPeers();
          toast(`已移除仓库：${peer.deviceName || peer.host}`);
        } catch (e) { toast(`无法移除仓库：${e.message}`); }
      });
    });
  }

  function switchTab(tab) {
    if (state.tab === 'novel' && tab !== 'novel' && state.novel.detail?.loading) {
      state.novel.detail = null;
      state.novel.showDetail = false;
    }
    if (state.tab === 'vault' && tab !== 'vault') $('#tab-vault form')?.reset();
    state.tab = tab;
    document.querySelectorAll('.nav-btn').forEach(b => {
      const active = b.dataset.tab === tab;
      b.classList.toggle('active', active);
      if (active) b.setAttribute('aria-current', 'page');
      else b.removeAttribute('aria-current');
    });
    document.querySelectorAll('.tab-panel').forEach(p => p.classList.toggle('active', p.id === `tab-${tab}`));
    renderWorkspace();

    if (tab === 'bookshelf') renderBookshelf();
    else if (tab === 'novel') { renderNovelTab(); loadNovelTab(); loadOnlineReads(); }
    else if (tab === 'vault') loadVaultTab();
    else if (tab === 'tools') { renderToolsTab(); loadToolsTab(); }
  }


  function openNotesCenterModal() {
    return openNotesCenter({
      api, openModal, closeModal, toast, esc, icon,
      openSource: note => {
        const item = localItemsById.get(note.itemId);
        if (!item || item.vaulted || normalizeMediaType(item.mediaType) !== normalizeMediaType(note.mediaType) ||
            !Number.isSafeInteger(note.position) || note.position < 0) {
          toast('原文已移除或无法定位');
          return;
        }
        closeModal();
        launchItem({ ...item, lastPosition: note.position }, null, openNotesCenterModal, null, null, true);
        toast('查看原文，不改动阅读进度');
      }
    });
  }

  let peerRequest = 0;
  async function refreshPeers() {
    const request = ++peerRequest;
    try {
      const data = await api('/api/lan/peers');
      if (request !== peerRequest) return;
      const previous = getActivePeer();
      state.lanPeers = data.peers || [];
      let advertised = getActivePeer();
      if (previous && !advertised && !state.activeRepoDeviceId) {
        // A legacy address-only record can acquire a device ID during the first handshake.
        advertised = state.lanPeers.find(peer => peer.host === previous.host && peer.port === previous.port);
        if (peerDeviceId(advertised)) {
          state.activeRepoKey = peerKey(advertised);
          state.activeRepoDeviceId = peerDeviceId(advertised);
        }
      }
      if (previous && !advertised) state.lanPeers.push({ ...previous, online: false });
      const keys = new Set(state.lanPeers.map(peerKey));
      for (const cache of [remoteCounts, remoteAvailability]) {
        for (const key of cache.keys()) if (!keys.has(key)) cache.delete(key);
      }

      const moved = advertised && (!previous || ['host', 'port', 'baseUrl', 'deviceId']
        .some(field => advertised[field] !== previous[field]));
      const online = advertised?.online === true;
      if (moved || (online && previous?.online !== true)) {
        remoteAvailability.delete(peerKey(advertised));
        loadActiveRemoteCatalog(advertised, { retainItems: true });
      } else if (previous?.online === true && !online) {
        remoteAvailability.set(peerKey(previous), false);
      } else if (online && (state.remoteError || peerAvailability(advertised) === false) && !state.remoteLoading) {
        loadActiveRemoteCatalog(advertised, { retainItems: true });
      }
      renderInterconnectPeers();
      renderWorkspace();
    } catch {}
  }


  let catalogRequest = 0;
  let handoffRequest = 0;
  let shelfRequest = 0;
  let libraryVersion = null;
  let progressVersion = null;
  let localItemsById = new Map();
  let localCardsById = new Map();
  let libraryRoot = '';
  let libraryPollRunning = false;
  let libraryPollPending = false;

  async function refreshLocalShelf() {
    const request = ++shelfRequest;
    const progressAtRequest = progressVersion;
    const [catalog, folders] = await Promise.all([api('/api/catalog'), api('/api/library/folders')]);
    if (request !== shelfRequest) return false;
    state.catalog = Array.isArray(catalog) ? catalog : (catalog.items || []);
    state.folders = folders.folders || [];
    localItemsById = new Map(state.catalog.map(item => [item.id, item]));
    if (progressVersion !== progressAtRequest) progressVersion = progressAtRequest;
    if (state.tab === 'bookshelf' && state.activeRepoKey === 'local') renderBookshelf();
    renderRepositories();
    return true;
  }

  async function refreshShelfProgress() {
    const request = shelfRequest;
    const since = progressVersion === null ? '' : `?since=${progressVersion}`;
    const data = await api(`/api/progress${since}`);
    if (request !== shelfRequest || !Number.isInteger(data.progressVersion)) return;
    progressVersion = data.progressVersion;
    for (const entry of data.items || []) applyShelfProgress(entry);
    if (state.tab === 'bookshelf' && state.activeRepoKey === 'local' && !$('#tab-bookshelf').inert) updateShelfResume();
  }

  function applyShelfProgress({ id, lastPosition, totalUnits, progress, lastOpenedAt }) {
    const item = localItemsById.get(id);
    if (!item || lastOpenedAt < item.lastOpenedAt) return;
    const filteredByProgress = state.tab === 'bookshelf' && ['active', 'unfinished', 'downloaded'].includes(state.smartShelf);
    const matchedBefore = filteredByProgress && applySmartShelf([item], state.smartShelf).length;
    Object.assign(item, { lastPosition, totalUnits, progress, lastOpenedAt });
    if (state.activeRepoKey !== 'local') return;
    if (filteredByProgress && matchedBefore !== applySmartShelf([item], state.smartShelf).length) {
      renderBookshelf();
      return;
    }
    const card = localCardsById.get(id);
    if (!card) return;
    const pct = percent(progress);
    updateProgressBar(card, pct);
    const label = card.querySelector('.row-progress > span, .book-meta > span');
    if (label) label.textContent = pct || state.view === 'list' ? `${pct}%` : folderName(item);
  }

  async function pollLibraryVersion() {
    if (document.hidden) return;
    if (libraryPollRunning) {
      libraryPollPending = true;
      return;
    }
    libraryPollRunning = true;
    try {
      const current = await api('/api/version');
      const next = current.libraryVersion;
      if (Number.isInteger(next) && (next !== libraryVersion || current.primaryDir !== libraryRoot)) {
        const prior = libraryVersion;
        const changedRoot = libraryRoot && current.primaryDir !== libraryRoot;
        if (!await refreshLocalShelf()) {
          libraryPollPending = true;
          return;
        }
        libraryVersion = next;
        libraryRoot = current.primaryDir;
        setStoragePath(current.primaryDir);
        if (changedRoot) {
          state.storage = null;
          clearVaultSession();
          state.vault.config = null;
          if (state.tab === 'vault') loadVaultTab();
          api('/api/storage/location').then(location => {
            showStorageLocation(location);
            state.info = { ...state.info, freeSpaceBytes: location.freeSpaceBytes, totalSpaceBytes: location.totalSpaceBytes };
            renderRailStorage();
          }).catch(() => {});
          if (state.tab === 'tools') loadToolsTab();
        }
        if (prior !== null && next > prior && current.lastEvent) toast(`${current.lastEvent}，书架已自动刷新`);
      }
      if (Number.isInteger(current.progressVersion) && current.progressVersion !== progressVersion) {
        await refreshShelfProgress();
      }
    } catch {
      // The next change or reconnect retries without interrupting the current shelf.
    } finally {
      libraryPollRunning = false;
      if (libraryPollPending) {
        libraryPollPending = false;
        pollLibraryVersion();
      }
    }
  }

  async function refreshHandoff() {
    if (document.hidden || state.tab !== 'bookshelf' || getActivePeer()) return;
    if (!state.lanPeers.length && !state.handoff?.available) return;
    const request = ++handoffRequest;
    try {
      const next = await api('/api/lan/handoff');
      if (request !== handoffRequest) return;
      state.handoff = next;
      if (state.tab === 'bookshelf' && state.activeRepoKey === 'local' && !$('#tab-bookshelf').inert) {
        updateShelfResume();
      }
    } catch {}
  }

  async function refreshCatalog() {
    const request = ++catalogRequest;
    const handoff = ++handoffRequest;
    try {
      const [info, latest] = await Promise.all([
        api('/api/info'),
        api('/api/lan/handoff').catch(() => null),
        refreshLocalShelf(),
        refreshPeers()
      ]);
      if (request !== catalogRequest) return;
      state.info = info;
      if (handoff === handoffRequest) state.handoff = latest;
      $('#pc-host-badge').textContent = info.version ? `v${info.version}` : 'Desktop';
      renderRailStorage();
      if (state.tab === 'bookshelf') renderBookshelf();
      else renderRepositories();
    } catch (e) {
      toast(`加载书库失败：${e.message}`);
    }
  }

  function startDesktopEvents() {
    const kinds = ['library', 'progress', 'tasks', 'peers', 'handoff', 'subscriptions'];
    const pending = new Set();
    let stream;
    let retryTimer;
    let fallbackTimer;
    let refreshTimer;
    let delay = 1000;
    let refreshing = false;

    async function refresh() {
      refreshTimer = undefined;
      if (document.hidden || refreshing || !pending.size) return;
      const changes = new Set(pending);
      pending.clear();
      refreshing = true;
      const requests = [];
      if (changes.has('library') || changes.has('progress')) requests.push(pollLibraryVersion());
      if (changes.has('tasks')) requests.push(pollTasks());
      if (changes.has('subscriptions') && ['novel', 'bookshelf'].includes(state.tab)) requests.push(loadOnlineReads());
      if (changes.has('peers')) requests.push(refreshPeers().then(refreshHandoff));
      else if (changes.has('handoff')) requests.push(refreshHandoff());
      try {
        await Promise.allSettled(requests);
      } finally {
        refreshing = false;
        if (pending.size) queueRefresh([]);
      }
    }

    function queueRefresh(changes, wait = 100) {
      for (const kind of changes) pending.add(kind);
      if (document.hidden || refreshing) return;
      if (wait === 0) {
        clearTimeout(refreshTimer);
        refreshTimer = undefined;
      }
      refreshTimer ??= setTimeout(refresh, wait);
    }

    function scheduleFallback() {
      fallbackTimer ??= setTimeout(() => {
        fallbackTimer = undefined;
        if (document.hidden || (stream && stream.readyState === EventSource.OPEN)) return;
        queueRefresh(kinds, 0);
        scheduleFallback();
      }, 15000);
    }

    function connect() {
      retryTimer = undefined;
      if (document.hidden || stream) return;
      if (typeof EventSource !== 'function') {
        scheduleFallback();
        return;
      }
      const next = new EventSource('/api/events');
      stream = next;
      next.onopen = () => {
        if (next !== stream) return;
        delay = 1000;
        clearTimeout(fallbackTimer);
        fallbackTimer = undefined;
        queueRefresh(kinds, 0);
      };
      for (const kind of kinds) {
        next.addEventListener(kind, () => {
          if (next === stream) queueRefresh([kind]);
        });
      }
      next.onerror = () => {
        if (next !== stream) return;
        next.close();
        stream = undefined;
        if (document.hidden) return;
        retryTimer = setTimeout(connect, delay);
        delay = Math.min(delay * 2, 30000);
        scheduleFallback();
      };
    }

    function suspend() {
      clearTimeout(retryTimer);
      clearTimeout(fallbackTimer);
      clearTimeout(refreshTimer);
      retryTimer = fallbackTimer = refreshTimer = undefined;
      stream?.close();
      stream = undefined;
      delay = 1000;
    }

    function align() {
      if (document.hidden) return;
      queueRefresh(kinds, 0);
      if (retryTimer === undefined) connect();
    }

    document.addEventListener('visibilitychange', () => {
      if (document.hidden) suspend();
      else align();
    });
    window.addEventListener('focus', align);
    window.addEventListener('pagehide', suspend);
    window.addEventListener('pageshow', align);
    connect();
  }

  const narrowShelf = matchMedia('(max-width: 1024px)');

  function applyShelfView() {
    const view = state.preferredView === 'auto' ? (narrowShelf.matches ? 'list' : 'grid') : state.preferredView;
    if (view === state.view) return;
    state.view = view;
    if (state.tab === 'bookshelf' && $('#tab-bookshelf').firstElementChild) renderBookshelf();
  }

  function toggleCovers() {
    coverPreferenceChanged = true;
    coverPreferenceReady = true;
    const hidden = !state.settings.hideCovers;
    setCoverPreference(hidden);
    renderBookshelf();
    coverSave = coverSave.then(() => api('/api/settings', {
      method: 'POST', body: JSON.stringify({ hideCovers: hidden })
    })).catch(() => toast('封面设置暂未同步到 PC'));
  }

  function toggleBatch() {
    if (state.batch.busy) return;
    state.batch.active = !state.batch.active;
    state.batch.ids.clear();
    renderBookshelf();
  }

  function navigateBack() {
    const ns = state.novel;
    if (state.tab === 'novel' && ns.showDetail) {
      const selected = $('.discovery-result[aria-pressed="true"]')?.dataset.result;
      ns.showDetail = false;
      ns.detail = null;
      renderNovelTab();
      ($('#tab-novel [data-result="' + selected + '"]') || $('#novel-query')).focus({ preventScroll: true });
    } else if (state.tab === 'novel' && (ns.query || ns.searching || ns.searched || ns.error)) {
      discoverySearch++;
      Object.assign(ns, { results: [], query: '', sourceId: '', filter: '', searching: false, searched: false, error: '' });
      renderNovelTab();
      $('#novel-query').focus();
    } else if (state.tab !== 'bookshelf') switchTab('bookshelf');
    else if (state.batch.active) toggleBatch();
    else if (state.searchQuery || state.category !== 'ALL' || state.folderFilter || state.smartShelf !== 'all') {
      if (state.searchQuery) state.searchQuery = $('#global-search').value = '';
      else if (state.smartShelf !== 'all') state.smartShelf = 'all';
      else if (state.category !== 'ALL') state.category = 'ALL';
      else state.folderFilter = '';
      $('#tab-bookshelf').scrollTop = 0;
      renderBookshelf();
    } else if (getActivePeer()) selectRepository('local');
  }

  async function init() {
    initUiLanguage();
    document.querySelectorAll('[data-icon]').forEach(el => el.insertAdjacentHTML('afterbegin', icon(el.dataset.icon)));
    document.querySelectorAll('.nav-btn').forEach(btn => {
      btn.onclick = () => switchTab(btn.dataset.tab);
    });
    $('#repo-list').onclick = e => {
      const repo = e.target.closest('[data-repo]');
      if (repo) selectRepository(repo.dataset.repo);
    };
    $('#btn-repo-connect').onclick = openConnectRepoModal;
    $('#btn-storage-location').onclick = openStorageLocation;
    $('#btn-open-skin-studio').onclick = openSkinStudioModal;
    $('#btn-open-tasks-rail').onclick = openTasksModal;
    $('#task-capsule').onclick = openTasksModal;
    $('#location-local').onclick = () => selectRepository('local');
    $('#location-path').onclick = e => {
      const level = e.target.closest('button')?.dataset.level;
      if (!level) return;
      if (level === 'repo') state.folderFilter = '';
      if (level !== 'smart') state.category = 'ALL';
      state.smartShelf = 'all';
      $('#tab-bookshelf').scrollTop = 0;
      renderBookshelf();
      const path = $('#location-path');
      (path.querySelector(`[data-level="${level}"]`) || path.querySelector('[aria-current]'))?.focus({ preventScroll: true });
    };

    const fileInput = $('#file-upload-input');
    const search = $('#global-search');
    const mac = /Mac/.test(navigator.platform);
    $('#search-shortcut').textContent = mac ? '⌘K' : 'Ctrl K';
    $('#btn-workspace-primary').onclick = () => {
      const peer = getActivePeer();
      if (!peer) chooseDesktopPaths();
      else if (state.remoteError) loadActiveRemoteCatalog(peer);
      else syncPeer(peer);
    };
    $('#btn-workspace-more').onclick = openWorkspaceMenu;
    $('#btn-desktop-settings').onclick = openDesktopSettings;
    window.myreaderOpenDesktopSettings = openDesktopSettings;
    $('#workspace-back').onclick = navigateBack;
    fileInput.onchange = () => { uploadFiles(fileInput.files); fileInput.value = ''; };

    let hideCovers = false;
    try {
      const saved = readLocal('myreader.shelfView');
      if (['list', 'grid'].includes(saved)) state.preferredView = saved;
      hideCovers = localStorage.getItem(COVER_PREFERENCE) === 'true';
    } catch {}
    setCoverPreference(hideCovers);
    applyShelfView();
    narrowShelf.addEventListener('change', applyShelfView);
    let searchTimer;
    search.oninput = () => {
      if (state.searchQuery === search.value) return;
      state.searchQuery = search.value;
      $('#tab-bookshelf').scrollTop = 0;
      clearTimeout(searchTimer);
      searchTimer = setTimeout(() => {
        if (state.tab === 'bookshelf') renderBookshelf();
      }, 90);
    };
    document.addEventListener('error', e => {
      if (e.target.matches?.('.cover-art img')) e.target.remove();
    }, true);
    document.addEventListener('load', e => {
      if (e.target.matches?.('.cover-art img')) e.target.classList.add('cover-loaded');
    }, true);

    let dragDepth = 0;
    const curtain = $('#drop-curtain');
    window.addEventListener('dragenter', e => {
      if (!e.dataTransfer?.types?.includes('Files')) return;
      dragDepth++;
      curtain.classList.remove('hidden');
    });
    window.addEventListener('dragover', e => e.preventDefault());
    window.addEventListener('dragleave', () => {
      dragDepth = Math.max(0, dragDepth - 1);
      if (!dragDepth) curtain.classList.add('hidden');
    });
    window.addEventListener('drop', e => {
      e.preventDefault();
      dragDepth = 0;
      curtain.classList.add('hidden');
      if (!e.dataTransfer?.files?.length) return;
      if (!window.pywebview?.api) uploadFiles(e.dataTransfer.files);
      else if (e.isTrusted && window.chrome?.webview?.postMessageWithAdditionalObjects) {
        window.chrome.webview.postMessageWithAdditionalObjects('FilesDropped', [...e.dataTransfer.files].slice(0, 64));
      }
    });

    $('#document-tabs').onclick = e => {
      const button = e.target.closest('button');
      if (!button) return;
      const tabs = [...documentTabs.values()];
      if (button.dataset.readerAction === 'library') { switchDocument(null); switchTab('bookshelf'); }
      else if (button.dataset.readerAction === 'open') chooseDesktopPaths();
      else if (button.dataset.readerIndex !== undefined) switchDocument(tabs[Number(button.dataset.readerIndex)]);
      else if (button.dataset.readerClose !== undefined) closeDocument(tabs[Number(button.dataset.readerClose)]);
    };

    window.addEventListener('keydown', e => {
      if (!window.pywebview?.api) return;
      const shortcuts = {
        open: () => chooseDesktopPaths(e.shiftKey),
        close: () => {
          if (activeDocument) closeDocument(activeDocument);
          else if ($('#online-reader').open) $('#online-reader').close();
          else $('#reader-overlay').querySelector('[id$="-back"]')?.click();
        },
        refresh: () => refreshWorkspace().catch(err => toast(err.message)),
        settings: openDesktopSettings,
        fullscreen: () => {
          const control = $('#video-fullscreen');
          if (control) control.click();
          else window.pywebview.api.toggle_fullscreen();
        }
      };
      const action = shortcuts[shortcutAction(e, desktopShortcuts)];
      if (typeof action === 'function') {
        e.preventDefault();
        e.stopImmediatePropagation();
        if (!e.repeat) action();
      }
    }, true);

    window.addEventListener('keydown', e => {
      const modal = $('#modal-overlay');
      if (!modal.classList.contains('hidden')) {
        if (e.key === 'Escape' && !e.isComposing) {
          e.preventDefault();
          e.stopImmediatePropagation();
          if (!e.repeat) closeModal();
        }
        if (e.key === 'Tab') {
          const targets = Array.from(modal.querySelectorAll('button, input, select, textarea, a[href], [tabindex="0"]'))
            .filter(el => !el.disabled && el.getClientRects().length);
          const first = targets[0];
          const last = targets.at(-1);
          if (e.shiftKey && (document.activeElement === first || document.activeElement === modal.firstElementChild)) {
            e.preventDefault(); last?.focus();
          } else if (!e.shiftKey && document.activeElement === last) {
            e.preventDefault(); first?.focus();
          }
        }
        return;
      }
      if (!$('#reader-overlay').classList.contains('hidden') && e.key === 'Tab') {
        const targets = [...$('#reader-overlay').querySelectorAll('button, input, select, textarea, a[href], [tabindex="0"]')]
          .filter(el => !el.disabled && el.getClientRects().length);
        const first = targets[0], last = targets.at(-1);
        if ((e.shiftKey && document.activeElement === first) || (!e.shiftKey && document.activeElement === last)) {
          e.preventDefault(); (e.shiftKey ? last : first)?.focus();
        }
      }
      if ($('#online-reader').open || !$('#reader-overlay').classList.contains('hidden')) return;
      if (e.key === 'Escape' && !e.isComposing && !e.defaultPrevented) {
        e.preventDefault();
        if (!e.repeat) navigateBack();
        return;
      }
      if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'k') {
        e.preventDefault();
        if (state.tab !== 'bookshelf') switchTab('bookshelf');
        search.focus();
        search.select();
        return;
      }
      const tab = Object.keys(TAB_TITLES)[Number(e.code.match(/^Digit([1-4])$/)?.[1] || e.key) - 1];
      if (e.altKey && !e.ctrlKey && tab) {
        e.preventDefault();
        switchTab(tab);
      }
    });

    renderWorkspace();
    try {
      const { hideCovers: savedHideCovers, ...saved } = await api('/api/settings');
      Object.assign(state.settings, saved);
      if (!coverPreferenceChanged && typeof savedHideCovers === 'boolean') setCoverPreference(savedHideCovers);
    } catch {}
    coverPreferenceReady = true;
    applySettingsToDom();
    try {
      const current = await api('/api/version');
      libraryVersion = current.libraryVersion;
      progressVersion = current.progressVersion;
      libraryRoot = current.primaryDir;
      setStoragePath(libraryRoot);
    } catch {}
    await refreshCatalog();
    if (state.tab === 'bookshelf' && !$('#tab-bookshelf').firstElementChild) renderBookshelf();
    await Promise.allSettled([pollTasks(), loadOnlineReads()]);
    startDesktopEvents();
  }


  init();
})();
