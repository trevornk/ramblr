import json
import tempfile
import unittest
from pathlib import Path

from corpus import sha
from score import (
    ARCHIVE_SHA, MODEL_ID, MODEL_MEMBERS, blind_packet, load_capture, nearest_rank,
    paired_binary, paired_bootstrap, summarize, stress_replay, wilson,
)


class CaptureTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.clips = {
            "r434-001": {"id": "r434-001", "cohort": "routine", "reference": ["Hello world."],
                         "spoken": "Hello world", "samples": 16, "audio": "speech"},
            "silence": {"id": "silence", "cohort": "stress", "reference": [], "spoken": None,
                        "samples": 16, "audio": "digital-silence"},
        }
        self.plan = [(id, sha(id.encode()), first) for id, first in zip(self.clips, "AB")]
        self.plan_sha = sha(b"plan")
        base = {"schemaVersion": 1, "runId": "run-123", "pipeline": "raw", "cleanup": False, "editor": False}
        self.meta = dict(base, status="complete", planSha256=self.plan_sha, pinnedArchiveSha256=ARCHIVE_SHA,
                         modelId=MODEL_ID, modelFileSha256=MODEL_MEMBERS, plannedClips=2, plannedAttempts=4, pcmFormat="s16le_mono",
                         sampleRateHz=16000, offlineAtEnd=True, availableProcessors=8,
                         activeNetwork=False, offlineAtStart=True, lastNetworkCheck="after", offlinePairsChecked=2,
                         arms={"A": {"threads": 4, "threadSource": "hardware_default"},
                               "B": {"threads": 2, "threadSource": "configured"}})
        self.rows = []
        for i, (id, digest, first) in enumerate(self.plan, 1):
            for j, arm in enumerate(first + ("B" if first == "A" else "A"), 1):
                text = "Hello world." if i == 1 else ""
                self.rows.append(dict(
                    base, attemptOrdinal=len(self.rows) + 1, clipOrdinal=i, pairPosition=j,
                    arm=arm, clipId=id, pcmSha256=digest, sampleCount=16, threads=self.meta["arms"][arm]["threads"],
                    inputAllZero=i == 2, text=text, status="nonempty" if text else "silence",
                    decodeNs=800, startToResultNs=1000, error=None, errorStage=None,
                ))

    def load(self):
        (self.root / "metadata.json").write_text(json.dumps(self.meta))
        (self.root / "results.jsonl").write_text("".join(json.dumps(row) + "\n" for row in self.rows))
        return load_capture(self.root, self.clips, self.plan, self.plan_sha)[1]

    def test_complete_coverage_and_exact_plan_order(self):
        self.assertEqual(len(self.load()), 4)
        self.rows[0], self.rows[1] = self.rows[1], self.rows[0]
        with self.assertRaisesRegex(ValueError, "attempt 1"):
            self.load()

    def test_missing_duplicate_stale_and_bad_digest(self):
        original = [row.copy() for row in self.rows]
        for changed in (original[:-1], original + [original[0]], [original[0]] * 4):
            with self.subTest(size=len(changed)), self.assertRaises(ValueError):
                self.rows = changed
                self.load()
        self.rows = original.copy()
        for key, value in [("runId", "other run"), ("pcmSha256", "a" * 64), ("editor", True),
                           ("editSeconds", 0), ("threads", 2)]:
            with self.subTest(field=key), self.assertRaises(ValueError):
                self.rows[0] = dict(original[0], **{key: value})
                self.load()
            self.rows[0] = original[0].copy()
        self.meta["planSha256"] = "stale"
        with self.assertRaisesRegex(ValueError, "planSha256"):
            self.load()

    def test_failed_latency_is_null_and_silence_is_observed(self):
        self.meta["status"] = "failed"
        self.rows[1].update(status="failed", text=None, errorStage="getResult", startToResultNs=None,
                            error={"message": "JNI", "stage": "getResult", "type": "IllegalStateException"})
        rows = self.load()
        report = summarize(self.clips, rows)
        self.assertIsNone(rows[1]["file_result_ns"])
        self.assertIsNone(rows[1]["send_ready_file_ns"])
        self.assertIsNone(rows[1]["decode_ns"])
        self.assertEqual(rows[1]["observed_decode_ns"], 800)
        self.assertEqual(report["routine"]["arms"]["B"]["edit_free"]["passes"], 0)
        self.assertEqual(report["routine"]["paired_file_result_ns"]["pairs"], 0)
        self.assertEqual(report["routine"]["paired_send_ready_file_ns"]["pairs"], 0)
        self.assertEqual(report["routine"]["paired_edit_free"]["A_only"], 1)
        self.assertEqual(report["stress"]["arms"]["A"]["status_counts"]["silence"], 1)
        self.assertEqual(rows[2]["file_result_ns"], 1000)
        self.assertIsNone(rows[2]["send_ready_file_ns"])
        self.assertEqual(report["stress"]["paired_file_result_ns"]["pairs"], 1)
        self.assertEqual(report["stress"]["paired_send_ready_file_ns"]["pairs"], 0)
        replay = stress_replay(self.clips, rows)
        self.assertEqual(len(replay["observations"]), 2)
        self.assertEqual(replay["observations"][0]["final"], "")
        self.assertIsNone(replay["observations"][0]["editSeconds"])

    def test_send_ready_timing_requires_exact_reference_match_in_each_arm(self):
        self.rows[1]["startToResultNs"] = 1150
        rows = self.load()
        self.assertEqual(rows[1]["send_ready_file_ns"], 1150)
        self.assertNotIn("send_ready_file_estimate_ns", rows[1])
        routine = summarize(self.clips, rows)["routine"]
        paired = routine["paired_send_ready_file_ns"]
        self.assertEqual((paired["pairs"], paired["excluded_pairs"]), (1, 0))
        self.assertEqual(paired["B_minus_A"], 150)
        self.assertEqual(paired["ci95"], [150, 150])
        self.assertEqual(paired["B"], {"n": 1, "p50": 1150, "p95": 1150})

        self.rows[1]["text"] = "Hello world"
        rows = self.load()
        self.assertIsNone(rows[1]["send_ready_file_ns"])
        routine = summarize(self.clips, rows)["routine"]
        self.assertEqual(routine["arms"]["A"]["send_ready_file_ns"], {"n": 1, "p50": 1000, "p95": 1000})
        self.assertEqual(routine["arms"]["B"]["send_ready_file_ns"], {"n": 0, "p50": None, "p95": None})
        self.assertEqual(routine["arms"]["B"]["file_result_ns"], {"n": 1, "p50": 1150, "p95": 1150})
        self.assertNotIn("send_ready_file_estimate_ns", routine["arms"]["B"])
        self.assertNotIn("paired_send_ready_file_estimate_ns", routine)
        self.assertEqual(routine["paired_file_result_ns"]["pairs"], 1)
        paired = routine["paired_send_ready_file_ns"]
        self.assertEqual((paired["pairs"], paired["excluded_pairs"]), (0, 1))
        self.assertIsNone(paired["B_minus_A"])
        self.assertIsNone(paired["ci95"])

    def test_blind_tokens_are_independent_and_key_round_trips(self):
        rows = self.load()
        packet, key = blind_packet(self.clips, rows)
        self.assertEqual(len(packet["items"]), 2)
        self.assertEqual(len({item["token"] for item in packet["items"]}), 2)
        for item in packet["items"]:
            self.assertEqual(set(item), {"token", "reference", "spoken", "candidate"})
            entry = key["items"][item["token"]]
            self.assertIn(entry["arm"], "AB")
            self.assertEqual(entry["clip_id"], "r434-001")
        second, _ = blind_packet(self.clips, rows)
        self.assertTrue({x["token"] for x in packet["items"]}.isdisjoint(
            x["token"] for x in second["items"]))


class StatisticsTests(unittest.TestCase):
    def test_nearest_rank_and_wilson(self):
        self.assertEqual(nearest_rank([90, 10, 60, 40], .5), 40)
        self.assertEqual(nearest_rank([90, 10, 60, 40], .95), 90)
        self.assertIsNone(nearest_rank([], .95))
        self.assertAlmostEqual(wilson(0, 10)[1], .27753, places=5)
        self.assertIsNone(wilson(0, 0))

    def test_paired_bootstrap_discordant_and_all_tied(self):
        pairs = [(True, True)] * 10 + [(True, False)] * 8 + [(False, True)] * 2
        result = paired_binary(pairs)
        self.assertEqual(result, paired_binary(pairs))
        self.assertEqual((result["A_only"], result["B_only"]), (8, 2))
        self.assertAlmostEqual(result["B_minus_A"], -.3)
        self.assertEqual(paired_binary([(True, True)] * 10)["ci95"], [0, 0])
        self.assertEqual(paired_bootstrap([150] * 20)["ci95"], [150, 150])
        self.assertIsNone(paired_bootstrap([])["ci95"])
