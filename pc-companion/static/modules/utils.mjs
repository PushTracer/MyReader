export function esc(s) {
  return String(s ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;');
}

export function formatBytes(b) {
  const n = Number(b || 0);
  if (n < 1024) return `${n} B`;
  if (n < 1024 ** 2) return `${(n / 1024).toFixed(1)} KB`;
  if (n < 1024 ** 3) return `${(n / 1024 ** 2).toFixed(1)} MB`;
  return `${(n / 1024 ** 3).toFixed(2)} GB`;
}

export function normalizeMediaType(raw) {
  const k = String(raw || '').trim().toUpperCase();
  if (k === 'WORD' || k === 'DOC' || k === 'DOCX') return 'DOCX';
  if (k === 'PPT' || k === 'PPTX') return 'PPTX';
  if (k === 'IMG' || k === 'IMAGE') return 'IMAGE';
  if (['CBZ', 'CBR', 'CB7', 'ZIP', 'COMIC'].includes(k)) return 'COMIC';
  if (['AUDIO', 'MP3', 'M4B', 'M4A', 'OGG', 'WAV', 'FLAC', 'AAC'].includes(k)) return 'AUDIO';
  if (k === 'TXT' || k === 'TEXT') return 'TEXT';
  return k || 'PDF';
}
