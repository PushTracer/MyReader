export const WORKSPACE_LIMIT = 12;
const usableId = value => typeof value === 'string' && /^[A-Za-z0-9_.:-]{1,120}$/.test(value);

export function workspaceSnapshot(tabs, active) {
  const ids = [...new Set(tabs.filter(tab => !tab.peer && !tab.item?.vaulted &&
    !tab.item?.isPrivate && usableId(tab.item?.id)).map(tab => tab.item.id))].slice(0, WORKSPACE_LIMIT);
  return { ids, active: ids.includes(active) ? active : ids.at(-1) || null };
}

export function restorePublicWorkspace(snapshot, localItems) {
  const ids = Array.isArray(snapshot?.ids) ? [...new Set(snapshot.ids.filter(usableId))].slice(0, WORKSPACE_LIMIT) : [];
  const items = ids.map(id => localItems.get(id)).filter(item => item && !item.vaulted && !item.isPrivate);
  return { items, active: items.find(item => item.id === snapshot?.active) || items.at(-1) || null };
}

export const DESKTOP_SHORTCUTS = [
  ['open', '打开文件 / Shift 打开文件夹', 'Ctrl+O', 'Ctrl+Alt+O'],
  ['close', '关闭当前文档', 'Ctrl+W', 'Ctrl+Alt+W'],
  ['refresh', '刷新书架', 'Ctrl+R', 'Ctrl+Alt+R'],
  ['settings', '打开设置', 'Ctrl+,', 'Ctrl+Alt+S'],
  ['fullscreen', '切换全屏', 'F11', 'Ctrl+Alt+F'],
];

export function normalizeShortcuts(saved) {
  return Object.fromEntries(DESKTOP_SHORTCUTS.map(([id, , normal, alt]) => {
    const value = saved?.[id];
    return [id, value === alt || value === '' ? value : normal];
  }));
}

export function shortcutAction(event, bindings) {
  if (event.isComposing) return null;
  const key = event.key.length === 1 ? event.key.toUpperCase() : event.key;
  const modifiers = (event.ctrlKey || event.metaKey ? 'Ctrl+' : '') + (event.altKey ? 'Alt+' : '');
  const combo = modifiers + key;
  const action = DESKTOP_SHORTCUTS.find(([id]) => bindings[id] === combo)?.[0];
  if (!action || (event.shiftKey && action !== 'open')) return null;
  return action;
}
