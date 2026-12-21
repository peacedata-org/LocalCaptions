'use strict';

const palette = ['#80d3ff', '#e4acff', '#ffbc87', '#87e6b5', '#ff91a5', '#e2db83'];
const clamp = (x, lo, hi) => Math.max(lo, Math.min(hi, x));
const round = x => Math.round(x * 1000) / 1000;
const uid = () => crypto.randomUUID();
function voice(i, name = 'Голос ' + (i + 1)) {
  return {id: uid(), name, color: palette[i % palette.length]};
}
function validate(data, duration) {
  const {version, speakers, segments} = data;
  const validIds = rows => Array.isArray(rows) && rows.every(({id}) =>
    Number.isSafeInteger(id) && id >= 0 || typeof id === 'string' && /^[\p{L}\p{N}_.-]{1,128}$/u.test(id))
    && new Set(rows.map(r => r.id)).size === rows.length;
  if (Object.keys(data).length !== 3 || version !== 1 || !validIds(speakers) || !validIds(segments)
    || speakers.some(v => Object.keys(v).length !== 3 || typeof v.name !== 'string' || !v.name.trim()
      || [...v.name].length > 256 || typeof v.color !== 'string' || !/^#[0-9a-f]{6}$/i.test(v.color))
    || segments.some(s => Object.keys(s).length !== 5 || !speakers.some(v => v.id === s.speaker) || typeof s.text !== 'string'
      || !Number.isFinite(s.start) || !Number.isFinite(s.end) || s.start < 0 || s.start >= s.end || s.end > duration)) {
    throw Error('Некорректная разметка');
  }
  return data;
}
function toTSV(data) {
  const names = new Map(data.speakers.map(v => [v.id, v.name]));
  const clean = s => s.replace(/[\t\r\n]+/g, ' ');
  return [...data.segments].sort((a,b) => a.start - b.start).map(s =>
    [s.start, s.end, clean(names.get(s.speaker)) + ': ' + clean(s.text)].join('\t')).join('\n');
}
function fromTSV(raw, duration) {
  const speakers = [], segments = [];
  for (const line of raw.split(/\r?\n/)) {
    if (!line.trim()) continue;
    const [a,b,label,...extra] = line.split('\t');
    if (!a.trim() || !b?.trim() || label == null || extra.length) throw Error('TSV');
    const colon = label.indexOf(': ');
    const name = (colon < 0 ? label : label.slice(0,colon)).trim() || 'Голос 1';
    const text = colon < 0 ? '' : label.slice(colon + 2);
    let v = speakers.find(v => v.name === name);
    if (!v) speakers.push(v = voice(speakers.length, name));
    segments.push({id: uid(), start: Number(a), end: Number(b), speaker: v.id, text});
  }
  if (!segments.length) throw Error('TSV');
  return validate({version: 1, speakers, segments}, duration);
}
function dragRange(s, mode, anchor, time, duration) {
  const t = clamp(round(time), 0, duration);
  if (mode === 'new') return {start: Math.min(anchor,t), end: Math.max(anchor,t)};
  if (mode === 'start') return {start: Math.min(t, Math.max(0,round(s.end-.01))), end:s.end};
  if (mode === 'end') return {start:s.start, end: Math.max(t, Math.min(duration,round(s.start+.01)))};
  const length = s.end - s.start;
  const start = clamp(round(s.start + t - anchor), 0, Math.max(0,duration - length));
  return {start, end: Math.min(duration, length < .001 ? start + length : round(start + length))};
}
function splitAt(s, time) {
  const end = round(time);
  if (!(s.start < end && end < s.end)) return null;
  const words = [...s.text.matchAll(/\S+/gu)];
  const count = Math.round(words.length * (end-s.start)/(s.end-s.start));
  const n = words.length > 1 ? clamp(count,1,words.length-1) : count;
  const cut = words[n]?.index ?? s.text.length;
  return [{...s,end,text:s.text.slice(0,cut).trimEnd()},
    {...s,id:uid(),start:end,text:s.text.slice(cut)}];
}
function nextVoiceSegment(rows, s) {
  const ordered = rows.filter(r => r.speaker === s.speaker).sort((a,b) => a.start-b.start);
  return ordered[ordered.indexOf(s)+1];
}
function mergeInto(s, next) {
  s.end = Math.max(s.end,next.end);
  s.text = [s.text,next.text].filter(Boolean).join(' ');
}
// One in-flight write. A switch waits for every revision, including edits made during POST.
function autosave(write, report, delay = 650) {
  let revision = 0, saved = 0, pending, timer, deadline;
  const dirty = () => revision !== saved;
  async function flush() {
    clearTimeout(timer); clearTimeout(deadline); deadline = null;
    while (dirty()) {
      if (!pending) {
        const target = revision;
        report('Сохранение…');
        pending = Promise.resolve().then(write).then(() => { saved = target; })
          .finally(() => { pending = null; });
      }
      try { await pending; }
      catch { report('Не сохранено. Повторите или экспортируйте JSON.', true); return false; }
    }
    report('Сохранено');
    return true;
  }
  function change() {
    revision++;
    report('Есть изменения');
    clearTimeout(timer);
    timer = setTimeout(flush, delay);
    deadline ??= setTimeout(flush, 5000); // Continuous editing must also reach disk.
  }
  return {flush, change, dirty};
}
function stamp(t, decimals = 0) {
  const n = Math.round(t * 10 ** decimals) / 10 ** decimals;
  const pad = x => String(x).padStart(2,'0');
  return [pad(Math.floor(n/3600)), pad(Math.floor(n/60)%60),
    (n%60).toFixed(decimals).padStart(decimals ? decimals+3 : 2,'0')].join(':');
}
if (typeof module !== 'undefined') module.exports = {validate, toTSV, fromTSV, dragRange, autosave, stamp, splitAt, nextVoiceSegment, mergeInto};
else init();

function init() {
  const $ = id => document.getElementById(id);
  const audio = document.querySelector('audio'), main = document.querySelector('main');
  const plot = $('plot'), wave = $('wave'), mini = $('mini'), files = $('files');
  let recordings, retryTarget, rec, data, peaks, active, selected, left, span, drag, loop = false;
  let history = [], busy = false, lane, signal, frame, previewEnd;
  const segment = () => data.segments.find(s => s.id === selected);
  const width = () => plot.clientWidth;
  const x = t => (t-left)*width()/span;
  const at = e => clamp(round(left + (e.clientX-plot.getBoundingClientRect().left)*span/width()), 0, rec.duration);
  const top = i => 32 + signal + i*lane;
  const url = (kind,r) => '/api/' + kind + '/' + encodeURIComponent(r.id);
  async function request(path, options) {
    const res = await fetch(path, {cache:'no-store', signal: AbortSignal.timeout(30000), ...options});
    if (!res.ok) throw Error('HTTP ' + res.status);
    return res;
  }
  function report(message, failed = false) {
    $('status').textContent = message;
    $('status').classList.toggle('failed', failed);
    $('retry').hidden = !failed;
  }
  const save = autosave(() => request(url('labels',rec), {
    method:'POST', headers:{'Content-Type':'application/json','X-Local-Editor':'1'}, body:JSON.stringify(data)
  }), report);
  window.onbeforeunload = e => {
    if (save.dirty() || drag) { e.preventDefault(); e.returnValue = ''; }
  };
  function lock(value) {
    busy = main.inert = value;
    files.disabled = value || !recordings?.length;
  }
  async function load(target) {
    if (busy || drag) { if (rec) files.value = rec.id; return; }
    lock(true);
    previewEnd = null; audio.pause();
    if (rec && !await save.flush()) { files.value = rec.id; lock(false); return; }
    report('Загрузка…');
    try {
      if (!recordings) {
        recordings = await (await request('/api/recordings')).json();
        if (!recordings.length) { recordings = null; report('Нет записей',true); return; }
        files.replaceChildren(...recordings.map(r => new Option(r.name,r.id)));
      }
      target ||= recordings.find(r => r.id === location.hash.slice(1)) || recordings[0]; retryTarget = target;
      const [labels, buf] = await Promise.all([
        request(url('labels',target)).then(r => r.json()), request(url('peaks',target)).then(r => r.arrayBuffer())
      ]);
      if (!buf.byteLength || buf.byteLength%4) throw Error('Пики');
      const next = Object.getPrototypeOf(labels) === Object.prototype && !Object.keys(labels).length
        ? {version:1,speakers:[voice(0),voice(1)],segments:[]} : validate(labels,target.duration);
      rec = target; data = next; peaks = new Int16Array(buf);
      files.value = rec.id;
      window.history.replaceState(null, '', '#' + rec.id);
      audio.src = url('audio',rec);
      $('error').textContent = '';
      $('duration').textContent = '/ ' + stamp(rec.duration);
      history = []; selected = null; left = 0; span = Math.min(30,rec.duration);
      active = data.speakers[0]?.id;
      refresh(); overview(); tick(); report('Открыто');
    } catch {
      if (rec) files.value = rec.id;
      report('Не удалось открыть запись. Проверьте сервер и разметку.', true);
    } finally { lock(false); main.inert = !rec; }
  }
  files.onchange = () => load(recordings.find(r => r.id === files.value));
  $('retry').onclick = () => save.dirty() ? save.flush() : load(retryTarget);
  $('save').onclick = save.flush;

  function checkpoint() {
    // Rows are flat; keep large transcript strings shared across undo steps.
    const copy = rows => rows.map(row => ({...row}));
    history.push({data:{...data,speakers:copy(data.speakers),segments:copy(data.segments)}, active, selected});
    if (history.length > 40) history.shift();
    $('undo').disabled = false;
  }
  function edit(action) {
    checkpoint(); action();
    if (previewEnd != null) previewEnd = segment()?.end;
    save.change(); refresh();
  }
  $('undo').onclick = () => {
    if (!history.length) return;
    previewEnd = null;
    ({data, active, selected} = history.pop());
    save.change(); refresh();
  };
  function typing(input, obj, key) {
    input.onfocus = () => {
      let first = true;
      input.oninput = () => {
        if (key === 'name' && !input.value.trim()) return;
        if (key === 'name') $('assign').options[data.speakers.indexOf(obj)].text = input.value;
        if (first) checkpoint();
        first = false; obj[key] = input.value; save.change(); draw();
      };
    };
    input.onblur = () => { input.value = obj[key]; };
  }
  function refresh() {
    $('voices').replaceChildren(...data.speakers.map((v,i) => {
      const row = document.createElement('div'), button = document.createElement('button'), input = document.createElement('input');
      row.className = 'voice' + (v.id === active ? ' active' : '');
      row.style.setProperty('--color',v.color);
      button.textContent = i+1; button.title = 'Выбрать голос: ' + v.name;
      button.setAttribute('aria-pressed', v.id === active);
      button.onclick = () => { active = v.id; selected = null; refresh(); };
      input.maxLength = 256; input.value = v.name; input.setAttribute('aria-label','Имя голоса ' + (i+1));
      typing(input,v,'name'); row.append(button,input); return row;
    }));
    const s = segment();
    $('undo').disabled = !history.length;
    $('count').textContent = 'Реплик: ' + data.segments.length;
    $('next').disabled = $('prev').disabled = !data.segments.length;
    $('create').disabled = active == null;
    $('assign').replaceChildren(...data.speakers.map((v,i) => new Option(v.name,i)));
    $('assign').selectedIndex = data.speakers.findIndex(v => v.id === s?.speaker);
    for (const id of ['assign','start','end','words','remove','loop']) $(id).disabled = !s;
    $('merge').disabled = !s || !nextVoiceSegment(data.segments,s);
    if (!s) loop = false;
    $('loop').setAttribute('aria-pressed',loop);
    $('words').value = s?.text ?? '';
    if (s) typing($('words'),s,'text');
    times(s); view(left);
  }
  function assign(index) {
    const s = segment(), v = data.speakers[index];
    if (s && v && s.speaker !== v.id) edit(() => { s.speaker = active = v.id; });
  }
  $('assign').onchange = e => assign(e.target.selectedIndex);
  $('split').onclick = () => {
    const s = segment(), parts = splitAt(s,audio.currentTime);
    if (!parts) return;
    audio.pause();
    edit(() => {
      data.segments.splice(data.segments.indexOf(s),1,...parts);
      selected = parts[1].id;
    });
  };
  $('merge').onclick = () => {
    const s = segment(), next = nextVoiceSegment(data.segments,s);
    edit(() => {
      mergeInto(s,next);
      data.segments.splice(data.segments.indexOf(next),1);
    });
  };
  function times(s) {
    $('start').value = s?.start ?? ''; $('end').value = s?.end ?? '';
  }
  for (const key of ['start','end']) $(key).onchange = () => {
    const s = segment(), value = $(key).valueAsNumber;
    if (!(key === 'start' ? value >= 0 && value < s.end : value > s.start && value <= rec.duration)) {
      times(s); alert('Проверьте границы реплики.'); return;
    }
    edit(() => { s[key] = value; });
  };
  $('add').onclick = () => {
    edit(() => {
      const v = voice(data.speakers.length); data.speakers.push(v); active = v.id; selected = null;
    });
    $('voices').lastChild.lastChild.select();
  };
  $('remove').onclick = () => edit(() => {
    data.segments = data.segments.filter(s => s.id !== selected); selected = null;
  });
  function create(start,end) {
    edit(() => {
      selected = uid(); data.segments.push({id:selected,speaker:active,start,end,text:''});
    });
  }
  $('create').onclick = () => {
    const start = Math.min(round(audio.currentTime), Math.max(0,rec.duration-.1));
    create(start,Math.min(rec.duration,round(start+1))); reveal(start);
  };
  function navigate(step) {
    previewEnd = null;
    const sorted = [...data.segments].sort((a,b) => a.start-b.start);
    const i = selected != null ? sorted.indexOf(segment()) : step > 0 ? -1 : 0;
    const s = sorted[(i+step+sorted.length)%sorted.length];
    selected = s.id; active = s.speaker; audio.currentTime = s.start; refresh(); reveal(s.start);
  }
  $('next').onclick = () => navigate(1);
  $('prev').onclick = () => navigate(-1);

  function setup(canvas) {
    const scale = window.devicePixelRatio || 1;
    canvas.width = canvas.clientWidth*scale; canvas.height = canvas.clientHeight*scale;
    const ctx = canvas.getContext('2d'); ctx.scale(scale,scale); return ctx;
  }
  function signalPlot(ctx, y, h, start, length, color) {
    const w = width(), step = length*rec.peakHz/w;
    ctx.fillStyle = color;
    for (let i=0; i<w; i++) {
      const a = start*rec.peakHz + i*step;
      let lo = 0, hi = 0;
      for (let j=Math.floor(a)*2; j<Math.min(peaks.length,Math.ceil(a+step)*2); j+=2) {
        lo = Math.min(lo,peaks[j]); hi = Math.max(hi,peaks[j+1]);
      }
      ctx.fillRect(i,y+h/2-hi*h/65536,1,Math.max(1,(hi-lo)*h/65536));
    }
  }
  function overview() { signalPlot(setup(mini),0,mini.clientHeight,0,rec.duration,'#6796aa'); }
  function draw() {
    const ctx = setup(wave), w = width(), h = wave.clientHeight;
    signal = $('source').offsetHeight; lane = $('voices').firstChild?.offsetHeight || 58;
    const step = [.05,.1,.2,.5,1,2,5,10,15,30,60,120,300,600,900,1800,3600,7200].find(t => t*w/span >= 100) || 14400;
    ctx.font = '12px monospace';
    for (let j=Math.floor(left*5/step); j*step/5<=left+span; j++) {
      const t = j*step/5, px = Math.floor(x(t));
      ctx.fillStyle = '#738599'; ctx.fillRect(px,24,1,8);
      if (j%5) continue;
      ctx.fillStyle = '#344153'; ctx.fillRect(px,24,1,h);
      ctx.fillStyle = '#c9d6e5'; ctx.fillText(stamp(t,step<1 ? 2 : 0),px+3,17);
    }
    const rows = new Map();
    data.speakers.forEach((v,i) => {
      rows.set(v.id,i); ctx.fillStyle = '#405064'; ctx.fillRect(0,top(i),w,1);
    });
    signalPlot(ctx,32,signal,left,span,'#85e2d4');
    const focus = drag?.preview || segment();
    function block(s,chosen) {
      const i = rows.get(s.speaker), color = data.speakers[i].color;
      const a = x(s.start), b = x(s.end), y = top(i)+5;
      if (b<0 || a>w) return;
      ctx.fillStyle = color + (chosen ? '64' : '33');
      ctx.fillRect(a,y,Math.max(1,b-a),lane-10);
      if (chosen) {
        ctx.fillStyle = color+'26'; ctx.fillRect(a,32,b-a,signal);
        ctx.strokeStyle = '#fff'; ctx.strokeRect(a,y,b-a,lane-10);
      }
      ctx.fillStyle = color; ctx.fillRect(a,y,b-a,3);
      for (const edge of [a,b]) ctx.fillRect(edge-1,y,chosen ? 4 : 2,lane-10);
      const begin = Math.max(0,a);
      if (b-begin < 24) return;
      ctx.save(); ctx.beginPath(); ctx.rect(begin+6,y,b-begin-10,lane-10); ctx.clip();
      ctx.fillStyle = '#fff'; ctx.font = '13px system-ui';
      ctx.fillText(s.text || data.speakers[i].name,begin+8,y+21);
      ctx.font = '11px monospace'; ctx.fillText(round(s.end-s.start)+' с',begin+8,y+38); ctx.restore();
    }
    for (const s of data.segments) if (s.id !== focus?.id && s.end>=left && s.start<=left+span) block(s,false);
    if (focus) block(focus,true);
  }
  function view(start) {
    left = clamp(start,0,rec.duration-span);
    $('scroll').max = rec.duration-span; $('scroll').value = left;
    $('span').value = round(span)+' с';
    const box = document.querySelector('i');
    box.style.left = 100*left/rec.duration+'%'; box.style.width = 100*span/rec.duration+'%';
    draw(); cursor();
  }
  function reveal(t) { if (t<left || t>=left+span) view(t-span*.15); }
  function zoom(factor, t = audio.currentTime) {
    if (t<left || t>left+span) t = left+span/2;
    const ratio = (t-left)/span;
    span = Math.min(rec.duration,Math.max(.5,span*factor)); view(t-ratio*span);
  }
  $('scroll').oninput = e => view(+e.target.value);
  $('in').onclick = () => zoom(.5);
  $('out').onclick = () => zoom(2);
  $('all').onclick = () => { span = rec.duration; view(0); };
  $('overview').onpointerdown = e => {
    e.currentTarget.setPointerCapture(e.pointerId);
    e.currentTarget.onpointermove = move => {
      if (move.currentTarget.hasPointerCapture(move.pointerId))
        view((move.clientX-mini.getBoundingClientRect().left)/width()*rec.duration-span/2);
    };
    e.currentTarget.onpointermove(e);
  };
  plot.onwheel = e => {
    e.preventDefault(); if (drag) return;
    if (e.ctrlKey) zoom(e.deltaY>0 ? 1.4 : 1/1.4, at(e));
    else view(left+(e.deltaX || e.deltaY)*span/width());
  };
  function hit(e) {
    const y = e.clientY-plot.getBoundingClientRect().top;
    const speaker = data.speakers[Math.floor((y-top(0))/lane)]?.id;
    if (speaker == null) return {mode:y<32 ? 'seek' : 'new'};
    const px = e.clientX-plot.getBoundingClientRect().left;
    const contains = s => s?.speaker === speaker && px>=x(s.start)-4 && px<=x(s.end)+4;
    const s = contains(segment()) ? segment() : data.segments.findLast(contains);
    if (!s) return {mode:'new',speaker};
    const a = Math.abs(px-x(s.start)), b = Math.abs(px-x(s.end));
    return {s,speaker,mode:Math.min(a,b)<7 ? a<b ? 'start' : 'end' : 'move'};
  }
  plot.onpointerdown = e => {
    if (e.button || drag) return;
    document.activeElement.blur();
    const target = hit(e), anchor = at(e);
    previewEnd = null; audio.pause();
    if (target.mode === 'seek' || active == null) { audio.currentTime = anchor; return; }
    active = target.speaker ?? active; selected = target.s?.id;
    audio.currentTime = target.s?.start ?? anchor;
    plot.setPointerCapture(e.pointerId);
    drag = {...target,anchor,id:e.pointerId,px:e.clientX}; refresh();
  };
  plot.onpointermove = e => {
    if (!drag) {
      const mode = hit(e).mode;
      plot.style.cursor = mode === 'move' ? 'grab' : ['start','end'].includes(mode) ? 'ew-resize' : 'crosshair';
      return;
    }
    if (drag.id !== e.pointerId || (!drag.preview && Math.abs(e.clientX-drag.px)<3)) return;
    const range = dragRange(drag.s,drag.mode,drag.anchor,at(e),rec.duration);
    drag.preview = {speaker:active,...drag.s,...range}; times(range); draw();
  };
  plot.onlostpointercapture = () => { if (drag) { drag = null; refresh(); } };
  plot.onpointerup = e => {
    if (!drag || drag.id !== e.pointerId) return;
    const {preview,s} = drag; drag = null;
    if (!preview && s) { previewEnd = s.end; play(); return; }
    if (!preview || preview.end<=preview.start) { refresh(); return; }
    if (s) edit(() => Object.assign(s,preview)); else create(preview.start,preview.end);
    audio.currentTime = preview.start;
  };
  function cursor() {
    const t = audio.currentTime, line = plot.querySelector('b');
    line.hidden = t<left || t>left+span; line.style.left = clamp(x(t),0,width()-2)+'px';
    $('clock').textContent = stamp(t,3);
    const s = segment();
    $('split').disabled = !s || round(t)<=s.start || round(t)>=s.end;
  }
  function tick() {
    cancelAnimationFrame(frame);
    if (!audio.paused) {
      const s = segment();
      if (loop && s && (audio.currentTime>=s.end || audio.currentTime<s.start)) audio.currentTime = s.start;
      if (!loop && previewEnd != null && audio.currentTime >= previewEnd) {
        audio.pause(); audio.currentTime = previewEnd; previewEnd = null;
      }
      if (!drag) reveal(audio.currentTime);
      frame = requestAnimationFrame(tick);
    }
    cursor();
  }
  $('speed').onchange = () => { audio.defaultPlaybackRate = audio.playbackRate = +$('speed').value; };
  audio.onseeked = cursor;
  audio.onplay = () => { $('play').textContent = 'Ⅱ Пауза'; tick(); };
  audio.onpause = () => { $('play').textContent = '▶ Слушать'; tick(); };
  audio.onended = () => { if (loop && segment()) { audio.currentTime = segment().start; play(); } };
  audio.onerror = () => { $('error').textContent = 'Аудио недоступно. Проверьте сервер и поддержку MP4.'; };
  function play() {
    $('error').textContent = '';
    audio.play().catch(e => { if (e.name !== 'AbortError') audio.onerror(); });
  }
  $('play').onclick = () => audio.paused ? play() : audio.pause();
  $('loop').onclick = () => {
    loop = !loop; $('loop').setAttribute('aria-pressed',loop);
    if (loop) audio.currentTime = segment().start;
  };
  document.onkeydown = e => {
    // Enter still activates a focused button; Space always controls transport.
    if (!rec || busy || drag || e.altKey || e.isComposing) return;
    if (e.target.matches('input,textarea,select')) {
      if (e.code === 'Escape') e.target.blur();
      return;
    }
    if (e.ctrlKey || e.metaKey) {
      if (e.code !== 'KeyZ') return;
      e.preventDefault(); $('undo').click(); return;
    }
    if (/^[1-5]$/.test(e.key)) { e.preventDefault(); assign(+e.key-1); return; }
    const button = {ArrowUp:'prev',ArrowDown:'next',KeyS:'split',KeyM:'merge',Space:'play',KeyL:'loop',Delete:'remove',Equal:'in',Minus:'out'}[e.code];
    if (button) { e.preventDefault(); if (!e.repeat) $(button).click(); }
    if (['ArrowLeft','ArrowRight'].includes(e.code)) {
      e.preventDefault(); previewEnd = null; audio.currentTime = clamp(audio.currentTime+(e.code==='ArrowLeft' ? -1 : 1),0,rec.duration);
      reveal(audio.currentTime);
    }
  };
  function download(ext, content) {
    const a = document.createElement('a');
    a.href = URL.createObjectURL(new Blob([content],{type:'text/plain;charset=utf-8'}));
    a.download = 'labels-'+rec.id+'.'+ext; a.click(); setTimeout(() => URL.revokeObjectURL(a.href),1000);
  }
  $('json').onclick = () => download('json',JSON.stringify(data,null,2));
  $('tsv').onclick = () => download('tsv',toTSV(data));
  $('import').onclick = () => $('upload').click();
  $('upload').onchange = async e => {
    const file = e.target.files[0]; if (!file) return;
    e.target.value = ''; lock(true); audio.pause();
    try {
      const raw = await file.text();
      const imported = /\.json$/i.test(file.name) ? validate(JSON.parse(raw),rec.duration) : fromTSV(raw,rec.duration);
      if (confirm('Заменить текущую разметку? Реплик в файле: '+imported.segments.length+'. Изменения сохранятся автоматически.')) {
        edit(() => { data = imported; active = data.speakers[0]?.id; selected = null; });
      }
    } catch { alert('Не удалось импортировать. Проверьте JSON или TSV и длительность записи.'); }
    finally { lock(false); }
  };
  new ResizeObserver(() => { if (rec) { overview(); view(left); } }).observe(plot);
  load();
}
