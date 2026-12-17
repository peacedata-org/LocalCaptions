from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
from voice_bench import ERRORS, read_result, score, summarize


class AttributionTest(unittest.TestCase):
    def test_names_are_absolute_and_pseudonyms_are_injective(self):
        turns = [(i*1000, (i+1)*1000, s) for i,s in enumerate(('me','me','B','x','y','x','y','B','me'))]
        labels = ('me','B','p','me','p','p','q','-','-')
        caps = [(a,b,label,int(label in ('p','q','-')),'слово') for (a,b,_),label in zip(turns, labels)]
        # p and q cannot both be correct for y: best assignment is x:p, y:q.
        s = dict(key='toy', known=['me','B'], split='tuning', condition='clean', reference='слово '*9)
        r = score(s, turns, caps, {(0,'me'):850, (1,'B'):220, (5,'p'):1200}, [(7200,7800,'p')])
        c = r['counts']; self.assertEqual(c['correct'], 3000)
        self.assertEqual([c[e] for e in ERRORS], [1000]*4)
        self.assertEqual((c['collision_ms'], c['fragment_ms']), (1000, 0))
        self.assertEqual((c['unassigned'],c['single_partial'],c['no_evidence']), (2000,1000,1000))
        self.assertEqual((c['background'],c['identified_segments'],c['tinted_segments']), (6000,7,6))
        self.assertEqual(r['latency'], [850,1200]); self.assertEqual(summarize([r])['p50s'], 1.02)
        self.assertEqual((c['owner_hit'], c['owner_ms'], c['ids'], c['edits']), (1000,3000,3,0))

    def test_slot_purity_and_wall_time_of_corrected_names(self):
        s = dict(key='toy', known=['me'], split='tuning', condition='clean', reference=None)
        with TemporaryDirectory() as tmp, patch('voice_bench.BENCH', Path(tmp)):
            Path(tmp, 'toy.tsv').write_text('0\t300\tme\ta\n300\t1000\tx\tb\n')
            Path(tmp, 'toy.out').write_text(
                'slot\t0\t1000\tp\ncaption\t0\t1000\tp\t1\tab\n'
                'correction\t0\t300\tme\t1000\t4000\n'  # correct while shown
                'correction\t300\t600\tme\t5000\t6500\n'
                'correction\t600\t1000\tme\t4500\t6000\n')
            result = summarize([read_result(s)])
        self.assertEqual((result['purity'], result['tempSec']), (70, 2))
        self.assertEqual(result['S>C'], 0)

    def test_fragment_is_not_a_collision(self):
        s = dict(key='toy', known=['me'], split='tuning', condition='clean', reference=None)
        caps = [(0,700,'p',1,'a'), (700,1000,'q',1,'b')]
        c = score(s, [(0,1000,'x')], caps, {}, [])['counts']
        self.assertEqual((c['collision_ms'], c['fragment_ms']), (0, 300))

    def test_reference_coverage_counts_overlapping_caption_edges_once(self):
        s = dict(key='toy', known=['me'], split='tuning', condition='clean', reference=None)
        caps = [(0,600,'me',0,'a'), (560,1000,'-',1,'b')]
        m = summarize([score(s, [(0,1000,'me')], caps, {}, [])])
        self.assertEqual(m['coverage'], 100)
        self.assertEqual(m['background'], 42.31)

    def test_each_false_name_limit_uses_unrounded_time(self):
        s = dict(key='toy', known=['me','B'], split='tuning', condition='clean', reference=None)
        for stranger, wrong in [(100,100), (101,100), (100,101)]:
            turns = [(0,stranger,'x'), (stranger,stranger+wrong,'B'), (stranger+wrong,100000,'me')]
            m = summarize([score(s, turns, [(0,100000,'me',0,'a')], {}, [])])
            self.assertEqual((m['S>C'], m['C>C']), (0.10, 0.10))
            self.assertEqual(m['nameGate'], 'pass' if stranger == wrong == 100 else 'fail')

    def test_no_caption_is_not_a_correct_negative_or_zero_wer(self):
        s = dict(key='toy', known=['me'], split='held-out', condition='overlap', reference=None)
        m = summarize([score(s, [(0,1000,'x')], [], {}, [])]); self.assertIsNone(m['correct'])
        self.assertIsNone(m['nameGate'])
        self.assertEqual(m['coverage'], 0); self.assertIsNone(m['WER']); self.assertIsNone(m['p50s'])


if __name__ == '__main__':
    unittest.main()
