import unittest
from contextlib import redirect_stdout
from io import StringIO

from g2_metrics import bridge, mapping, role_scores, runs
from g2_real_eval import align, guest_boundaries, turn_score


class G2EvaluationTest(unittest.TestCase):
    def test_review_uses_emitted_majority_fixed_owner_and_counts_missing_turns(self):
        rows = [dict(a=i*5, b=i*5+5, speaker=k) for i, k in enumerate([0, 1, 2, 1, 3])]
        cards = [(0, 5, 'x'), (5, 6, 0), (6, 8, 'x'), (10, 15, 'x'), (20, 25, 'y')]
        self.assertEqual(turn_score(rows, cards, 25),
                         '25.0% (1/4) owner 0/1 guests 1/3 guest IDs shown/ref 1/2')

    def test_generic_guest_is_not_strict_credit_or_owner_credit(self):
        ref = [0] * 10 + [1] * 10
        scores = role_scores(ref, [True] * 20, [(0, 5, 0), (5, 15, "-")])
        self.assertEqual(scores["strict"], 25)
        self.assertEqual(scores["overall"], 50)
        self.assertEqual(scores["mixed"], 1)

    def test_boundary_drift_is_not_word_loss(self):
        rows = [dict(a=i, b=i+1, speaker=k, text=w)
                for i, (k, w) in enumerate([(0, 'да'), (1, 'нет'), (3, 'там'), (2, 'тут')])]
        self.assertEqual(guest_boundaries(rows, [(1, 'да'), (1.5, 'нет')]), (1, 2, 0))
        self.assertEqual(guest_boundaries(rows, [(1.5, 'нет')]), (1, 1, 1))
        rows[0]['b'] = .5
        self.assertEqual(guest_boundaries(rows, []), (0, 0, 0))

    def test_fragmentation_not_credited_as_identity(self):
        ref = [0, 0, 0, 1, 1, 2, 2]
        hyp = ["a", "a", "b", "c", "-", "d", None]
        self.assertEqual(mapping(ref, hyp), {"a": 0, "c": 1, "d": 2})

    def test_explicit_owner_cannot_be_permuted(self):
        self.assertEqual(mapping([0, 0, 1, 2], [1, 1, 0, 2], True)[0], 0)

    def test_bridge_only_short_same_id_gaps(self):
        seq = [0, None, 0, None, 1, None, None, 1]
        self.assertEqual(list(runs(bridge(seq, 1))), [(0, 3, 0), (4, 5, 1), (7, 8, 1)])

    def test_chunk_timing_uses_words_not_overrun(self):
        rows = [dict(text="один два", end=20), dict(text="три четыре", end=50)]
        utterances = [dict(start=300, end=304, text="один два три четыре")]
        with redirect_stdout(StringIO()):
            self.assertEqual(align(rows, utterances, 300, 304), [6000, 6040, 6080])
            with self.assertRaises(ValueError):
                align(rows, [], 300, 304)
