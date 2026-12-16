import { uiText } from './ui_language.mjs';

export function formatVideoTime(value) {
  if (!Number.isFinite(value) || value < 0) return '–:––';
  const seconds = Math.floor(value);
  const hh = Math.floor(seconds / 3600);
  const mm = Math.floor(seconds / 60) % 60;
  const ss = String(seconds % 60).padStart(2, '0');
  return hh ? hh + ':' + String(mm).padStart(2, '0') + ':' + ss : mm + ':' + ss;
}

export function mountVideoControls(shell, video, ctx, timeline) {
  const root = document.createElement('div');
  root.className = 'player-controls';
  const button = (id,label,glyph,cls='') =>
    '<button type="button" class="player-button '+cls+'" id="'+id+'" aria-label="'+label+'" title="'+label+'">'+ctx.icon(glyph,20)+'</button>';
  root.innerHTML = `
    <input type="range" id="video-timeline" class="player-scrubber" min="0" max="1" step="0.1"
      value="0" disabled aria-label="视频进度" aria-valuetext="–:––">
    <div class="player-actions">
      ${button('video-play-pause','播放','play','player-play')}
      ${button('video-back5','回退 5 秒','skip-back')}
      ${button('video-forward5','前进 5 秒','skip-forward')}
      <span class="player-time"><span id="video-current">0:00</span><span class="player-time-divider"> / </span><span id="video-total">–:––</span></span>
      <div class="player-spacer"></div>
      ${button('video-mute','静音','volume')}
      <input type="range" id="video-volume" class="player-volume" min="0" max="1" step="0.05" value="1" aria-label="音量">
      ${button('video-subtitle-menu','字幕设置','file')}
      ${button('video-fullscreen','全屏','maximize')}
    </div>`;
  shell.appendChild(root);
  const status = document.createElement('span');
  status.className = 'player-loading';
  status.setAttribute('role','status');
  status.innerHTML = '<i class="spinner-dot" aria-hidden="true"></i><span>等待视频…</span>';
  shell.appendChild(status);
  const message = status.lastElementChild;
  const get = id => root.querySelector('#' + id);
  const seekbar = get('video-timeline'), play = get('video-play-pause'), mute = get('video-mute');
  const back = get('video-back5'), forward = get('video-forward5');
  const fullscreen = get('video-fullscreen'), volume = get('video-volume');
  const current = get('video-current'), total = get('video-total');
  const aborter = new AbortController();
  const on = (element,event,listener) => element.addEventListener(event,listener,{signal:aborter.signal});
  let idleTimer = null, scrubbing = false, fullscreenEndedAt = -Infinity;
  let caption = '等待视频…';
  let savedVolume;
  try {
    const raw = localStorage.getItem('myreader.videoVolume');
    if (raw !== null) savedVolume = Number(raw);
    video.muted = localStorage.getItem('myreader.videoMuted') === 'true';
  } catch {}
  if (Number.isFinite(savedVolume)) video.volume = Math.min(1,Math.max(0,savedVolume));
  let lastVolume = video.volume || 0.8;

  function stateLabel(node,name,glyph) {
    const label = uiText(name);
    if(node.dataset.caption !== name) {
      node.dataset.caption = name;
      node.innerHTML = ctx.icon(glyph,20);
    }
    node.setAttribute('aria-label',label);
    node.title=label;
  }

  function refresh() {
    const {position,duration,canSeek} = timeline.read();
    const enabled = canSeek && Number.isFinite(duration) && duration > 0;
    seekbar.disabled = back.disabled = forward.disabled = !enabled;
    if(enabled) seekbar.max = String(duration);
    if(!scrubbing) seekbar.value = String(enabled ? Math.min(duration,position) : 0);
    const shown = scrubbing ? Number(seekbar.value) : position;
    current.textContent = formatVideoTime(shown);
    total.textContent = formatVideoTime(duration);
    seekbar.setAttribute('aria-valuetext', formatVideoTime(shown) + ' / ' + formatVideoTime(duration));
    seekbar.style.setProperty('--played', (enabled ? Math.min(100,Math.max(0,shown/duration*100)) : 0) + '%');
    stateLabel(play, video.paused || video.ended ? '播放' : '暂停', video.paused || video.ended ? 'play' : 'pause');
    stateLabel(mute, video.muted || video.volume === 0 ? '取消静音' : '静音', video.muted || video.volume === 0 ? 'volume-off' : 'volume');
    volume.value = String(video.muted ? 0 : video.volume);
    const full = document.fullscreenElement === shell;
    stateLabel(get('video-subtitle-menu'), '字幕设置', 'file');
    stateLabel(fullscreen, full ? '退出全屏' : '全屏', full ? 'minimize' : 'maximize');
    fullscreen.setAttribute('aria-pressed',String(full));
    const localized = uiText(caption);
    if (message.textContent !== localized) message.textContent = localized;
  }

  function hide() {
    clearTimeout(idleTimer);
    if (!scrubbing && !root.querySelector(':focus-visible')) shell.classList.add('player-idle');
  }
  function reveal() {
    clearTimeout(idleTimer);
    shell.classList.remove('player-idle');
    idleTimer = setTimeout(() => {
      if (root.matches(':hover') || root.querySelector(':focus-visible') || video.error) return;
      hide();
    },2050);
  }
  function toggleHud() {
    if (shell.classList.contains('player-idle')) reveal();
    else { root.querySelector(':focus-visible')?.blur(); hide(); }
  }
  function loading(value) {
    caption = value || caption;
    status.classList.toggle('hidden',!value || Boolean(video.error));
    refresh();
  }
  function togglePlayback() {
    if (video.paused || video.ended) video.play().catch(() => { reveal(); });
    else video.pause();
  }
  function toggleMute() {
    if (video.muted) video.muted = false;
    else if (video.volume === 0) video.volume = lastVolume;
    else video.muted = true;
  }
  function skip(offset) {
    const {position,duration,canSeek}=timeline.read();
    if(canSeek && Number.isFinite(duration)) timeline.seek(Math.min(duration,Math.max(0,position+offset)));
    refresh();
    reveal();
  }
  function toggleFullscreen() {
    if (fullscreen.disabled) { ctx.toast('当前系统不能切换视频全屏'); return; }
    const task = document.fullscreenElement
      ? document.exitFullscreen()
      : shell.requestFullscreen();
    return Promise.resolve(task).catch(() => ctx.toast('当前系统不能切换视频全屏'));
  }
  fullscreen.disabled = document.fullscreenEnabled === false || typeof shell.requestFullscreen !== 'function';
  play.onclick = togglePlayback;
  mute.onclick = toggleMute;
  back.onclick = () => skip(-5);
  forward.onclick = () => skip(5);
  fullscreen.onclick = toggleFullscreen;
  const subButton=get('video-subtitle-menu');
  subButton.setAttribute('aria-controls','subtitle-tuner');
  subButton.setAttribute('aria-expanded','false');
  subButton.onclick=()=>timeline.subtitles?.(subButton);
  seekbar.onpointerdown = () => { scrubbing = true; reveal(); };
  seekbar.oninput = () => { scrubbing = true; refresh(); reveal(); };
  seekbar.onchange = () => {
    const target = Number(seekbar.value);
    scrubbing = false;
    timeline.seek(target);
    refresh();
    reveal();
  };
  on(seekbar,'pointercancel',() => { scrubbing=false; refresh(); reveal(); });
  on(window,'pointerup',() => {
    if(scrubbing) setTimeout(() => { scrubbing=false; refresh(); reveal(); },0);
  });
  volume.oninput = () => {
    video.muted = false;
    video.volume = Number(volume.value);
  };
  on(video,'volumechange',() => {
    if(video.volume>0) lastVolume=video.volume;
    try {
      localStorage.setItem('myreader.videoVolume',String(video.volume));
      localStorage.setItem('myreader.videoMuted',String(video.muted));
    } catch {}
    refresh();
  });
  for(const event of ['loadedmetadata','durationchange','timeupdate','play','pause','seeking','seeked','ended']) {
    on(video,event,refresh);
  }
  for(const event of ['pause','ended']) on(video,event,reveal);
  on(video,'loadstart', () => loading('等待视频…'));
  on(video,'waiting', () => loading('正在缓冲…'));
  on(video,'seeking', () => loading('正在定位…'));
  for(const event of ['canplay','playing','seeked','pause','error','ended']) on(video,event,() => loading(''));
  on(shell,'pointermove',reveal);
  on(shell,'pointerleave',() => { if (!scrubbing) hide(); });
  on(shell,'pointerdown',reveal);
  on(shell,'keydown', e => { if(e.key==='Tab') reveal(); });
  on(root,'pointerenter',reveal);
  on(shell,'focusin',reveal);
  on(root,'pointerleave',reveal);
  on(root,'focusout',reveal);
  on(window,'myreader-language',refresh);
  on(document,'fullscreenchange',() => {
    if (document.fullscreenElement !== shell) fullscreenEndedAt = performance.now();
    refresh();
    if(document.fullscreenElement === shell && !root.querySelector(':focus-visible')) hide();
    else reveal();
  });
  refresh(); hide();
  return {
    refresh,reveal,toggleHud,togglePlayback,toggleMute,toggleFullscreen,skip,
    escapeHandled() {
      if(document.fullscreenElement === shell) { document.exitFullscreen().catch(()=>{}); return true; }
      return performance.now()-fullscreenEndedAt < 400;
    },
    cleanup() {
      aborter.abort();
      clearTimeout(idleTimer);
      if(document.fullscreenElement===shell) document.exitFullscreen().catch(()=>{});
    }
  };
}

