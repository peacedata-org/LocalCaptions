# Сайт «Пары слов»

https://paraslov.dorblustudio.ru — статическая страница без сборки плюс одна функция Vercel.

- `public/index.html` — тексты, разметка для поисковиков, вопросы. Ответы в JSON-LD должны дословно совпадать с видимыми.
- `public/city/` — мультфильм: `day.js` и `night.js` — рисунок сцен, `cast.js` — персонажи и позы, `engine.js` — прокрутка, монтаж и камера.
- `api/beta.js` — заявка на бету для Even G2 → письмо на paraslov@dorblustudio.ru. Нужна переменная `PARASLOV_SMTP_PASSWORD` в проекте Vercel `paraslov`.

Посмотреть: открыть `public/index.html` в браузере. Выложить: `npm ci && vercel deploy --prod` из этой папки.

Кнопка «Скачать» ведёт на `releases/latest/download/paraslov.apk`, поэтому в каждом релизе должен быть файл с таким именем.

Шрифт Golos Text — SIL Open Font License 1.1.
