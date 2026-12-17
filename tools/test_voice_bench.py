import unittest
from voice_bench import ERRORS, score, summarize


class AttributionTest(unittest.TestCase):
    def test_names_are_absolute_and_pseudonyms_are_injective(self):
        turns = [(i*1000, (i+1)*1000, s) for i,s in enumerate(('me','me','B','x','y','x','y','B','me'))]
        labels = ('me','B','p','me','p','p','q','-','-')
        caps = [(a,b,label,'слово') for (a,b,_),label in zip(turns, labels)]
        # p and q cannot both be correct for y: best assignment is x:p, y:q.
        s = dict(key='toy', known=['me','B'], split='tuning', condition='clean', reference='слово '*9)
        r = score(s, turns, caps, {(0,'me'):850, (1,'B'):220, (5,'p'):1200}, [(7200,7800,'p')])
        c = r['counts']; self.assertEqual(c['correct'], 3000)
        self.assertEqual([c[e] for e in ERRORS], [1000]*4)
        self.assertEqual((c['uncoloured'],c['single_track_abstention'],c['no_evidence']), (2000,1000,1000))
        self.assertEqual(r['latency'], [850,1200]); self.assertEqual(summarize([r])['p50s'], 1.02)
        self.assertEqual((c['owner_hit'], c['owner_ms'], c['ids'], c['edits']), (1000,3000,3,0))

    def test_no_caption_is_not_a_correct_negative_or_zero_wer(self):
        s = dict(key='toy', known=['me'], split='held-out', condition='overlap', reference=None)
        m = summarize([score(s, [(0,1000,'x')], [], {}, [])]); self.assertIsNone(m['correct'])
        self.assertEqual(m['coverage'], 0); self.assertIsNone(m['WER']); self.assertIsNone(m['p50s'])


if __name__ == '__main__':
    unittest.main()
