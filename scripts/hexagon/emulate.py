"""Run a QNN context binary on the x86_64 HTP emulator for dumped graph B steps (QAIRT_SDK_ROOT, LIBCXX_DIR; STEPS=i,j,...).
usage: emulate.py <ctx.bin> <dump dir> <tag> <workers> <name=file,...> [stride] [extra flags]"""
import os, subprocess, sys
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
Q = os.environ['QAIRT_SDK_ROOT']
ctx, dump, tag, workers, mapping = sys.argv[1], Path(sys.argv[2]), sys.argv[3], int(sys.argv[4]), sys.argv[5]
stride = int(sys.argv[6]) if len(sys.argv) > 6 else 1
extra = sys.argv[7].split() if len(sys.argv) > 7 else []
pairs = [p.split('=') for p in mapping.split(',')]
steps, first = [], 0
for line in (dump / 'sessions.txt').read_text().split('\n'):
    _, n = line.split(); n = int(n)
    steps += [dump / f'{i:04d}' for i in range(first, first + n, stride)]; first += n
if os.environ.get('STEPS'): steps = [dump / f'{int(i):04d}' for i in os.environ['STEPS'].split(',')]
steps = [s for s in steps if not (s / tag).exists()]
env = dict(os.environ, LD_LIBRARY_PATH=':'.join(filter(None, [os.environ.get('LIBCXX_DIR'), f'{Q}/lib/x86_64-linux-clang'])))
def run(chunk):
    lst = dump / f'{tag}-{chunk[0].name}.txt'
    lst.write_text(''.join(' '.join(f'{n}:={s / f}' for n, f in pairs) + '\n' for s in chunk))
    tmp = dump / f'{tag}-{chunk[0].name}.out'
    subprocess.run([f'{Q}/bin/x86_64-linux-clang/qnn-net-run', '--backend', f'{Q}/lib/x86_64-linux-clang/libQnnHtp.so',
                    '--retrieve_context', ctx, '--input_list', str(lst), '--output_dir', str(tmp)] + extra,
                   env=env, check=True, stdout=subprocess.DEVNULL)
    for i, s in enumerate(chunk): (tmp / f'Result_{i}').rename(s / tag)
chunks = [steps[i::workers] for i in range(workers) if steps[i::workers]]
with ThreadPoolExecutor(len(chunks) or 1) as pool: list(pool.map(run, chunks))
print('done', len(steps))
