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

function readContext(passages) {
  return passages.slice().sort((a, b) => a.unit - b.unit)
    .map(({ unit, text }) => `[${unit + 1}]\n${text}`).join('\n\n').slice(0, 16000);
}

export function openReaderAssistant(ctx, item, selection, unit, textBook = true) {
  const passages = readBooks.get(item.id) || [];
  const chapter = readContext(passages.filter(entry => entry.unit === unit));
  const book = readContext(passages);
  const options = [
    ['definition', selection.slice(0, 3000)], ['translation', selection.slice(0, 3000)],
    ['recap', book], ['chapter-outline', textBook ? chapter : ''], ['book-outline', book],
    ['relationships', book]
  ];
  ctx.openModal('阅读助手', `
    <form class="reading-assistant-form">
      <button type="button" class="btn" data-mark>将所选文字记录为已读</button>
      <label>操作<select name="operation" class="select-input">
        ${options.map(([op, text]) => `<option value="${op}" ${text ? '' : 'disabled'}>${actions[op]}</option>`).join('')}
      </select></label>
      <p class="muted">回顾、大纲和人物关系只使用本次打开应用后手动记录的已读片段。</p>
      <details><summary>查看将发送给模型的文字</summary><pre class="assistant-result" data-preview></pre></details>
      <button type="submit" class="btn primary">发送给已配置的模型</button>
      <div role="status" class="assistant-result" aria-live="polite"></div>
    </form>`, card => {
    const form = card.querySelector('form');
    const mark = card.querySelector('[data-mark]');
    const button = form.querySelector('[type=submit]');
    const status = form.querySelector('[role=status]');
    const operation = form.elements.operation;
    const payloads = new Map(options);
    operation.value = options.find(([, text]) => text)?.[0] || '';
    const preview = () => {
      button.disabled = !payloads.get(operation.value);
      card.querySelector('[data-preview]').textContent = payloads.get(operation.value) || '请先选择或记录已读文字。';
    };
    operation.onchange = preview;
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
      openReaderAssistant(ctx, item, selection, unit, textBook);
    };
    form.onsubmit = async event => {
      event.preventDefault();
      const text = payloads.get(operation.value);
      if (!text) return;
      operation.disabled = mark.disabled = true;
      const result = await send(ctx.api, { operation: operation.value, itemId: item.id, text }, status, button);
      if (result) status.textContent = result.answer;
      operation.disabled = false;
      mark.disabled = !selection;
      preview();
    };
  });
}

export function openLibraryQuestion(ctx) {
  ctx.openModal('跨书库笔记问答', `
    <form class="reading-assistant-form">
      <label>问题<input name="question" class="text-input" required maxlength="1500" /></label>
      <p class="muted">发送时会选取本机公开书库中的相关文字笔记。视频截图与私密库内容不会发送。</p>
      <button type="submit" class="btn primary">发送问题和相关笔记</button>
      <div role="status" class="assistant-result" aria-live="polite"></div>
      <ol class="assistant-sources"></ol>
    </form>`, card => {
    const form = card.querySelector('form');
    const status = form.querySelector('[role=status]');
    const sources = form.querySelector('ol');
    form.onsubmit = async event => {
      event.preventDefault();
      sources.replaceChildren();
      const result = await send(ctx.api, { operation: 'library-qa', question: form.elements.question.value.trim() },
        status, form.querySelector('[type=submit]'));
      if (!result) return;
      status.textContent = result.answer;
      for (const source of result.sources) {
        const line = document.createElement('li');
        line.textContent = source.label ? `${source.itemTitle} · ${source.label}` : source.itemTitle;
        sources.append(line);
      }
    };
  });
}
