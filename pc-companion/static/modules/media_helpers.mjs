export function assToVtt(assText) {
  const lines = String(assText || '').replace(/\r/g, '').split('\n');
  const cues = [];
  let fmt = null;
  const normTime = (raw) => {
    const m = /^(\d+):(\d{1,2}):(\d{1,2})[.,](\d{1,3})$/.exec(String(raw || '').trim());
    if (!m) return null;
    const hh = m[1].padStart(2, '0');
    const mm = m[2].padStart(2, '0');
    const ss = m[3].padStart(2, '0');
    const cs = m[4].length <= 2 ? m[4].padEnd(3, '0') : m[4].slice(0, 3);
    return `${hh}:${mm}:${ss}.${cs}`;
  };
  for (const line of lines) {
    if (line.startsWith('Format:') && !fmt) {
      fmt = line.slice(7).split(',').map(s => s.trim().toLowerCase());
    } else if (line.startsWith('Dialogue:')) {
      const cols = fmt || ['layer', 'start', 'end', 'style', 'name', 'marginl', 'marginr', 'marginv', 'effect', 'text'];
      const parts = line.slice(9).trimStart().split(',');
      const startIdx = Math.max(1, cols.indexOf('start'));
      const endIdx = Math.max(2, cols.indexOf('end'));
      const textIdx = cols.indexOf('text') >= 0 ? cols.indexOf('text') : cols.length - 1;
      const st = normTime(parts[startIdx]);
      const ed = normTime(parts[endIdx]);
      const body = parts.slice(textIdx).join(',').replace(/\{\\[^}]*\}/g, '').replace(/\\[nN]/g, '\n').replace(/\\h/g, ' ').trim();
      if (st && ed && body) cues.push(`${st} --> ${ed}\n${body}`);
    }
  }
  return 'WEBVTT\n\n' + cues.join('\n\n') + '\n';
}
