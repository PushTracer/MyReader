import { uiText } from './ui_language.mjs';

const fonts = {screen:'屏幕无衬线', book:'阅读衬线', mono:'等宽字体'};
const positions = {bottom:'画面下方', middle:'画面中部', top:'画面上方'};
const outlines = {outline:'细描边', contrast:'高对比描边', plate:'字后小底色'};
const colors = {white:'白色', warm:'暖黄色'};
const baseline = Object.freeze({font:'screen', size:100, position:'bottom', edge:'outline', color:'white'});
const groupValue = (value, options, otherwise) => Object.hasOwn(options, typeof value === 'string' ? value : '') ? value : otherwise;

export function normalizeSubtitles(value) {
  const s=value && typeof value === 'object' ? value : {};
  return {
    font:groupValue(s.font, fonts, baseline.font),
    size:typeof s.size === 'number' && Number.isFinite(s.size) ? Math.round(Math.min(180, Math.max(75,s.size))) : baseline.size,
    position:groupValue(s.position, positions, baseline.position),
    edge:groupValue(s.edge, outlines, baseline.edge),
    color:groupValue(s.color, colors, baseline.color),
  };
}

export function mountSubtitles(shell, video, ctx, actions) {
  const aborter=new AbortController();
  const listen=(node,name,fn)=>node.addEventListener(name,fn,{signal:aborter.signal});
  const cue=document.createElement('div'), lines=document.createElement('span');
  cue.className='player-caption'; cue.hidden=true; cue.setAttribute('lang','');
  lines.setAttribute('data-user-content','');
  cue.append(lines);
  shell.append(cue);
  const panel=document.createElement('section');
  panel.className='subtitle-tuner'; panel.id='subtitle-tuner'; panel.hidden=true;
  panel.setAttribute('aria-labelledby','subtitle-tuner-label');
  const option=(id,title,items)=>`<label>${uiText(title)}<select data-subtitle="${id}">${Object.entries(items).map(([k,v])=>`<option value="${k}">${uiText(v)}</option>`).join('')}</select></label>`;
  panel.innerHTML=`
    <div class="subtitle-sheet-head"><strong id="subtitle-tuner-label">${uiText('字幕设置')}</strong>
      <button type="button" class="player-button" data-sub-action="close" aria-label="${uiText('关闭')}">${ctx.icon('x',16)}</button></div>
    <div class="subtitle-controls">
      ${option('font','字幕字体',fonts)}
      <label>${uiText('字幕大小')} <output>100%</output><input data-subtitle="size" type="range" min="75" max="180" step="5" value="100"></label>
      ${option('position','显示位置',positions)}
      ${option('edge','描边与底色',outlines)}
      ${option('color','字幕颜色',colors)}
    </div>
    <div class="subtitle-tuner-preview" aria-label="${uiText('字幕预览')}" data-user-content>潮水正在退去 · The tide is going out</div>
    <div class="subtitle-tuner-actions">
      <button type="button" class="btn sm" data-sub-action="file">${uiText('载入字幕文件')}</button>
      ${actions.sample ? `<button type="button" class="btn sm" data-sub-action="sample">${uiText('载入样例字幕')}</button>`:''}
      <button type="button" class="btn sm" data-sub-action="off">${uiText('关闭字幕')}</button>
      <button type="button" class="btn sm" data-sub-action="reset">${uiText('恢复默认')}</button>
    </div>`;
  shell.append(panel);
  let prefs=normalizeSubtitles(ctx.getSettings().videoSubtitles);
  let trackEl, trackListener, returnFocus, lastVisibleText='', lastActiveCues=null, stateSequence=0;
  const fields=[...panel.querySelectorAll('[data-subtitle]')];
  panel.querySelector('[data-sub-action="sample"]')?.addEventListener('click', actions.sample);
  function place() {
    const box=video.getBoundingClientRect(), sw=video.videoWidth, sh=video.videoHeight;
    if(!box.width||!box.height) return;
    // object-fit:contain can create horizontal or vertical letterboxing, but never changes the video box.
    const scale=sw&&sh?Math.min(box.width/sw,box.height/sh):0;
    const width=scale?sw*scale:box.width, height=scale?sh*scale:box.height;
    const edge=Math.max(0,(box.height-height)/2);
    shell.style.setProperty('--cap-frame-edge',edge.toFixed(2)+'px');
    shell.style.setProperty('--cap-frame-width',Math.max(120,width*.88).toFixed(2)+'px');
    shell.style.setProperty('--cap-base',Math.max(13,Math.min(46,height*.047)).toFixed(2)+'px');
    shell.style.setProperty('--cap-pad',Math.max(6,Math.min(19,height*.044)).toFixed(2)+'px');
  }
  function update() {
    for (const node of [cue,panel]) {
      node.dataset.capFont=prefs.font;
      node.dataset.capPosition=prefs.position;
      node.dataset.capEdge=prefs.edge;
      node.dataset.capColor=prefs.color;
      node.style.setProperty('--cap-scale',String(prefs.size/100));
    }
    for(const field of fields) if(field.value!==String(prefs[field.dataset.subtitle])) field.value=String(prefs[field.dataset.subtitle]);
    panel.querySelector('output').textContent=prefs.size+'%';
  }
  function save() {
    const data={...prefs};
    const stamp=++stateSequence;
    Promise.resolve(ctx.updateSettings({videoSubtitles:data})).catch(()=>{
      if(stamp===stateSequence) ctx.toast(uiText('未能保存字幕设置'));
    });
  }
  for(const field of fields) listen(field,'input',()=>{
    prefs=normalizeSubtitles({...prefs,[field.dataset.subtitle]:field.type==='range'?Number(field.value):field.value});
    update(); save();
  });
  function close() {
    if(panel.hidden) return false;
    panel.hidden=true;
    returnFocus?.focus({preventScroll:true});
    if(returnFocus) returnFocus.setAttribute('aria-expanded','false');
    return true;
  }
  listen(panel,'click',e=>{
    const action=e.target.closest('[data-sub-action]')?.dataset.subAction;
    if(action==='close') close();
    if(action==='reset') {prefs=normalizeSubtitles();update();save();}
    if(action==='off') actions.off();
    if(action==='file') {close();actions.file();}
  });
  function activate(force=false) {
    const textTrack=trackEl?.track;
    const current=textTrack?.activeCues;
    if(!force && current===lastActiveCues && current?.length===0) return;
    lastActiveCues=current;
    const offset=actions.timeOffset?.()||0;
    let entries=current;
    if(offset&&textTrack?.cues) {
      const c=textTrack.cues, t=video.currentTime+offset, list=[];
      let left=0,right=c.length;
      while(left<right){const i=(left+right)>>1;if(c[i].startTime<=t) left=i+1; else right=i;}
      // The nearby earlier start times can overlap when speakers share a cue interval.
      for(let i=Math.max(0,left-48);i<left;i++) if(c[i].endTime>t) list.push(c[i]);
      entries=list;
    }
    const text=entries ? Array.from(entries).slice(0,6).map(c => c.getCueAsHTML ? c.getCueAsHTML().textContent : c.text)
      .filter(Boolean).join('\n').slice(0,600) : '';
    if(text !== lastVisibleText) {lastVisibleText=text;lines.textContent=text;cue.hidden=!text;}
  }
  const ro=new ResizeObserver(place);
  ro.observe(video);
  listen(video,'loadedmetadata',place);
  for(const type of ['timeupdate','seeked','playing','loadedmetadata']) listen(video,type,()=>activate());
  listen(document,'fullscreenchange',()=>{place(); if(!document.fullscreenElement) close();});
  listen(window,'myreader-language',()=>close());
  update();
  return {
    setTrack(next){
      if(trackEl) {
        trackEl.track.removeEventListener('cuechange',trackListener);
        trackEl.track.mode='disabled';
      }
      trackEl=next;
      lastActiveCues=null;lastVisibleText='';lines.textContent='';cue.hidden=true;
      if(!next) return;
      trackListener=()=>activate(true);
      listen(next,'load',()=>activate(true));
      next.track.addEventListener('cuechange',trackListener);
      next.track.mode='hidden';
    },
    toggle(trigger){
      if(!panel.hidden) {close();return;}
      returnFocus=trigger;
      panel.hidden=false;
      trigger.setAttribute('aria-expanded','true');
      fields[0]?.focus({preventScroll:true});
    },
    close,
    destroy(){this.setTrack(null);ro.disconnect();aborter.abort();}
  };
}
