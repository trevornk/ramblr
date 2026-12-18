import random
import struct
import unittest
from collections import Counter

from corpus import load_sources, plan_order, add_noise


class CorpusTests(unittest.TestCase):
    def test_pinned_alignment_and_recipe(self):
        clips, _ = load_sources()
        self.assertEqual(Counter(c["cohort"] for c in clips), {"routine": 108, "stress": 15})
        stress = {c["id"]: c for c in clips if c["cohort"] == "stress"}
        self.assertIsNone(stress["silence"]["spoken"])
        self.assertEqual(stress["noise"]["spoken"], "Turn the light off in the office")
        self.assertEqual(stress["noise"]["audio"], "speech-plus-seeded-noise")
        self.assertEqual(stress["uncertainty"]["audio"], "short-speech")
        self.assertIn("May 12 no sorry May 14", stress["long-pause"]["spoken"])

    def test_seeded_order_is_balanced_in_each_cohort(self):
        clips, _ = load_sources()
        order = plan_order(clips)
        self.assertEqual(order, plan_order(list(reversed(clips))))
        self.assertEqual([arm for _, arm in order], list("AB" * 61 + "A"))
        cohorts = {c["id"]: c["cohort"] for c in clips}
        self.assertEqual(Counter((cohorts[id], arm) for id, arm in order), {
            ("routine", "A"): 54, ("routine", "B"): 54,
            ("stress", "A"): 8, ("stress", "B"): 7,
        })

    def test_seeded_noise_is_a_bounded_overlay(self):
        pcm = struct.pack("<100h", *([0, 32767, -32768, 300, -400] * 20))
        first = add_noise(pcm, 434)
        self.assertEqual(first, add_noise(pcm, 434))
        self.assertNotEqual(first, add_noise(pcm, 435))
        self.assertEqual(len(first), len(pcm))
        rng = random.Random(434)
        expected = [max(-32768, min(32767, sample + rng.randint(-700, 700)))
                    for sample in struct.unpack("<100h", pcm)]
        self.assertEqual(struct.unpack("<100h", first), tuple(expected))
