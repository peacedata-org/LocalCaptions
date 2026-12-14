"""usage: compare.py <dump dir> <tag> [reference dump dir]: decisions over valid rows vs CPU logits of the reference dump."""
import sys, numpy as np
from pathlib import Path
dump, tag = Path(sys.argv[1]), sys.argv[2]; ref = Path(sys.argv[3]) if len(sys.argv) > 3 else dump
sess, first = {}, 0
for line in (dump / 'sessions.txt').read_text().split('\n'):
    n_, c = line.split(); c = int(c); sess.update({first + i: n_ for i in range(c)}); first += c
t = dict(frames=0, set=0, bits=0, ae=0.0, n=0, err=0, spk=0); per = {}; steps = 0
for i, name in sess.items():
    d = dump / f'{i:04d}'; f = next(iter((d / tag).glob('*.raw')), None) if (d / tag).exists() else None
    if f is None: continue
    steps += 1; L = int((d / 'length').read_text()) * 8
    a = np.load(ref / f'{i:04d}' / 'cpu.npy')[:L]; b = np.fromfile(f, np.float32).reshape(-1, 8)[:L]
    A, B = a > 0, b > 0
    t['frames'] += L; t['set'] += np.all(A == B, 1).sum(); t['bits'] += (A == B).sum(); t['ae'] += np.abs(a - b).sum(); t['n'] += a.size
    t['err'] += (np.maximum(A.sum(1), B.sum(1)) - (A & B).sum(1)).sum(); t['spk'] += A.sum()
    per.setdefault(name, [0, 0]); per[name][0] += L; per[name][1] += np.all(A == B, 1).sum()
print(f"{tag}: steps {steps}, sessions {len(per)}, frames {t['frames']}; active-set {t['set']/t['frames']:.4%}; "
      f"bits {t['bits']/(t['frames']*8):.4%}; rel.DER {t['err']/max(t['spk'],1):.3%}; MAE {t['ae']/t['n']:.4f}")
print(' '.join(f"{k}:{v[1]/v[0]:.2%}" for k, v in sorted(per.items())))
