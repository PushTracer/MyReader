import { openLibraryQuestion } from './assistant.mjs';

const kinds = { bookmark: '书签', annotation: 'PDF 批注', clipping: '摘录', screenshot: '视频截图' };

export function videoTimestamp(ms) {
  const seconds = Math.floor(ms / 1000);
  return [Math.floor(seconds / 3600), Math.floor(seconds / 60) % 60, seconds % 60]
    .map(value => String(value).padStart(2, '0')).join(':');
}

export function captureVideoFrame(video) {
  if (video.readyState < 2 || !video.videoWidth || !video.videoHeight) return '';
  const canvas = document.createElement('canvas');
  const scale = Math.min(1, 1280 / Math.max(video.videoWidth, video.videoHeight));
  canvas.width = Math.max(1, Math.round(video.videoWidth * scale));
  canvas.height = Math.max(1, Math.round(video.videoHeight * scale));
  canvas.getContext('2d').drawImage(video, 0, 0, canvas.width, canvas.height);
  return canvas.toDataURL('image/jpeg', 0.82).split(',')[1] || '';
}

export function openNoteEditor(ctx, item, draft) {
  ctx.openModal(kinds[draft.kind], `
    <form class="reading-assistant-form">
      <div class="muted" data-anchor></div>
      <blockquote class="note-excerpt" hidden></blockquote>
      <label>笔记<textarea name="note" class="text-input" rows="4" maxlength="8000"></textarea></label>
      <label>标签<input name="tags" class="text-input" maxlength="600" placeholder="用逗号分隔" /></label>
      <button type="submit" class="btn primary">保存到笔记中心</button>
      <div role="status" class="muted"></div>
    </form>`, card => {
    const form = card.querySelector('form');
    form.querySelector('[data-anchor]').textContent = draft.label;
    if (draft.excerpt) {
      const quote = form.querySelector('blockquote');
      quote.hidden = false;
      quote.textContent = draft.excerpt;
    }
    form.onsubmit = async event => {
      event.preventDefault();
      const button = form.querySelector('[type=submit]');
      button.disabled = true;
      try {
        const tags = form.elements.tags.value.split(/[,，]/).map(tag => tag.trim()).filter(Boolean);
        await ctx.api('/api/notes/' + encodeURIComponent(item.id), {
          method: 'POST', body: JSON.stringify({ ...draft, tags, note: form.elements.note.value.trim() })
        });
        if (form.isConnected) ctx.closeModal();
        ctx.toast('已保存到笔记中心');
      } catch (error) {
        form.querySelector('[role=status]').textContent = error.message;
      } finally {
        button.disabled = false;
      }
    };
  });
}

function noteRow(note, { esc }) {
  const endpoint = [note.itemId, note.id].map(encodeURIComponent).join('/');
  const kind = note.kind || 'bookmark';
  const tags = Array.isArray(note.tags) ? note.tags : [];
  return `<article class="list-row note-row">
    <div>
      <strong>${esc(note.itemTitle)}</strong>
      <div class="muted">${kinds[kind] || kinds.bookmark} · ${esc(note.label)}</div>
      ${tags.length ? `<div class="note-tags">${tags.map(tag => `<button class="btn sm" type="button" data-note-topic="${esc(tag)}">${esc(tag)}</button>`).join('')}</div>` : ''}
      ${note.excerpt ? `<blockquote class="note-excerpt">${esc(note.excerpt)}</blockquote>` : ''}
      ${note.note ? `<p class="note-excerpt">${esc(note.note)}</p>` : ''}
      ${note.hasImage ? `<a href="/api/notes/${esc(endpoint)}/image" target="_blank" rel="noopener">
        <img class="note-image" loading="lazy" src="/api/notes/${esc(endpoint)}/image" alt="视频截图 ${videoTimestamp(note.position)}" />
      </a>` : ''}
    </div>
    <div class="assistant-actions"><button class="btn sm" type="button" data-note-source="${esc(endpoint)}">回到原文</button>
    <button class="btn sm danger" data-delete="/api/${kind === 'bookmark' ? 'bookmarks' : 'notes'}/${esc(endpoint)}">删除</button></div>
  </article>`;
}

export async function openNotesCenter(ctx) {
  const { api, openModal, toast, esc, icon } = ctx;
  try {
    let notes = (await api('/api/notes/all')).notes;
    const books = new Map(notes.map(note => [note.itemId, note.itemTitle]));
    const tags = Array.from(new Set(notes.flatMap(note => Array.isArray(note.tags) ? note.tags : []))).sort();
    openModal('书签与阅读笔记', `
      <div class="notes-filters">
        <input class="text-input" type="search" aria-label="搜索笔记" placeholder="搜索笔记…" />
        <select class="select-input" name="book" aria-label="按书名筛选">
          <option value="">全部书籍</option>
          ${Array.from(books, ([id, title]) => `<option value="${esc(id)}">${esc(title)}</option>`).join('')}
        </select>
        <select class="select-input" name="tag" aria-label="按标签筛选">
          <option value="">全部标签</option>
          ${tags.map(tag => `<option value="${esc(tag)}">${esc(tag)}</option>`).join('')}
        </select>
      </div>
      <div class="assistant-actions">
        <a class="btn primary" data-archive download="MyReader_Notes.zip">${icon('download', 16)} 导出筛选结果</a>
        <button class="btn" type="button" data-incremental title="选择之前导出的 manifest.json">增量导出</button>
        <input type="file" accept=".json,application/json" data-manifest hidden />
        <a class="btn" href="/api/notes/export.md" download="MyReader_Notes.md">导出单个 Markdown</a>
        <button class="btn" type="button" data-ask>跨书库提问</button>
      </div>
      <div class="notes-list"></div>`, card => {
      const search = card.querySelector('input[type=search]');
      const book = card.querySelector('[name=book]');
      const tag = card.querySelector('[name=tag]');
      const list = card.querySelector('.notes-list');
      const archive = card.querySelector('[data-archive]');
      const incremental = card.querySelector('[data-incremental]');
      const manifest = card.querySelector('[data-manifest]');
      incremental.onclick = () => manifest.click();
      manifest.onchange = async () => {
        const file = manifest.files?.[0];
        manifest.value = '';
        if (!file) return;
        incremental.disabled = true;
        try {
          if (file.size > 2 * 1024 * 1024) throw new Error('清单大于 2 MiB');
          const previous = JSON.parse(await file.text());
          const response = await fetch('/api/notes/incremental.zip', {
            method: 'POST', headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ book: book.value, tag: tag.value, text: search.value, previous })
          });
          if (!response.ok) {
            const error = await response.json();
            throw new Error(error.error || '增量导出失败');
          }
          const url = URL.createObjectURL(await response.blob());
          const link = document.createElement('a');
          link.href = url;
          link.download = 'MyReader_Notes_Incremental.zip';
          link.click();
          setTimeout(() => URL.revokeObjectURL(url), 60_000);
          toast('增量包不删除旧文件，删除清单仅供参考。');
        } catch (error) {
          toast(error instanceof SyntaxError ? '请选择有效的 manifest.json' : error.message);
        } finally {
          incremental.disabled = false;
        }
      };
      function render() {
        const text = search.value.trim().toLowerCase();
        const tagged = tag.value.toLowerCase();
        const filtered = notes.filter(note => {
          const noteTags = Array.isArray(note.tags) ? note.tags : [];
          return (!book.value || note.itemId === book.value) &&
            (!tagged || noteTags.some(value => value.toLowerCase() === tagged)) &&
            (!text || [note.itemTitle, note.label, note.excerpt, note.note, ...noteTags]
              .some(value => String(value).toLowerCase().includes(text)));
        });
        archive.href = '/api/notes/archive.zip?' + new URLSearchParams({ book: book.value, tag: tag.value, text: search.value });
        list.innerHTML = filtered.map(note => noteRow(note, ctx)).join('') || '<p class="muted">没有符合筛选条件的笔记。</p>';
      }
      search.oninput = book.onchange = tag.onchange = render;
      card.querySelector('[data-ask]').onclick = () => openLibraryQuestion(ctx, {
        book: book.value, tag: tag.value, text: search.value
      });
      list.onclick = async event => {
        const topic = event.target.closest('[data-note-topic]');
        if (topic) {
          tag.value = topic.dataset.noteTopic;
          render();
          return;
        }
        const source = event.target.closest('[data-note-source]');
        if (source) {
          const match = notes.find(note => [note.itemId, note.id].map(encodeURIComponent).join('/') === source.dataset.noteSource);
          if (match) ctx.openSource(match);
          return;
        }
        const button = event.target.closest('[data-delete]');
        if (!button) return;
        button.disabled = true;
        try {
          await api(button.dataset.delete, { method: 'DELETE' });
          notes = (await api('/api/notes/all')).notes;
          render();
        } catch (error) {
          toast(error.message);
          button.disabled = false;
        }
      };
      render();
    });
  } catch (error) {
    toast(error.message);
  }
}
