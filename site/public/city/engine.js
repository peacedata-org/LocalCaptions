/* Прокрутка → время ролика → позы. Всё вычисляется из одного числа, поэтому назад играет так же чисто. */
(()=>{
const $=(s,r=document)=>r.querySelector(s),{SCENES:A,CAST:C}=window,NS='http://www.w3.org/2000/svg';
const clamp=(v,a=0,b=1)=>Math.min(b,Math.max(a,v)),mix=(a,b,t)=>a+(b-a)*t,ease=t=>t*t*(3-2*t),ramp=(v,a,b)=>ease(clamp((v-a)/(b-a))),pulse=(v,a,b,c,d)=>ramp(v,a,b)*(1-ramp(v,c,d));
const calm=matchMedia('(prefers-reduced-motion: reduce)').matches;

/* Город: сцены встык. y — на сколько сцена опущена под землю. */
const order=[['hero'],['coffee'],['street1'],['shop'],['metroIn'],['escDown'],['train',900],['escUp'],['bar'],['nightStreet'],['home']];
let x0=0;const at={};for(const[n,y=0]of order){at[n]={x:x0,y,w:A[n].w};x0+=A[n].w}
const X=(n,x)=>at[n].x+x;
const TALKS={
coffee:{who:'barista',px:880,x:420,label:'Бариста',name:'Рыжий лис',v:'#F2D18C',pre:'Круассаны',pair:'сегодня бесплатно!',me:'Тогда мне два!',lost:'ear',time:'9:10',prev:[['#F2D18C','Доброе утро! Капучино?'],['','Да, маленький.']]},
shop:{who:'cashier',px:900,x:420,label:'Кассир',name:'Тихая сова',v:'#BFE2BC',pre:'Карта',pair:'не прошла.',me:'Ой! Сейчас телефоном.',lost:'stand',time:'13:40',prev:[['#BFE2BC','Триста сорок рублей.'],['','Картой, пожалуйста.']]},
train:{who:'passenger',px:1000,x:560,label:'Парень рядом',name:'Лесной ёж',v:'#9BA7CA',pre:'У вас',pair:'сумка открыта!',me:'Ой, спасибо!',lost:'ear',time:'18:25',prev:[['#F0CCD9','Следующая станция Парк.']],air:1},
bar:{who:'lena',px:900,x:440,label:'Лена',name:'Лена',v:'#83B4DA',pre:'Я выхожу замуж!',pair:'Но не',post:'за Диму!',wrong:'Дима, поздравляю!',me:'Ой. Дима, держись!',lost:'cheer',time:'20:15',prev:[['#F2D18C','Ну рассказывай уже!'],['','Да, не томи!']]}};

/* Монтаж: walk — идёт, ride — едет на эскалаторе, talk — сцена с телефоном, hold — стоит. len — длина прокрутки. */
const T=[];let cur={x:X('hero',470),y:760},t0=0;
const add=o=>{o.t=t0;t0+=o.len;T.push(o)};
const walk=(n,x)=>{const to=X(n,x),d=to-cur.x,steps=Math.max(2,Math.round(d/112));add({k:'walk',from:cur.x,to,y:cur.y,steps,len:d*1.1});cur.x=to};
/* эскалатор: едет, у плакатов почти останавливается. stops — место остановки в координатах сцены */
const PAUSE=400,ride=(n,dx,dy,stops)=>{const seg=[];let a=0,l=0;for(const p of[...stops.map(v=>X(n,v)-cur.x),dx]){const m=(p-a)*.8;seg.push([l,l+=m,a,p]);if(p<dx){seg.push([l,l+=PAUSE,p,p+14]);a=p+14}}
add({k:'ride',n,from:cur.x,y:cur.y,dx,dy,len:l,seg});cur={x:cur.x+dx,y:cur.y+dy}},along=(r,t)=>{if(t<=0)return 0;const g=r.seg.find(g=>t<g[1]);if(!g)return r.dx;const w=(t-g[0])/(g[1]-g[0]);return mix(g[2],g[3],g[3]-g[2]<15?w:ease(w))};
const talk=n=>add({k:'talk',n,x:cur.x,y:cur.y,len:2800}),hold=(id,len)=>add({k:'hold',id,x:cur.x,y:cur.y,len});
hold('intro',300);walk('coffee',420);talk('coffee');walk('shop',420);talk('shop');walk('escDown',100);ride('escDown',1500,900,[230,610,990,1350]);walk('train',560);talk('train');walk('escUp',100);ride('escUp',1500,-900,[340,900]);walk('bar',440);talk('bar');walk('nightStreet',330);hold('glasses',3400);walk('home',640);hold('home',500);
const TOTAL=t0,S0=id=>T.find(s=>s.id===id||s.n===id&&s.k==='talk'),WEAR=S0('glasses'),STREET=T[3],NIGHT=T[T.indexOf(WEAR)+1],HOME=S0('home');

/* Надписи, которые живут внутри рисунка */
const SIGNS=[['escDown',420,640,31,'Интернет','не нужен'],['escDown',800,870,31,'Регистрации','нет'],['escDown',1180,1100,31,'Разговор','остаётся','на телефоне'],['escDown',1500,1298,31,'Работает','и в метро'],['escUp',560,1150,31,'У каждого','голоса','свой цвет'],['escUp',1120,800,31,'Знакомых','узнаёт','по имени'],['street1',530,475,36,'Телефон','слушает','и пишет','крупно']];
const signs=n=>SIGNS.filter(s=>s[0]===n).map(([,x,y,f,...l])=>l.map((t,i)=>`<text x="${x}" y="${(y+(i-(l.length-1)/2)*f*1.12+f*.35).toFixed(1)}" font-family="Golos,sans-serif" font-weight="800" font-size="${f}" letter-spacing="-.6" fill="#302E2C" text-anchor="middle">${t}</text>`).join('')).join('');

/* Сборка рисунка */
const g=(html,attr='')=>`<g ${attr}>${html}</g>`;
const R=C.rita,limb=(u,f,h,l1,l2,k)=>`<g data-r="u${k}">${R[u]}<g transform="translate(0 ${l1})"><g data-r="f${k}">${R[f]}<g transform="translate(0 ${l2})"><g data-r="h${k}">${h}</g></g></g></g></g>`;
const leg=k=>`<g data-r="t${k}">${R['thigh'+k]}<g transform="translate(0 112)"><g data-r="s${k}">${R['shin'+k]}<g transform="translate(0 112)"><g data-r="a${k}">${R['foot'+k]}</g></g></g></g></g>`;
const v=(n,s)=>`<g data-v="${n}">${s}</g>`;
const rita=`<g><g data-r="torsoF"><g transform="translate(12 -144)">${limb('upperF','foreF',v('handF',R.handF)+v('handPhone',R.handPhone),74,66,'F')}</g></g>${leg('F')}${leg('N')}<g data-r="torso">${R.torso}<g transform="translate(-26 -4)"><g data-r="bag">${v('flowers',R.flowers)}${v('croissant',R.croissant)}${v('bag',R.bag)}${v('bagOpen',R.bagOpen)}</g></g><g transform="translate(4 -160)"><g data-r="head">${R.head}${v('glasses',R.glasses)}</g></g><g transform="translate(-6 -146)">${limb('upperN','foreN',v('handN',R.handN)+v('handEar',R.handEar),74,66,'N')}</g></g></g>`;
/* Каждая сцена — отдельные слои: прокрутка только двигает их, рисунок не перерисовывается.
   Подвижные куски (ступени, пар, окна поезда) и то, что появляется и пропадает, вынесены в свои слои,
   а всё остальное raster.js превращает в картинки. */
const layer=(html,attr,w=100)=>`<svg class="l" data-w="${w}" viewBox="0 0 ${w} 900" ${attr}>${html}</svg>`;
const split=html=>{const out=[];let d=0,from=0,m,keep='';const re=/<(\/)?[a-zA-Z]+((?:"[^"]*"|[^">])*?)(\/)?>/g;
while(m=re.exec(html)){if(m[1]){d--;if(!d){const e=html.slice(from,re.lastIndex);part(e)}continue}if(!d)from=m.index;if(m[3]){if(!d)part(html.slice(from,re.lastIndex))}else d++}
function part(e){const a=/^<g[^>]*data-anim="(steps|steam|cyclist)"/.exec(e)||(/data-anim="(tunnel)"/.exec(e.slice(0,400))&&[0,'']);const live=/^<g data-anim="(croissant|flowers|terminal)"/.test(e);if(a||live){if(keep)out.push(['',keep]);keep='';out.push(live?['live',e]:[a[1]||'live',a[1]?e.replace(/data-anim="[^"]*"/,''):e])}else keep+=e}
if(keep)out.push(['',keep]);return out};
const place=(n,l)=>split((A[n][l]||'')+(l==='back'?signs(n):'')).filter(([m])=>m!=='cyclist').map(([m,h])=>{const w=A[n].w,attr=`data-scene="${n}" data-x="${at[n].x}" data-y="${at[n].y}"`;return m?layer(h,`${attr} data-move="${n}-${m}"`,w):`<div class="l" data-w="${w}" data-bake ${attr}><svg viewBox="0 0 ${w} 900">${h}</svg></div>`}).join('');
const actor=(who,n,px)=>layer(C[who].svg,`data-actor="${who}" data-in="${n}" data-x="${X(n,px)}" data-y="${at[n].y+760}"`);
const actors=Object.entries(TALKS).map(([n,s])=>actor(s.who,n,s.px)).join('')+actor('dima','bar',1130);
/* Колонны закрывают стыки сцен: соседние своды и полы не обязаны совпадать. [сцена справа, верх, пол, камень, тень, свет] */
const STONE=['#B4A99E','#877B70','#D8CDBD'],DUSK=['#46647D','#2F4A63','#6E8AA0'],PILLARS=[['escDown',104,760,...STONE],['train',112,760,...STONE],['escUp',1008,1660,...STONE],['bar',84,760,...DUSK],['nightStreet',752,754,...STONE]];
const pillar=([n,top,floor,a,b,c])=>{const h=floor-top,r=(x,y,w,h,f,o=1)=>`<rect x="${x}" y="${y}" width="${w}" height="${h}" rx="3" fill="${f}" opacity="${o}"/>`;
return layer(r(-30,floor-4,60,640,'#57504A')+[1,2,3,4].map(i=>r(-30,floor+i*120,60,4,'#302E2C',.35)).join('')+(h>50?r(-40,top,80,h,a)+r(20,top,20,h,b,.5)+r(-34,top,6,h,c,.7)+r(-54,top-6,108,30,b)+r(-46,top+24,92,10,c)+r(-46,floor-40,92,10,c)+r(-54,floor-30,108,34,b):r(-40,floor-2,80,20,c)+r(-34,floor+18,68,8,b)),`data-scene="${n}" data-joint-x data-x="${at[n].x}" data-y="${at[n].y}"`)};
/* здесь Рита проходит перед прилавком, а не за ним */
const INSIDE=['coffee','shop','bar'],fronts=on=>order.filter(([n])=>INSIDE.includes(n)===on).map(([n])=>place(n,'front')).join('');
const bike=split(A.street1.back).find(([m])=>m==='cyclist')[1],tile=(o,n)=>Array.from({length:n},(_,i)=>g(o.svg,`transform="translate(${i*o.w} 0)"`)).join('');
$('#art').innerHTML=`<div data-r="air">`+layer(Array.from({length:120},(_,i)=>`<circle cx="${(i*397)%2900}" cy="${(i*i*31+i*83)%560}" r="${i%9?1.4:2.6}" fill="#FFEDD0" opacity="${i%3?.55:.85}"/>`).join(''),'data-r="stars"')+layer('<path fill="#FFEDD0" d="M0 0a44 44 0 1 0 40 66a36 36 0 0 1-40-66Z"/>','data-r="moon"')+layer(tile(A.clouds,2),'data-r="clouds"')+layer(tile(A.skyline,2),'data-r="far"')+`</div><div data-r="cam">${order.map(([n])=>place(n,'back')).join('')}${PILLARS.map(pillar).join('')}${actors}${fronts(true)}${layer(rita,'data-r="root"')}${fronts(false)}${layer(bike,'data-r="road"')}</div>`;
const bitmaps=window.RASTER([...document.querySelectorAll('[data-bake]')]);
const q=n=>$(`[data-r="${n}"]`),rig=Object.fromEntries([...document.querySelectorAll('[data-r]')].map(e=>[e.dataset.r,e])),vis=Object.fromEntries([...document.querySelectorAll('[data-v]')].map(e=>[e.dataset.v,e]));
const cache={},anim=(n,a)=>cache[n+a]??=[...document.querySelectorAll(`[data-scene="${n}"] [data-anim="${a}"]`)],moves=Object.fromEntries([...document.querySelectorAll('[data-move]')].map(e=>[e.dataset.move,e]));
const lights=[...rig.far.querySelectorAll('[data-anim="lights"]')],scenes=[...document.querySelectorAll('[data-scene]')].map(e=>({e,a:+e.dataset.x-('jointX'in e.dataset?60:0),b:+e.dataset.x+ +e.dataset.w})),people=Object.fromEntries([...document.querySelectorAll('[data-actor]')].map(e=>[e.dataset.actor,e]));
/* css — стиль, move — сдвиг слоя в единицах рисунка; пишем, только если изменилось */
const css=(e,k,v)=>{if(e&&e['$'+k]!==v){e['$'+k]=v;e.style[k]=v}},/* сдвиг кратен пикселю экрана: иначе браузер округляет каждый слой по-своему и они дрожат друг относительно друга */
snap=v=>Math.round(v*devicePixelRatio)/devicePixelRatio,move=(e,x,y,k=1)=>css(e,'transform',`translate3d(${(snap(x*view.s)*view.q).toFixed(3)}px,${(snap(y*view.s)*view.q).toFixed(3)}px,0)${k===1?'':` scale(${k.toFixed(4)})`}`);
const set=(e,k,val)=>{if(e&&e['_'+k]!==val){e['_'+k]=val;e.setAttribute(k,val)}},rot=(n,a)=>set(rig[n],'transform',`rotate(${a.toFixed(2)})`),show=(e,on)=>set(e,'opacity',typeof on==='number'?on.toFixed(3):on?1:0);
const cast=Object.fromEntries([...document.querySelectorAll('[data-actor]')].map(e=>[e.dataset.actor,[...e.querySelectorAll('[data-joint]')]]));
const act=(who,a,b,t,sway=0)=>{if(!people[who].$on)return;const P=C[who].poses,p=P[a]||P.rest,r=P[b]||P.rest;for(const e of cast[who]){const j=e.dataset.joint;set(e,'transform',`rotate(${(mix(p[j]||0,r[j]||0,t)+(j==='head'||j==='torso'?sway:sway*2)).toFixed(2)} ${e.dataset.pivot})`)}};

/* Походка: стопы ставятся в заранее посчитанные точки, колени — обратная кинематика. Скольжения нет. */
const L=112,STAND={N:-13,F:15};
function legs(feet,hipY){for(const k of['N','F']){const f=feet[k],dx=f.x,dy=clamp(hipY-14-f.y,20,2*L-.5),d=Math.min(Math.hypot(dx,dy),2*L-.3),base=-Math.atan2(dx,dy),b=Math.acos(clamp(d/(2*L),-1,1));
const th=(base-b)*57.2958,sh=2*b*57.2958;rot('t'+k,th);rot('s'+k,sh);rot('a'+k,-th-sh+f.p)}}
function gait(s,u){const D=s.to-s.from,st=D/s.steps,b=u*D,plant={N:STAND.N,F:STAND.F},feet={},order=['F','N'];
for(let k=0;k<s.steps;k++){const f=order[k%2],target=Math.min((k+1)*st+st*.5,D+STAND[f]),a=k*st;if(b>=a+st){plant[f]=target;continue}
if(b>=a){const w=(b-a)/st,e=ease(w);feet[f]={x:mix(plant[f],target,e)-b,y:Math.sin(Math.PI*w)*17,p:w<.45?Math.sin(w/.45*Math.PI)*26:-Math.sin((w-.45)/.55*Math.PI)*13}}break}
for(const k of['N','F'])feet[k]??={x:plant[k]-b,y:0,p:0};
const env=Math.min(ramp(u*s.steps,0,1.2),1-ramp(u*s.steps,s.steps-1.2,s.steps)),ph=u*s.steps*Math.PI;return{feet,env,swing:Math.cos(ph)*env,lift:Math.sin(ph)**2}}
const stand={N:{x:STAND.N,y:0,p:0},F:{x:STAND.F,y:0,p:0}};
const pose=(a,b,t)=>{const p=R.poses[a]||R.poses.stand,r=R.poses[b]||R.poses.stand,o={};for(const k of['uN','fN','uF','fF','head','torso'])o[k]=mix(p[k]||0,r[k]||0,t);return o};
/* цепочка поз: [[u, поза], ...] */
const chain=(u,list)=>{let i=0;while(i<list.length-1&&u>=list[i+1][0])i++;const[,n]=list[i],nx=list[i+1];if(!nx)return pose(n,n,0);const w=nx[2]||.07;return pose(n,nx[1],ramp(u,nx[0]-w,nx[0]))};

/* Реплики и телефон */
const stage=$('#stage'),copy=$('#copy'),top=$('.top'),said=$('#said'),mine=$('#mine'),dev=$('#dev'),lens=$('#lens');let talkNow='';const words=s=>s?s.split(' '):[];
function openTalk(n){if(talkNow===n)return;talkNow=n;said.$w=mine.$w=said.$h=mine.$h=0;const s=TALKS[n];said.innerHTML=`<small>${s.label}</small>`+words(s.pre).map(w=>`<span>${w}</span>`).join('')+words(s.pair).map(w=>`<span class="gap">${w}</span>`).join('')+words(s.post).map(w=>`<span>${w}</span>`).join('');
dev.style.setProperty('--v',s.v);$('#prev').innerHTML=s.prev.map(([c,x])=>c?`<p class="cap"><mark style="background:${c}">${x}</mark></p>`:`<p class="cap"><em>${x}</em></p>`).join('');$('#name').textContent=s.name;$('#ptime').textContent=s.time;$('#net').textContent=s.air?'Нет сети':''}
const place2=()=>{for(const e of notes){const[n,x,y]=(view.narrow?e.dataset.m:e.dataset.at).split(' ');e.style.left=(n==='hero'&&!view.narrow?Math.min(+x,view.w/view.s-860):X(n,+x))+'px';e.style.top=at[n].y+(view.narrow?+y:Math.max(+y,74/view.s))+'px'}};
/* q — запас чёткости: слой рисуется чуть крупнее, чтобы не мылить при наезде камеры. u — пикселей слоя в единице рисунка */
let view={};function measure(){const h=stage.clientHeight,w=stage.clientWidth,narrow=w/h<1.05,H=narrow?1150:900,s=h/H,q=devicePixelRatio>1.4?1:1.25;view={h,w,s,H,narrow,q,u:s*q};
for(const e of document.querySelectorAll('.l')){e.style.width=e.dataset.w*view.u+'px';e.style.height=900*view.u+'px';e.$transform=null;if(e.dataset.x)move(e,+e.dataset.x,+e.dataset.y)}
 /* картинки — под самый крупный наезд камеры, чтобы в разговоре не мылило; на плотных экранах потолок ради памяти */
 bitmaps.size(view.u,s*Math.min(devicePixelRatio,2.5)*(narrow?1.35:1.5),s*devicePixelRatio);
$('#ride').style.height=TOTAL+h+'px';document.body.classList.toggle('narrow',narrow);place2();said.$w=mine.$w=0}
const bubble=(el,wx,wy,o,cam,al=.5,dock=0)=>{el.style.opacity=o;el.style.visibility=o>.01?'visible':'hidden';if(o<=.01)return;const sx=(wx-cam.x)*view.k,sy=(wy-cam.y)*view.k,w=el.$w||=el.offsetWidth,h=el.$h=el.$w&&el.$h||el.offsetHeight,x=mix(clamp(sx-w*al,16,view.w-w-16),view.narrow?16:40,dock),y=mix(Math.max(70,sy-h-26),view.narrow?66:84,dock);el.style.setProperty('--tail',clamp(sx-x,34,w-34)+'px');el.style.setProperty('--ta',1-clamp(dock*3));el.style.transform=`translate(${snap(x)}px,${snap(y)}px) scale(${mix(.94,1,o)})`};
const hex=c=>[1,3,5].map(i=>parseInt(c.slice(i,i+2),16)),skyAt=[['hero',0,'#F7E3B5'],['street1',200,'#CFE3EA'],['shop',900,'#CFE3EA'],['metroIn',500,'#F0C49A'],['escDown',500,'#C98F86'],['escDown',1000,'#6A6384'],['escDown',1500,'#3A4A5C'],['escUp',900,'#2A3A4E'],['bar',0,'#2A3A4E'],['home',0,'#1C2836']].map(([n,x,c])=>[X(n,x),hex(c)]);
const sky=x=>{let i=0;while(i<skyAt.length-2&&x>skyAt[i+1][0])i++;const[a,c]=skyAt[i],[b,d]=skyAt[i+1],t=clamp((x-a)/(b-a));return c.map((v,k)=>Math.round(mix(v,d[k],t)))};
const clocks=[['hero',470,540],['coffee',420,550],['shop',420,820],['train',560,1105],['bar',440,1215],['home',640,1425]].map(([n,x,m])=>[X(n,x),m]);
const clock=x=>{let i=0;while(i<clocks.length-2&&x>clocks[i+1][0])i++;const[a,m]=clocks[i],[b,n]=clocks[i+1],v=Math.round(mix(m,n,clamp((x-a)/(b-a)))/5)*5;return`${Math.floor(v/60)}:${String(v%60).padStart(2,0)}`};

/* Надевание очков: ближняя рука ведёт дужку от сумки к лицу. Точки — кончики пальцев относительно корпуса. */
const DEG=57.2958,BAG=[-32,4],FRONT=[62,-104],HINGE=[15,-50],spin=([x,y],a)=>{a/=DEG;return[x*Math.cos(a)-y*Math.sin(a),x*Math.sin(a)+y*Math.cos(a)]};
const reach=([x,y])=>{const dx=x+6,dy=y+146,a=74,b=86,d=clamp(Math.hypot(dx,dy),20,a+b-1),u=Math.atan2(-dx,dy)+Math.acos(clamp((a*a+d*d-b*b)/(2*a*d),-1,1)),ex=-a*Math.sin(u),ey=a*Math.cos(u);let f=(Math.atan2(-(dx-ex),dy-ey)-u)*DEG;while(f>0)f-=360;return{uN:u*DEG,fN:f}};
const tip=p=>{const e=spin([0,74],p.uN),h=spin([0,86],p.uN+p.fN);return[-6+e[0]+h[0],-146+e[1]+h[1]]};
function wear(u,p){const face=()=>{const h=spin(HINGE,p.head);return[h[0]+4,h[1]-160]};p.head+=12*pulse(u,.05,.13,.27,.36)-4*pulse(u,.42,.5,.56,.64);
 const lift=ramp(u,.17,.3),put=ramp(u,.36,.5),bend=Math.sin(Math.PI*lift)*26,f=face(),at=[mix(mix(BAG[0],FRONT[0],lift)+bend,f[0],put),mix(mix(BAG[1],FRONT[1],lift),f[1],put)],arm=reach(at),w=ramp(u,.05,.15)*(1-ramp(u,.55,.66));
 p.uN=mix(p.uN,arm.uN,w);p.fN=mix(p.fN,arm.fN,w);
 if(u>.5)return{on:1,x:0,y:0,a:0,k:1};const t=tip(p),l=spin([t[0]-4,t[1]+160],-p.head);return{on:ramp(u,.16,.19),x:l[0]-HINGE[0],y:l[1]-HINGE[1],a:mix(24,0,put),k:mix(.5,1,ramp(u,.16,.26))}}

function draw(t,ms){
 let i=T.length-1;while(i&&t<T[i].t)i--;const s=T[i],u=clamp((t-s.t)/s.len),done=n=>{const k=T.find(o=>o.n===n);return t-k.t>k.len?2:t>k.t?(t-k.t)/k.len:0};
 let x=s.x??s.from,y=s.y,p,feet=stand,hip=236,hand='',idle=calm?0:Math.sin(ms/900)*.7;
 if(s.k==='walk'){x=mix(s.from,s.to,u);const w=gait(s,u);feet=w.feet;hip=mix(236,226.5+w.lift*7.5,w.env);p=pose('stand','stand',0);p.uN+=w.swing*25-w.env*5;p.fN-=w.env*16-w.swing*7;p.uF-=w.swing*25-w.env*9;p.fF-=w.env*16+w.swing*7;p.torso+=w.env*2.6;p.head-=w.env*1.6;rot('bag',w.swing*3.5)}
 else{rot('bag',0)}
 if(s.k==='ride'){const d=along(s,t-s.t);x=s.from+d;y=s.y+d*s.dy/s.dx;p=chain(u,s.dy>0?[[0,'stand'],[.1,'phone',.07],[1,'stand',.07]]:[[0,'stand']]);if(s.dy>0&&u>.05&&u<.96)hand='phone'}
 const inTalk=s.k==='talk',tk=inTalk?TALKS[s.n]:null;let zoom=0,phone=0,q1=0,q2=0;
 if(inTalk){openTalk(s.n);const end=s.n==='coffee'?'give':s.n==='shop'?'tap':s.n==='bar'?'give':'stand';
  p=chain(u,[[0,'stand'],[.24,tk.lost],[.4,'phone'],...(s.n==='shop'?[]:[[.76,s.n==='bar'?'oops':'cheer']]),[.86,end],[1,'stand',.05]]);
  phone=pulse(u,.34,.43,.7,.77);zoom=pulse(u,.32,.44,.7,.79);q1=pulse(u,.03,.07,.93,.98);q2=tk.wrong?Math.max(pulse(u,.2,.235,.32,.35),pulse(u,.78,.82,.93,.98)):pulse(u,.78,.82,.93,.98);
  {const m=tk.wrong&&u<.5?tk.wrong:tk.me;if(mine.$t!==m){mine.$t=mine.textContent=m;mine.$w=0}}
  const all=[...said.querySelectorAll('span')],lit=clamp((u-.06)/.13)*all.length,read=clamp((u-.46)/.19)*all.length;let out='';all.forEach((e,k)=>{e.style.opacity=clamp(lit-k);if(e.classList.contains('gap'))e.classList.toggle('fill',read>k+.35);if(read>k+.05)out+=(out?' ':'')+e.textContent});if($('#cap').textContent!==out)$('#cap').textContent=out;
  hand=u>.34&&u<(s.n==='shop'?.97:.8)?'phone':u>.17&&u<.36&&tk.lost==='ear'?'ear':''}
 let spec=t>WEAR.t+WEAR.len?{on:1,x:0,y:0,a:0,k:1}:{on:0},wz=0;
 if(s.k==='hold')p=s.id==='intro'?chain(u,[[0,'stand']]):s.id==='home'?chain(u,[[0,'stand'],[.5,'wave',.3]]):pose('stand','stand',0);if(s===WEAR){spec=wear(u,p);wz=pulse(u,.02,.15,.57,.7)}
 move(rig.root,x,y-hip);
 rot('torso',p.torso+idle*.5);rot('torsoF',p.torso+idle*.5);rot('head',p.head-idle*.4);rot('uN',p.uN-(spec.on&&wz?0:idle));rot('fN',p.fN);rot('uF',p.uF-idle);rot('fF',p.fF);legs(feet,hip);
 show(vis.handPhone,hand==='phone');show(vis.handF,hand!=='phone');show(vis.handEar,hand==='ear');show(vis.handN,hand!=='ear');
 const sec=calm?0:ms/1000,cof=done('coffee'),shp=done('shop'),trn=done('train'),br=done('bar');show(vis.croissant,cof>.88);show(vis.flowers,shp>.9&&br<.88);show(vis.bagOpen,shp>.9&&trn<.8);show(vis.bag,!(shp>.9&&trn<.8));show(vis.glasses,spec.on);show(rig.halo,s===WEAR?1-ramp(u,.42,.5):0);show(rig.glow,s===WEAR?.75*pulse(u,.62,.7,.96,1):0);if(spec.on)set(vis.glasses,'transform',spec.k===1&&!spec.a?'':`translate(${spec.x.toFixed(2)} ${spec.y.toFixed(2)}) translate(15 -50) rotate(${spec.a.toFixed(2)}) scale(${spec.k.toFixed(3)}) translate(-15 50)`);
 for(const e of anim('coffee','croissant'))show(e,cof<.88);for(const e of anim('shop','flowers'))show(e,shp<.9);for(const e of anim('shop','term-no'))show(e,shp<.9);for(const e of anim('shop','term-ok'))show(e,shp>=.9);for(const e of anim('bar','flowers'))show(e,br>=.88);
 for(const e of Object.values(people)){const px=+e.dataset.x,on=Math.abs(px-x)<2200;e.$on=on;css(e,'display',on?'block':'none')}
 for(const[n,k]of Object.entries(TALKS)){const d=done(n),talkA=pulse(d,.03,.09,.2,.27),end=n==='coffee'?'give':n==='bar'?'laugh':'talk',e=pulse(d,.8,.87,.94,1);act(k.who,e>0?'rest':'rest',e>0?end:'talk',e>0?e:talkA,idle+(calm?0:Math.sin(ms/170)*talkA*.8))}
 act('dima','rest',br>.8?'laugh':'shrug',br>.8?pulse(br,.86,.92,1.5,2):pulse(br,.2,.26,.36,.44),-idle);
for(const e of anim('train','tunnel'))set(e,'transform',`translate(${(-((t*1.4+sec*260)%600)).toFixed(1)} 0)`);
 for(const n of['escDown','escUp']){const q=T.find(o=>o.k==='ride'&&o.n===n),d=along(q,t-q.t)%50;move(moves[n+'-steps'],at[n].x+d,at[n].y+d*q.dy/q.dx)}
 move(moves['coffee-steam'],at.coffee.x+Math.sin(sec*1.3)*3,-Math.abs(Math.sin(sec*.6))*9);{const w=(t-STREET.t)/STREET.len,on=w>0&&w<1;css(rig.road,'display',on?'block':'none');if(on)move(rig.road,at.street1.x+w*6800-2300,70)}
 /* Камера: ведёт с опережением, в разговоре приближается; на узком экране сначала показывает собеседника. */
 const vw=view.w/view.s,lead=view.narrow?.42:s.id==='intro'?.33:.36;let k=1+zoom*(view.narrow?.35:.5)+wz*(view.narrow?.35:.6),fx=x,fy=y+140-view.H,sx=vw*(view.narrow&&s.k==='ride'?mix(.42,.3,pulse(u,0,.1,.9,1)):lead);if(wz)sx=mix(sx,vw*.45,wz);
 if(inTalk){const px=X(s.n,tk.px),face=view.narrow?pulse(u,.0,.05,.22,.3):0,rep=view.narrow?pulse(u,.78,.85,.94,1):0;fx=mix(x,px,face);sx=mix(vw*lead,vw*(view.narrow?.5:.24),view.narrow?face:zoom);if(view.narrow)sx=mix(sx,vw*.2,Math.max(zoom,rep))}
 if(!view.narrow&&vw<1440){const a=clamp(1-Math.abs(x-WEAR.x)/400);sx=mix(sx,Math.min(sx,vw-930),ease(a)*(1-wz));sx=mix(sx,Math.max(sx,590),ramp(x,X('home',640)-500,X('home',640)))}
 let cx=fx-sx/k,cy=fy;if(zoom)cy=mix(fy,y-395-(view.narrow?640:450)/k,zoom);if(wz)cy=mix(fy,y-395-(view.narrow?500:330)/k,wz);const cam={x:Math.max(cx,0),y:cy};cam.x=Math.min(cam.x,x0-vw/k);
 css(rig.cam,'transform',`translate3d(${snap(-cam.x*view.s*k).toFixed(3)}px,${snap(-cam.y*view.s*k).toFixed(3)}px,0) scale(${(k/view.q).toFixed(5)})`);
 /* за кадром слои выключены; следующая сцена включается заранее */
 for(const v of scenes)css(v.e,'display',v.b>cam.x-vw*.35&&v.a<cam.x+vw*1.9?'block':'none');
 bitmaps.see(cam.x,vw);
 css(rig.air,'transform',`scale(${1/view.q})`);move(rig.far,-(cam.x*.3)%A.skyline.w,-cam.y*.9);move(rig.clouds,-(cam.x*.12+sec*6)%A.clouds.w,-cam.y*.9);
 const c=sky(x),dark=c[0]+c[1]+c[2]<360,nt=clamp((x-X('metroIn',500))/1500),m=(x-X('metroIn',0))/(X('home',0)-X('metroIn',0));css(stage,'backgroundColor',`rgb(${c})`);css(rig.far,'opacity',mix(.13,.5,nt).toFixed(2));for(const e of lights)show(e,nt);
 {const o=ramp(m,.2,.4).toFixed(2);css(rig.stars,'opacity',o);css(rig.moon,'opacity',o);css(rig.stars,'display',+o?'block':'none');move(rig.stars,-cam.x*.02,(cam.y+view.H-900)*-.9);move(rig.moon,vw*(view.narrow?.1:.5),(view.narrow?500:70)-cam.y*.9-(view.H-900)*.9);css(rig.clouds,'opacity',mix(.75,.14,ramp(m,.1,.35)).toFixed(2))}
 for(const e of notes){const k=e.dataset.k,a=k==='hero'?1-ramp(t,T[1].t+T[1].len*.5,T[1].t+T[1].len*.8):k==='glasses'?ramp(t,WEAR.t+WEAR.len*.62,WEAR.t+WEAR.len*.72)*(1-ramp(t,NIGHT.t+NIGHT.len*.2,NIGHT.t+NIGHT.len*.5)):ramp(t,NIGHT.t+NIGHT.len*.6,HOME.t);if(e._a!==a){e._a=a;e.style.opacity=a;e.style.visibility=a>.01?'visible':'hidden'}}
 css(copy,'transform',`translate3d(${snap(-cam.x*view.s*k).toFixed(3)}px,${snap(-cam.y*view.s*k).toFixed(3)}px,0) scale(${(view.s*k).toFixed(4)})`);if(draw.dark!==dark){draw.dark=dark;top.classList.toggle('on-dark',dark)}{const h=clock(x);if(draw.h!==h)$('#clock').textContent=draw.h=h}
 view.k=view.s*k;if(inTalk){const px=X(s.n,tk.px),nr=view.narrow;bubble(said,px,s.y-(nr?640:505),q1,cam,nr?.5:.3,zoom);bubble(mine,x,s.y-500,q2,cam,nr?.3:.7)}else said.style.visibility=mine.style.visibility='hidden';
 dev.style.transform=`translateY(${((1-phone)*120).toFixed(1)}vh) rotate(${mix(7,-2,phone).toFixed(2)}deg)`;dev.style.visibility=phone>.005?'visible':'hidden';
 const gl=s===WEAR?pulse(u,.7,.78,.96,1):0;lens.style.opacity=gl;lens.style.visibility=gl>.01?'visible':'hidden';
}
/* Страница догоняет прокрутку с ограничением скорости: рывок колеса превращается в ровный ход.
   Далёкие прыжки (ссылка в шапке, клавиша End) не проигрываются. */
let shown=null,last=0,tick=0;
const frame=ms=>{requestAnimationFrame(frame);const dt=Math.min(ms-last,50)/1000;last=ms;const y=scrollY,target=clamp(y,0,TOTAL),gone=y>TOTAL+innerHeight;
 document.body.classList.toggle('past',y>TOTAL+innerHeight*.55);
 const d=target-(shown??target),far=Math.abs(d);if(shown===null||calm||gone||far>9000)shown=target;else if(far<.3)shown=target;else shown+=Math.sign(d)*Math.min(far,dt*Math.min(far/.28,900+Math.max(0,far-1500)*1.5));
 /* когда ничего не крутится, хватает и половины кадров на дыхание */
 if(!gone&&(far>=.3||++tick%2||!draw.once)){draw.once=1;draw(shown,ms)}};
const notes=[...document.querySelectorAll('#copy .note')];
measure();addEventListener('resize',()=>{if(stage.clientHeight!==view.h||stage.clientWidth!==view.w)measure()});window.__city={T,TOTAL,ready:bitmaps.ready,draw:(t,ms=0)=>{shown=t;draw(t,ms)}};requestAnimationFrame(frame);
/* Экран загрузки уходит, когда шрифт на месте и первые кадры уже нарисованы */
const nap=ms=>new Promise(r=>setTimeout(r,ms)),paint=()=>new Promise(requestAnimationFrame);
Promise.race([Promise.all([400,600,800].map(w=>document.fonts.load(w+' 40px Golos','Пара слов'))).catch(()=>{}),nap(3000)]).then(async()=>{measure();draw.once=0;for(let i=0;i<2;i++)await paint();await Promise.race([bitmaps.ready(),nap(3000)]);for(let i=0;i<2;i++)await paint();document.body.classList.add('ready')});
})();
