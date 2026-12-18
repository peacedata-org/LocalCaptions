"""Offline review. Set G2_ROOT to the checkout holding eval-data; pass both WAVs in order."""

import argparse
from array import array
import base64
import hashlib
import io
import json
from pathlib import Path
from statistics import median
import subprocess
import wave

from g2_real_eval import DATA, align

REVIEW = DATA / 'review'


def candidates(wav, rec, transcript):
    utterances = json.loads((DATA / 'kwispr' / transcript / 'transcript.json').read_text())['utterances']
    alternative = []
    for u in utterances:
        words = u['text'].split()
        for i, word in enumerate(words):
            alternative.append((20 * (u['start'] + (i + .5) * (u['end'] - u['start']) / len(words)), word))
    with wave.open(str(wav)) as audio:
        if audio.getparams()[:3] != (1, 2, 16000):
            raise ValueError('Expected mono S16LE 16 kHz')
        n = audio.getnframes() // 800
        # Median frame energy avoids selecting long pauses as quiet speech.
        energy = [sum(x*x for x in array('h', audio.readframes(800))[::10]) for _ in range(n)]
    for path in sorted((DATA / 'gemini-diar' / rec).glob('chunk*.json')):
        data = json.loads(path.read_text())
        raw, start = data['raw'], data['offset']
        rows, _ = json.JSONDecoder().raw_decode(raw[raw.index('['):])
        bounds = align(rows, utterances, start, min(start + 300, n / 20))
        turns = []
        for row, a, b in zip(rows, bounds, bounds[1:]):
            words = row['text'].split()
            parts = min(len(words), (b-a+399)//400)
            for i in range(parts):
                lo, hi = [round(a + (b-a)*j/parts) for j in (i, i+1)]
                text = ' '.join(words[len(words)*i//parts:len(words)*(i+1)//parts])
                alt = ' '.join(w for t, w in alternative if lo <= t < hi)
                turns.append(dict(wav=wav.name, rec=rec, a=lo, b=hi, speaker='ABC'.index(row['speaker']),
                                  text=text, alt=alt, checked=False))
        # Stay within one chunk: guest numbers can change across chunks.
        speech = [median(energy[t['a']:t['b']]) for t in turns]
        quiet = sorted(speech)[len(speech)//3]
        for i, first in enumerate(turns):
            window = [t for t in turns[i:] if t['b'] - first['a'] <= 4900]
            duration = window[-1]['b'] - first['a']
            if duration < 4650:
                continue
            changes = sum(x['speaker'] != y['speaker'] for x, y in zip(window, window[1:]))
            soft = sum(t['b']-t['a'] for t, e in zip(window, speech[i:]) if t['speaker'] and 0 < e <= quiet)
            if soft:
                yield changes + min(soft, 600)/100 - abs(duration-4800)/100, window


def generate(wav, rec, transcript):
    _, turns = max(candidates(wav, rec, transcript), key=lambda x: x[0])
    a, b = turns[0]['a'], turns[-1]['b']
    print(rec, len(turns), 'turns, seconds:', (b-a)/20, 'start:', a/20)
    clips = []
    # Pack adjacent short replies together but keep separate speaker controls.
    for t in turns:
        if not clips or t['b'] - clips[-1]['a'] > 400:
            clips.append(dict(a=t['a']))
        clips[-1]['b'] = t['b']
        t['clip'] = len(clips)-1
    for clip in clips:
        audio = subprocess.check_output(['ffmpeg', '-v', 'error', '-ss', str(clip['a']/20), '-i', str(wav),
                                         '-t', str((clip['b']-clip['a'])/20), '-f', 's16le', '-'])
        # A streamed ffmpeg WAV has unknown length; write a seekable header.
        buf = io.BytesIO()
        with wave.open(buf, 'wb') as out:
            out.setparams((1, 2, 16000, 0, 'NONE', ''))
            out.writeframes(audio)
        clip['src'] = 'data:audio/wav;base64,' + base64.b64encode(buf.getvalue()).decode()
    return turns, clips


PAGE = r'''<!doctype html><html lang="ru"><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; media-src data:">
<title>Проверка разговора</title>
<style>
:root{color-scheme:light dark;--accent:light-dark(#006452,#83e4c3)}
body{font:19px/1.5 system-ui;max-width:1100px;margin:auto;padding:1rem}
h1{font-size:1.55rem}nav,section,aside{display:flex;align-items:center;gap:.6rem;flex-wrap:wrap}
nav{position:sticky;top:0;background:Canvas;padding:.7rem 0;border-bottom:1px solid GrayText;z-index:1}
button,select,textarea{font:inherit;border:1px solid GrayText;border-radius:.45rem;padding:.45rem;cursor:pointer}
button:hover,button:focus,section.active{outline:2px solid var(--accent)}
section{padding:1rem;margin:.75rem 0;border-radius:.6rem;background:color-mix(in srgb,CanvasText 5%,Canvas);scroll-margin-top:10rem}
aside{flex:1 1 100%;font-size:1rem}div{flex:1 1 28rem;min-width:0}textarea{width:100%;box-sizing:border-box;cursor:text;resize:vertical;field-sizing:content;min-height:4rem}
.alt{color:light-dark(#626262,#bbb);background:none;border:none;text-align:left;font-size:1rem}
input[type=checkbox]{width:1.25rem;height:1.25rem}#names input{font:inherit;padding:.3rem}strong,output{color:var(--accent)}label{margin-left:auto}code{overflow-wrap:anywhere}
</style>
<h1>Проверка разговора</h1>
▶ — повторить, пробел — пауза, ↑ ↓ — соседняя реплика вне поля ввода.<br>
«Я» — кто носит очки. Проверьте голос и слова, нажмите на серый вариант для замены.<br>
Сверху ▶ проигрывает самую длинную реплику каждого голоса — послушайте и впишите имя (только для удобства). Отметьте «Проверено». Перенесите corrections.json из загрузок в <code>eval-data/g2/real/review/</code>.
<nav><button id="pause">⏯ Пауза</button><button id="save">Сохранить</button><button id="load">Открыть JSON</button><input hidden type="file" accept=".json" id="file"><output></output></nav>
<p id="names"></p>
<main></main>
<script>
const {turns,clips,key}=__DATA__, main=document.querySelector('main'), audio=new Audio();
let current=0, stopAt=0, names={rec1:['Я','Собеседник 1','Собеседник 2'],rec3:['Я','Собеседник 1','Собеседник 2']};
try{Object.assign(names,JSON.parse(localStorage.getItem(key+'-names')||'{}'))}catch{}
function relabel(){document.querySelectorAll('main select').forEach((s,i)=>names[turns[i].rec].forEach((n,j)=>s.options[j].text=n.trim()||['Я','Собеседник 1','Собеседник 2'][j]))}
document.querySelector('#names').append(...Object.keys(names).map(rec=>{
 const span=document.createElement('span');span.textContent=rec==='rec1'?'Запись 1: ':' Запись 3: ';
 names[rec].forEach((n,j)=>{const f=document.createElement('input');f.value=n;f.size=12;f.ariaLabel=['Кто в очках','Собеседник 1','Собеседник 2'][j];
  f.oninput=()=>{names[rec][j]=f.value;relabel();try{localStorage.setItem(key+'-names',JSON.stringify(names))}catch{}};
  const own=turns.map((t,i)=>i).filter(i=>turns[i].rec===rec&&turns[i].speaker===j),
   longest=own.reduce((x,i)=>x<0||turns[i].b-turns[i].a>turns[x].b-turns[x].a?i:x,-1),hear=document.createElement('button');
  hear.textContent='▶';hear.ariaLabel='Послушать голос';hear.hidden=longest<0;hear.onclick=()=>{main.children[longest].scrollIntoView({block:'center'});play(longest)};
  span.append(hear,f,' ')});
 return span}));
function progress(){document.querySelector('output').textContent=`Проверено ${turns.filter(t=>t.checked).length} из ${turns.length}`}
function snapshot(){return JSON.stringify(turns.map(({wav,a,b,text,speaker,checked})=>({wav,a,b,text,speaker,checked})))}
function persist(){progress();try{localStorage.setItem(key,snapshot())}catch{document.querySelector('output').textContent='Автосохранение недоступно — сохраните JSON'}}
function restore(raw){
 const rows=JSON.parse(raw);
 if(!Array.isArray(rows)||rows.length!==turns.length||rows.some((r,i)=>r.wav!==turns[i].wav||r.a!==turns[i].a||r.b!==turns[i].b||typeof r.text!=='string'||typeof r.checked!=='boolean'||![0,1,2,3].includes(r.speaker)))throw Error();
 rows.forEach(({text,speaker,checked},i)=>Object.assign(turns[i],{text,speaker,checked}));
}
function select(i){
 if(i!==current){audio.pause();audio.removeAttribute('src');main.children[current].classList.remove('active')}
 current=i;main.children[i].classList.add('active');
}
function play(i,replay=true){
 select(i);const t=turns[i],clip=clips[t.rec][t.clip];
 if(!replay&&!audio.paused){audio.pause();return}
 if(!audio.hasAttribute('src'))audio.src=clip.src;
 stopAt=(t.b-clip.a)/20;
 if(replay||audio.ended||audio.currentTime>=stopAt)audio.currentTime=(t.a-clip.a)/20;
 audio.play().catch(e=>{if(e.name!=='AbortError')alert('Не удалось воспроизвести запись')});
}
setInterval(()=>{if(!audio.paused&&audio.currentTime>=stopAt)audio.pause()},25);
function render(){
 audio.pause();audio.removeAttribute('src');main.replaceChildren();
 turns.forEach((t,i)=>{
 const row=document.createElement('section');
 row.innerHTML=`<aside><strong>${t.rec==='rec1'?'Запись 1 · Я — вы':'Запись 3 · Я — друг'}</strong> №${i+1} · ${Math.floor(t.a/1200)}:${String(Math.floor(t.a/20)%60).padStart(2,'0')} · ${((t.b-t.a)/20).toFixed(1)} с<label><input type="checkbox"> Проверено</label></aside>
 <button aria-label="Повторить">▶</button><select aria-label="Говорит"><option>Я</option><option>Собеседник 1</option><option>Собеседник 2</option><option>Не понять</option></select>
 <div><textarea spellcheck="false" aria-label="Реплика"></textarea><button class="alt"></button></div>`;
 const [check,btn,speaker,box,alt]=row.querySelectorAll('input,button,select,textarea');
 check.checked=t.checked;box.value=t.text;speaker.selectedIndex=t.speaker;alt.textContent=t.alt;alt.hidden=!t.alt;
 row.onfocusin=()=>select(i);btn.onclick=()=>play(i);check.onchange=()=>{t.checked=check.checked;persist();btn.focus()};
 speaker.onchange=box.oninput=()=>{t.speaker=speaker.selectedIndex;t.text=box.value;persist()};
 alt.onclick=()=>{[box.value,alt.textContent]=[alt.textContent,box.value];box.oninput()};main.append(row);
 });relabel();progress();select(Math.max(0,turns.findIndex(t=>!t.checked)));
 if(current)main.children[current].scrollIntoView({block:'center'});
}
document.onkeydown=e=>{
 if(e.target.matches('textarea,select,input')||e.ctrlKey||e.altKey||e.metaKey)return;
 if(e.code==='Space'){e.preventDefault();play(current,false)}
 if(['ArrowUp','ArrowDown','ArrowLeft','ArrowRight'].includes(e.key)){
 e.preventDefault();const i=current+(['ArrowUp','ArrowLeft'].includes(e.key)?-1:1);
 if(turns[i]){main.children[i].querySelector('button').focus();play(i);main.children[i].scrollIntoView({block:'center'})}}
};
document.querySelector('#pause').onclick=()=>play(current,false);
document.querySelector('#save').onclick=()=>{const a=document.createElement('a');a.download='corrections.json';a.href=URL.createObjectURL(new Blob([snapshot()],{type:'application/json'}));a.click();setTimeout(()=>URL.revokeObjectURL(a.href),10000)};
const file=document.querySelector('#file');document.querySelector('#load').onclick=()=>file.click();
file.onchange=async()=>{try{restore(await file.files[0].text());persist();render()}catch{alert('Файл не подходит к этой записи')}file.value=''};
try{const saved=localStorage.getItem(key);if(saved)restore(saved)}catch{document.querySelector('h1').append(' · Не удалось открыть автосохранение')}
render();
</script></html>'''


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('rec1', type=Path)
    parser.add_argument('rec3', type=Path)
    args = parser.parse_args()
    REVIEW.mkdir(parents=True, exist_ok=True, mode=0o700)
    first, one = generate(args.rec1, 'rec1', '2026-12-18_14-29-20_edbbf5f2')
    third, three = generate(args.rec3, 'rec3', 'rec3')
    turns = first + third
    key = 'g2-' + hashlib.sha256(json.dumps(turns).encode()).hexdigest()
    payload = json.dumps(dict(turns=turns, clips=dict(rec1=one, rec3=three), key=key), ensure_ascii=False)
    (REVIEW / 'index.html').write_text(PAGE.replace('__DATA__', payload.replace('<', r'\u003c')))
