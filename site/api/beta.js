// Заявка на бету для Even G2: форма на сайте → письмо на paraslov@dorblustudio.ru.
import nodemailer from 'nodemailer';

const BOX = 'paraslov@dorblustudio.ru', HOUR = 3600e3, seen = new Map();
const mail = nodemailer.createTransport({
  host: 'mail.peacedata.company', port: 465, secure: true,
  auth: { user: BOX, pass: process.env.PARASLOV_SMTP_PASSWORD },
  connectionTimeout: 8000, greetingTimeout: 8000, socketTimeout: 10000,
});

// Счётчик живёт, пока жив экземпляр функции: от случайного флуда хватает, хранить адреса не нужно.
function tooOften(ip) {
  const now = Date.now(), hits = (seen.get(ip) || []).filter((t) => now - t < HOUR);
  if (seen.size > 5000) seen.clear();
  seen.set(ip, [...hits, now]);
  return hits.length >= 5;
}

export default async function handler(req, res) {
  res.setHeader('Cache-Control', 'no-store');
  if (req.method !== 'POST') return res.setHeader('Allow', 'POST').status(405).json({ error: 'method' });
  const email = String(req.body?.email ?? '').trim();
  const telegram = String(req.body?.telegram ?? '').trim().replace(/^(https?:\/\/)?(www\.)?t(elegram)?\.me\//i, '').replace(/^@/, '').replace(/\/$/, '');
  const phone = telegram.replace(/[\s()-]/g, '');
  const name = String(req.body?.name ?? '').replace(/\s+/g, ' ').trim().slice(0, 80);
  if (req.body?.site) return res.status(200).json({ ok: true }); // ловушка для ботов
  if (email.length > 200 || !/^[^\s@<>,;:"]+@[^\s@<>,;:"]+\.[^\s@<>,;:"]{2,}$/.test(email)) return res.status(400).json({ error: 'email' });
  const nick = /^[a-z][a-z0-9_]{3,31}$/i.test(telegram);
  if (!nick && !/^\+?\d{10,15}$/.test(phone)) return res.status(400).json({ error: 'telegram' });
  if (tooOften(String(req.headers['x-real-ip'] ?? ''))) return res.status(429).json({ error: 'often' });
  try {
    await mail.sendMail({
      from: { name: 'Сайт «Пара слов»', address: BOX }, to: BOX, replyTo: email,
      subject: 'Заявка на бету для Even G2',
      text: `Почта аккаунта Even Realities: ${email}\nТелеграм: ${nick ? `@${telegram} (https://t.me/${telegram})` : phone}\nИмя: ${name || 'не указано'}\n\nЗаявка с сайта paraslov.dorblustudio.ru. Ответ на это письмо уйдёт заявителю на почту.`,
    });
    return res.status(200).json({ ok: true });
  } catch (e) {
    console.error('beta mail failed', e.code, e.responseCode);
    return res.status(502).json({ error: 'mail' });
  }
}
