export const SMART_SHELVES = [
  ['all', '全部状态'], ['active', '正在阅读'], ['unfinished', '尚未读完'],
  ['new', '近 14 天新增'], ['downloaded', '已下载未开始'], ['series', '按系列筛选'],
];

const recentWindow = 14 * 24 * 60 * 60 * 1000;
const downloadedFolders = new Set(['subscriptions', '网文下载', '漫画订阅', 'remote cache']);
const seriesPattern = /^(.+?)[\s:：·-]*(?:第\s*([0-9]{1,3}|[一二三四五六七八九十]{1,3})\s*[卷册部]|(?:vol(?:ume)?\.?|part|book)\s*([0-9]{1,3}))[\s.。]*$/i;

export function seriesVolume(title) {
  const match = seriesPattern.exec(String(title || '').trim());
  if (!match) return null;
  const name = match[1].trim().replace(/[:：·-]+$/, '').trim();
  const raw = match[2] || match[3];
  if (!name) return null;
  let number = Number(raw);
  if (!Number.isFinite(number)) {
    const digits = '〇一二三四五六七八九';
    const parts = raw.split('十');
    const tens = parts[0] ? digits.indexOf(parts[0]) : 1;
    const units = parts[1] ? digits.indexOf(parts[1]) : 0;
    if (parts.length > 2 || parts.some(part => part.length > 1)) return null;
    number = parts.length === 1 ? digits.indexOf(raw) : tens > 0 && units >= 0 ? 10 * tens + units : 0;
  }
  return number > 0 ? { name, number } : null;
}

export function applySmartShelf(items, shelf, now = Date.now()) {
  if (shelf === 'series') {
    const groups = new Map();
    for (const item of items) {
      const volume = seriesVolume(item.title);
      if (!volume) continue;
      const key = JSON.stringify([item.folderTag || '', item.mediaType || '', volume.name.toLowerCase()]);
      if (!groups.has(key)) groups.set(key, []);
      groups.get(key).push({ item, number: volume.number });
    }
    return [...groups.keys()].sort((a, b) => a.localeCompare(b, 'zh-CN')).flatMap(key => {
      const volumes = groups.get(key);
      if (new Set(volumes.map(volume => volume.number)).size < 2) return [];
      return volumes.sort((a, b) => a.number - b.number).map(volume => volume.item);
    });
  }
  if (shelf === 'all') return items;
  return items.filter(item => {
    const progress = item.progress || 0;
    const added = item.createdAt || 0;
    const started = progress > 0 || (added > 0 && item.lastOpenedAt > added);
    if (shelf === 'active') return started && progress < 1;
    if (shelf === 'unfinished') return progress < 1;
    if (shelf === 'new') return added > 0 && added <= now && now - added <= recentWindow;
    if (shelf === 'downloaded') return !started && downloadedFolders.has(String(item.folderTag || '').trim().toLowerCase());
    return true;
  });
}
