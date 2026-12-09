export const NOVEL_PALETTES = [
  { name: '跟随皮肤', bg: null, fg: null },
  { name: '宣纸暖白', bg: '#f6f1e6', fg: '#26211b' },
  { name: '护眼豆沙', bg: '#e3eddf', fg: '#1f2e22' },
  { name: '羊皮古卷', bg: '#ede0c8', fg: '#2f2316' },
  { name: '柔黑夜读', bg: '#111318', fg: '#d5dae3' }
];

export function escHtml(str) {
  return String(str ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

export function proxyParams(peer, itemId, extra = {}) {
  const p = new URLSearchParams({ host: peer.host, port: String(peer.port), itemId: String(itemId) });
  if (peer.deviceId) p.set('deviceId', peer.deviceId);
  for (const [k, v] of Object.entries(extra)) {
    if (v !== undefined && v !== null) p.set(k, String(v));
  }
  return p.toString();
}

export function paginateChapterText(title, body, budgetChars) {
  const safeBudget = Math.max(180, Math.min(3600, budgetChars || 900));
  const cleanBody = String(body || '').replace(/\r\n/g, '\n').replace(/\r/g, '\n').trim();
  if (!cleanBody) {
    return [title ? `${title}\n\n（本章暂无内容）` : '（本章暂无内容）'];
  }
  const fullText = title ? `${title}\n\n${cleanBody}` : cleanBody;
  if (fullText.length <= safeBudget) return [fullText];

  const pages = [];
  let cursor = 0;
  const total = fullText.length;

  while (cursor < total) {
    while (cursor < total && fullText[cursor] === '\n') cursor++;
    if (cursor >= total) break;

    let idx = cursor;
    let units = 0;
    let lastNl = -1;
    let lastSent = -1;
    let lastSpace = -1;

    while (idx < total && units < safeBudget) {
      const ch = fullText[idx];
      const code = fullText.charCodeAt(idx);
      units += ch === '\n' ? 24 : (code < 128 ? 1 : 2);
      if (ch === '\n') lastNl = idx + 1;
      else if ('。！？”.!?'.includes(ch)) lastSent = idx + 1;
      else if (ch === ' ' || ch === '\t') lastSpace = idx + 1;
      idx++;
    }

    if (idx >= total) {
      const tail = fullText.slice(cursor).trimEnd();
      if (tail) pages.push(tail);
      break;
    }

    const minCut = cursor + Math.max(1, Math.floor((idx - cursor) * 0.55));
    const cut = Math.max(
      cursor + 1,
      lastNl >= minCut ? lastNl : (lastSent >= minCut ? lastSent : (lastSpace >= minCut ? lastSpace : idx))
    );
    const slice = fullText.slice(cursor, cut).trimEnd();
    if (slice) pages.push(slice);
    cursor = cut;
  }
  return pages.length ? pages : [fullText];
}
