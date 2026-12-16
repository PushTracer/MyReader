export const SKINS = [
  { id: 'paper_light', name: '月白书笺', desc: '典雅纸感浅色' },
  { id: 'obsidian_dark', name: '墨曜暗夜', desc: '低眩光深色护眼' },
  { id: 'warm_xuan', name: '宣纸暖光', desc: '温润书香暖调' },
  { id: 'moss_forest', name: '苔藓静林', desc: '自然青绿护眼' },
  { id: 'nebula_violet', name: '霞紫星穹', desc: '深邃星云氛围' },
  { id: 'vintage_parchment', name: '复古羊皮', desc: '古卷羊皮典藏' },
  { id: 'linseed', name: '亚麻白', desc: '低饱和灰米与素色纸纹' },
  { id: 'tidal', name: '潮汐蓝', desc: '冷蓝灰底，青色强调' },
  { id: 'ember', name: '余烬', desc: '深茶炭灰与琥珀光' },
  { id: 'ink_contrast', name: '纯墨高对比', desc: '清楚的轮廓和亮白字' }
];
export const READING_SURFACES = {
  follow:'跟随应用皮肤', cream:'暖纸', moss:'浅灰绿', graphite:'暖深灰', contrast:'黑白高对比'
};
export const UI_SHAPES = { soft:'柔和圆角', precise:'小圆角' };
export const hasOption = (value, options) =>
  typeof value === 'string' && Object.hasOwn(options,value);
