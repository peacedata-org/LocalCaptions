import itertools
import unittest
from importlib.util import find_spec

from asr_eval import edits, normalize


@unittest.skipUnless(find_spec('numpy'), 'optional G2 probe dependency')
class ProbeTest(unittest.TestCase):
    def test_alignment(self):
        from g2_asr_probe import alignment

        samples = [list(seq) for n in range(4) for seq in itertools.product('ab', repeat=n)]
        for a, b in itertools.product(samples, repeat=2):
            ops = list(reversed(list(alignment(a, b))))
            self.assertEqual(edits(a, b), sum(op != 'M' for _, _, op in ops))
            self.assertEqual(list(range(len(a))), [i for i, _, op in ops if op != 'I'])
            self.assertEqual(list(range(len(b))), [j for _, j, op in ops if op != 'D'])

    def test_number_sensitivity(self):
        from g2_asr_probe import number

        for token in ('007', '1000', '2а'):
            self.assertEqual(number(token), [token])
        self.assertEqual(number('0'), ['ноль'])
        self.assertEqual(number('316'), normalize('триста шестнадцать'))
        self.assertEqual(number('42'), normalize('сорок два'))
        self.assertEqual(normalize('Ёж'), normalize('еж'))
