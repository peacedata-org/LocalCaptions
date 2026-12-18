import unittest
from collections import Counter
from name_targets import lower_bound, score, summary

TURNS = [(0, 4000, 'me'), (4000, 8000, 'guest')]


def run(events, turns=TURNS, known=('me', 'ann')):
    return score(turns, known, events)


class NameTargetsTest(unittest.TestCase):
    def test_correct_name(self):
        c = run([(3000, 'a', 0, 4000, 'me', False)])
        self.assertEqual((c['right_ms'], c['named_ms'], c['covered_ms'], c['contact_ms']), (4000,) * 4)

    def test_stranger_or_other_contact_under_a_name_is_wrong(self):
        for name in ('me', 'ann'):
            c = run([(8000, 'a', 4000, 8000, name, False)])
            self.assertEqual((c['right_ms'], c['named_ms'], c['wrong_captions']), (0, 4000, 1))

    def test_edge_spill_costs_its_time_without_margin(self):
        c = run([(5000, 'a', 0, 4005, 'me', False)])
        self.assertEqual((c['right_ms'], c['named_ms'], c['strict_ms']), (4000, 4005, 0))

    def test_simultaneous_speakers_both_count(self):
        c = run([(4000, 'a', 0, 4000, 'me', False)], [(0, 4000, 'me'), (3000, 4000, 'guest')])
        self.assertEqual((c['right_ms'], c['named_ms']), (4000, 5000))

    def test_corrected_wrong_name_still_fails_whole_caption(self):
        c = run([(1000, 'a', 0, 4000, 'ann', False), (1100, 'a', 0, 4000, 'me', False)])
        self.assertEqual((c['right_ms'], c['named_ms'], c['covered_ms']), (0, 4000, 4000))

    def test_wrong_name_that_vanishes_still_counts(self):
        for end in (4000, 0):
            c = run([(1000, 'a', 0, 4000, 'ann', False), (1100, 'a', 0, end, None, False)])
            self.assertEqual((c['right_ms'], c['named_ms']), (0, 4000))

    def test_withdrawn_correct_name_is_lost_coverage_only(self):
        c = run([(1000, 'a', 0, 4000, 'me', False), (1100, 'a', 0, 4000, 'voice-1', False)])
        self.assertEqual((c['named_ms'], c['covered_ms'], c['contact_ms']), (0, 0, 4000))

    def test_name_over_silence_is_wrong_for_full_length(self):
        c = run([(9500, 'a', 8500, 9500, 'me', False)])
        self.assertEqual((c['right_ms'], c['named_ms']), (0, 1000))

    def test_anonymous_and_manual_labels_earn_nothing(self):
        for label, manual in (('voice-1', False), (None, False), ('me', True)):
            c = run([(1000, 'a', 0, 4000, label, manual)])
            self.assertEqual((c['named_ms'], c['covered_ms'], c['prompt_turns'], c['turns']), (0, 0, 0, 1))

    def test_coverage_counts_each_moment_once(self):
        c = run([(1, 'a', 0, 3000, 'me', False), (2, 'b', 1000, 3000, 'me', False)])
        self.assertEqual(c['covered_ms'], 3000)

    def test_delay_limit_and_short_turns(self):
        turns = [(0, 1499, 'me'), (2000, 3500, 'me')]
        for now, hits in ((7000, 1), (7001, 0)):
            c = run([(now, 'a', 2000, 3500, 'me', False)], turns)
            self.assertEqual((c['turns'], c['prompt_turns']), (1, hits))

    def test_rounding_never_passes(self):
        result = summary([Counter(right_ms=99899, named_ms=100000)])
        self.assertFalse(result['T1']['met'])
        self.assertTrue(summary([Counter(right_ms=999, named_ms=1000)])['T1']['met'])
        self.assertFalse(summary([])['T1']['met'])

    def test_bound_matches_commitment(self):
        self.assertGreaterEqual(lower_bound(3000, 0), .999)
        self.assertLess(lower_bound(2900, 0), .999)
        self.assertGreaterEqual(lower_bound(4750, 1), .999)
        self.assertLess(lower_bound(4700, 1), .999)


if __name__ == '__main__':
    unittest.main()
