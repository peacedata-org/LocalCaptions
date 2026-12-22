/* Заявка на бету: отправка без перезагрузки страницы */
(()=>{const f=document.querySelector('.beta'),say=f.querySelector('.say'),b=f.querySelector('.btn'),box='paraslov@dorblustudio.ru';
f.addEventListener('submit',async e=>{e.preventDefault();b.disabled=true;say.textContent='Отправляем…';
let ok=false,code=0,err='';try{const r=await fetch(f.action,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(Object.fromEntries(new FormData(f)))});ok=r.ok;code=r.status;if(!ok)err=(await r.json()).error}catch{}
b.disabled=false;if(ok){f.classList.add('sent');say.textContent='Заявка у нас. Ответим в Телеграме или на почту.'}else say.textContent=err==='telegram'?'Проверьте Телеграм: нужен ник вроде @username или номер телефона.':code===400?'Проверьте почту: похоже, в ней опечатка.':code===429?'Слишком много заявок подряд. Попробуйте через час.':'Не отправилось. Напишите нам на '+box})})();
