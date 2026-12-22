/* Неподвижные слои сцен → картинки, только в Firefox: он перерисовывает большие SVG на лету и дёргает
   прокрутку, а готовый canvas просто двигает. Chrome с живым SVG справляется, а подготовка картинок
   только добавляла бы ему рывки. Пока картинки нет на месте живой SVG;
   если шрифт прочитать не вышло (бывает через file://), он там и остаётся. */
window.RASTER=nodes=>{
if(!CSS.supports('-moz-orient','inline'))return{size(){},see(){},ready:()=>Promise.resolve()};
const MAX=12e6,PAD=24;
const frame=()=>new Promise(requestAnimationFrame),xml=new XMLSerializer();
let font,u=1,r=0,d=1,want=0,timer,busy=false,off=false,cam=0,vw=0,waiting=[];
const list=nodes.map(e=>({e,svg:e.firstChild,a:+e.dataset.x,b:+e.dataset.x+ +e.dataset.w}));
/* картинка из SVG не видит шрифты страницы, поэтому кладём Golos внутрь неё */
const face=async(name,range)=>{const res=await fetch(`assets/golos-${name}.woff2`);if(!res.ok)throw 0;const file=new FileReader(),blob=await res.blob();await new Promise(ok=>{file.onload=ok;file.readAsDataURL(blob)});return`@font-face{font-family:Golos;src:url(${file.result}) format("woff2");font-weight:400 900;unicode-range:${range}}`};
const fonts=()=>font??=Promise.all([face('cyrillic','U+0400-045F,U+2116'),face('latin','U+0000-00FF,U+2000-206F,U+20AC')]).then(f=>`<style>${f.join('')}</style>`);
const fit=n=>{const c=n.canvas;if(!c)return;const[x,y,w,h]=n.at;Object.assign(c.style,{left:x*u+'px',top:y*u+'px',width:w*u+'px',height:h*u+'px'})};

/* По одной картинке за раз, в отдельных кадрах, чтобы подготовка не тормозила прокрутку.
   Резать на куски нельзя: Chrome разбирает весь SVG заново на каждый. */
async function bake(n){const style=await fonts(),to=r;
 if(!n.box){const was=n.e.style.display;n.e.style.display='block';const b=n.svg.getBBox();n.e.style.display=was;
  const x=Math.floor(b.x)-PAD,y=Math.floor(b.y)-PAD;n.box=[x,y,Math.ceil(b.x+b.width)+PAD-x,Math.ceil(b.y+b.height)+PAD-y];
  n.html=n.svg.innerHTML;n.body=[...n.svg.childNodes].map(c=>xml.serializeToString(c)).join('');if(n.body.includes('<text'))n.body=style+n.body;
  /* на clipPath ссылаются соседние живые слои */
  n.defs=[...n.svg.querySelectorAll('clipPath')].map(c=>xml.serializeToString(c)).join('')}
 /* края — на целых пикселях экрана: картинку на полпикселя Firefox округляет то туда, то сюда, и слой дрожит */
 const at=n.box.map((v,i)=>i<2?Math.floor(v*d)/d:Math.ceil(v*d/2+1)*2/d),[x,y,w,h]=at,k=Math.min(to,Math.sqrt(MAX/(w*h)),8192/w,8192/h),W=Math.round(w*k),H=Math.round(h*k),c=document.createElement('canvas');c.width=W;c.height=H;const g=c.getContext('2d');if(!g)throw 0;
 const img=new Image(),url=URL.createObjectURL(new Blob([`<svg xmlns="http://www.w3.org/2000/svg" width="${W}" height="${H}" viewBox="${x} ${y} ${w} ${h}" preserveAspectRatio="none">${n.body}</svg>`],{type:'image/svg+xml'}));
 try{img.src=url;await img.decode();await frame();g.drawImage(img,0,0)}finally{URL.revokeObjectURL(url)}
 await frame();
 /* подмена в одной задаче: ни пустого кадра, ни двойного рисунка */
 n.canvas?.remove();n.canvas=c;n.at=at;n.want=to;fit(n);n.e.appendChild(c);n.svg.innerHTML=n.defs}
const free=n=>{n.svg.innerHTML=n.html;n.canvas.width=0;n.canvas.remove();n.canvas=null};

/* Сначала то, что в кадре, потом соседи; далёкое выбрасываем, чтобы не копить память */
function pump(){if(busy||off||!r||!vw)return;let next,best=Infinity;
 for(const n of list){if(n.canvas&&(n.b<cam-2200||n.a>cam+vw+2800))free(n);
  if(n.b<cam-900||n.a>cam+vw+1500||n.canvas&&n.want===r)continue;const d=Math.max(0,n.a-cam-vw,cam-n.b)+(n.canvas?1e5:0);if(d<best){best=d;next=n}}
 if(!next){waiting.splice(0).forEach(ok=>ok());return}
 busy=true;bake(next).then(()=>{busy=false;pump()},()=>{off=true;waiting.splice(0).forEach(ok=>ok())})}

return{
 /* В единице рисунка: scale — CSS-пикселей слоя, density — пикселей картинки, dots — пикселей экрана. Поворот экрана: старые растягиваем сразу, новые рисуем, когда размер устоялся */
 size(scale,density,dots){u=scale;d=dots;list.forEach(fit);if(density===want)return;want=density;clearTimeout(timer);const set=()=>{r=want;pump()};r?timer=setTimeout(set,300):set()},
 see(x,width){cam=x;vw=width;pump()},
 ready:()=>new Promise(ok=>{if(off)return ok();waiting.push(ok);pump()})}};
