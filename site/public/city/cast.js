// Герои города. Всё нарисовано «лицом вправо»; остальных героев зеркалит flip().
(() => {
  const P = (fill, d, extra = '') => `<path fill="${fill}" d="${d}"${extra}/>`;
  const S = (stroke, w, d, extra = '') => `<path fill="none" stroke="${stroke}" stroke-width="${w}" stroke-linecap="round" stroke-linejoin="round" d="${d}"${extra}/>`;
  const C = (fill, cx, cy, r) => `<circle fill="${fill}" cx="${cx}" cy="${cy}" r="${r}"/>`;
  const G = (name, pivot, body) => `<g data-joint="${name}" data-pivot="${pivot[0]} ${pivot[1]}">${body}</g>`;
  // Только абсолютные и парные команды (M L C Q), поэтому зеркало — смена знака каждого x.
  const flip = (s) => s
    .replace(/ d="([^"]*)"/g, (_, d) => { let i = 0; return ` d="${d.replace(/-?[\d.]+/g, (n) => (i++ % 2 ? n : String(-n)))}"`; })
    .replace(/ cx="([^"]*)"/g, (_, x) => ` cx="${-x}"`);

  const INK = '#302E2C', CREAM = '#FFEDD0', WHITE = '#FFF9EE', GREY = '#B4A99E', DGREY = '#877B70',
    YEL = '#FFD655', DYEL = '#E2AF28', SKY = '#83B4DA', NAVY = '#2F4A63', GREEN = '#7FA68A', DGREEN = '#35564A',
    TERRA = '#D9785F', HEAR = '#2F6BFF';
  const LIGHT = ['#FFDDBE', '#EDBE94'], MID = ['#D9A07A', '#BF8259'], DARK = ['#A8714F', '#8C5A3C'];

  // Звено конечности: круглые концы (перекрытие на сгибе), r0 у сустава, r1 внизу.
  const limb = (r0, r1, len, fill, shade, belly = 0) => {
    const k = 1.33, m = (r0 + r1) / 2;
    return P(fill, `M${-r0} 0 C${-r0} ${-r0 * k} ${r0} ${-r0 * k} ${r0} 0 C${r0} ${len * .34} ${r1 + 1} ${len * .66} ${r1} ${len} C${r1} ${len + r1 * k} ${-r1} ${len + r1 * k} ${-r1} ${len} C${-r1 - belly} ${len * .62} ${-m - belly} ${len * .3} ${-r0} 0Z`)
      + P(shade, `M${-r0 + 1} 4 C${-m - belly} ${len * .3} ${-r1 - belly} ${len * .62} ${-r1 + .5} ${len - 3} C${-r1 * .35} ${len * .66} ${-r0 * .42} ${len * .34} ${-r0 + 1} 4Z`);
  };

  // Кисть: запястье (0,0), пальцы вниз, большой палец впереди (+x).
  const hand = (s) => P(s[0], 'M-6 -3 C-7 5 -9 10 -7 17 C-6 22 -3 27 1 26 C5 25 6 21 6 17 L5 11 C7 14 8 18 11 17 C14 15 11 8 9 4 C8 1 7 -1 6 -3Z')
    + S(s[1], 1.5, 'M-6 -1 C-7 5 -9 10 -7 17 C-6 22 -3 27 1 26 M-2 15 Q-2 20 0 25 M2 15 Q3 19 3 22 M5 11 Q4 8 3 6');
  // Ладонь лодочкой: пальцы вместе, дугой в сторону -x.
  const handCup = (s) => P(s[0], 'M-6 -3 C-9 5 -13 13 -14 20 C-15 26 -11 29 -8 25 C-6 20 -4 18 -1 18 C-4 25 -2 30 2 27 C7 21 10 12 8 5 C8 1 7 -1 6 -3Z')
    + S(s[1], 1.6, 'M-6 -1 C-9 5 -13 13 -14 20 C-15 26 -11 29 -8 25 M-9 21 Q-5 12 1 9 M-4 24 Q0 17 4 14');
  const handPhone = (s) => P(s[0], 'M-6 -3 C-8 6 -8 14 -3 20 L8 21 C9 14 9 4 6 -3Z')
    + P(INK, 'M-5 13 C-5 10 -3 9 0 9 L31 11 C34 11 35 13 35 15 L34 22 C34 24 32 25 30 25 L-1 23 C-4 23 -5 21 -5 19Z')
    + S(SKY, 2, 'M1 12 L30 14')
    + P(s[0], 'M-2 11 C0 18 3 23 8 24 C13 25 15 21 12 19 C8 18 7 12 4 6Z')
    + S(s[1], 1.4, 'M-4 18 L1 18 M-3 23 L2 23');

  // Голова: (0,0) в основании шеи, профиль вправо, без черт.
  const neck = (s) => P(s[0], 'M-12 8 C-10 -4 -10 -18 -13 -34 L15 -34 C12 -20 12 -6 16 6 C8 12 -4 13 -12 8Z')
    + P(s[1], 'M-11 -28 C-2 -16 8 -13 14 -16 C13 -12 12 -8 12 -6 C2 -6 -7 -13 -11 -22Z');
  const face = (s) => P(s[0], 'M-22 -52 C-22 -74 -6 -85 9 -84 C25 -83 33 -71 32 -58 C31 -53 33 -50 36 -45 C38 -41 36 -39 32 -39 C33 -32 32 -18 20 -15 C7 -12 -8 -19 -15 -29 C-20 -36 -22 -43 -22 -52Z');
  const ear = (s) => P(s[0], 'M-1 -55 C-10 -58 -15 -47 -11 -39 C-9 -33 -3 -28 1 -33 C4 -39 7 -53 -1 -55Z')
    + S(s[1], 2, 'M0 -51 C-7 -53 -9 -44 -5 -40 M-4 -38 Q1 -39 0 -44');

  // ---------- Рита ----------
  const jacket = DGREEN, jShade = '#294438', jLight = '#41685A';
  const jeans = [NAVY, '#263D53'], jeansF = ['#263D53', '#1E3143'];
  const thigh = (c) => limb(19, 13.5, 112, c[0], c[1], 1) + S('#4C6A86', 1.4, 'M11 14 Q11 60 9 108', ' stroke-dasharray="3 5"');
  const shin = (c) => limb(13.5, 10, 106, c[0], c[1])
    + P(c[0], 'M-11 92 C-12 102 -13 110 -13 116 Q0 120 14 115 C12 108 11 100 10 92Z')
    + S(c[1], 2, 'M-11 108 Q0 112 12 107 M-6 8 Q2 13 10 9')
    + S('#4C6A86', 1.4, 'M9 4 Q9 60 8 114', ' stroke-dasharray="3 5"');
  const sneaker = (top, sole, toe) => P(top, 'M-12 -5 C-13 0 -15 6 -13 11 L28 11 C34 8 29 2 20 1 C14 0 11 -4 9 -7 C2 -4 -6 -4 -12 -5Z')
    + P(sole, 'M-13 8 Q6 10 31 7 C33 10 31 14 27 14 L-10 14 C-14 13 -14 11 -13 8Z')
    + P(toe, 'M-13 -2 Q-7 1 -6 9 L-13 9 C-15 6 -14 2 -13 -2Z')
    + S(GREY, 1.6, 'M7 -2 L13 1 M4 0 L11 4 M-6 9 Q3 1 8 -5');
  const upper = (fill, shade) => limb(15, 11.5, 74, fill, shade, 1.5) + S(shade, 2, 'M-6 60 Q1 68 10 63 M-2 70 Q4 74 10 72');
  const fore = (fill, shade, s) => P(s[1], 'M-6 56 L6 56 L6 68 L-6 68Z') + limb(11.5, 9, 56, fill, shade, 1)
    + P(shade, 'M-10 52 Q0 56 10 52 L9 62 Q0 66 -9 62Z') + S(shade, 2, 'M-3 8 Q3 12 10 8');

  const torso =
    P(jeans[0], 'M-21 -6 L23 -6 C25 8 24 20 20 30 C10 36 -10 36 -21 28 C-24 16 -23 4 -21 -6Z')
    // куртка одним куском
    + P(jacket, 'M-7 -163 C-20 -159 -28 -152 -29 -139 C-33 -116 -28 -88 -25 -66 C-24 -40 -31 -8 -32 24 Q-8 31 8 27 L13 -52 L19 26 Q27 26 33 22 C28 -6 25 -36 27 -62 C30 -88 35 -102 32 -122 C30 -140 24 -156 13 -162 Q4 -157 -7 -163Z')
    + P(CREAM, 'M2 -160 Q10 -155 15 -160 C22 -130 17 -90 13 -52 L19 26 Q14 28 8 27 L13 -52 C9 -90 2 -128 2 -160Z')
    + P(jShade, 'M-29 -139 C-33 -116 -28 -88 -25 -66 C-24 -40 -31 -8 -32 24 L-21 27 C-20 -10 -15 -40 -17 -66 C-20 -90 -24 -118 -29 -139Z')
    + P(jLight, 'M-7 -163 L3 -162 C2 -146 6 -130 10 -119 L-1 -127 L-2 -136 L-8 -137 C-10 -148 -10 -156 -7 -163Z')
    + P(jLight, 'M13 -162 C20 -158 25 -148 27 -137 L20 -135 L21 -128 L13 -118 C17 -132 16 -148 13 -162Z')
    + S(jShade, 2, 'M13 -52 L8 27 M-25 9 Q-8 15 8 11 M16 10 Q24 10 31 7 M-26 -62 Q-18 -58 -12 -63')
    + S(GREEN, 1.3, 'M-30 19 Q-10 26 8 22 M-22 -28 L-4 -24', ' stroke-dasharray="3 4" opacity=".7"')
    + C(CREAM, 7, -34, 2.6) + C(CREAM, 5, -6, 2.6)
    // ремень сумки
    + S(YEL, 6, 'M18 -151 C10 -110 -10 -50 -27 -3')
    + S(DYEL, 1.4, 'M18 -149 C10 -108 -10 -48 -27 -5', ' stroke-dasharray="3 5"')
    + P(DYEL, 'M-3 -84 L5 -80 L1 -71 L-7 -75Z');

  const hair = '#D9785F', hairD = '#BC5F4A', hairL = '#E8937A';
  const head =
    neck(LIGHT) + face(LIGHT)
    // каре, прядь заправлена за ухо
    + P(hair, 'M33 -61 C36 -80 20 -93 1 -92 C-24 -92 -36 -74 -35 -54 C-34 -38 -36 -27 -43 -15 C-33 -8 -18 -9 -8 -16 C-13 -24 -16 -32 -15 -40 C-17 -52 -12 -61 -3 -62 C8 -63 19 -67 24 -76 C26 -69 29 -64 33 -61Z')
    + P(hairD, 'M-35 -50 C-34 -38 -36 -27 -43 -15 C-33 -8 -18 -9 -8 -16 C-20 -14 -28 -18 -30 -22 C-28 -32 -30 -44 -35 -50Z')
    + S(hairL, 2.4, 'M-24 -76 Q-6 -90 18 -84 M-30 -62 Q-24 -74 -12 -79 M20 -82 Q14 -68 -3 -66')
    + ear(LIGHT)
    // слуховой аппарат: корпус за ухом, тонкая трубочка и вкладыш
    + P(WHITE, 'M-10 -62 C-20 -62 -23 -48 -19 -37 C-17 -30 -8 -30 -9 -37 C-12 -46 -10 -52 -6 -55 C-3 -59 -6 -62 -10 -62Z')
    + P(HEAR, 'M-10 -60.5 C-18 -60 -21 -48 -17.5 -38 C-16 -33 -10.5 -32 -11 -38 C-14 -47 -12 -53 -8 -56 C-5 -59 -7 -60.5 -10 -60.5Z')
    + S('#9DB9FF', 1.3, 'M-15 -55 Q-18 -49 -16 -42') + C('#1E45B8', -13.5, -36, 1.4)
    + S(HEAR, 1.7, 'M-9 -59 C-3 -63 1 -57 0 -51 C0 -48 0 -46 -1 -45')
    + P(HEAR, 'M-3 -46 C0 -48 3 -45 2 -42 C0 -40 -4 -42 -3 -46Z');

  const bagBody = P(YEL, 'M-22 7 Q0 2 23 7 C27 20 28 35 24 45 Q2 51 -23 46 C-28 33 -26 19 -22 7Z')
    + P(DYEL, 'M-25 34 Q0 42 26 33 C26 38 26 42 24 45 Q2 51 -23 46Z')
    + S(DYEL, 3, 'M-9 6 C-7 -3 5 -3 8 6');
  const bag = bagBody
    + P('#F5C63F', 'M-23 8 Q0 2 24 8 C25 15 25 20 23 24 Q2 33 -22 26 C-24 20 -24 14 -23 8Z')
    + S(DYEL, 1.4, 'M-19 22 Q1 28 20 20', ' stroke-dasharray="3 4"') + P(INK, 'M-3 24 L6 24 L5 33 L-2 33Z') + C(CREAM, 1.5, 28.5, 1.8);
  const bagOpen = P(DYEL, 'M-22 8 C-31 -2 -34 -15 -28 -21 Q-20 -23 -13 -16 C-15 -7 -14 2 -9 8Z')
    + P('#8F6A1C', 'M-22 7 Q0 2 23 7 L22 13 Q0 9 -22 13Z') + bagBody.replace('M-22 7 Q0 2 23 7', 'M-22 11 Q0 7 23 11')
    + C(INK, 1, 28, 2.6);
  const croissant = P('#D89A45', 'M-17 6 C-20 -10 -10 -24 3 -27 C15 -29 24 -22 21 -15 C17 -19 10 -17 9 -11 C9 -3 12 2 8 8Z')
    + P('#EDB865', 'M-12 2 C-14 -10 -6 -20 3 -23 C5 -15 2 -4 3 6Z') + S('#A96F2C', 2, 'M-12 -8 Q-6 -10 -2 -5 M-5 -20 Q2 -18 5 -13 M9 -26 Q13 -22 13 -17');
  const flowers = S(DGREEN, 2.6, 'M-2 12 Q-8 -10 -16 -28 M2 12 Q2 -14 0 -40 M5 12 Q10 -8 16 -26')
    + P(GREEN, 'M-5 -8 C-18 -8 -22 -16 -23 -20 C-13 -21 -7 -16 -5 -8Z M4 -6 C10 -18 18 -17 23 -15 C19 -7 11 -4 4 -6Z')
    + [[-16, -30, TERRA], [0, -42, WHITE], [16, -28, SKY]].map(([x, y, c]) =>
      [[0, -6], [6, -1], [4, 6], [-4, 6], [-6, -1]].map(([a, b]) => C(c, x + a, y + b, 4.6)).join('') + C(YEL, x, y, 4)).join('');
  const lensPath = 'M15 -55 C21 -57 30 -57 34 -54 C35 -47 31 -43 25 -43 C18 -43 15 -48 15 -55Z', frame = lensPath + ' M15 -54 L3 -53 M34 -54 L37 -52';
  // halo — светлый контур, пока очки в руке на тёмном фоне; glow — экран в линзе
  const glasses = `<g data-r="halo">${S('#FFEDD0', 5.5, frame)}</g>` + P('#CFE3EA', lensPath) + `<g data-r="glow">${P('#6BFF97', lensPath)}</g>` + S(INK, 2.4, frame);

  const rita = {
    thighN: thigh(jeans), thighF: thigh(jeansF), shinN: shin(jeans), shinF: shin(jeansF),
    footN: sneaker(WHITE, CREAM, TERRA), footF: sneaker('#E9DFCF', '#D8C9AE', '#B8624E'),
    upperN: upper(jLight, jacket), upperF: upper(jShade, '#20362D'),
    foreN: fore(jLight, jacket, LIGHT), foreF: fore(jShade, '#20362D', LIGHT),
    handN: hand(LIGHT), handF: hand(['#F5CDA9', '#DDAA80']), handPhone: handPhone(['#F5CDA9', '#DDAA80']), handEar: handCup(LIGHT),
    torso, head, bag, bagOpen, croissant, flowers, glasses,
    at: { hip: [0, -238], shoulderN: [-6, -146], shoulderF: [12, -144], hipN: [-7, 0], hipF: [8, 0], neck: [4, -160], bag: [-26, -4] },
    // uF/fF — дальняя рука. handN/handF — какой вариант кисти взять.
    poses: {
      stand: { uN: 5, fN: -12, uF: -8, fF: -14, head: 0, torso: 0 },
      ear: { uN: -92, fN: -148, uF: -4, fF: -20, head: 4, torso: 7, handN: 'handEar' },
      phone: { uN: 6, fN: -14, uF: 3, fF: -137, head: 15, torso: 2, handF: 'handPhone' },
      give: { uN: 8, fN: -12, uF: -47, fF: -71, head: 3, torso: 4 },
      cheer: { uN: 122, fN: 46, uF: -142, fF: -20, head: -8, torso: -3 },
      oops: { uN: -69, fN: -135, uF: -5, fF: -16, head: 10, torso: 3 },
      rail: { uN: 6, fN: -12, uF: -11, fF: -72, head: 0, torso: 3 },
      wave: { uN: -78, fN: -101, uF: -8, fF: -14, head: -4, torso: 0 },
      tap: { uN: 7, fN: -12, uF: -32, fF: -81, head: 9, torso: 7, handF: 'handPhone' },
    },
  };

  // ---------- Остальные (смотрят влево) ----------
  // o: hip — высота таза, sh — плечи над тазом, w — ширина корпуса
  function person(o) {
    const { skin, top, pants, shoe } = o, H = -o.hip, sy = H - 142, ny = H - 156;
    const stance = o.stance ?? 14, leg = (x0, x1, c) => P(c[0], `M${x0 - 17} ${H - 8} C${x0 - 18} ${H + 60} ${x1 - 13} ${H + 110} ${x1 - 11} -13 L${x1 + 12} -13 C${x1 + 14} ${H + 110} ${x0 + 17} ${H + 60} ${x0 + 18} ${H - 8}Z`)
      + P(c[1], `M${x0 - 16} ${H + 4} C${x0 - 17} ${H + 60} ${x1 - 12} ${H + 110} ${x1 - 10} -14 L${x1 - 4} -14 C${x1 - 4} ${H + 110} ${x0 - 7} ${H + 60} ${x0 - 16} ${H + 4}Z`)
      + S(c[1], 2, `M${(x0 + x1) / 2 - 5} ${H / 2 + 2} Q${(x0 + x1) / 2 + 4} ${H / 2 + 7} ${(x0 + x1) / 2 + 10} ${H / 2 + 2}`);
    const boot = (x, c) => `<g transform="translate(${-x} -14)">${flip(sneaker(c[0], c[1], c[2]))}</g>`;
    const lower = o.lower ?? (leg(8, stance + 8, [pants[1], pants[2]]) + leg(-6, -stance, pants));
    const legs = flip(lower) + boot(stance + 8, shoe) + boot(-stance, shoe);
    const arm = (side, sx, fill, shade, s) => {
      const e = [sx, sy + 74], u = 'u' + side, f = 'f' + side;
      const foreSkin = o.shortSleeve ? [s[0], s[1]] : [fill, shade];
      const fsvg = o.shortSleeve ? limb(10, 7, 62, ...foreSkin) : P(s[1], 'M-6 54 L6 54 L6 66 L-6 66Z') + limb(11.5, 9, 54, fill, shade, 1) + P(shade, 'M-10 50 Q0 54 10 50 L9 60 Q0 64 -9 60Z') + S(shade, 2, 'M-3 8 Q3 12 10 8');
      const upperSvg = limb(o.arm ?? 15, 11.5, 74, fill, shade, 1.5) + S(shade, 2, 'M-6 60 Q1 68 10 63');
      const at = (x, y, body) => `<g transform="translate(${x} ${y})">${flip(body)}</g>`;
      return G(u, [-sx, sy], at(-sx, sy, upperSvg) + G(f, [-e[0], e[1]], at(-e[0], e[1], fsvg + `<g transform="translate(0 64)">${hand(s)}</g>`)));
    };
    const T = (body) => `<g transform="translate(0 ${H})">${flip(body)}</g>`;
    const headSvg = G('head', [-4, ny], `<g transform="translate(-4 ${ny})">${flip((o.hairBack ?? '') + neck(skin) + face(skin) + o.hair + (o.noEar ? '' : ear(skin)) + (o.headTop ?? ''))}</g>`);
    const svg = legs + G('torso', [0, H],
      (o.behind ? T(o.behind) : '')
      + arm('F', 14, o.sleeve[1], o.sleeve[2], [skin[1], skin[1]])
      + T(o.torso)
      + headSvg
      + (o.front ? T(o.front) : '')
      + arm('N', -12, o.sleeve[0], o.sleeve[1], skin));
    const joints = { torso: [0, H], head: [-4, ny], uN: [12, sy], fN: [12, sy + 74], uF: [-14, sy], fF: [-14, sy + 74] };
    const base = { torso: 0, head: 0, uN: -4, fN: 10, uF: 5, fF: 10 };
    const poses = {
      rest: { ...base, ...o.rest },
      talk: { ...base, torso: -3, head: -5, uN: 22, fN: 78, uF: 2, fF: 24, ...o.talk },
      give: { ...base, torso: -5, head: 3, uN: 56, fN: 30, ...o.give },
    };
    for (const [k, v] of Object.entries(o.extra ?? {})) poses[k] = { ...base, ...v };
    return { svg, joints, poses };
  }

  // Торс по умолчанию (таз в 0,0, плечи -150): спина слева, грудь справа.
  const body = (fill, shade, hem = 14, w = 0) =>
    P(fill, `M-7 -159 C-22 -156 ${-31 - w} -147 ${-31 - w} -132 C${-33 - w} -100 -25 -74 -25 -54 C-25 -32 ${-29 - w} -12 ${-29 - w} ${hem} Q0 ${hem + 8} ${29 + w} ${hem - 1} C${27 + w} -14 25 -34 26 -56 C28 -78 ${34 + w} -98 ${32 + w} -120 C30 -140 24 -154 13 -159 Q3 -153 -7 -159Z`)
    + P(shade, `M${-31 - w} -132 C${-33 - w} -100 -25 -74 -25 -54 C-25 -32 ${-29 - w} -12 ${-29 - w} ${hem} L${-18 - w} ${hem + 2} C-17 -20 -14 -38 -17 -58 C-20 -82 -26 -108 ${-31 - w} -132Z`);

  const barista = person({
    hip: 240, skin: MID, pants: [INK, '#24221F', '#1B1917'], shoe: ['#6B4A38', '#4A3328', '#4A3328'], shortSleeve: true,
    sleeve: [CREAM, '#E6D2AE', '#CDB78F'],
    torso: body(CREAM, '#E6D2AE', 6, 2)
      + P(DGREEN, 'M-2 -122 L27 -124 C27 -100 27 -78 26 -56 C30 -20 33 30 34 76 Q4 84 -26 76 C-24 34 -24 -10 -25 -54 L-5 -62Z')
      + S(DGREEN, 4, 'M0 -121 L-4 -157 M26 -123 L15 -158')
      + S(INK, 5, 'M-25 -56 Q2 -50 27 -58') + S(INK, 3, 'M-22 -54 Q-30 -38 -28 -24 M-22 -54 Q-18 -40 -20 -30')
      + P('#294438', 'M-12 -24 Q8 -20 24 -26 L25 6 Q8 14 -12 8Z') + S(GREEN, 1.4, 'M-11 -19 Q8 -15 23 -21 M5 -20 L5 8 M-22 70 Q4 77 30 70', ' stroke-dasharray="3 4"')
      + P(CREAM, 'M10 -36 L14 -36 L15 -22 L11 -22Z') + P(INK, 'M16 -34 L20 -34 L20 -22 L17 -22Z')
      + P('#CDB78F', 'M-7 -159 L3 -150 L-6 -143Z M13 -159 L3 -150 L14 -143Z'),
    hair: P('#3A2A22', 'M31 -66 C38 -82 27 -96 10 -93 C-4 -99 -27 -88 -26 -68 C-30 -54 -24 -38 -15 -30 L-12 -50 C-10 -60 -2 -62 6 -61 L8 -70 C18 -70 27 -69 31 -66Z')
      + S('#6B4A38', 2.4, 'M-8 -86 Q10 -92 24 -82 M-18 -76 Q-6 -84 6 -83'),
    headTop: P('#3A2A22', 'M7 -40 C9 -31 17 -26 27 -30 C29 -34 31 -35 33 -36 C34 -26 32 -17 22 -14 C10 -10 -4 -16 -12 -30 C-5 -27 3 -31 7 -40Z'),
    talk: {}, extra: { laugh: { torso: 5, head: -12, uN: 16, fN: 100, uF: 12, fF: 50 }, point: { torso: -4, uN: 82, fN: 12 }, shrug: { head: 8, uN: 24, fN: 70, uF: -20, fF: -60 } },
  });

  const cashier = person({
    hip: 222, skin: LIGHT, pants: [DGREY, '#70665C', '#5C544C'], shoe: [INK, '#1F1D1B', '#1F1D1B'], stance: 10, arm: 16,
    sleeve: [WHITE, '#E4D9C4', '#CDC0A8'], rest: { torso: -4, head: 3 },
    torso: body(WHITE, '#E4D9C4', 12, 4)
      + P(TERRA, 'M-9 -156 C-24 -150 -34 -140 -33 -126 C-35 -90 -28 -68 -29 -48 C-30 -24 -35 -4 -35 14 Q-6 24 34 13 C31 -10 29 -34 30 -56 C33 -78 40 -96 37 -116 C35 -136 28 -152 17 -157 C14 -140 11 -122 9 -108 C2 -124 -6 -142 -9 -156Z')
      + P('#BC5F4A', 'M-33 -126 C-35 -90 -28 -68 -29 -48 C-30 -24 -35 -4 -35 14 L-23 17 C-20 -20 -18 -40 -21 -62 C-24 -90 -28 -110 -33 -126Z')
      + S('#BC5F4A', 2, 'M9 -108 Q11 -50 12 17 M-22 -14 L-2 -11 M18 -12 L29 -14')
      + C(CREAM, 16, -88, 3) + C(CREAM, 17, -62, 3) + C(CREAM, 17, -36, 3) + C(CREAM, 18, -10, 3)
      + P(WHITE, 'M-18 -108 L2 -106 L1 -94 L-19 -96Z') + S(DGREY, 2, 'M-15 -102 L-2 -101')
      + P(YEL, 'M3 -150 Q10 -142 17 -149 L13 -132 L10 -141 L5 -131Z'),
    hair: P(GREY, 'M32 -60 C37 -80 22 -91 4 -91 C-20 -92 -33 -75 -31 -56 C-31 -44 -26 -32 -14 -29 C-18 -40 -16 -55 -6 -60 C8 -62 18 -68 22 -77 C24 -69 28 -63 32 -60Z')
      + C(GREY, -28, -76, 17) + P(DGREY, 'M-43 -72 C-42 -60 -28 -56 -17 -64 C-26 -62 -37 -66 -43 -72Z')
      + S(WHITE, 2, 'M-22 -80 Q-4 -92 18 -83 M-38 -82 Q-32 -90 -20 -89', ' opacity=".8"') + S(TERRA, 4, 'M-37 -66 Q-28 -74 -18 -73'),
    headTop: S(INK, 2, 'M15 -55 C21 -57 30 -57 34 -54 C35 -47 31 -43 25 -43 C18 -43 15 -48 15 -55Z M15 -54 L3 -51') + C(YEL, -5, -33, 3),
    extra: { shrug: { head: 10, torso: -2, uN: 18, fN: 82, uF: -16, fF: -70 }, point: { torso: -6, uN: 76, fN: 14 }, cheer: { head: -8, uN: 30, fN: 125, uF: -20, fF: -125 } },
  });

  const passenger = person({
    hip: 236, skin: LIGHT, pants: ['#6F8298', '#5C6D82', '#4B5A6C'], shoe: [WHITE, CREAM, GREEN], stance: 20,
    sleeve: [GREEN, '#668A73', '#54745F'], rest: { torso: -6, head: 8, uN: 6, fN: 14 },
    behind: P(NAVY, 'M-20 -150 C-52 -156 -68 -118 -66 -84 C-66 -56 -56 -44 -36 -44 L-20 -54Z') + P('#263D53', 'M-66 -92 C-66 -56 -56 -44 -36 -44 L-24 -50 C-48 -52 -56 -70 -66 -92Z')
      + S(SKY, 2, 'M-58 -86 Q-48 -92 -34 -88', ' stroke-dasharray="3 4"') + S(YEL, 3, 'M-64 -100 L-68 -86'),
    torso: body(GREEN, '#668A73', 16, 3)
      + P('#668A73', 'M-22 -154 C-30 -146 -20 -134 -4 -138 L-6 -156Z M-22 -30 Q4 -38 24 -28 L27 0 Q2 6 -25 2Z')
      + P(GREEN, 'M-18 -28 Q4 -34 21 -26 L23 -4 Q2 1 -21 -2Z') + P('#54745F', 'M-29 8 Q0 18 29 7 L29 16 Q0 25 -29 16Z')
      + S(NAVY, 6, 'M-10 -155 C0 -130 -2 -96 -28 -74') + S(CREAM, 2, 'M9 -138 Q12 -122 10 -104 M17 -138 Q21 -122 20 -108'),
    front: S(INK, 5, 'M-13 -160 C-12 -130 18 -128 20 -152') + P(INK, 'M15 -155 C25 -160 31 -149 26 -140 C20 -134 12 -143 15 -155Z M-17 -163 C-8 -166 -5 -154 -10 -147 C-18 -144 -22 -156 -17 -163Z') + C(YEL, 22, -148, 3.5),
    hair: P(INK, 'M33 -62 C44 -70 39 -84 27 -84 C27 -95 9 -99 0 -91 C-17 -96 -32 -80 -28 -66 C-33 -52 -27 -36 -15 -30 L-12 -50 C-9 -61 0 -62 6 -60 C10 -68 22 -73 33 -62Z')
      + S('#5C544C', 2.4, 'M-12 -84 Q4 -92 20 -85 M-20 -70 Q-12 -79 0 -80'),
    talk: { torso: -3, head: -2, uN: 34, fN: 70 }, extra: { shrug: { head: 14, uN: 20, fN: 75, uF: -14, fF: -66 }, laugh: { torso: 4, head: -10, uN: -10, fN: 36 }, cheer: { head: -10, uN: -122, fN: -46, uF: 144, fF: 18 }, point: { uN: 84, fN: 8 } },
  });

  const lenaHair = '#2A211E';
  const lena = person({
    hip: 236, skin: DARK, pants: [CREAM, '#E2CDA6', '#C9B288'], shoe: [TERRA, '#BC5F4A', '#BC5F4A'], stance: 8, arm: 13.5,
    sleeve: [SKY, '#6B9CC3', '#5786AD'], rest: { head: -3 },
    hairBack: P(lenaHair, 'M10 -90 C-22 -98 -40 -74 -37 -48 C-35 -26 -54 -6 -46 20 C-42 36 -50 48 -40 62 C-24 60 -10 50 -8 36 C0 20 -12 6 -8 -12 L2 -40Z'),
    torso: body(SKY, '#6B9CC3', 4, -3)
      + P(WHITE, 'M-7 -159 L3 -151 L-5 -138 L-13 -154Z M13 -159 L3 -151 L12 -138 L19 -153Z') + P(DARK[0], 'M-3 -156 L3 -151 L9 -156 L5 -138Z')
      + S('#5786AD', 2, 'M4 -138 Q11 -80 8 -4 M-22 -56 Q-12 -50 -2 -57 M14 -54 Q20 -50 26 -55')
      + C(WHITE, 10, -110, 2) + C(WHITE, 12, -84, 2) + C(WHITE, 11, -58, 2) + C(WHITE, 10, -32, 2)
      + P('#8C5A3C', 'M-25 -4 Q0 4 27 -5 L28 7 Q0 16 -26 8Z') + P(YEL, 'M6 -2 L16 -3 L16 9 L6 10Z'),
    hair: P(lenaHair, 'M33 -61 C36 -80 22 -94 3 -93 C-22 -94 -36 -76 -34 -54 C-33 -36 -30 -18 -40 -4 C-26 2 -14 -10 -13 -26 C-18 -40 -14 -58 -3 -62 C10 -63 20 -68 25 -77 C27 -69 29 -64 33 -61Z')
      + S('#5A463C', 2.4, 'M-22 -78 Q-4 -91 18 -84 M-30 -56 Q-28 -70 -16 -79 M-28 -28 Q-26 -18 -32 -8'),
    headTop: S(YEL, 2.4, 'M-6 -33 C-12 -28 -10 -20 -5 -21 C0 -22 0 -30 -6 -33Z'),
    talk: { uN: 30, fN: 95, head: -7 }, extra: { laugh: { torso: 4, head: -12, uN: 12, fN: 112, uF: 14, fF: 40 }, cheer: { head: -8, uN: -122, fN: -46, uF: 142, fF: 20 }, point: { uN: 86, fN: 6 }, shrug: { head: 9, uN: 22, fN: 78, uF: -18, fF: -66 } },
  });

  const dima = person({
    hip: 242, skin: LIGHT, pants: [DGREEN, '#294438', '#20362D'], shoe: ['#8C5A3C', '#6B4A38', '#6B4A38'], stance: 17, arm: 16.5,
    sleeve: [YEL, DYEL, '#C7951B'],
    torso: body(YEL, DYEL, 8, 4)
      + P(DYEL, 'M-32 -2 Q0 8 33 -3 L33 11 Q0 21 -33 11Z') + P(WHITE, 'M-8 -160 Q3 -148 14 -160 L11 -163 Q3 -155 -5 -163Z')
      + S(DYEL, 5, 'M-11 -159 Q3 -141 17 -158') + S('#C7951B', 1.6, 'M-22 2 L-21 13 M-11 5 L-11 16 M1 6 L1 17 M13 5 L14 16 M24 3 L25 13 M8 -56 Q18 -48 28 -55 M-14 -40 Q-6 -36 0 -40'),
    hair: P('#F0CC78', 'M31 -63 C42 -72 36 -90 20 -88 C14 -100 -14 -98 -20 -86 C-34 -82 -34 -64 -28 -56 C-31 -44 -24 -34 -15 -31 L-11 -50 C-8 -60 0 -61 6 -59 C8 -67 14 -71 18 -72 C20 -66 26 -63 31 -63Z')
      + S('#C9A050', 2.4, 'M-16 -82 Q0 -92 18 -86 M-24 -66 Q-18 -78 -6 -80 M14 -80 Q24 -82 29 -73'),
    talk: { torso: 2, uN: 40, fN: 62 }, extra: { laugh: { torso: 7, head: -13, uN: 10, fN: 104, uF: 18, fF: 36 }, cheer: { head: -6, uN: -118, fN: -50, uF: 138, fF: 26 }, point: { torso: -5, uN: 88, fN: 4 }, shrug: { head: 10, uN: 28, fN: 68, uF: -24, fF: -58 } },
  });

  window.CAST = { rita, barista, cashier, passenger, lena, dima };
})();
