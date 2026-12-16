const actions = {
  definition: '解释选中文字', translation: '翻译选中文字', recap: '已读回顾',
  'chapter-outline': '本章已读大纲', 'book-outline': '全书已读大纲', relationships: '已读人物关系'
};
const readBooks = new Map();

export function selectedText(root) {
  const selection = document.getSelection();
  return selection?.rangeCount && !selection.isCollapsed &&
    root.contains(selection.anchorNode) && root.contains(selection.focusNode) ? selection.toString().trim() : '';
}

export function bindSelectionButton(button, action) {
  if (!button) return;
  button.addEventListener('mousedown', event => event.preventDefault());
  button.onclick = action;
}

export async function openAssistantSettings({ api, openModal, toast }) {
  try {
    const config = await api('/api/assistant/settings');
    openModal('阅读助手设置', `
      <form class="reading-assistant-form">
        <label>API 地址<input name="baseUrl" type="url" class="text-input" required maxlength="2048"
          placeholder="https://api.openai.com/v1" /></label>
        <div class="assistant-actions">
          <button type="button" class="btn sm" data-endpoint="http://127.0.0.1:11434/v1">Ollama</button>
          <button type="button" class="btn sm" data-endpoint="http://127.0.0.1:1234/v1">LM Studio</button>
        </div>
        <label>模型<input name="model" class="text-input" required maxlength="200" /></label>
        <label>API 密钥<input name="apiKey" type="password" class="text-input" autocomplete="new-password"
          maxlength="4096" /></label>
        <label><input name="clearKey" type="checkbox" /> 清除已保存的密钥</label>
        <div class="muted">Windows 使用系统保护密钥。本地模型可将密钥留空。</div>
        <button class="btn primary" type="submit">保存</button>
        <div role="status" class="muted"></div>
      </form>`, card => {
      const form = card.querySelector('form');
      const { baseUrl, model, apiKey, clearKey } = form.elements;
      const status = form.querySelector('[role=status]');
      baseUrl.value = config.baseUrl;
      model.value = config.model;
      function updateKey(saved) {
        apiKey.value = '';
        apiKey.placeholder = saved.hasKey ? '已保存，留空保留' : '可选';
        clearKey.checked = false;
        clearKey.disabled = !saved.hasKey;
      }
      updateKey(config);
      form.querySelectorAll('[data-endpoint]').forEach(button => {
        button.onclick = () => { baseUrl.value = button.dataset.endpoint; model.focus(); };
      });
      form.onsubmit = async event => {
        event.preventDefault();
        const submit = form.querySelector('[type=submit]');
        submit.disabled = true;
        try {
          updateKey(await api('/api/assistant/settings', {
            method: 'POST',
            body: JSON.stringify({ baseUrl: baseUrl.value.trim(), model: model.value.trim(),
              apiKey: apiKey.value.trim(), clearKey: clearKey.checked })
          }));
          status.textContent = '已保存。';
        } catch (error) {
          status.textContent = error.message;
        } finally {
          submit.disabled = false;
        }
      };
    });
  } catch (error) {
    toast(error.message);
  }
}

async function send(api, body, status, button) {
  button.disabled = true;
  status.textContent = '正在等待模型回复…';
  try {
    return await api('/api/assistant/ask', {
      method: 'POST', body: JSON.stringify({ ...body, send: true })
    });
  } catch (error) {
    status.textContent = error.message;
    return null;
  } finally {
    button.disabled = false;
  }
}

export function readEvidence(passages, current, { here = false, textBook = true } = {}) {
  const eligible = passages.filter(row => Number.isSafeInteger(row.unit) && row.unit >= 0 &&
    (here ? row.unit === current : row.unit <= current) && typeof row.text === 'string' && row.text.trim());
  const references = [];
  let content = '';
  for (const row of eligible.sort((a, b) => a.unit - b.unit)) {
    const number = references.length + 1;
    const label = textBook ? `章节 ${row.unit + 1}` : `第 ${row.unit + 1} 页`;
    const heading = (content ? '\n\n' : '') + `[${number}] ${label}\n`;
    const remaining = 16000 - content.length - heading.length;
    if (remaining < 24) break;
    const excerpt = row.text.slice(0, remaining);
    content += heading + excerpt;
    references.push({ number, label, position: row.unit, excerpt });
  }
  return { text: content, references };
}

export function answerCitations(answer, count) {
  return [...new Set([...String(answer).matchAll(/\[([1-9][0-9]{0,3})\]/g)]
    .map(match => Number(match[1])).filter(number => number <= count))];
}

function renderReaderCitations(container, answer, references, onOpen) {
  container.replaceChildren();
  if (!references.length) return;
  const cited = answerCitations(answer, references.length);
  const heading = document.createElement('p');
  heading.textContent = cited.length ? '模型引用的资料（不代表已证实）' : '回答没有有效引用；以下为提供的资料';
  container.append(heading);
  for (const number of cited.length ? cited : references.map(row => row.number)) {
    const row = references[number - 1];
    const link = document.createElement(onOpen ? 'button' : 'span');
    if (onOpen) {
      link.type = 'button';
      link.className = 'btn sm';
      link.onclick = () => onOpen(row);
    }
    link.textContent = `[${number}] ${row.label}`;
    container.append(link);
  }
}

export function openReaderAssistant(ctx, item, selection, unit, textBook = true, onJump = null) {
  const passages = readBooks.get(item.id) || [];
  const chapter = readEvidence(passages, unit, { here: true, textBook });
  const book = readEvidence(passages, unit, { textBook });
  const selected = { text: selection.slice(0, 3000), references: [] };
  const options = [
    ['definition', selected], ['translation', selected],
    ['recap', book], ['chapter-outline', textBook ? chapter : { text: '', references: [] }], ['book-outline', book],
    ['relationships', book]
  ];
  ctx.openModal('阅读助手', `
    <form class="reading-assistant-form">
      <button type="button" class="btn" data-mark>将所选文字记录为已读</button>
      <label>操作<select name="operation" class="select-input">
        ${options.map(([op, payload]) => `<option value="${op}" ${payload.text ? '' : 'disabled'}>${actions[op]}</option>`).join('')}
      </select></label>
      <p class="muted">回顾、大纲和人物关系只使用本次打开应用后手动记录、且不在当前位置之后的片段。</p>
      <details open><summary>查看将发送给模型的文字</summary><pre class="assistant-result" data-preview></pre></details>
      <button type="submit" class="btn primary">发送预览中的文字</button>
      <div role="status" class="assistant-result" aria-live="polite"></div>
      <div class="assistant-actions" data-citations></div>
    </form>`, card => {
    const form = card.querySelector('form');
    const mark = card.querySelector('[data-mark]');
    const button = form.querySelector('[type=submit]');
    const status = form.querySelector('[role=status]');
    const operation = form.elements.operation;
    const payloads = new Map(options);
    const citations = card.querySelector('[data-citations]');
    operation.value = options.find(([, payload]) => payload.text)?.[0] || '';
    const preview = () => {
      const text = payloads.get(operation.value)?.text;
      button.disabled = !text;
      card.querySelector('[data-preview]').textContent = text || '请先选择或记录已读文字。';
    };
    operation.onchange = () => {
      citations.replaceChildren();
      status.textContent = '';
      preview();
    };
    preview();
    mark.disabled = !selection;
    mark.onclick = () => {
      const entry = { unit, text: selection.slice(0, 8000) };
      const updated = passages.filter(old => old.unit !== entry.unit || old.text !== entry.text);
      updated.push(entry);
      while (updated.reduce((size, part) => size + part.text.length, 0) > 15000 || updated.length > 64) updated.shift();
      readBooks.delete(item.id);
      readBooks.set(item.id, updated);
      if (readBooks.size > 24) readBooks.delete(readBooks.keys().next().value);
      ctx.toast('已记录选中的文字');
      openReaderAssistant(ctx, item, selection, unit, textBook, onJump);
    };
    form.onsubmit = async event => {
      event.preventDefault();
      const payload = payloads.get(operation.value);
      if (!payload?.text) return;
      operation.disabled = mark.disabled = true;
      citations.replaceChildren();
      const result = await send(ctx.api, { operation: operation.value, itemId: item.id, text: payload.text }, status, button);
      if (result) {
        status.textContent = result.answer;
        renderReaderCitations(citations, result.answer, payload.references, onJump ? source => {
          ctx.closeModal();
          onJump(source.position);
        } : null);
      }
      operation.disabled = false;
      mark.disabled = !selection;
      preview();
    };
  });
}

export function openLibraryQuestion(ctx, activeScope = {}) {
  const filtered = Object.values(activeScope).some(Boolean);
  ctx.openModal('笔记问答', `
    <form class="reading-assistant-form">
      <label>问题<input name="question" class="text-input" required maxlength="1500" /></label>
      ${filtered ? '<label><input name="onlyFiltered" type="checkbox" checked /> 仅用当前筛选的笔记</label>' : ''}
      <p class="muted">先在本机预览选中的公开笔记；只有确认发送才会请求模型。图片与私密库不发送。</p>
      <div data-qa-preview hidden>
        <p class="muted" data-qa-provider></p>
        <pre class="assistant-result" data-qa-evidence></pre>
      </div>
      <button type="submit" class="btn primary">预览相关笔记（仅本机）</button>
      <div role="status" class="assistant-result" aria-live="polite"></div>
      <div class="assistant-actions" data-qa-sources></div>
    </form>`, card => {
    const form = card.querySelector('form'), status = form.querySelector('[role=status]');
    const sources = form.querySelector('[data-qa-sources]'), preview = form.querySelector('[data-qa-preview]');
    const button = form.querySelector('[type=submit]'), question = form.elements.question;
    const useFilter = form.elements.onlyFiltered;
    let reviewed = null;
    let busy = false;
    const reset = () => {
      reviewed = null;
      preview.hidden = true;
      sources.replaceChildren();
      status.textContent = '';
      button.textContent = '预览相关笔记（仅本机）';
      button.disabled = false;
    };
    form.oninput = reset;
    form.onsubmit = async event => {
      event.preventDefault();
      if (busy) return;
      const q = question.value.trim();
      if (!q) return;
      const scope = useFilter?.checked ? activeScope : {};
      busy = question.disabled = button.disabled = true;
      if (useFilter) useFilter.disabled = true;
      try {
        if (!reviewed) {
          const candidate = await ctx.api('/api/assistant/preview', {
            method: 'POST', body: JSON.stringify({ question: q, scope })
          });
          preview.hidden = false;
          form.querySelector('[data-qa-provider]').textContent = candidate.endpoint
            ? `发送目标：${new URL(candidate.endpoint).host} / ${candidate.model}` : '尚未配置模型';
          form.querySelector('[data-qa-evidence]').textContent = candidate.notes.map(row =>
            `[${row.number}] ${row.book} · ${row.label}\n${row.excerpt}\n${row.note}`).join('\n\n') || '没有符合范围的相关笔记。';
          if (candidate.notes.length && candidate.endpoint) {
            reviewed = candidate;
            button.textContent = '发送问题和预览中的笔记';
          }
        } else {
          const result = await send(ctx.api, {
            operation: 'library-qa', question: q, scope, evidenceDigest: reviewed.digest
          }, status, button);
          if (!result) {
            reviewed = null;
            button.textContent = '预览相关笔记（仅本机）';
            return;
          }
          status.textContent = result.answer;
          renderReaderCitations(sources, result.answer, result.sources.map(source => ({
            ...source, label: source.label ? `${source.itemTitle} · ${source.label}` : source.itemTitle
          })), ctx.openSource || null);
        }
      } catch (error) {
        status.textContent = error.message;
      } finally {
        busy = question.disabled = button.disabled = false;
        if (useFilter) useFilter.disabled = false;
      }
    };
  });
}
