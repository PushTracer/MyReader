import { mountVideoControls } from './modules/video_controls.mjs';
import { mountSubtitles } from './modules/video_subtitles.mjs';
import { bindSelectionButton, openReaderAssistant, selectedText } from './modules/assistant.mjs';
import { assToVtt } from './modules/media_helpers.mjs';
import { captureVideoFrame, openNoteEditor, videoTimestamp } from './modules/notes.mjs';
import { NOVEL_PALETTES, escHtml, proxyParams, paginateChapterText } from './modules/text_pagination.mjs';

/**
 * MyReader Desktop · 120Hz Horizontal Swipe Engine & Multi-Format Readers
 * Supports: TXT/EPUB (Horizontal Paginated + Scroll), PDF (Canvas Swipe + Native),
 * Image Gallery, PPTX Presentation, DOCX Reader/Editor, Video Player (Range 206 + PiP + 2x).
 */
export const readers = (() => {

  /**
   * 120Hz GPU-accelerated horizontal swipe controller supporting:
   * - Touch swipe & Mouse drag-to-flip (live translate3d follow + spring snapback)
   * - Trackpad two-finger horizontal gesture
   * - Click left/right tap zones & center HUD toggle
   */
  function attachSwipeController({
    viewport,
    stage,
    onNext,
    onPrev,
    onToggleHud,
    isEnabled = () => true,
    isRtl = () => false,
    allowTapZones = () => true
  }) {
    let dragging = false;
    let activePointerId = null;
    let startX = 0;
    let startY = 0;
    let startTime = 0;
    let lastDx = 0;
    let decided = 0; // 0 undecided, 1 horizontal swipe, -1 vertical/other
    let wheelCooldownUntil = 0;
    let movedSinceDown = false;

    function animateFlip(dir) {
      const sign = (isRtl() ? dir : -dir);
      stage.classList.add('animating');
      stage.style.transform = `translate3d(${sign * 180}px, 0, 0)`;
      setTimeout(() => {
        if (dir > 0) onNext(); else onPrev();
        stage.classList.remove('animating');
        stage.style.transform = `translate3d(${-sign * 120}px, 0, 0)`;
        requestAnimationFrame(() => {
          stage.classList.add('animating');
          stage.style.transform = 'translate3d(0, 0, 0)';
        });
      }, 95);
    }

    function snapBack() {
      stage.classList.add('animating');
      stage.style.transform = 'translate3d(0, 0, 0)';
    }

    function onPointerDown(e) {
      if (e.button !== 0 && e.pointerType === 'mouse') return;
      if (e.target.closest('button, input, select, textarea, a, .no-swipe')) return;
      if (!isEnabled()) return;
      dragging = true;
      activePointerId = e.pointerId;
      startX = e.clientX;
      startY = e.clientY;
      startTime = performance.now();
      lastDx = 0;
      decided = 0;
      movedSinceDown = false;
      stage.classList.remove('animating');
    }

    function onPointerMove(e) {
      if (!dragging || e.pointerId !== activePointerId) return;
      const dx = e.clientX - startX;
      const dy = e.clientY - startY;
      if (Math.abs(dx) > 6 || Math.abs(dy) > 6) movedSinceDown = true;

      if (decided === 0) {
        if (Math.abs(dx) > 12 && Math.abs(dx) > Math.abs(dy) * 1.2) {
          decided = 1;
          try { viewport.setPointerCapture(e.pointerId); } catch {}
        } else if (Math.abs(dy) > 16 && Math.abs(dy) > Math.abs(dx) * 1.2) {
          decided = -1;
        }
      }
      if (decided === 1) {
        lastDx = dx;
        stage.style.transform = `translate3d(${dx * 0.72}px, 0, 0)`;
      }
    }

    function onPointerUp(e) {
      if (!dragging || e.pointerId !== activePointerId) return;
      dragging = false;
      try { viewport.releasePointerCapture(e.pointerId); } catch {}

      if (decided === 1) {
        const dt = Math.max(16, performance.now() - startTime);
        const velocity = (lastDx / dt) * 1000;
        const threshold = Math.min(160, Math.max(68, viewport.clientWidth * 0.14));
        let rawDir = 0;
        if (lastDx <= -threshold || (velocity <= -520 && lastDx <= -32)) rawDir = 1;
        else if (lastDx >= threshold || (velocity >= 520 && lastDx >= 32)) rawDir = -1;
        const dir = isRtl() ? -rawDir : rawDir;
        if (dir !== 0) animateFlip(dir);
        else snapBack();
      } else if (!movedSinceDown && allowTapZones()) {
        const rect = viewport.getBoundingClientRect();
        const fx = (e.clientX - rect.left) / Math.max(1, rect.width);
        if (fx > 0.72) animateFlip(isRtl() ? -1 : 1);
        else if (fx < 0.28) animateFlip(isRtl() ? 1 : -1);
        else if (onToggleHud) onToggleHud();
      }
    }

    function onWheel(e) {
      if (!isEnabled()) return;
      if (Math.abs(e.deltaX) > Math.abs(e.deltaY) * 1.3 && Math.abs(e.deltaX) > 28) {
        e.preventDefault();
        const now = performance.now();
        if (now < wheelCooldownUntil) return;
        wheelCooldownUntil = now + 320;
        const rawDir = e.deltaX > 0 ? 1 : -1;
        animateFlip(isRtl() ? -rawDir : rawDir);
      }
    }

    viewport.addEventListener('pointerdown', onPointerDown);
    viewport.addEventListener('pointermove', onPointerMove);
    viewport.addEventListener('pointerup', onPointerUp);
    viewport.addEventListener('pointercancel', onPointerUp);
    viewport.addEventListener('wheel', onWheel, { passive: false });

    return () => {
      viewport.removeEventListener('pointerdown', onPointerDown);
      viewport.removeEventListener('pointermove', onPointerMove);
      viewport.removeEventListener('pointerup', onPointerUp);
      viewport.removeEventListener('pointercancel', onPointerUp);
      viewport.removeEventListener('wheel', onWheel);
    };
  }

  /* =======================================================================
     1. TXT & EPUB READER (Horizontal Swipe Paginated + Vertical Scroll)
     ======================================================================= */
  const EPUB_CONTENT_TAGS = new Set([
    'article', 'section', 'div', 'p', 'span', 'h1', 'h2', 'h3', 'h4', 'h5', 'h6',
    'em', 'i', 'strong', 'b', 'u', 's', 'small', 'sup', 'sub', 'blockquote', 'br',
    'hr', 'ol', 'ul', 'li', 'figure', 'figcaption', 'pre', 'code', 'img',
    'table', 'thead', 'tbody', 'tfoot', 'tr', 'td', 'th', 'caption',
    'ruby', 'rt', 'rp', 'dl', 'dt', 'dd'
  ]);
  const EPUB_OMIT_TAGS = new Set(['script', 'style', 'iframe', 'object', 'embed', 'template', 'link', 'meta', 'noscript']);

  function epubImageUrl(src, itemId) {
    if (!src?.startsWith('/api/')) return null;
    try {
      const url = new URL(src, location.origin);
      if (url.origin !== location.origin) return null;
      const local = /^\/api\/reader\/epub\/([^/]+)\/asset\/.+$/.exec(url.pathname);
      if (local && decodeURIComponent(local[1]) === String(itemId)) return url.href;
      if (url.pathname.startsWith('/api/vault/preview-reader/')) return url.href;
      if (url.pathname.startsWith('/api/lan/proxy/reader/epub/asset/') &&
          url.searchParams.get('itemId') === String(itemId)) return url.href;
    } catch {}
    return null;
  }

  function epubFragment(html, itemId, purify) {
    // A template is inert. Rebuild the visible fragment without source attributes.
    const template = document.createElement('template');
    template.innerHTML = html;
    const fragment = document.createDocumentFragment();

    function appendClean(source, target) {
      for (const node of source.childNodes) {
        if (node.nodeType === Node.TEXT_NODE) {
          target.append(document.createTextNode(purify(node.data)));
          continue;
        }
        if (node.nodeType !== Node.ELEMENT_NODE || node.namespaceURI !== 'http://www.w3.org/1999/xhtml') continue;
        const tag = node.localName;
        if (EPUB_OMIT_TAGS.has(tag)) continue;
        if (!EPUB_CONTENT_TAGS.has(tag)) {
          appendClean(node, target);
          continue;
        }
        const clean = document.createElement(tag);
        if (tag === 'img') {
          const src = epubImageUrl(node.getAttribute('src'), itemId);
          if (!src) continue;
          clean.src = src;
          clean.alt = node.getAttribute('alt') || '';
          clean.decoding = 'async';
        } else {
          if (tag === 'td' || tag === 'th') {
            const cs = parseInt(node.getAttribute('colspan') || '', 10);
            const rs = parseInt(node.getAttribute('rowspan') || '', 10);
            if (cs > 1 && cs <= 32) clean.colSpan = cs;
            if (rs > 1 && rs <= 32) clean.rowSpan = rs;
          }
          appendClean(node, clean);
        }
        target.append(clean);
      }
    }

    appendClean(template.content, fragment);
    return fragment;
  }

  async function openTextReader(item, ctx) {
    const overlay = ctx.overlay;
    overlay.classList.remove('hidden');

    const prefs = Object.assign({
      fontSize: 19,
      lineHeight: 1.8,
      serif: true,
      palette: 0,
      horizontalPaging: true,
      charset: 'auto',
      purifyRules: ''
    }, ctx.getSettings().reader || {});

    const localNotes = !item.vaulted && !ctx.vaultPreviewSessionId && !ctx.remotePeer;
    let chapters = [];
    let currentChapter = Math.max(0, Number(item.lastPosition || 0));
    let chapterTitle = item.title;
    let chapterBody = '';
    let chapterHtml = null;
    let chapterRequest = 0;
    let indexRequest = 0;
    let closed = false;
    let pageCount = 1;
    let pageIdx = 0;
    let landLastPage = false;
    let epubLayout = null;
    let hudVisible = true;
    let tocOpen = window.innerWidth >= 960;
    let speaking = false;
    let cleanupSwipe = null;

    overlay.innerHTML = `
      <div class="reader-header" id="txt-hdr">
        <div style="display:flex;align-items:center;gap:10px;min-width:0;">
          <button class="btn sm" data-reader-return id="txt-back">← 返回</button>
          <button class="btn sm" id="txt-toc-toggle">${ctx.icon('list', 15)} 目录</button>
          <div style="min-width:0;">
            <div data-reader-title style="font-weight:700;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;">${escHtml(item.title)}</div>
            <div class="muted" id="txt-sub">正在解析章节…</div>
          </div>
        </div>
        <div style="display:flex;align-items:center;gap:6px;flex-wrap:wrap;">
          <button class="btn sm" id="txt-mode-btn">${ctx.icon(prefs.horizontalPaging ? 'book' : 'list', 15)} ${prefs.horizontalPaging ? '左右滑动翻页' : '上下滚动'}</button>
          <button class="btn sm" id="txt-search-btn">${ctx.icon('search', 15)} 搜书</button>
          <button class="btn sm" id="txt-bm-btn" ${ctx.vaultPreviewSessionId ? 'hidden' : ''}>${ctx.icon('bookmark', 15)} 书签</button>
          ${localNotes ? `<button class="btn sm" id="txt-clip">${ctx.icon('bookmark', 15)} 摘录</button>
            <button class="btn sm" id="txt-assistant">${ctx.icon('book', 15)} 伴读</button>` : ''}
          <button class="btn sm" id="txt-tts-btn">${ctx.icon('activity', 15)} 听书</button>
          <button class="btn sm" id="txt-typo-btn">Aa 排版</button>
        </div>
      </div>
      <div class="reader-body">
        <aside class="reader-sidebar ${tocOpen ? '' : 'collapsed'}" id="txt-toc"></aside>
        <div class="reader-viewport" id="txt-viewport">
          <div class="swipe-stage" id="txt-stage"></div>
        </div>
      </div>
      <div class="reader-footer" id="txt-ftr">
        <div style="display:flex;align-items:center;gap:8px;">
          <button class="btn sm" id="txt-prev">← 上一页</button>
          <button class="btn sm" id="txt-next">下一页 →</button>
        </div>
        <div style="flex:1;display:flex;align-items:center;gap:10px;max-width:460px;">
          <span class="muted" id="txt-chap-lbl">1/1</span>
          <input type="range" id="txt-slider" min="0" max="0" value="0" style="flex:1;" />
        </div>
        <span class="muted">提示：支持鼠标/触屏左右拖动翻页、触控板双指横滑、←/→ 快捷键</span>
      </div>
    `;

    const hdr = overlay.querySelector('#txt-hdr');
    const tocEl = overlay.querySelector('#txt-toc');
    const viewport = overlay.querySelector('#txt-viewport');
    const stage = overlay.querySelector('#txt-stage');
    const slider = overlay.querySelector('#txt-slider');
    const subEl = overlay.querySelector('#txt-sub');
    const chapLbl = overlay.querySelector('#txt-chap-lbl');
    const modeBtn = overlay.querySelector('#txt-mode-btn');
    const ttsBtn = overlay.querySelector('#txt-tts-btn');
    const chapterError = error => {
      if (!closed) ctx.toast(`章节加载失败：${error.message}`);
    };

    function applyPalette() {
      const p = NOVEL_PALETTES[prefs.palette] || NOVEL_PALETTES[0];
      viewport.style.background = p.bg || 'var(--reading-bg,var(--bg))';
      viewport.style.color = p.fg || 'var(--reading-text,var(--text))';
    }

    function applyPurify(text) {
      const raw = String(prefs.purifyRules || '').trim();
      if (!raw) return text;
      let out = text;
      for (const line of raw.split('\n')) {
        const rule = line.trim();
        if (!rule) continue;
        try {
          out = out.replace(new RegExp(rule, 'g'), '');
        } catch {
          out = out.split(rule).join('');
        }
      }
      return out;
    }

    function computePageBudget() {
      const w = Math.min(760, Math.max(300, viewport.clientWidth - 88));
      const h = Math.max(260, viewport.clientHeight - 110);
      const lineH = prefs.fontSize * prefs.lineHeight;
      const lines = Math.max(8, Math.floor(h / lineH));
      const cjkPerLine = Math.max(12, Math.floor(w / (prefs.fontSize * 1.04)));
      return Math.floor(lines * cjkPerLine * 2 * 0.86);
    }

    function bindScrollButtons() {
      stage.querySelector('#scroll-prev-chap')?.addEventListener('click', () => goChapter(currentChapter - 1, false));
      stage.querySelector('#scroll-next-chap')?.addEventListener('click', () => goChapter(currentChapter + 1, false));
    }

    function scrollButtons() {
      return `<div style="display:flex;justify-content:space-between;margin-top:36px;padding-top:16px;border-top:1px solid var(--border);">
        <button class="btn" id="scroll-prev-chap" ${currentChapter <= 0 ? 'disabled' : ''}>← 上一章</button>
        <button class="btn primary" id="scroll-next-chap" ${currentChapter + 1 >= chapters.length ? 'disabled' : ''}>下一章 →</button>
      </div>`;
    }

    function renderEpub(fontFamily) {
      const content = document.createElement('article');
      content.className = 'epub-content';
      content.style.fontFamily = fontFamily;
      content.style.fontSize = `${prefs.fontSize}px`;
      content.style.lineHeight = String(prefs.lineHeight);
      content.append(epubFragment(chapterHtml, item.id, applyPurify));
      if (!content.hasChildNodes()) content.textContent = '（本章暂无内容）';

      if (!prefs.horizontalPaging) {
        stage.innerHTML = `<div class="novel-scroll-shell">${scrollButtons()}</div>`;
        stage.firstElementChild.prepend(content);
        bindScrollButtons();
        return;
      }

      stage.innerHTML = `
        <div class="novel-page-shell">
          <div style="font-size:12.5px;opacity:.58;margin-bottom:12px;">${escHtml(chapterTitle)}</div>
          <div class="epub-page-window"></div>
          <div class="novel-footer">
            <span>左右滑动翻页 · 单击中央隐藏栏</span>
            <span id="epub-page-count"></span>
          </div>
        </div>`;
      const windowEl = stage.querySelector('.epub-page-window');
      const counter = stage.querySelector('#epub-page-count');
      content.classList.add('epub-columns');
      windowEl.append(content);
      const columnWidth = Math.max(1, windowEl.clientWidth);
      const columnGap = parseFloat(getComputedStyle(content).columnGap) || 0;
      const pitch = columnWidth + columnGap;
      content.style.setProperty('--epub-column-width', `${columnWidth}px`);
      content.style.setProperty('--epub-image-height', `${Math.max(1, windowEl.clientHeight - 28)}px`);
      let followLastPage = landLastPage;
      landLastPage = false;

      function alignPage() {
        pageIdx = Math.max(0, Math.min(pageCount - 1, pageIdx));
        content.style.transform = `translateX(${-pageIdx * pitch}px)`;
        counter.textContent = `第 ${pageIdx + 1} / ${pageCount} 页 · 第 ${currentChapter + 1}/${chapters.length} 章`;
      }

      function measurePages() {
        if (!content.isConnected) return;
        // The viewport is one measured column wide. The extra columns overflow horizontally.
        pageCount = Math.max(1, Math.ceil((content.scrollWidth + columnGap - 1) / pitch));
        if (followLastPage) pageIdx = pageCount - 1;
        alignPage();
      }

      epubLayout = () => { followLastPage = false; alignPage(); };
      content.addEventListener('load', measurePages, true);
      measurePages();
    }

    function renderView() {
      applyPalette();
      epubLayout = null;
      const fontFam = prefs.serif
        ? '"Noto Serif SC", "Source Han Serif CN", "Songti SC", Georgia, serif'
        : '"Segoe UI", "PingFang SC", "Microsoft YaHei", sans-serif';
      const cleanText = applyPurify(chapterBody);

      if (chapterHtml !== null) {
        renderEpub(fontFam);
      } else if (prefs.horizontalPaging) {
        const pages = paginateChapterText(chapterTitle, cleanText, computePageBudget());
        pageCount = pages.length;
        if (landLastPage) {
          pageIdx = Math.max(0, pages.length - 1);
          landLastPage = false;
        } else {
          pageIdx = Math.max(0, Math.min(pageIdx, pages.length - 1));
        }
        stage.innerHTML = `
          <div class="novel-page-shell">
            <div style="font-size:12.5px;opacity:.58;margin-bottom:12px;">${escHtml(chapterTitle)}</div>
            <div class="novel-page-content" style="font-family:${fontFam};font-size:${prefs.fontSize}px;line-height:${prefs.lineHeight};">${escHtml(pages[pageIdx])}</div>
            <div class="novel-footer">
              <span>左右滑动翻页 · 单击中央隐藏栏</span>
              <span>第 ${pageIdx + 1} / ${pages.length} 页 · 第 ${currentChapter + 1}/${Math.max(1, chapters.length)} 章</span>
            </div>
          </div>
        `;
      } else {
        stage.innerHTML = `
          <div class="novel-scroll-shell" style="font-family:${fontFam};font-size:${prefs.fontSize}px;line-height:${prefs.lineHeight};">
            <h2 style="margin:0 0 20px;font-size:${prefs.fontSize + 5}px;">${escHtml(chapterTitle)}</h2>
            <div style="white-space:pre-wrap;word-break:break-word;">${escHtml(cleanText || '（本章暂无内容）')}</div>
            ${scrollButtons()}
          </div>
        `;
        bindScrollButtons();
      }

      subEl.textContent = `${chapterTitle} · ${currentChapter + 1}/${Math.max(1, chapters.length)}`;
      chapLbl.textContent = `${currentChapter + 1}/${Math.max(1, chapters.length)}`;
      slider.max = String(Math.max(0, chapters.length - 1));
      slider.value = String(currentChapter);
      modeBtn.innerHTML = prefs.horizontalPaging ? `${ctx.icon('book', 15)} 左右滑动翻页` : `${ctx.icon('list', 15)} 上下滚动`;
      tocEl.querySelectorAll('.toc-item').forEach((el, i) => el.classList.toggle('active', i === currentChapter));
    }

    async function loadChapter(idx, toLastPage = false, matchOffset = null) {
      if (!chapters.length) return;
      const target = Math.max(0, Math.min(idx, chapters.length - 1));
      const request = ++chapterRequest;
      const chUrl = ctx.vaultPreviewSessionId
        ? `/api/vault/preview-reader/${encodeURIComponent(ctx.vaultPreviewSessionId)}/text/chapter/${target}?charset=${encodeURIComponent(prefs.charset)}`
        : ctx.remotePeer
        ? `/api/lan/proxy/reader/text/chapter/${target}?${proxyParams(ctx.remotePeer, item.id, { charset: prefs.charset })}`
        : `/api/reader/text/${encodeURIComponent(item.id)}/chapter/${target}?charset=${encodeURIComponent(prefs.charset)}`;
      const data = await ctx.api(chUrl);
      if (closed || request !== chapterRequest) return;
      currentChapter = target;
      chapterTitle = data.title || chapters[currentChapter]?.title || item.title;
      chapterBody = data.content || '';
      chapterHtml = String(item.mediaType).toUpperCase() === 'EPUB' && typeof data.html === 'string' ? data.html : null;
      landLastPage = toLastPage;
      pageIdx = 0;
      const offset = Number.isSafeInteger(matchOffset) && matchOffset >= 0 && matchOffset <= chapterBody.length
        ? applyPurify(chapterBody.slice(0, matchOffset)).length : null;
      if (offset != null && chapterHtml === null && prefs.horizontalPaging) {
        const clean = applyPurify(chapterBody);
        const pages = paginateChapterText(chapterTitle, clean, computePageBudget());
        const prefix = chapterTitle ? chapterTitle + '\n\n' : '';
        const full = prefix + clean.replace(/\r\n?/g, '\n').trim();
        const at = prefix.length + clean.slice(0, offset).replace(/\r\n?/g, '\n').trimStart().length;
        let cursor = 0;
        for (let i = 0; i < pages.length; ++i) {
          const start = full.indexOf(pages[i], cursor);
          if (start < 0) break;
          cursor = start + pages[i].length;
          pageIdx = i;
          if (cursor > at) break;
        }
      }
      renderView();
      if (offset != null && !prefs.horizontalPaging && chapterHtml === null) {
        const shell = stage.querySelector('.novel-scroll-shell');
        const node = shell?.querySelector('h2 + div')?.firstChild;
        if (node?.nodeType === Node.TEXT_NODE && offset < node.length) {
          const range = document.createRange();
          range.setStart(node, offset);
          range.setEnd(node, offset + 1);
          shell.scrollTop += range.getBoundingClientRect().top - shell.getBoundingClientRect().top - 48;
        }
      }

      const progress = chapters.length > 0 ? (currentChapter + 1) / chapters.length : 0;
      ctx.saveProgress(item.id, currentChapter, chapters.length, progress);
      if (speaking) startTts();
    }

    function goChapter(idx, toLastPage) {
      if (idx < 0) { ctx.toast('已是第一章'); return; }
      if (idx >= chapters.length) { ctx.toast('已是最后一章'); return; }
      loadChapter(idx, toLastPage).catch(chapterError);
    }

    function nextPageOrChap() {
      if (prefs.horizontalPaging && pageIdx + 1 < pageCount) {
        pageIdx++;
        if (epubLayout) epubLayout();
        else renderView();
      } else {
        goChapter(currentChapter + 1, false);
      }
    }

    function prevPageOrChap() {
      if (prefs.horizontalPaging && pageIdx > 0) {
        pageIdx--;
        if (epubLayout) epubLayout();
        else renderView();
      } else {
        goChapter(currentChapter - 1, prefs.horizontalPaging);
      }
    }

    function stopTts() {
      speaking = false;
      if (window.speechSynthesis) window.speechSynthesis.cancel();
      ttsBtn.innerHTML = `${ctx.icon('activity', 15)} 听书`;
    }

    function startTts() {
      if (!window.speechSynthesis) { ctx.toast('当前环境不支持语音朗读'); return; }
      window.speechSynthesis.cancel();
      speaking = true;
      ttsBtn.innerHTML = `${ctx.icon('activity', 15)} 停止朗读`;
      const utt = new SpeechSynthesisUtterance(applyPurify(chapterBody).slice(0, 6000));
      utt.lang = 'zh-CN';
      utt.onend = () => {
        if (speaking && currentChapter + 1 < chapters.length) {
          goChapter(currentChapter + 1, false);
        } else {
          stopTts();
        }
      };
      window.speechSynthesis.speak(utt);
    }

    async function loadIndex() {
      const request = ++indexRequest;
      chapterRequest++;
      const idxUrl = ctx.vaultPreviewSessionId
        ? `/api/vault/preview-reader/${encodeURIComponent(ctx.vaultPreviewSessionId)}/text/chapters?charset=${encodeURIComponent(prefs.charset)}`
        : ctx.remotePeer
        ? `/api/lan/proxy/reader/text/chapters?${proxyParams(ctx.remotePeer, item.id, { charset: prefs.charset })}`
        : `/api/reader/text/${encodeURIComponent(item.id)}/chapters?charset=${encodeURIComponent(prefs.charset)}`;
      const meta = await ctx.api(idxUrl);
      if (closed || request !== indexRequest) return;
      chapters = meta.chapters || [];
      tocEl.innerHTML = `<div style="font-weight:700;padding:4px 6px 8px;">目录 (${chapters.length} 章) · ${escHtml(meta.detectedCharset || '')}</div>` +
        chapters.map((c, i) => `<div class="toc-item ${i === currentChapter ? 'active' : ''}" data-idx="${i}">${escHtml(c.title)}</div>`).join('');
      tocEl.querySelectorAll('.toc-item').forEach(el => {
        el.addEventListener('click', () => loadChapter(Number(el.dataset.idx)).catch(chapterError));
      });
      await loadChapter(Math.min(currentChapter, Math.max(0, chapters.length - 1)));
    }

    cleanupSwipe = attachSwipeController({
      viewport,
      stage,
      onNext: nextPageOrChap,
      onPrev: prevPageOrChap,
      onToggleHud: () => {
        hudVisible = !hudVisible;
        hdr.classList.toggle('hud-hidden', !hudVisible);
      },
      allowTapZones: () => prefs.horizontalPaging
    });

    function onKey(e) {
      if (e.target.closest('#modal-overlay') || e.ctrlKey || e.metaKey || e.altKey || e.isComposing) return;
      if (e.key !== 'Escape' && e.target.closest('input, textarea, select, button')) return;
      if (e.key === 'ArrowRight' || e.key === 'PageDown' || e.key === ' ') { e.preventDefault(); nextPageOrChap(); }
      else if (e.key === 'ArrowLeft' || e.key === 'PageUp') { e.preventDefault(); prevPageOrChap(); }
      else if (e.key === 'Escape') close();
    }
    window.addEventListener('keydown', onKey);
    const onResize = () => { if (prefs.horizontalPaging) renderView(); };
    window.addEventListener('resize', onResize);

    function close() {
      if (closed) return;
      closed = true;
      stopTts();
      if (cleanupSwipe) cleanupSwipe();
      window.removeEventListener('keydown', onKey);
      window.removeEventListener('resize', onResize);
      overlay.classList.add('hidden');
      overlay.innerHTML = '';
      ctx.onClose();
    }

    ctx.closeReader = close;
    bindSelectionButton(overlay.querySelector('#txt-assistant'), () => {
      openReaderAssistant(ctx, item, selectedText(stage), currentChapter, true,
        position => loadChapter(position).catch(chapterError));
    });
    bindSelectionButton(overlay.querySelector('#txt-clip'), () => {
      const excerpt = selectedText(stage).slice(0, 8000);
      if (!excerpt) return ctx.toast('请先划选要摘录的正文');
      openNoteEditor(ctx, item, { kind: 'clipping', position: currentChapter, label: chapterTitle.slice(0, 250), excerpt });
    });
    overlay.querySelector('#txt-back').onclick = close;
    overlay.querySelector('#txt-toc-toggle').onclick = () => { tocOpen = !tocOpen; tocEl.classList.toggle('collapsed', !tocOpen); renderView(); };
    overlay.querySelector('#txt-prev').onclick = prevPageOrChap;
    overlay.querySelector('#txt-next').onclick = nextPageOrChap;
    slider.onchange = () => loadChapter(Number(slider.value)).catch(chapterError);
    modeBtn.onclick = () => {
      prefs.horizontalPaging = !prefs.horizontalPaging;
      ctx.updateSettings({ reader: prefs });
      renderView();
    };
    ttsBtn.onclick = () => { if (speaking) stopTts(); else startTts(); };

    overlay.querySelector('#txt-bm-btn').onclick = async () => {
      await ctx.api(`/api/bookmarks/${encodeURIComponent(item.id)}`, {
        method: 'POST',
        body: JSON.stringify({
          label: `${chapterTitle} (第${pageIdx + 1}页)`,
          position: currentChapter,
          excerpt: chapterBody.slice(0, 60).replace(/\n/g, ' ')
        })
      });
      ctx.toast('已加入书签');
    };

    overlay.querySelector('#txt-search-btn').onclick = () => {
      ctx.openModal('全文搜索', `
        <div style="display:flex;gap:8px;">
          <input maxlength="250" id="book-search-q" class="text-input" style="flex:1;" placeholder="输入关键词回车搜索…" />
          <button class="btn primary" id="book-search-go">搜索</button>
        </div>
        <div id="book-search-res" class="list-table" style="max-height:360px;overflow-y:auto;"></div>
      `, (m) => {
        const input = m.querySelector('#book-search-q');
        const list = m.querySelector('#book-search-res');
        list.setAttribute('aria-live', 'polite');
        let request;
        input.oninput = () => { request?.abort(); list.replaceChildren(); };
        input.focus();
        const go = async () => {
          const q = input.value.trim();
          if (!q) return;
          request?.abort();
          const active = request = new AbortController();
          list.textContent = '正在搜索…';
          const searchUrl = ctx.vaultPreviewSessionId
            ? `/api/vault/preview-reader/${encodeURIComponent(ctx.vaultPreviewSessionId)}/text/search?q=${encodeURIComponent(q)}&charset=${encodeURIComponent(prefs.charset)}`
            : ctx.remotePeer
            ? `/api/lan/proxy/reader/text/search?${proxyParams(ctx.remotePeer, item.id, { q, charset: prefs.charset })}`
            : `/api/reader/text/${encodeURIComponent(item.id)}/search?q=${encodeURIComponent(q)}&charset=${encodeURIComponent(prefs.charset)}`;
          let res;
          try {
            res = await ctx.api(searchUrl, { signal: active.signal });
          } catch {
            if (m.isConnected && !active.signal.aborted) list.textContent = '搜索失败，请检查文件或连接后重试';
            return;
          }
          if (!m.isConnected || active.signal.aborted) return;
          if (!res.matches?.length) {
            list.innerHTML = '<div class="muted">未找到匹配内容</div>';
            return;
          }
          list.innerHTML = res.matches.map(hit => `
            <div class="list-row" style="cursor:pointer;" data-ch="${Number(hit.chapterIndex)}">
              <div>
                <div style="font-weight:600;">${escHtml(hit.chapterTitle)}</div>
                <div class="muted">${escHtml(hit.snippet)}</div>
              </div>
              <button class="btn sm">跳转</button>
            </div>
          `).join('');
          list.querySelectorAll('.list-row').forEach((row, index) => {
            row.onclick = () => {
              ctx.closeModal();
              loadChapter(Number(row.dataset.ch), false, res.matches[index].charOffset).catch(chapterError);
            };
          });
        };
        m.querySelector('#book-search-go').onclick = go;
        m.querySelector('#book-search-q').onkeydown = (e) => { if (e.key === 'Enter') go(); };
      });
    };

    overlay.querySelector('#txt-typo-btn').onclick = () => {
      ctx.openModal('阅读排版、编码与净化', `
        <div class="chip-row" id="pal-chips">
          ${NOVEL_PALETTES.map((p, i) => `<button class="chip ${prefs.palette === i ? 'active' : ''}" data-pal="${i}">${p.name}</button>`).join('')}
        </div>
        <label>字号：<strong id="fs-val">${prefs.fontSize}px</strong>
          <input id="fs-range" type="range" min="14" max="32" value="${prefs.fontSize}" style="width:100%;" />
        </label>
        <label>行距：<strong id="lh-val">${prefs.lineHeight}x</strong>
          <input id="lh-range" type="range" min="1.3" max="2.4" step="0.05" value="${prefs.lineHeight}" style="width:100%;" />
        </label>
        <div class="chip-row">
          <button class="chip ${prefs.serif ? 'active' : ''}" id="font-serif">典雅宋体</button>
          <button class="chip ${!prefs.serif ? 'active' : ''}" id="font-sans">现代黑体</button>
        </div>
        <label>文本编码（解决乱码）
          <select id="charset-sel" class="select-input" style="width:100%;margin-top:6px;">
            ${['auto', 'utf-8', 'gb18030', 'big5', 'utf-16le', 'utf-16be'].map(c =>
              `<option value="${c}" ${prefs.charset === c ? 'selected' : ''}>${c === 'auto' ? '自动智能识别' : c.toUpperCase()}</option>`
            ).join('')}
          </select>
        </label>
        <label>内容净化正则（每行一条过滤规则）
          <textarea id="purify-box" class="textarea-input" rows="3" style="width:100%;margin-top:6px;" placeholder="例如：请收藏本站.*">${escHtml(prefs.purifyRules || '')}</textarea>
        </label>
      `, (m) => {
        m.querySelectorAll('#pal-chips .chip').forEach(b => {
          b.onclick = () => {
            prefs.palette = Number(b.dataset.pal);
            m.querySelectorAll('#pal-chips .chip').forEach(x => x.classList.toggle('active', x === b));
            ctx.updateSettings({ reader: prefs });
            renderView();
          };
        });
        m.querySelector('#fs-range').oninput = (e) => {
          prefs.fontSize = Number(e.target.value);
          m.querySelector('#fs-val').textContent = `${prefs.fontSize}px`;
          ctx.updateSettings({ reader: prefs });
          renderView();
        };
        m.querySelector('#lh-range').oninput = (e) => {
          prefs.lineHeight = Number(e.target.value);
          m.querySelector('#lh-val').textContent = `${prefs.lineHeight}x`;
          ctx.updateSettings({ reader: prefs });
          renderView();
        };
        m.querySelector('#font-serif').onclick = () => { prefs.serif = true; ctx.updateSettings({ reader: prefs }); renderView(); };
        m.querySelector('#font-sans').onclick = () => { prefs.serif = false; ctx.updateSettings({ reader: prefs }); renderView(); };
        m.querySelector('#charset-sel').onchange = (e) => {
          prefs.charset = e.target.value;
          ctx.updateSettings({ reader: prefs });
          loadIndex().catch(chapterError);
        };
        m.querySelector('#purify-box').oninput = (e) => {
          prefs.purifyRules = e.target.value;
          ctx.updateSettings({ reader: prefs });
          renderView();
        };
      });
    };

    try {
      await loadIndex();
    } catch (err) {
      if (!closed) stage.innerHTML = `<div class="panel-card">加载失败：${escHtml(err.message)}</div>`;
    }
  }

  /* =======================================================================
     2. PDF READER (Offline PDF.js canvas, text search, and outline)
     ======================================================================= */
  const PDF_JS_ROOT = '/static/vendor/pdfjs/';
  let pdfJsPromise;

  function loadPdfJs() {
    if (!pdfJsPromise) {
      pdfJsPromise = (async () => {
        let style = document.querySelector('#pdfjs-stylesheet');
        if (!style) {
          style = document.createElement('link');
          style.id = 'pdfjs-stylesheet';
          style.rel = 'stylesheet';
          style.href = PDF_JS_ROOT + 'pdf_viewer.css';
          const cssReady = new Promise((resolve, reject) => {
            style.onload = resolve;
            style.onerror = () => { style.remove(); reject(new Error('无法载入 PDF 阅读样式')); };
          });
          document.head.append(style);
          await cssReady;
        }
        const pdfjs = await import(PDF_JS_ROOT + 'pdf.min.mjs');
        pdfjs.GlobalWorkerOptions.workerSrc = PDF_JS_ROOT + 'pdf.worker.min.mjs';
        // The PDF.js viewer component reads the matching API module from this global.
        globalThis.pdfjsLib = pdfjs;
        const viewer = await import(PDF_JS_ROOT + 'pdf_viewer.mjs');
        return { pdfjs, ...viewer };
      })().catch(error => {
        pdfJsPromise = null;
        throw error;
      });
    }
    return pdfJsPromise;
  }

  async function openPdfReader(item, ctx, overrideUrl = null) {
    const overlay = ctx.overlay;
    const fileUrl = overrideUrl || (ctx.remotePeer
      ? `/api/lan/proxy/file?${proxyParams(ctx.remotePeer, item.id)}`
      : `/api/file/${encodeURIComponent(item.id)}`);
    const localNotes = !overrideUrl && !item.vaulted && !ctx.vaultPreviewSessionId && !ctx.remotePeer;
    const storedPage = Math.max(1, (Math.trunc(Number(item.lastPosition)) || 0) + 1);
    let totalPages = Math.max(0, Math.trunc(Number(item.totalUnits)) || 0);
    let currentPage = totalPages ? Math.min(totalPages, storedPage) : storedPage;
    let savedPage = 0;
    let mode = window.innerWidth >= 1120 ? 'dual' : 'single';
    let rtl = false;
    let zoom = 1;
    let fitScale = 1;
    let usingNative = false;
    let initializing = true;
    let closed = false;
    let suppressPageChange = false;
    let loadTask;
    let pdfDoc;
    let viewer;
    let eventBus;
    let findController;
    let FindState;
    let ScrollMode;
    let SpreadMode;
    let searchQuery = '';
    const lifetime = new AbortController();

    overlay.classList.remove('hidden');
    overlay.innerHTML = `
      <header class="reader-header pdf-header">
        <div class="pdf-heading">
          <button class="btn sm" data-reader-return id="pdf-back">${ctx.icon('chevron-left', 15)} 返回</button>
          <div class="pdf-title">
            <strong data-reader-title>${escHtml(item.title)}</strong>
            <div class="muted" id="pdf-sub" role="status">正在载入 PDF…</div>
          </div>
        </div>
        <div class="pdf-controls">
          <button class="btn sm" id="pdf-outline-toggle" aria-controls="pdf-toc" aria-expanded="false" disabled>${ctx.icon('list', 15)} 目录</button>
          <button class="btn sm" id="pdf-find-toggle" aria-controls="pdf-find" aria-expanded="false" disabled>${ctx.icon('search', 15)} 搜索</button>
          <select class="select-input" id="pdf-mode" aria-label="页面布局" disabled>
            <option value="single">单页翻阅</option>
            <option value="dual">双页对开</option>
            <option value="continuous">连续滚动</option>
          </select>
          <button class="btn sm" id="pdf-rtl" aria-pressed="false" disabled>右至左</button>
          <button class="btn sm" id="pdf-night" aria-pressed="false">${ctx.icon('palette', 15)} 夜间反色</button>
          <button class="btn sm" id="pdf-zoom-out" aria-label="缩小" disabled>−</button>
          <button class="btn sm" id="pdf-zoom-in" aria-label="放大" disabled>${ctx.icon('plus', 15)}</button>
          ${localNotes ? `<button class="btn sm" id="pdf-note">${ctx.icon('bookmark', 15)} 批注</button>
            <button class="btn sm" id="pdf-assistant">${ctx.icon('book', 15)} 伴读</button>` : ''}
          <button class="btn sm" id="pdf-bm" ${overrideUrl ? 'hidden' : ''}>${ctx.icon('bookmark', 15)} 书签</button>
        </div>
      </header>
      <div class="pdf-find hidden" id="pdf-find" role="search">
        <input id="pdf-find-input" class="text-input" type="search" maxlength="250" aria-label="PDF 搜索关键词" placeholder="搜索 PDF 全文" />
        <button class="btn sm" id="pdf-find-prev" disabled>上一处</button>
        <button class="btn sm" id="pdf-find-next" disabled>下一处</button>
        <span class="muted" id="pdf-find-status" aria-live="polite"></span>
        <button class="btn sm" id="pdf-find-close" aria-label="关闭搜索">${ctx.icon('x', 15)}</button>
      </div>
      <div class="reader-body">
        <aside class="reader-sidebar pdf-outline collapsed" id="pdf-toc" aria-label="PDF 目录"></aside>
        <div class="reader-viewport" id="pdf-viewport">
          <div class="swipe-stage" id="pdf-stage">
            <div class="pdf-scroll" id="pdf-scroll"><div class="pdfViewer"></div></div>
          </div>
        </div>
      </div>
      <footer class="reader-footer">
        <div class="pdf-controls">
          <button class="btn sm" id="pdf-prev" disabled>${ctx.icon('chevron-left', 15)} 上一页</button>
          <button class="btn sm" id="pdf-next" disabled>下一页 ${ctx.icon('chevron-right', 15)}</button>
        </div>
        <div class="pdf-page-control">
          <span class="muted" id="pdf-page-lbl"></span>
          <input type="range" id="pdf-slider" min="1" max="1" value="1" aria-label="PDF 页码" disabled />
        </div>
      </footer>
    `;

    const $ = id => overlay.querySelector('#' + id);
    const viewport = $('pdf-viewport');
    const stage = $('pdf-stage');
    const scroll = $('pdf-scroll');
    const toc = $('pdf-toc');
    const outlineToggle = $('pdf-outline-toggle');
    const modeSelect = $('pdf-mode');
    const sub = $('pdf-sub');
    const pageLabel = $('pdf-page-lbl');
    const slider = $('pdf-slider');
    const findPanel = $('pdf-find');
    const findToggle = $('pdf-find-toggle');
    const findInput = $('pdf-find-input');
    const findStatus = $('pdf-find-status');
    const findPrev = $('pdf-find-prev');
    const findNext = $('pdf-find-next');

    function updatePageControls() {
      pageLabel.textContent = totalPages ? `${currentPage} / ${totalPages}` : `${currentPage} / —`;
      slider.max = String(Math.max(1, totalPages));
      slider.value = String(currentPage);
      slider.disabled = initializing || totalPages < 2;
      $('pdf-prev').disabled = initializing || currentPage <= 1;
      $('pdf-next').disabled = initializing || !totalPages || currentPage >= totalPages;
      if (!initializing) {
        sub.textContent = usingNative ? '浏览器 PDF 预览 · 使用 MyReader 翻页按钮记录进度' : `PDF.js · ${Math.round(zoom * 100)}%`;
      }
    }

    function saveProgress(force = false) {
      if (initializing || !totalPages || (overrideUrl && !ctx.remotePeer)) return;
      if (!force && currentPage === savedPage) return;
      savedPage = currentPage;
      ctx.saveProgress(item.id, currentPage - 1, totalPages, currentPage / totalPages);
    }

    function setCurrentPage(page, save = true) {
      currentPage = Math.max(1, Math.min(totalPages || page, page));
      updatePageControls();
      if (save) saveProgress();
    }

    function renderNativePage() {
      const frame = document.createElement('iframe');
      frame.className = 'pdf-native-frame';
      frame.title = item.title;
      frame.src = fileUrl + '#page=' + currentPage;
      frame.classList.toggle('inverted', viewport.classList.contains('pdf-inverted'));
      stage.replaceChildren(frame);
    }

    function goToPage(page) {
      if (initializing || closed || !Number.isInteger(page)) return;
      setCurrentPage(page);
      if (usingNative) renderNativePage();
      else viewer.currentPageNumber = currentPage;
    }

    function stepPage(direction) {
      if (mode === 'dual' && !usingNative) {
        const firstPageOfSpread = currentPage - (currentPage - 1) % 2;
        const target = firstPageOfSpread + 2 * direction;
        if (target >= 1 && target <= totalPages) goToPage(target);
        else if (direction > 0 && currentPage < totalPages) goToPage(totalPages);
        else if (direction < 0 && currentPage > 1) goToPage(1);
      } else {
        const target = currentPage + direction;
        if (target >= 1 && target <= totalPages) goToPage(target);
      }
    }

    function applyZoom() {
      if (!viewer || initializing) return;
      viewer.currentScale = fitScale * zoom;
      updatePageControls();
    }

    function fitDocument() {
      if (!viewer || initializing) return;
      suppressPageChange = true;
      try {
        viewer.currentPageNumber = currentPage;
        viewer.currentScaleValue = mode === 'continuous' ? 'page-width' : 'page-fit';
        fitScale = viewer.currentScale;
        if (zoom !== 1) applyZoom();
      } finally {
        suppressPageChange = false;
      }
    }

    function setMode(nextMode) {
      suppressPageChange = true;
      try {
        if (nextMode === 'continuous') {
          viewer.spreadMode = SpreadMode.NONE;
          viewer.scrollMode = ScrollMode.VERTICAL;
        } else {
          viewer.scrollMode = ScrollMode.PAGE;
          viewer.spreadMode = nextMode === 'dual' ? SpreadMode.ODD : SpreadMode.NONE;
        }
      } finally {
        suppressPageChange = false;
      }
      mode = nextMode === 'continuous' && viewer.scrollMode !== ScrollMode.VERTICAL ? 'single' : nextMode;
      modeSelect.value = mode;
      scroll.classList.toggle('pdf-paginated', mode !== 'continuous');
      fitDocument();
    }

    async function renderOutline() {
      const outline = await pdfDoc.getOutline();
      if (closed) return;
      if (!outline?.length) {
        toc.textContent = '此 PDF 没有目录';
        return;
      }

      function outlineList(items) {
        const list = document.createElement('ul');
        for (const entry of items) {
          const row = document.createElement('li');
          const label = document.createElement(entry.dest ? 'button' : 'span');
          label.className = 'toc-item pdf-outline-label';
          label.textContent = entry.title;
          label.title = entry.title;
          if (entry.dest) {
            label.type = 'button';
            label.onclick = async () => {
              try {
                const dest = typeof entry.dest === 'string' ? await pdfDoc.getDestination(entry.dest) : entry.dest;
                if (!Array.isArray(dest)) return;
                const ref = dest[0];
                const pageIndex = Number.isInteger(ref) ? ref : await pdfDoc.getPageIndex(ref);
                if (!closed) goToPage(pageIndex + 1);
              } catch {
                if (!closed) ctx.toast('无法打开此目录位置');
              }
            };
          }
          row.append(label);
          if (entry.items?.length) row.append(outlineList(entry.items));
          list.append(row);
        }
        return list;
      }

      toc.replaceChildren(outlineList(outline));
    }

    function toggleOutline() {
      const opened = toc.classList.toggle('collapsed') === false;
      outlineToggle.setAttribute('aria-expanded', String(opened));
    }

    function toggleFind(opened) {
      findPanel.classList.toggle('hidden', !opened);
      findToggle.setAttribute('aria-expanded', String(opened));
      if (opened) {
        findInput.focus();
        findInput.select();
        if (findInput.value.trim()) find(false, true);
      } else {
        eventBus?.dispatch('findbarclose', { source: overlay });
        findToggle.focus();
      }
    }

    function find(previous = false, repeat = false) {
      if (!eventBus) return;
      const query = findInput.value.trim();
      findPrev.disabled = findNext.disabled = !query;
      if (!query) findStatus.textContent = '';
      else if (query !== searchQuery || !repeat) findStatus.textContent = '正在搜索…';
      const type = repeat && query === searchQuery ? 'again' : '';
      searchQuery = query;
      eventBus.dispatch('find', {
        source: overlay,
        type,
        query,
        caseSensitive: false,
        entireWord: false,
        highlightAll: true,
        findPrevious: previous,
        matchDiacritics: false
      });
    }

    function showFindCount({ current, total }) {
      if (searchQuery && total) findStatus.textContent = `${current} / ${total} 处`;
    }

    function onFindState({ state, matchesCount }) {
      if (!searchQuery || findPanel.classList.contains('hidden')) return;
      if (state === FindState.PENDING) {
        findStatus.textContent = '正在搜索…';
      } else if (state === FindState.NOT_FOUND) {
        findStatus.textContent = '未找到匹配';
      } else {
        showFindCount(matchesCount);
        const page = findController.selected.pageIdx + 1;
        // The active match may be on the second page of an already visible spread.
        if (page > 0) setCurrentPage(page);
      }
    }

    const cleanupSwipe = attachSwipeController({
      viewport,
      stage,
      onNext: () => stepPage(1),
      onPrev: () => stepPage(-1),
      isEnabled: () => !initializing && !closed && !usingNative && mode !== 'continuous' && zoom <= 1.05,
      isRtl: () => rtl
    });

    function onKey(e) {
      if (e.target.closest('#modal-overlay')) return;
      if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'f' && !findToggle.disabled) {
        e.preventDefault();
        toggleFind(true);
      } else if (e.key === 'Escape') {
        if (findPanel.classList.contains('hidden')) close();
        else toggleFind(false);
      } else if (!e.target.closest('input, select, textarea') && !e.ctrlKey && !e.metaKey && !e.altKey) {
        const direction = e.key === 'ArrowRight' ? (rtl ? -1 : 1)
          : e.key === 'ArrowLeft' ? (rtl ? 1 : -1)
          : e.key === 'PageDown' || (e.key === ' ' && !e.target.closest('button')) ? 1
          : e.key === 'PageUp' ? -1 : 0;
        if (direction) {
          e.preventDefault();
          stepPage(direction);
        }
      }
    }

    function close() {
      if (closed) return;
      if (mode === 'continuous' && !initializing) viewer?.update();
      saveProgress(true);
      closed = true;
      lifetime.abort();
      cleanupSwipe();
      resizeObserver.disconnect();
      viewer?.setDocument(null);
      loadTask?.destroy().catch(() => {});
      overlay.classList.add('hidden');
      overlay.replaceChildren();
      ctx.onClose();
    }

    const resizeObserver = new ResizeObserver(fitDocument);
    resizeObserver.observe(viewport);
    window.addEventListener('keydown', onKey, { signal: lifetime.signal });
    window.addEventListener('pagehide', () => {
      if (mode === 'continuous' && !initializing) viewer?.update();
      saveProgress();
    }, { signal: lifetime.signal });
    ctx.closeReader = close;
    function selectionPage() {
      const selection = document.getSelection();
      const range = selection?.rangeCount ? selection.getRangeAt(0) : null;
      const anchor = range?.startContainer;
      const element = anchor?.nodeType === Node.ELEMENT_NODE ? anchor : anchor?.parentElement;
      const page = element?.closest('[data-page-number]');
      return page && stage.contains(page) ? Number(page.dataset.pageNumber) : currentPage;
    }
    bindSelectionButton($('pdf-note'), () => {
      if (initializing) return;
      const page = selectionPage();
      const excerpt = selectedText(stage).slice(0, 8000);
      openNoteEditor(ctx, item, { kind: 'annotation', position: page - 1, label: `? ${page} ?`, excerpt });
    });
    bindSelectionButton($('pdf-assistant'), () => {
      if (!initializing) openReaderAssistant(ctx, item, selectedText(stage), selectionPage() - 1,
        false, position => goToPage(position + 1));
    });
    $('pdf-back').onclick = close;
    $('pdf-prev').onclick = () => stepPage(-1);
    $('pdf-next').onclick = () => stepPage(1);
    slider.onchange = () => goToPage(Number(slider.value));
    modeSelect.onchange = () => setMode(modeSelect.value);
    outlineToggle.onclick = toggleOutline;
    $('pdf-rtl').onclick = e => {
      rtl = !rtl;
      scroll.classList.toggle('pdf-rtl', rtl);
      e.currentTarget.setAttribute('aria-pressed', String(rtl));
      viewer?.update();
    };
    $('pdf-night').onclick = e => {
      const inverted = viewport.classList.toggle('pdf-inverted');
      e.currentTarget.setAttribute('aria-pressed', String(inverted));
      stage.querySelector('iframe')?.classList.toggle('inverted', inverted);
    };
    $('pdf-zoom-in').onclick = () => { zoom = Math.min(3, zoom + 0.25); applyZoom(); };
    $('pdf-zoom-out').onclick = () => { zoom = Math.max(0.5, zoom - 0.25); applyZoom(); };
    findToggle.onclick = () => toggleFind(findPanel.classList.contains('hidden'));
    $('pdf-find-close').onclick = () => toggleFind(false);
    findInput.oninput = () => find();
    findInput.onkeydown = e => {
      if (e.key !== 'Enter') return;
      e.preventDefault();
      find(e.shiftKey, true);
    };
    findPrev.onclick = () => find(true, true);
    findNext.onclick = () => find(false, true);
    $('pdf-bm').onclick = async () => {
      if (initializing || overrideUrl) return;
      const label = `第 ${currentPage} 页`;
      if (ctx.remotePeer) {
        const peer = ctx.remotePeer;
        await ctx.api('/api/lan/proxy/bookmarks', {
          method: 'POST',
          body: JSON.stringify({
            host: peer.host,
            port: peer.port,
            deviceId: peer.deviceId || undefined,
            itemId: item.id,
            title: item.title,
            mediaType: item.mediaType,
            fileSizeBytes: item.fileSizeBytes || 0,
            lastPosition: currentPage - 1,
            totalUnits: totalPages,
            progress: currentPage / Math.max(1, totalPages),
            label,
            position: currentPage - 1,
            excerpt: item.title
          })
        });
      } else {
        await ctx.api(`/api/bookmarks/${encodeURIComponent(item.id)}`, {
          method: 'POST',
          body: JSON.stringify({ label, position: currentPage - 1, excerpt: item.title })
        });
      }
      ctx.toast(`已收藏第 ${currentPage} 页`);
    };

    updatePageControls();

    try {
      const engine = await loadPdfJs();
      if (closed) return;
      ({ FindState, ScrollMode, SpreadMode } = engine);
      const { pdfjs, EventBus, PDFLinkService, PDFFindController, PDFViewer } = engine;
      loadTask = pdfjs.getDocument({
        url: fileUrl,
        cMapUrl: PDF_JS_ROOT + 'cmaps/',
        cMapPacked: true,
        standardFontDataUrl: PDF_JS_ROOT + 'standard_fonts/',
        rangeChunkSize: 65536,
        isEvalSupported: false
      });
      pdfDoc = await loadTask.promise;
      if (closed) return;
      totalPages = pdfDoc.numPages;
      currentPage = Math.min(storedPage, totalPages);
      eventBus = new EventBus();
      const linkService = new PDFLinkService({ eventBus });
      findController = new PDFFindController({ eventBus, linkService });
      viewer = new PDFViewer({
        container: scroll,
        eventBus,
        linkService,
        findController,
        annotationMode: pdfjs.AnnotationMode.ENABLE,
        maxCanvasPixels: 12000000,
        abortSignal: lifetime.signal
      });
      linkService.setViewer(viewer);
      linkService.setDocument(pdfDoc);
      eventBus.on('pagechanging', ({ pageNumber }) => {
        // Preserve an explicit selection within a spread. PDF.js may prefer either visible page.
        if (!initializing && !closed && !suppressPageChange && mode === 'continuous') setCurrentPage(pageNumber);
      });
      eventBus.on('updatefindmatchescount', ({ matchesCount }) => showFindCount(matchesCount));
      eventBus.on('updatefindcontrolstate', onFindState);
      await new Promise((resolve, reject) => {
        const abort = () => reject(new DOMException('PDF 已关闭', 'AbortError'));
        lifetime.signal.addEventListener('abort', abort, { once: true });
        eventBus.on('pagesinit', () => {
          lifetime.signal.removeEventListener('abort', abort);
          resolve();
        }, { once: true });
        viewer.setDocument(pdfDoc);
        viewer.pagesPromise.catch(reject);
      });
      if (closed) return;
      initializing = false;
      setMode(mode);
      for (const id of ['pdf-outline-toggle', 'pdf-mode', 'pdf-find-toggle', 'pdf-rtl', 'pdf-zoom-in', 'pdf-zoom-out']) $(id).disabled = false;
      const continuousMode = modeSelect.querySelector('[value="continuous"]');
      continuousMode.disabled = viewer.pagesCount > 10000;
      updatePageControls();
      saveProgress();
      renderOutline().catch(() => {
        if (!closed) toc.textContent = '无法载入目录';
      });
    } catch {
      if (closed) return;
      viewer?.setDocument(null);
      viewer = null;
      loadTask?.destroy().catch(() => {});
      usingNative = true;
      if (!totalPages && !overrideUrl && !ctx.remotePeer) {
        const info = await ctx.api(`/api/reader/pdf/${encodeURIComponent(item.id)}/info`).catch(() => null);
        if (closed) return;
        totalPages = Number(info?.pageCount) || 0;
      }
      initializing = false;
      setCurrentPage(storedPage);
      renderNativePage();
    }
  }

  /* =======================================================================
     3. IMAGE GALLERY VIEWER (Horizontal Swipe + 6x Zoom + EXIF)
     ======================================================================= */
  function openImageReader(item, album, ctx, overrideUrl = null) {
    const overlay = ctx.overlay;
    overlay.classList.remove('hidden');
    const list = (!overrideUrl && album?.length) ? album : [item];
    let idx = Math.max(0, list.findIndex(x => x.id === item.id));
    let scale = 1;
    let panX = 0;
    let panY = 0;
    let rot = 0;
    let dark = true;

    overlay.innerHTML = `
      <div class="reader-header">
        <div style="display:flex;align-items:center;gap:10px;">
          <button class="btn sm" data-reader-return id="img-back">← 返回</button>
          <div>
            <div data-reader-title id="img-title" style="font-weight:700;"></div>
            <div id="img-sub" class="muted"></div>
          </div>
        </div>
        <div style="display:flex;gap:6px;">
          <button class="btn sm" id="img-rot">⟳ 旋转</button>
          <button class="btn sm" id="img-reset">1:1 复位</button>
          <button class="btn sm" id="img-bg">切换底色</button>
          <button class="btn sm" id="img-exif">${ctx.icon('file', 15)} EXIF</button>
        </div>
      </div>
      <div class="reader-body">
        <div class="reader-viewport" id="img-viewport" style="background:#07080b;">
          <div class="video-retry hidden" id="img-failure">
            <span role="status">图片无法打开，请检查原件或共享状态</span>
            <button class="btn sm" id="img-retry">重新加载</button>
          </div>
          <div class="swipe-stage" id="img-stage">
            <img id="img-el" class="image-stage-img" alt="" />
          </div>
        </div>
      </div>
      <div class="reader-footer">
        <div style="display:flex;gap:8px;">
          <button class="btn sm" id="img-prev">← 上一张</button>
          <button class="btn sm" id="img-next">下一张 →</button>
        </div>
        <span class="muted">左右滑动切图 · 滚轮缩放(最高6x) · 双击放大</span>
      </div>
    `;

    const viewport = overlay.querySelector('#img-viewport');
    const stage = overlay.querySelector('#img-stage');
    const imgEl = overlay.querySelector('#img-el');
    const titleEl = overlay.querySelector('#img-title');
    const subEl = overlay.querySelector('#img-sub');

    function applyTransform() {
      imgEl.style.transform = `translate3d(${panX}px, ${panY}px, 0) scale(${scale}) rotate(${rot}deg)`;
    }

    const failure = overlay.querySelector('#img-failure');
    imgEl.addEventListener('error', () => failure.classList.remove('hidden'));
    imgEl.addEventListener('load', () => failure.classList.add('hidden'));
    overlay.querySelector('#img-retry').onclick = renderImg;

    function renderImg() {
      failure.classList.add('hidden');
      const cur = list[idx];
      scale = 1; panX = 0; panY = 0; rot = 0;
      imgEl.src = overrideUrl || (ctx.remotePeer
        ? `/api/lan/proxy/file?${proxyParams(ctx.remotePeer, cur.id)}`
        : `/api/file/${encodeURIComponent(cur.id)}`);
      titleEl.textContent = cur.title;
      subEl.textContent = `${idx + 1} / ${list.length} · ${ctx.remotePeer ? '远程实时预览 · ' : ''}左右滑动切换相册`;
      applyTransform();
    }

    function nextImg() { if (idx + 1 < list.length) { idx++; renderImg(); } else if (list.length > 1) ctx.toast('已是最后一张'); }
    function prevImg() { if (idx > 0) { idx--; renderImg(); } else if (list.length > 1) ctx.toast('已是第一张'); }

    const cleanupSwipe = attachSwipeController({
      viewport,
      stage,
      onNext: nextImg,
      onPrev: prevImg,
      isEnabled: () => scale <= 1.05 && list.length > 1
    });

    // Zoom & pan when zoomed
    let panning = false, pStartX = 0, pStartY = 0;
    viewport.addEventListener('wheel', (e) => {
      if (Math.abs(e.deltaY) >= Math.abs(e.deltaX)) {
        e.preventDefault();
        scale = Math.max(1, Math.min(6, +(scale * (e.deltaY < 0 ? 1.16 : 0.86)).toFixed(2)));
        if (scale <= 1.02) { scale = 1; panX = 0; panY = 0; }
        applyTransform();
      }
    }, { passive: false });
    viewport.addEventListener('dblclick', () => {
      if (scale > 1.1) { scale = 1; panX = 0; panY = 0; } else scale = 2.5;
      applyTransform();
    });
    viewport.addEventListener('pointerdown', (e) => {
      if (scale > 1.05) { panning = true; pStartX = e.clientX - panX; pStartY = e.clientY - panY; }
    });
    viewport.addEventListener('pointermove', (e) => {
      if (panning) { panX = e.clientX - pStartX; panY = e.clientY - pStartY; applyTransform(); }
    });
    viewport.addEventListener('pointerup', () => { panning = false; });

    function onKey(e) {
      if (e.key === 'ArrowRight') nextImg();
      else if (e.key === 'ArrowLeft') prevImg();
      else if (e.key === 'Escape') close();
    }
    window.addEventListener('keydown', onKey);

    function close() {
      cleanupSwipe();
      window.removeEventListener('keydown', onKey);
      overlay.classList.add('hidden');
      overlay.innerHTML = '';
      ctx.onClose();
    }

    ctx.closeReader = close;
    overlay.querySelector('#img-back').onclick = close;
    overlay.querySelector('#img-prev').onclick = prevImg;
    overlay.querySelector('#img-next').onclick = nextImg;
    overlay.querySelector('#img-rot').onclick = () => { rot = (rot + 90) % 360; applyTransform(); };
    overlay.querySelector('#img-reset').onclick = () => { scale = 1; panX = 0; panY = 0; rot = 0; applyTransform(); };
    overlay.querySelector('#img-bg').onclick = () => { dark = !dark; viewport.style.background = dark ? '#07080b' : 'var(--bg)'; };
    overlay.querySelector('#img-exif').onclick = async () => {
      if (overrideUrl) { ctx.toast('加密/预览图片无外置 EXIF'); return; }
      const id = list[idx].id;
      const info = await ctx.api(`/api/reader/image/${encodeURIComponent(id)}/exif`).catch(() => null);
      if (id !== list[idx].id || !imgEl.isConnected) return;
      if (!info) { ctx.toast('暂时无法读取图片信息'); return; }
      ctx.openModal('图片信息与 EXIF', `
        <div class="list-table">
          <div class="list-row"><span>分辨率</span><strong>${info.width || '-'} × ${info.height || '-'}</strong></div>
          <div class="list-row"><span>格式</span><strong>${escHtml(info.format || '-')}</strong></div>
          <div class="list-row"><span>大小</span><strong>${ctx.formatBytes(info.fileSizeBytes || 0)}</strong></div>
          <div class="list-row"><span>设备</span><strong>${escHtml(info.camera || '无记录')}</strong></div>
          <div class="list-row"><span>拍摄时间</span><strong>${escHtml(info.dateTaken || '无记录')}</strong></div>
          <div class="list-row"><span>曝光参数</span><strong>${escHtml(info.exposure || '无记录')}</strong></div>
        </div>
      `);
    };

    renderImg();
  }

  /* =======================================================================
     4. PPTX SLIDE VIEWER (Horizontal Swipe + Outline Rail + Notes + Fullscreen)
     ======================================================================= */
  async function openPptxReader(item, ctx) {
    const overlay = ctx.overlay;
    overlay.classList.remove('hidden');
    let slides = [];
    let aspectRatio = 16 / 9;
    let slideIdx = Math.max(0, Number(item.lastPosition || 0));
    let showNotes = false;

    overlay.innerHTML = `
      <div class="reader-header">
        <div style="display:flex;align-items:center;gap:10px;">
          <button class="btn sm" data-reader-return id="ppt-back">← 返回</button>
          <div>
            <div data-reader-title style="font-weight:700;">${escHtml(item.title)}</div>
            <div class="muted" id="ppt-sub">正在解析幻灯片…</div>
          </div>
        </div>
        <div style="display:flex;gap:6px;">
          <button class="btn sm" id="ppt-notes-btn">${ctx.icon('file', 15)} 备注</button>
          <button class="btn sm" id="ppt-fs-btn">${ctx.icon('external-link', 15)} 全屏演示</button>
        </div>
      </div>
      <div class="reader-body">
        <aside class="reader-sidebar" id="ppt-outline"></aside>
        <div class="reader-viewport" id="ppt-viewport">
          <div class="swipe-stage" id="ppt-stage"></div>
        </div>
      </div>
      <div class="reader-footer">
        <div style="display:flex;gap:8px;">
          <button class="btn sm" id="ppt-prev">← 上一页</button>
          <button class="btn sm" id="ppt-next">下一页 →</button>
        </div>
        <span class="muted">左右滑动 / ←→ / 空格键翻页</span>
      </div>
    `;

    const outlineEl = overlay.querySelector('#ppt-outline');
    const viewport = overlay.querySelector('#ppt-viewport');
    const stage = overlay.querySelector('#ppt-stage');
    const subEl = overlay.querySelector('#ppt-sub');

    function slideMediaUrl(name) {
      if (ctx.vaultPreviewSessionId) {
        return `/api/vault/preview-reader/${encodeURIComponent(ctx.vaultPreviewSessionId)}/pptx/media/${encodeURIComponent(name)}`;
      }
      if (ctx.remotePeer) {
        return `/api/lan/proxy/reader/pptx/media/${encodeURIComponent(name)}?${proxyParams(ctx.remotePeer, item.id)}`;
      }
      return `/api/reader/pptx/${encodeURIComponent(item.id)}/media/${encodeURIComponent(name)}`;
    }

    function renderSlide() {
      const sl = slides[slideIdx];
      if (!sl) return;
      subEl.textContent = `幻灯片 ${slideIdx + 1} / ${slides.length} · 左右滑动或点按翻页`;
      const elements = Array.isArray(sl.elements) ? sl.elements : [];
      const hasPositioned = elements.some(el => el && el.rect && Number(el.rect.width) > 0 && Number(el.rect.height) > 0);
      const safeBg = /^#[0-9a-f]{6}$/i.test(sl.backgroundColor || '') ? sl.backgroundColor : '#ffffff';
      let slideInner = '';
      if (hasPositioned) {
        slideInner = elements.map(el => {
          const r = el.rect || { left: 0.06, top: 0.08, width: 0.88, height: 0.8 };
          const boxStyle = `left:${(Math.max(0, Math.min(0.98, Number(r.left) || 0)) * 100).toFixed(2)}%;top:${(Math.max(0, Math.min(0.98, Number(r.top) || 0)) * 100).toFixed(2)}%;width:${(Math.max(0.02, Math.min(1, Number(r.width) || 0.2)) * 100).toFixed(2)}%;height:${(Math.max(0.02, Math.min(1, Number(r.height) || 0.1)) * 100).toFixed(2)}%;`;
          if (el.type === 'image' && el.mediaName) {
            return `<div class="pptx-el pptx-el-img" style="${boxStyle}"><img src="${slideMediaUrl(el.mediaName)}" alt="" /></div>`;
          }
          if (el.type === 'table' && Array.isArray(el.rows)) {
            return `<div class="pptx-el pptx-el-table" style="${boxStyle}"><table>${el.rows.map(row => `<tr>${row.map(c => `<td>${escHtml(c)}</td>`).join('')}</tr>`).join('')}</table></div>`;
          }
          const styled = Array.isArray(el.styledParagraphs) && el.styledParagraphs.length
            ? el.styledParagraphs
            : (el.paragraphs || []).map(t => ({ text: t }));
          const cls = el.isTitle ? 'pptx-el pptx-el-title' : 'pptx-el pptx-el-text';
          const parasHtml = styled.map(p => {
            const pAlign = p.align === 'ctr' ? 'center' : p.align === 'r' ? 'right' : 'left';
            const pSize = p.fontSize ? `font-size:clamp(11px, ${(p.fontSize * 0.95 / 12).toFixed(2)}vw, ${p.fontSize}px);` : '';
            const pColor = /^#[0-9a-f]{6}$/i.test(p.color || '') ? `color:${p.color};` : '';
            const pWeight = (p.bold || el.isTitle) ? 'font-weight:700;' : '';
            return `<div style="text-align:${pAlign};${pSize}${pColor}${pWeight}">${escHtml(p.text)}</div>`;
          }).join('');
          return `<div class="${cls}" style="${boxStyle}">${parasHtml}</div>`;
        }).join('');
      } else {
        const imgsHtml = (sl.images || []).map(name =>
          `<img src="${slideMediaUrl(name)}" style="max-width:100%;max-height:260px;object-fit:contain;border-radius:8px;" />`
        ).join('');
        const tablesHtml = (sl.tables || []).map(tbl =>
          `<table>${tbl.map(r => `<tr>${r.map(c => `<td>${escHtml(c)}</td>`).join('')}</tr>`).join('')}</table>`
        ).join('');
        slideInner = `
          <h2>${escHtml(sl.title || `第 ${slideIdx + 1} 页`)}</h2>
          ${(sl.texts || []).map(t => `<div style="font-size:16px;line-height:1.6;">• ${escHtml(t)}</div>`).join('')}
          ${imgsHtml}
          ${tablesHtml}`;
      }
      const notesHtml = showNotes && sl.speakerNotes
        ? `<div class="panel-card" style="width:min(960px,92%);margin-top:12px;"><strong>演讲者备注</strong><div>${escHtml(sl.speakerNotes)}</div></div>`
        : '';

      stage.innerHTML = `
        <div style="display:flex;flex-direction:column;align-items:center;width:100%;padding:16px;">
          <div class="pptx-slide-card ${hasPositioned ? 'pptx-canvas-mode' : ''}" style="aspect-ratio:${aspectRatio};background:${safeBg};">
            ${slideInner}
          </div>
          ${notesHtml}
        </div>
      `;
      outlineEl.querySelectorAll('.toc-item').forEach((el, i) => el.classList.toggle('active', i === slideIdx));
      ctx.saveProgress(item.id, slideIdx, slides.length, (slideIdx + 1) / slides.length);
    }

    function nextSl() { if (slideIdx + 1 < slides.length) { slideIdx++; renderSlide(); } else ctx.toast('已是最后一页'); }
    function prevSl() { if (slideIdx > 0) { slideIdx--; renderSlide(); } else ctx.toast('已是第一页'); }

    const cleanupSwipe = attachSwipeController({ viewport, stage, onNext: nextSl, onPrev: prevSl });
    function onKey(e) {
      if (e.key === 'ArrowRight' || e.key === ' ' || e.key === 'PageDown') { e.preventDefault(); nextSl(); }
      else if (e.key === 'ArrowLeft' || e.key === 'PageUp') { e.preventDefault(); prevSl(); }
      else if (e.key === 'Escape') close();
    }
    window.addEventListener('keydown', onKey);

    function close() {
      cleanupSwipe();
      window.removeEventListener('keydown', onKey);
      if (document.fullscreenElement) document.exitFullscreen().catch(() => {});
      overlay.classList.add('hidden');
      overlay.innerHTML = '';
      ctx.onClose();
    }

    ctx.closeReader = close;
    overlay.querySelector('#ppt-back').onclick = close;
    overlay.querySelector('#ppt-prev').onclick = prevSl;
    overlay.querySelector('#ppt-next').onclick = nextSl;
    overlay.querySelector('#ppt-notes-btn').onclick = () => { showNotes = !showNotes; renderSlide(); };
    overlay.querySelector('#ppt-fs-btn').onclick = () => {
      if (document.fullscreenElement) document.exitFullscreen();
      else overlay.requestFullscreen?.();
    };

    try {
      const pptUrl = ctx.vaultPreviewSessionId
        ? `/api/vault/preview-reader/${encodeURIComponent(ctx.vaultPreviewSessionId)}/pptx`
        : ctx.remotePeer
        ? `/api/lan/proxy/reader/pptx?${proxyParams(ctx.remotePeer, item.id)}`
        : `/api/reader/pptx/${encodeURIComponent(item.id)}`;
      const data = await ctx.api(pptUrl);
      aspectRatio = Math.max(0.5, Math.min(3.5, Number(data.aspectRatio) || (16 / 9)));
      slides = data.slides || [];
      slideIdx = Math.max(0, Math.min(slideIdx, Math.max(0, slides.length - 1)));
      outlineEl.innerHTML = `<div style="font-weight:700;padding:4px 6px 8px;">大纲 (${slides.length} 页)</div>` +
        slides.map((s, i) => `<div class="toc-item" data-i="${i}">${i + 1}. ${escHtml(s.title || '幻灯片')}</div>`).join('');
      outlineEl.querySelectorAll('.toc-item').forEach(el => {
        el.onclick = () => { slideIdx = Number(el.dataset.i); renderSlide(); };
      });
      renderSlide();
    } catch (err) {
      stage.innerHTML = `<div class="panel-card">PPTX 解析失败：${escHtml(err.message)}</div>`;
    }
  }

  /* =======================================================================
     5. DOCX READER & FIDELITY-PRESERVING EDITOR
     ======================================================================= */
  async function openDocxReader(item, ctx) {
    const overlay = ctx.overlay;
    overlay.classList.remove('hidden');
    let editMode = false;
    let docData = { paragraphs: [], tables: [], blocks: [], images: [] };
    let docxSaveTimer = null;

    function docxMediaUrl(name) {
      const encoded = String(name || '').split('/').map(encodeURIComponent).join('/');
      if (ctx.vaultPreviewSessionId) {
        return `/api/vault/preview-reader/${encodeURIComponent(ctx.vaultPreviewSessionId)}/docx/media/${encoded}`;
      }
      if (ctx.remotePeer) {
        return `/api/lan/proxy/reader/docx/media/${encoded}?${proxyParams(ctx.remotePeer, item.id)}`;
      }
      return `/api/reader/docx/${encodeURIComponent(item.id)}/media/${encoded}`;
    }

    const isReadOnlyRemote = Boolean(ctx.remotePeer || ctx.vaultPreviewSessionId);
    overlay.innerHTML = `
      <div class="reader-header">
        <div style="display:flex;align-items:center;gap:10px;">
          <button class="btn sm" data-reader-return id="doc-back">← 返回</button>
          <div>
            <div data-reader-title style="font-weight:700;">${escHtml(item.title)}</div>
            <div class="muted">${ctx.vaultPreviewSessionId ? '隐私空间加密文档临时预览（关闭立即销毁）' : isReadOnlyRemote ? '远程 Word (.docx) 实时流式预览 · 零本地存储占用' : '原生 OOXML 保真阅读与编辑'}</div>
          </div>
        </div>
        <div style="display:flex;gap:8px;">
          ${isReadOnlyRemote ? '' : `<button class="btn sm" id="doc-edit-toggle">${ctx.icon('sliders', 15)} 切换编辑模式</button><button class="btn sm primary hidden" id="doc-save">${ctx.icon('check', 15)} 保真保存</button>`}
        </div>
      </div>
      <div class="reader-body" style="justify-content:center;overflow:hidden;">
        <div class="docx-editor-shell" id="doc-shell"><div class="muted">正在解析 DOCX…</div></div>
      </div>
    `;

    const shell = overlay.querySelector('#doc-shell');
    const editBtn = overlay.querySelector('#doc-edit-toggle');
    const saveBtn = overlay.querySelector('#doc-save');

    function saveDocxProgress() {
      const maxScroll = Math.max(0, shell.scrollHeight - shell.clientHeight);
      const pos = maxScroll > 0 ? Math.round((shell.scrollTop / maxScroll) * 1000) : 0;
      const pct = maxScroll > 0 ? Math.min(1, shell.scrollTop / maxScroll) : (docData.paragraphs?.length ? 1 : 0);
      ctx.saveProgress(item.id, pos, 1000, pct);
    }

    function renderDoc() {
      const paras = docData.paragraphs || [];
      const tables = docData.tables || [];
      const blocks = Array.isArray(docData.blocks) && docData.blocks.length ? docData.blocks : null;
      if (editMode) {
        shell.innerHTML = paras.map((p, i) =>
          `<textarea class="docx-para-input ${p.isHeading ? 'heading' : ''}" data-pidx="${i}">${escHtml(p.text)}</textarea>`
        ).join('');
      } else if (blocks) {
        shell.innerHTML = blocks.map(b => {
          if (b.type === 'image' && b.mediaName) {
            return `<figure style="margin:12px 0;text-align:center;"><img class="docx-inline-img" src="${docxMediaUrl(b.mediaName)}" alt="" loading="lazy" /></figure>`;
          }
          if (b.type === 'table' && Array.isArray(b.rows)) {
            return `<table style="width:100%;border-collapse:collapse;margin:14px 0;background:var(--surface);">${
              b.rows.map(r => `<tr>${r.map(c => `<td style="border:1px solid var(--border);padding:8px;">${escHtml(c)}</td>`).join('')}</tr>`).join('')
            }</table>`;
          }
          const style = `${b.bold ? 'font-weight:700;' : ''}${b.italic ? 'font-style:italic;' : ''}`;
          return b.isHeading
            ? `<h2 style="margin:14px 0 6px;${style}">${escHtml(b.text || '')}</h2>`
            : `<p style="margin:6px 0;line-height:1.8;font-size:16px;${style}">${escHtml(b.text || '')}</p>`;
        }).join('');
      } else {
        shell.innerHTML = paras.map(p => {
          const style = `${p.bold ? 'font-weight:700;' : ''}${p.italic ? 'font-style:italic;' : ''}`;
          return p.isHeading
            ? `<h2 style="margin:14px 0 6px;${style}">${escHtml(p.text)}</h2>`
            : `<p style="margin:6px 0;line-height:1.8;font-size:16px;${style}">${escHtml(p.text)}</p>`;
        }).join('') + tables.map(t =>
          `<table style="width:100%;border-collapse:collapse;margin:14px 0;background:var(--surface);">${
            t.map(r => `<tr>${r.map(c => `<td style="border:1px solid var(--border);padding:8px;">${escHtml(c)}</td>`).join('')}</tr>`).join('')
          }</table>`
        ).join('');
      }
      if (editBtn) editBtn.innerHTML = editMode ? `${ctx.icon('eye', 15)} 返回阅读模式` : `${ctx.icon('sliders', 15)} 切换编辑模式`;
      if (saveBtn) saveBtn.classList.toggle('hidden', !editMode);
    }

    function onDocKey(e) {
      if (e.key === 'Escape') close();
    }
    window.addEventListener('keydown', onDocKey);
    shell.addEventListener('scroll', () => {
      if (editMode) return;
      clearTimeout(docxSaveTimer);
      docxSaveTimer = setTimeout(saveDocxProgress, 400);
    }, { passive: true });

    function close() {
      clearTimeout(docxSaveTimer);
      window.removeEventListener('keydown', onDocKey);
      if (!editMode) saveDocxProgress();
      overlay.classList.add('hidden');
      overlay.innerHTML = '';
      ctx.onClose();
    }

    ctx.closeReader = close;
    overlay.querySelector('#doc-back').onclick = close;
    if (editBtn) editBtn.onclick = () => { editMode = !editMode; renderDoc(); };
    if (saveBtn) saveBtn.onclick = async () => {
      const updated = Array.from(shell.querySelectorAll('.docx-para-input')).map(el => el.value);
      await ctx.api(`/api/reader/docx/${encodeURIComponent(item.id)}`, {
        method: 'POST',
        body: JSON.stringify({ paragraphs: updated })
      });
      const data = await ctx.api(`/api/reader/docx/${encodeURIComponent(item.id)}`);
      docData = data;
      ctx.toast('已保真保存回 .docx 文件');
      editMode = false;
      renderDoc();
    };

    try {
      const docUrl = ctx.vaultPreviewSessionId
        ? `/api/vault/preview-reader/${encodeURIComponent(ctx.vaultPreviewSessionId)}/docx`
        : ctx.remotePeer
        ? `/api/lan/proxy/reader/docx?${proxyParams(ctx.remotePeer, item.id)}`
        : `/api/reader/docx/${encodeURIComponent(item.id)}`;
      docData = await ctx.api(docUrl);
      renderDoc();
      const ratio = Number(item.lastPosition || 0) / 1000;
      if (ratio > 0) {
        requestAnimationFrame(() => {
          const maxScroll = Math.max(0, shell.scrollHeight - shell.clientHeight);
          shell.scrollTop = Math.round(maxScroll * Math.min(1, ratio));
        });
      }
    } catch (err) {
      shell.innerHTML = `<div class="panel-card">DOCX 解析失败：${escHtml(err.message)}</div>`;
    }
  }

  /* =======================================================================
     6. HIGH-PERFORMANCE VIDEO PLAYER (Range 206 + Hold-2x + PiP + Subtitles)
     ======================================================================= */
  const VIDEO_SPEED_KEY = 'myreader.videoSpeed';
  let videoSpeedSave = Promise.resolve();

  function openVideoPlayer(item, ctx, overrideUrl = null) {
    const overlay = ctx.overlay;
    overlay.classList.add('video-reader');
    overlay.classList.remove('hidden');
    const url = overrideUrl || (ctx.remotePeer
      ? `/api/lan/proxy/file?${proxyParams(ctx.remotePeer, item.id)}`
      : `/api/file/${encodeURIComponent(item.id)}`);
    let normalRate = ctx.getSettings().videoSpeed;
    try { normalRate = Number(localStorage.getItem(VIDEO_SPEED_KEY) || normalRate); } catch {}
    if (!Number.isFinite(normalRate) || normalRate < 0.5 || normalRate > 3) normalRate = 1.0;
    const rates = [...new Set([0.5, 0.75, 1, 1.25, 1.5, 2, 2.5, 3, normalRate])].sort((a, b) => a - b);
    let holdTimer = null;
    let holding2x = false;
    let resumeSeconds = Number(item.lastPosition || 0) / 1000;
    let automaticRetry = true;
    let closing = false;
    let activeSubBlobUrl = null;
    let transcodeProbe = null;
    let usingTranscode = false;
    let transcodeStart = 0;
    const localCapture = !overrideUrl && !item.vaulted && !ctx.vaultPreviewSessionId && !ctx.remotePeer;

    function setTrackSource(srcUrl, label) {
      if (activeSubBlobUrl && activeSubBlobUrl !== srcUrl) {
        URL.revokeObjectURL(activeSubBlobUrl);
        activeSubBlobUrl = null;
      }
      subtitles.setTrack(null);
      video.querySelectorAll('track').forEach(t => t.remove());
      if (!srcUrl) return;
      const tr = document.createElement('track');
      tr.kind = 'subtitles';
      tr.label = label || '字幕';
      tr.src = srcUrl;
      video.appendChild(tr);
      subtitles.setTrack(tr);
    }

    overlay.innerHTML = `
      <div class="reader-header">
        <div style="display:flex;align-items:center;gap:10px;">
          <button class="btn sm" data-reader-return id="vid-back">${ctx.icon('chevron-left', 15)} 返回</button>
          <div>
            <div data-reader-title style="font-weight:700;">${escHtml(item.title)}</div>
            <div class="muted" id="vid-sub">按住画面可临时以 2x 倍速播放</div>
          </div>
        </div>
        <div style="display:flex;gap:6px;align-items:center;flex-wrap:wrap;">
          <select id="vid-rate" class="select-input" aria-label="播放速度" style="padding:5px 8px;">
            ${rates.map(r => `<option value="${r}" ${r === normalRate ? 'selected' : ''}>${r}x</option>`).join('')}
          </select>
          <select id="vid-emb-sub" class="select-input hidden" aria-label="内嵌字幕" style="padding:5px 8px;"></select>
          <button class="btn sm" id="vid-sub-btn">${ctx.icon('file', 15)} 字幕（SRT / VTT / ASS）</button>
          <input id="vid-sub-input" type="file" accept=".srt,.vtt,.ass,.ssa" hidden />
          ${localCapture ? `<button class="btn sm" id="vid-capture">${ctx.icon('image', 15)} 截图笔记</button>` : ''}
          <button class="btn sm" id="vid-pip">${ctx.icon('external-link', 15)} 画中画</button>
        </div>
      </div>
      <div class="video-shell" id="vid-shell">
        <div class="speed-2x-pill hidden" id="vid-2x-pill">${ctx.icon('play', 15)} 2.0x 临时倍速中</div>
        <video id="vid-el" autoplay playsinline preload="metadata"></video>
        <div class="video-retry hidden">
          <span role="status">无法继续播放视频</span>
          <button class="btn sm" id="vid-retry">${ctx.icon('refresh', 15)} 重试</button>
        </div>
      </div>
    `;

    const video = overlay.querySelector('#vid-el');
    const capture = overlay.querySelector('#vid-capture');
    if (capture) capture.onclick = () => {
      try {
        const position = Math.round((transcodeStart + video.currentTime) * 1000);
        const image = captureVideoFrame(video);
        if (!image) return ctx.toast('当前画面尚未就绪');
        openNoteEditor(ctx, item, { kind: 'screenshot', position, label: videoTimestamp(position), image });
      } catch {
        ctx.toast('当前视频帧无法截图');
      }
    };
    const pill2x = overlay.querySelector('#vid-2x-pill');
    const rateSel = overlay.querySelector('#vid-rate');
    const subInput = overlay.querySelector('#vid-sub-input');
    const embSubSel = overlay.querySelector('#vid-emb-sub');
    const subHint = overlay.querySelector('#vid-sub');
    const retryPanel = overlay.querySelector('.video-retry');

    const localStreamBase = (!overrideUrl && !ctx.remotePeer && !ctx.vaultPreviewSessionId)
      ? `/api/reader/video/${encodeURIComponent(item.id)}/stream`
      : '';

    function timelineState() {
      const direct = Number.isFinite(video.duration) && video.duration > 0 ? video.duration : NaN;
      const sourceDuration = Number(transcodeProbe?.duration) || Number(item.totalUnits || 0) / 1000;
      const duration = usingTranscode ? (sourceDuration > 0 ? sourceDuration : NaN) : direct;
      const position = transcodeStart + (Number(video.currentTime) || 0);
      return { position, duration, canSeek: video.readyState >= 1 && (!usingTranscode || Boolean(localStreamBase)) };
    }
    function seekAbsolute(seconds) {
      const state = timelineState();
      if (!state.canSeek || !Number.isFinite(state.duration) || !Number.isFinite(seconds)) return;
      const target = Math.max(0, Math.min(state.duration, seconds));
      if (!usingTranscode) { video.currentTime = target; return; }
      video.autoplay = !video.paused;
      transcodeStart = Number(target.toFixed(1));
      video.src = localStreamBase + '?start=' + encodeURIComponent(transcodeStart);
      video.load();
    }
    const shell = overlay.querySelector('#vid-shell');
    const isDemo = item.title === '河面航标（18 秒视频）' && item.folderTag === '测试样例';
    const subtitles = mountSubtitles(shell, video, ctx, {
      timeOffset: () => transcodeStart,
      file: () => subInput.click(),
      off: () => { embSubSel.value = ''; setTrackSource('', ''); },
      sample: isDemo ? () => setTrackSource('/static/demo-river-subtitles.vtt','样例字幕') : null,
    });
    const controls = mountVideoControls(shell, video, ctx, {
      read: timelineState, seek: seekAbsolute, subtitles: trigger => subtitles.toggle(trigger),
    });
    function persistPosition() {
      const { position, duration } = timelineState();
      if ((!overrideUrl || ctx.remotePeer) && Number.isFinite(duration) && duration > 0) {
        ctx.saveProgress(item.id, Math.floor(position * 1000), Math.floor(duration * 1000),
          Math.min(1, position / duration));
      }
    }

    video.addEventListener('loadedmetadata', () => {
      video.playbackRate = normalRate;
      if (!usingTranscode && resumeSeconds > 2 && video.duration > 0 && resumeSeconds < video.duration - 3) {
        video.currentTime = resumeSeconds;
      }
    });

    video.addEventListener('error', () => {
      if (closing) return;
      if (localStreamBase && !usingTranscode && transcodeProbe?.ffmpegAvailable) {
        usingTranscode = true;
        const startAt = Math.max(0, video.currentTime || resumeSeconds || 0);
        subHint.textContent = '已自动切换实时转码兼容流 · 按住画面 2x 倍速';
        transcodeStart = Number(startAt.toFixed(1));
        video.src = `${localStreamBase}?start=${encodeURIComponent(transcodeStart)}`;
        video.load();
        return;
      }
      if (retryPanel) {
        if (automaticRetry && [MediaError.MEDIA_ERR_ABORTED, MediaError.MEDIA_ERR_NETWORK].includes(video.error?.code)) {
          automaticRetry = false;
          if (video.currentTime > 0) resumeSeconds = video.currentTime;
          retryPanel.classList.add('hidden');
          video.load();
        } else {
          retryPanel.querySelector('[role=status]').textContent = video.error?.code === MediaError.MEDIA_ERR_NETWORK
            ? '连接中断，请检查共享或网络' : '请检查文件是否完整、格式是否支持';
          retryPanel.classList.remove('hidden');
        }
      }
    });

    if (retryPanel) {
      const retry = () => {
        if (usingTranscode && localStreamBase) {
          transcodeStart += Math.max(0, video.currentTime || 0);
          video.src = `${localStreamBase}?start=${encodeURIComponent(transcodeStart.toFixed(1))}`;
        } else if (video.currentTime > 0) resumeSeconds = video.currentTime;
        retryPanel.classList.add('hidden');
        video.load();
      };
      video.addEventListener('playing', () => {
        automaticRetry = true;
        retryPanel.classList.add('hidden');
      });
      retryPanel.querySelector('button').onclick = retry;
    }
    video.defaultPlaybackRate = normalRate;
    video.playbackRate = normalRate;
    video.src = url;
    if(isDemo && !overrideUrl && !ctx.remotePeer) setTrackSource('/static/demo-river-subtitles.vtt','样例字幕');

    if (!overrideUrl && !ctx.remotePeer && !ctx.vaultPreviewSessionId) {
      ctx.api(`/api/reader/video/${encodeURIComponent(item.id)}/probe`).then(probe => {
        if (closing) return;
        transcodeProbe = probe;
        controls.refresh();
        if (probe.needsTranscode && probe.ffmpegAvailable && !usingTranscode) {
          usingTranscode = true;
          const startAt = resumeSeconds > 2 ? resumeSeconds : 0;
          subHint.textContent = `ffmpeg 实时转码（${probe.strategy}） · 按住画面 2x 倍速`;
          transcodeStart = Number(startAt.toFixed(1));
          video.src = transcodeStart > 0
            ? `${localStreamBase}?start=${encodeURIComponent(transcodeStart)}`
            : localStreamBase;
          video.load();
        }
        const subs = Array.isArray(probe.subtitleTracks) ? probe.subtitleTracks : [];
        if (subs.length && probe.ffmpegAvailable) {
          embSubSel.innerHTML = `<option value="">内嵌字幕（关闭）</option>` + subs.map(s => {
            const label = [s.title, s.language, s.codec].filter(Boolean).join(' · ') || `轨道 ${s.index + 1}`;
            return `<option value="${s.index}">${escHtml(label)}</option>`;
          }).join('');
          embSubSel.classList.remove('hidden');
        }
      }).catch(() => {});
    }

    embSubSel.onchange = () => {
      const val = embSubSel.value;
      if (!val) {
        setTrackSource('', '');
        return;
      }
      const subUrl = `/api/reader/video/${encodeURIComponent(item.id)}/subtitle/${encodeURIComponent(val)}`;
      setTrackSource(subUrl, embSubSel.selectedOptions?.[0]?.textContent || '内嵌字幕');
    };

    const saveTimer = setInterval(persistPosition, 5000);

    let swallowedClick = false;
    video.addEventListener('click', () => {
      if (swallowedClick) { swallowedClick = false; return; }
      controls.togglePlayback();
      controls.reveal();
    });
    // Only the video surface changes the temporary rate; controls are sibling elements.
    video.addEventListener('pointerdown', (e) => {
      if (e.button !== 0 || !e.isPrimary || video.paused) return;
      swallowedClick = false;
      holdTimer = setTimeout(() => {
        swallowedClick = true;
        holding2x = true;
        video.playbackRate = 2.0;
        pill2x.classList.remove('hidden');
      }, 280);
    });
    const endHold = () => {
      clearTimeout(holdTimer);
      if (holding2x) {
        holding2x = false;
        video.playbackRate = normalRate;
        pill2x.classList.add('hidden');
      }
    };
    window.addEventListener('pointerup', endHold);
    window.addEventListener('pointercancel', endHold);

    rateSel.onchange = () => {
      normalRate = Number(rateSel.value);
      video.defaultPlaybackRate = normalRate;
      if (!holding2x) video.playbackRate = normalRate;
      try { localStorage.setItem(VIDEO_SPEED_KEY, String(normalRate)); } catch {}
      const videoSpeed = normalRate;
      videoSpeedSave = videoSpeedSave.then(() => ctx.updateSettings({ videoSpeed })).catch(() => {});
    };

    overlay.querySelector('#vid-pip').onclick = async () => {
      try {
        if (document.pictureInPictureElement) await document.exitPictureInPicture();
        else await video.requestPictureInPicture();
      } catch {
        ctx.toast('当前浏览器未开启画中画支持');
      }
    };

    overlay.querySelector('#vid-sub-btn').onclick = () => subInput.click();
    subInput.onchange = async () => {
      const f = subInput.files?.[0];
      if (!f) return;
      if(f.size > 2 * 1024 ** 2) { ctx.toast('字幕文件不能超过 2 MB'); return; }
      let text = await f.text();
      const lower = f.name.toLowerCase();
      if (lower.endsWith('.srt')) {
        text = 'WEBVTT\n\n' + text.replace(/\r/g, '').replace(/(\d\d:\d\d:\d\d),(\d\d\d)/g, '$1.$2');
      } else if (lower.endsWith('.ass') || lower.endsWith('.ssa')) {
        text = assToVtt(text);
      }
      const vttUrl = URL.createObjectURL(new Blob([text], { type: 'text/vtt' }));
      setTrackSource(vttUrl, f.name);
      activeSubBlobUrl = vttUrl;
      ctx.toast(`已加载字幕：${f.name}`);
    };

    function onKey(e) {
      if (e.defaultPrevented || e.altKey || e.ctrlKey || e.metaKey || e.isComposing ||
          e.target.closest?.('#modal-overlay, textarea, [contenteditable=true]')) return;
      if (e.key === 'Escape') {
        e.preventDefault();
        if (!e.repeat && !subtitles.close() && !controls.escapeHandled()) close();
        return;
      }
      if(e.target.closest?.('.subtitle-tuner')) return;
      if (e.target.closest?.('select,input') || (e.key === ' ' && e.target.closest?.('button'))) return;
      const key = e.key.toLowerCase();
      if (key === 'arrowright') { e.preventDefault(); controls.skip(5); }
      else if (key === 'arrowleft') { e.preventDefault(); controls.skip(-5); }
      else if ((key === ' ' || key === 'k') && !e.repeat) { e.preventDefault(); controls.togglePlayback(); controls.reveal(); }
      else if (key === 'm' && !e.repeat) { e.preventDefault(); controls.toggleMute(); controls.reveal(); }
      else if (key === 'f' && !e.repeat) { e.preventDefault(); controls.toggleFullscreen(); }
      else if (key === 'h' && !e.repeat) { e.preventDefault(); controls.toggleHud(); }
    }
    window.addEventListener('keydown', onKey);

    function close() {
      closing = true;
      clearInterval(saveTimer);
      endHold();
      window.removeEventListener('pointerup', endHold);
      window.removeEventListener('pointercancel', endHold);
      window.removeEventListener('keydown', onKey);
      persistPosition();
      controls.cleanup();
      subtitles.destroy();
      if (activeSubBlobUrl) {
        URL.revokeObjectURL(activeSubBlobUrl);
        activeSubBlobUrl = null;
      }
      video.querySelectorAll('track').forEach(t => t.remove());
      video.pause();
      video.removeAttribute('src');
      video.load();
      overlay.classList.remove('video-reader');
      overlay.classList.add('hidden');
      overlay.innerHTML = '';
      ctx.onClose();
    }

    ctx.closeReader = close;
    overlay.querySelector('#vid-back').onclick = close;
  }

  /* =======================================================================
     7. ZERO-EXTRACTION COMIC / MANGA ARCHIVE READER (.cbz / .zip)
     ======================================================================= */
  async function openComicReader(item, ctx) {
    const overlay = ctx.overlay;
    overlay.classList.remove('hidden');

    let totalPages = Math.max(1, Number(item.totalUnits || 1));
    let currentPage = Math.max(0, Number(item.lastPosition || 0));
    let dualSpread = window.innerWidth >= 1080;
    let coverAlone = true;
    let webtoonMode = false;
    let rtlManga = true;
    let scale = 1.0;
    let panX = 0;
    let panY = 0;
    let dragging = false;
    let dragOriginX = 0;
    let dragOriginY = 0;
    let dragStartPanX = 0;
    let dragStartPanY = 0;

    overlay.innerHTML = `
      <div class="reader-header">
        <div style="display:flex;align-items:center;gap:10px;min-width:0;">
          <button class="btn sm" data-reader-return id="cm-back">← 返回</button>
          <div style="min-width:0;">
            <div data-reader-title style="font-weight:700;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;">${escHtml(item.title)}</div>
            <div class="muted" id="cm-sub">正在索引漫画…</div>
          </div>
        </div>
        <div style="display:flex;gap:6px;flex-wrap:wrap;align-items:center;">
          <button class="btn sm primary" id="cm-rtl">日漫右→左</button>
          <button class="btn sm" id="cm-dual">${ctx.icon(dualSpread ? 'book' : 'file', 15)} ${dualSpread ? '双页对开' : '单页模式'}</button>
          <button class="btn sm ${coverAlone ? 'primary' : ''}" id="cm-cover-alone">封面单页</button>
          <button class="btn sm" id="cm-webtoon">${ctx.icon('list', 15)} 条漫下拉</button>
          <button class="btn sm" id="cm-zoom-out" aria-label="缩小">−</button>
          <button class="btn sm" id="cm-zoom-reset" aria-label="重置缩放">100%</button>
          <button class="btn sm" id="cm-zoom-in" aria-label="放大">+</button>
          <button class="btn sm" id="cm-bm" ${ctx.vaultPreviewSessionId || ctx.remotePeer ? 'hidden' : ''}>${ctx.icon('bookmark', 15)} 书签</button>
        </div>
      </div>
      <div class="reader-body">
        <div class="reader-viewport" id="cm-viewport" style="background:#0a0c10;">
          <div class="swipe-stage" id="cm-stage"><div class="muted">正在流式加载页面…</div></div>
        </div>
      </div>
      <div class="reader-footer">
        <div style="display:flex;gap:8px;">
          <button class="btn sm" id="cm-prev">← 上一页</button>
          <button class="btn sm" id="cm-next">下一页 →</button>
        </div>
        <div style="flex:1;display:flex;align-items:center;gap:10px;max-width:460px;">
          <span class="muted" id="cm-lbl">1 / 1</span>
          <input type="range" id="cm-slider" min="0" max="0" value="0" style="flex:1;" />
        </div>
        <span class="muted">零解压直读 · 左右滑动 / 触控板横滑 / ←→ 翻页</span>
      </div>
    `;

    const viewport = overlay.querySelector('#cm-viewport');
    const stage = overlay.querySelector('#cm-stage');
    const subEl = overlay.querySelector('#cm-sub');
    const lblEl = overlay.querySelector('#cm-lbl');
    const slider = overlay.querySelector('#cm-slider');
    const pageUrl = (idx) => ctx.vaultPreviewSessionId
      ? `/api/vault/preview-reader/${encodeURIComponent(ctx.vaultPreviewSessionId)}/comic/page/${idx}`
      : ctx.remotePeer
      ? `/api/lan/proxy/reader/comic/page/${idx}?${proxyParams(ctx.remotePeer, item.id)}`
      : `/api/reader/comic/${encodeURIComponent(item.id)}/page/${idx}`;

    function prefetch(base) {
      [base + 1, base + 2, base + 3].forEach(i => {
        if (i >= 0 && i < totalPages) {
          const im = new Image();
          im.src = pageUrl(i);
        }
      });
    }

    function applyComicTransform() {
      const target = stage.querySelector('.comic-spread-row, .comic-stage-webtoon');
      if (target) {
        target.style.transform = scale > 1.01
          ? `translate3d(${panX.toFixed(1)}px, ${panY.toFixed(1)}px, 0) scale(${scale.toFixed(2)})`
          : 'none';
      }
      const resetBtn = overlay.querySelector('#cm-zoom-reset');
      if (resetBtn) resetBtn.textContent = `${Math.round(scale * 100)}%`;
      viewport.style.cursor = scale > 1.05 ? (dragging ? 'grabbing' : 'grab') : '';
    }

    function setComicZoom(nextScale) {
      scale = Math.max(1.0, Math.min(4.0, Number(nextScale) || 1.0));
      if (scale <= 1.02) {
        scale = 1.0;
        panX = 0;
        panY = 0;
      }
      applyComicTransform();
    }

    function comicStepCount(page) {
      if (!dualSpread || webtoonMode) return 1;
      if (coverAlone && page === 0) return 1;
      return page + 1 < totalPages ? 2 : 1;
    }

    function comicHasSecondPage(page) {
      if (!dualSpread || webtoonMode || page + 1 >= totalPages) return false;
      if (coverAlone && page === 0) return false;
      return true;
    }

    function renderComic() {
      currentPage = Math.max(0, Math.min(currentPage, Math.max(0, totalPages - 1)));
      panX = 0;
      panY = 0;
      if (webtoonMode) {
        const imgs = Array.from({ length: totalPages }, (_, i) =>
          `<img src="${pageUrl(i)}" data-cpage="${i}" loading="lazy" alt="第 ${i + 1} 页" />`
        ).join('');
        stage.innerHTML = `<div class="comic-stage-webtoon" id="cm-webtoon-list">${imgs}</div>`;
        const list = stage.querySelector('#cm-webtoon-list');
        if (list) {
          const targetImg = list.querySelector(`[data-cpage="${currentPage}"]`);
          targetImg?.scrollIntoView({ behavior: 'auto', block: 'start' });
          list.addEventListener('scroll', () => {
            const top = list.scrollTop + 40;
            for (const im of list.querySelectorAll('img[data-cpage]')) {
              if (im.offsetTop + im.offsetHeight >= top) {
                const idx = Number(im.dataset.cpage || 0);
                if (idx !== currentPage) {
                  currentPage = idx;
                  subEl.textContent = `第 ${currentPage + 1} / ${totalPages} 页 · 条漫下拉模式`;
                  lblEl.textContent = `${currentPage + 1} / ${totalPages}`;
                  slider.value = String(currentPage);
                  ctx.saveProgress(item.id, currentPage, totalPages, (currentPage + 1) / Math.max(1, totalPages));
                }
                break;
              }
            }
          }, { passive: true });
        }
        subEl.textContent = `第 ${currentPage + 1} / ${totalPages} 页 · 条漫下拉模式`;
      } else {
        const hasSecond = comicHasSecondPage(currentPage);
        const urls = hasSecond
          ? (rtlManga ? [pageUrl(currentPage + 1), pageUrl(currentPage)] : [pageUrl(currentPage), pageUrl(currentPage + 1)])
          : [pageUrl(currentPage)];

        stage.innerHTML = `<div class="comic-spread-row ${hasSecond ? '' : 'single'}">${
          urls.map(u => `<img src="${u}" alt="" />`).join('')
        }</div>`;
        subEl.textContent = `第 ${currentPage + 1} / ${totalPages} 页 · ${rtlManga ? '日漫右→左' : '常规左→右'} · 零解压直读`;
      }
      applyComicTransform();

      lblEl.textContent = `${currentPage + 1} / ${totalPages}`;
      slider.max = String(Math.max(0, totalPages - 1));
      slider.value = String(currentPage);
      ctx.saveProgress(item.id, currentPage, totalPages, (currentPage + 1) / Math.max(1, totalPages));
      prefetch(currentPage);
    }

    function step(delta) {
      if (webtoonMode) return;
      if (delta > 0) {
        const target = currentPage + comicStepCount(currentPage);
        if (target >= totalPages) { ctx.toast('已是最后一页'); return; }
        currentPage = target;
        renderComic();
        return;
      }
      if (currentPage <= 0) { ctx.toast('已是第一页'); return; }
      if (!dualSpread) {
        currentPage = Math.max(0, currentPage - 1);
      } else if (coverAlone && currentPage === 1) {
        currentPage = 0;
      } else {
        currentPage = Math.max(coverAlone ? 1 : 0, currentPage - 2);
      }
      renderComic();
    }

    const cleanupSwipe = attachSwipeController({
      viewport,
      stage,
      onNext: () => step(1),
      onPrev: () => step(-1),
      isEnabled: () => !webtoonMode && scale <= 1.05,
      isRtl: () => rtlManga
    });

    function onViewportWheel(e) {
      if (!e.ctrlKey && Math.abs(e.deltaY) < 4) return;
      if (e.ctrlKey || scale > 1.05) {
        e.preventDefault();
        setComicZoom(scale + (e.deltaY < 0 ? 0.2 : -0.2));
      }
    }
    function onViewportDblClick() {
      setComicZoom(scale > 1.05 ? 1.0 : 2.0);
    }
    function onPointerDown(e) {
      if (scale <= 1.05 || e.button !== 0) return;
      dragging = true;
      dragOriginX = e.clientX;
      dragOriginY = e.clientY;
      dragStartPanX = panX;
      dragStartPanY = panY;
      applyComicTransform();
    }
    function onPointerMove(e) {
      if (!dragging) return;
      panX = dragStartPanX + (e.clientX - dragOriginX);
      panY = dragStartPanY + (e.clientY - dragOriginY);
      applyComicTransform();
    }
    function onPointerUp() {
      if (!dragging) return;
      dragging = false;
      applyComicTransform();
    }
    viewport.addEventListener('wheel', onViewportWheel, { passive: false });
    viewport.addEventListener('dblclick', onViewportDblClick);
    viewport.addEventListener('pointerdown', onPointerDown);
    window.addEventListener('pointermove', onPointerMove);
    window.addEventListener('pointerup', onPointerUp);

    function onKey(e) {
      if (e.key === 'ArrowRight' || e.key === 'PageDown' || e.key === ' ') { e.preventDefault(); step(rtlManga ? -1 : 1); }
      else if (e.key === 'ArrowLeft' || e.key === 'PageUp') { e.preventDefault(); step(rtlManga ? 1 : -1); }
      else if (e.key === '+' || e.key === '=') setComicZoom(scale + 0.25);
      else if (e.key === '-') setComicZoom(scale - 0.25);
      else if (e.key === '0') setComicZoom(1.0);
      else if (e.key === 'Escape') close();
    }
    window.addEventListener('keydown', onKey);

    function close() {
      cleanupSwipe();
      viewport.removeEventListener('wheel', onViewportWheel);
      viewport.removeEventListener('dblclick', onViewportDblClick);
      viewport.removeEventListener('pointerdown', onPointerDown);
      window.removeEventListener('pointermove', onPointerMove);
      window.removeEventListener('pointerup', onPointerUp);
      window.removeEventListener('keydown', onKey);
      overlay.classList.add('hidden');
      overlay.innerHTML = '';
      ctx.onClose();
    }

    ctx.closeReader = close;
    overlay.querySelector('#cm-back').onclick = close;
    overlay.querySelector('#cm-prev').onclick = () => step(-1);
    overlay.querySelector('#cm-next').onclick = () => step(1);
    slider.onchange = () => { currentPage = Number(slider.value); renderComic(); };
    overlay.querySelector('#cm-rtl').onclick = (e) => {
      rtlManga = !rtlManga;
      e.target.classList.toggle('primary', rtlManga);
      e.target.textContent = rtlManga ? '日漫右→左' : '常规左→右';
      renderComic();
    };
    overlay.querySelector('#cm-dual').onclick = (e) => {
      dualSpread = !dualSpread;
      e.currentTarget.innerHTML = `${ctx.icon(dualSpread ? 'book' : 'file', 15)} ${dualSpread ? '双页对开' : '单页模式'}`;
      renderComic();
    };
    overlay.querySelector('#cm-cover-alone').onclick = (e) => {
      coverAlone = !coverAlone;
      e.currentTarget.classList.toggle('primary', coverAlone);
      renderComic();
    };
    overlay.querySelector('#cm-webtoon').onclick = (e) => {
      webtoonMode = !webtoonMode;
      e.currentTarget.classList.toggle('primary', webtoonMode);
      renderComic();
    };
    overlay.querySelector('#cm-zoom-out').onclick = () => setComicZoom(scale - 0.25);
    overlay.querySelector('#cm-zoom-reset').onclick = () => setComicZoom(1.0);
    overlay.querySelector('#cm-zoom-in').onclick = () => setComicZoom(scale + 0.25);
    overlay.querySelector('#cm-bm').onclick = async () => {
      await ctx.api(`/api/bookmarks/${encodeURIComponent(item.id)}`, {
        method: 'POST',
        body: JSON.stringify({ label: `第 ${currentPage + 1} 页`, position: currentPage, excerpt: item.title })
      });
      ctx.toast(`已收藏第 ${currentPage + 1} 页`);
    };

    try {
      const comicUrl = ctx.vaultPreviewSessionId
        ? `/api/vault/preview-reader/${encodeURIComponent(ctx.vaultPreviewSessionId)}/comic`
        : ctx.remotePeer
        ? `/api/lan/proxy/reader/comic?${proxyParams(ctx.remotePeer, item.id)}`
        : `/api/reader/comic/${encodeURIComponent(item.id)}`;
      const meta = await ctx.api(comicUrl);
      totalPages = Math.max(1, Number(meta.pageCount || 1));
      renderComic();
    } catch (err) {
      stage.innerHTML = `<div class="panel-card">压缩包读取失败：${escHtml(err.message)}</div>`;
    }
  }

  /* =======================================================================
     8. AUDIOBOOK / AUDIO STREAM PLAYER
     ======================================================================= */
  function openAudioPlayer(item, ctx, overrideUrl = null) {
    const overlay = ctx.overlay;
    overlay.classList.remove('hidden');

    const url = overrideUrl || (
      ctx.remotePeer
        ? `/api/lan/proxy/file?${proxyParams(ctx.remotePeer, item.id)}`
        : `/api/file/${encodeURIComponent(item.id)}`
    );
    const storedRate = Number(ctx.getSettings().videoSpeed ?? localStorage.getItem(VIDEO_SPEED_KEY));
    let normalRate = [0.5, 0.75, 1, 1.25, 1.5, 2].includes(storedRate) ? storedRate : 1;
    let resumeSec = Number(item.lastPosition || 0) / 1000;
    let closing = false;

    const fmtTime = (sec) => {
      const s = Math.max(0, Math.floor(sec || 0));
      const h = Math.floor(s / 3600);
      const m = Math.floor((s % 3600) / 60);
      const rem = s % 60;
      return h > 0
        ? `${h}:${String(m).padStart(2, '0')}:${String(rem).padStart(2, '0')}`
        : `${m}:${String(rem).padStart(2, '0')}`;
    };

    overlay.innerHTML = `
      <div class="reader-header">
        <div style="display:flex;align-items:center;gap:10px;min-width:0;">
          <button class="btn sm" data-reader-return id="aud-back">${ctx.icon('chevron-left', 15)} 返回</button>
          <div style="min-width:0;">
            <div data-reader-title style="font-weight:700;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">${escHtml(item.title)}</div>
            <div class="muted" id="aud-sub">有声书播放 · 进度自动保存</div>
          </div>
        </div>
        <div style="display:flex;gap:6px;align-items:center;">
          <select id="aud-rate" class="select-input" aria-label="播放速度" style="padding:5px 8px;">
            ${[0.5, 0.75, 1, 1.25, 1.5, 2].map(r => `<option value="${r}" ${r === normalRate ? 'selected' : ''}>${r}x</option>`).join('')}
          </select>
        </div>
      </div>
      <div class="audio-player-shell">
        <div class="panel-card audio-player-card">
          <div class="audio-cover-badge">${ctx.icon('play', 34)}</div>
          <h2 style="margin:12px 0 4px;text-align:center;">${escHtml(item.title)}</h2>
          <div class="muted" id="aud-time" style="margin-bottom:14px;">0:00 / 0:00</div>
          <audio id="aud-el" controls autoplay preload="metadata" style="width:100%;"></audio>
          <div style="display:flex;gap:10px;justify-content:center;margin-top:14px;">
            <button class="btn sm" id="aud-rw">${ctx.icon('chevron-left', 15)} 后退 15s</button>
            <button class="btn sm primary" id="aud-ff">快进 15s ${ctx.icon('chevron-right', 15)}</button>
          </div>
        </div>
      </div>
    `;

    const audio = overlay.querySelector('#aud-el');
    const timeEl = overlay.querySelector('#aud-time');
    const rateSel = overlay.querySelector('#aud-rate');

    function syncTime() {
      timeEl.textContent = `${fmtTime(audio.currentTime)} / ${fmtTime(audio.duration)}`;
    }

    audio.addEventListener('loadedmetadata', () => {
      audio.playbackRate = normalRate;
      if (resumeSec > 2 && audio.duration > 0 && resumeSec < audio.duration - 2) {
        audio.currentTime = resumeSec;
      }
      syncTime();
    });
    audio.addEventListener('timeupdate', syncTime);
    audio.defaultPlaybackRate = normalRate;
    audio.playbackRate = normalRate;
    audio.src = url;

    const saveTimer = setInterval(() => {
      if (!closing && (!overrideUrl || ctx.remotePeer) && audio.duration > 0) {
        ctx.saveProgress(item.id, Math.floor(audio.currentTime * 1000), Math.floor(audio.duration * 1000), audio.currentTime / audio.duration);
      }
    }, 5000);

    rateSel.onchange = () => {
      normalRate = Number(rateSel.value) || 1;
      audio.defaultPlaybackRate = normalRate;
      audio.playbackRate = normalRate;
      ctx.updateSettings({ videoSpeed: normalRate }).catch(() => {});
    };
    overlay.querySelector('#aud-rw').onclick = () => { audio.currentTime = Math.max(0, audio.currentTime - 15); };
    overlay.querySelector('#aud-ff').onclick = () => { audio.currentTime = Math.min(audio.duration || 0, audio.currentTime + 15); };

    function onKey(e) {
      if (e.key === 'Escape') close();
      else if (e.key === ' ') { e.preventDefault(); if (audio.paused) audio.play(); else audio.pause(); }
      else if (e.key === 'ArrowLeft') { e.preventDefault(); audio.currentTime = Math.max(0, audio.currentTime - 15); }
      else if (e.key === 'ArrowRight') { e.preventDefault(); audio.currentTime = Math.min(audio.duration || 0, audio.currentTime + 15); }
    }
    window.addEventListener('keydown', onKey);

    function close() {
      closing = true;
      clearInterval(saveTimer);
      window.removeEventListener('keydown', onKey);
      if ((!overrideUrl || ctx.remotePeer) && audio.duration > 0) {
        ctx.saveProgress(item.id, Math.floor(audio.currentTime * 1000), Math.floor(audio.duration * 1000), audio.currentTime / audio.duration);
      }
      audio.pause();
      audio.removeAttribute('src');
      audio.load();
      overlay.classList.add('hidden');
      overlay.innerHTML = '';
      ctx.onClose();
    }
    ctx.closeReader = close;
    overlay.querySelector('#aud-back').onclick = close;
  }

  return {
    openTextReader,
    openPdfReader,
    openImageReader,
    openPptxReader,
    openDocxReader,
    openVideoPlayer,
    openComicReader,
    openAudioPlayer
  };
})();

window.MyReaderReaders = readers;
