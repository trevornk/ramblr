"""Validate and summarize a captured #434 paired offline emulator run."""

import argparse
import json
import math
import random
import secrets
import tempfile
from collections import Counter
from pathlib import Path

from corpus import FIXTURE_SHA, HERE, SAMPLE_RATE, SEED, dump, load_sources, plan_order, sha

ARCHIVE_SHA = "a2bc508667e1016024d4a335627c1f3d866a0b9e70a2279fed299b18e756e3d1"
MODEL_ID = "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8"
MODEL_MEMBERS = {
    "decoder.int8.onnx": "0222a86147299d4dee90edf95b6d13827edb42ad8b7c9cf0b2582f030937c0b5",
    "encoder.int8.onnx": "269c3819b33395c9a85b68afa6378d76cb52ccb2f38cb9e657285c23e0a1ebe8",
    "joiner.int8.onnx": "cbd02f3696e9944970111fb439d9c3fd365a80374565f13f2b9c7007d253fc98",
    "tokens.txt": "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d",
}
ROUTES = {"A": "parakeet-v3/threads-auto", "B": "parakeet-v3/threads-2"}
SCHEMA = {"schemaVersion": 1, "pipeline": "raw", "cleanup": False, "editor": False}
STATUSES = ("nonempty", "silence", "failed", "absent")
TIMED = {"nonempty", "silence"}
BOOTSTRAP_DRAWS = 10000


def require_fields(row, expected, where):
    for key, value in expected.items():
        if key not in row or type(row[key]) is not type(value) or row[key] != value:
            raise ValueError(f"{where}: unexpected {key}, expected {value!r}")


def read_object(data):
    def unique(pairs):
        result = {}
        for key, value in pairs:
            if key in result:
                raise ValueError(f"duplicate JSON key: {key}")
            result[key] = value
        return result

    def reject_constant(value):
        raise ValueError(f"invalid JSON constant: {value}")

    obj = json.loads(data, object_pairs_hook=unique, parse_constant=reject_constant)
    if not isinstance(obj, dict):
        raise ValueError("expected a JSON object")
    return obj


def load_bundle(root):
    sources, fixtures = load_sources()
    manifest = read_object((root / "manifest.json").read_bytes())
    plan_bytes = (root / "plan.tsv").read_bytes()
    require_fields(manifest, {
        "version": 1, "encoding": "s16le", "channels": 1, "sample_rate": SAMPLE_RATE,
        "plan_seed": SEED, "plan_sha256": sha(plan_bytes), "fixture_sha256": FIXTURE_SHA,
        "text_sha256": {name: sha((HERE / name).read_bytes()) for name in ("routine.tsv", "stress.tsv")},
    }, "manifest")
    clips = {}
    if [c["id"] for c in manifest["clips"]] != [c["id"] for c in sources]:
        raise ValueError("manifest: unexpected clip coverage or order")
    for clip, source in zip(manifest["clips"], sources):
        id = source["id"]
        pcm = (root / "pcm" / f"{id}.pcm").read_bytes()
        if not pcm or len(pcm) % 2 or (not any(pcm)) != (source["audio"] == "digital-silence"):
            raise ValueError(f"{id}: invalid PCM")
        require_fields(clip, dict(source, sha256=sha(pcm), samples=len(pcm) // 2), f"manifest {id}")
        clips[id] = clip
    plan = [(id, clips[id]["sha256"], first) for id, first in plan_order(sources)]
    if plan_bytes != "".join("\t".join(row) + "\n" for row in plan).encode():
        raise ValueError("plan.tsv does not match the fixed ordering or validated PCM")
    return clips, plan, manifest["plan_sha256"], fixtures


def validate_attempt(row, clip, expected, where):
    require_fields(row, expected, where)
    status = row["status"]
    if status not in STATUSES or row.get("editSeconds") is not None:
        raise ValueError(f"{where}: invalid status or human edit time")
    if row["sampleCount"] is None and status == "failed" and row["errorStage"] == "readPcm":
        require_fields(row, {"inputAllZero": None}, where)
    else:
        require_fields(row, {
            "sampleCount": clip["samples"], "inputAllZero": clip["audio"] == "digital-silence",
        }, where)
    text, decode, file_result, error = (row[field] for field in ("text", "decodeNs", "startToResultNs", "error"))
    for value in (decode, file_result):
        if value is not None and (type(value) is not int or value < 0):
            raise ValueError(f"{where}: invalid timing")
    if status in TIMED:
        if (not isinstance(text, str) or bool(text.strip()) != (status == "nonempty")
                or decode is None or file_result is None or file_result < decode
                or error is not None or row["errorStage"] is not None):
            raise ValueError(f"{where}: invalid result or timing for {status}")
    elif (text is not None or file_result is not None
          or (status == "failed" and not isinstance(error, dict))
          or (status == "absent" and error is not None)):
        raise ValueError(f"{where}: invalid failure/absence evidence")
    return {
        "clip_id": clip["id"], "arm": row["arm"], "attempt_ordinal": row["attemptOrdinal"],
        "pcm_sha256": row["pcmSha256"], "status": status, "raw": text, "final": text,
        "edit_seconds": None, "decode_ns": decode if status in TIMED else None,
        "observed_decode_ns": decode, "file_result_ns": file_result,
        "send_ready_file_ns": file_result if status == "nonempty" and text in clip["reference"] else None,
        "error_stage": row["errorStage"], "error": error,
    }


def load_capture(root, clips, plan, plan_sha, expected_run_id=None):
    meta = read_object((root / "metadata.json").read_bytes())
    run_id = meta["runId"]
    if not isinstance(run_id, str) or not run_id.strip() or (expected_run_id and run_id != expected_run_id):
        raise ValueError("metadata: missing or stale runId")
    require_fields(meta, dict(SCHEMA, planSha256=plan_sha, pinnedArchiveSha256=ARCHIVE_SHA,
                              modelId=MODEL_ID, modelFileSha256=MODEL_MEMBERS,
                              plannedClips=len(plan), plannedAttempts=2 * len(plan),
                              pcmFormat="s16le_mono", sampleRateHz=SAMPLE_RATE,
                              activeNetwork=False, lastNetworkCheck="after", offlineAtStart=True,
                              offlineAtEnd=True, offlinePairsChecked=len(plan)), "metadata")
    if meta["status"] not in ("complete", "failed"):
        raise ValueError("metadata: run has no terminal status")
    for arm, source in (("A", "hardware_default"), ("B", "configured")):
        require_fields(meta["arms"][arm], {"threadSource": source}, f"metadata arm {arm}")
    arms = {arm: meta["arms"][arm]["threads"] for arm in ROUTES}
    if (set(meta["arms"]) != set(ROUTES) or any(type(t) is not int or t <= 0 for t in arms.values())
            or arms["B"] != 2 or arms["A"] == arms["B"]):
        raise ValueError("metadata: invalid thread settings")
    lines = (root / "results.jsonl").read_bytes().splitlines()
    if len(lines) != 2 * len(plan):
        raise ValueError(f"expected {2 * len(plan)} result rows, found {len(lines)}")
    results = []
    for i, (id, digest, first) in enumerate(plan, 1):
        for j, arm in enumerate((first, "B" if first == "A" else "A"), 1):
            ordinal = len(results) + 1
            row = read_object(lines[ordinal - 1])
            expected = dict(SCHEMA, runId=run_id, clipId=id, pcmSha256=digest,
                            arm=arm, threads=arms[arm], attemptOrdinal=ordinal, clipOrdinal=i, pairPosition=j)
            results.append(validate_attempt(row, clips[id], expected, f"attempt {ordinal}"))
    if meta["status"] == "complete" and any(row["status"] not in TIMED for row in results):
        raise ValueError("complete run contains failed or absent rows")
    return meta, results


def nearest_rank(values, probability):
    return sorted(values)[math.ceil(probability * len(values)) - 1] if values else None


def percentiles(values):
    return {"n": len(values), "p50": nearest_rank(values, .5), "p95": nearest_rank(values, .95)}


def wilson(passes, total):
    if not total:
        return None
    z = 1.959963984540054
    p = passes / total
    denominator = 1 + z * z / total
    center = (p + z * z / (2 * total)) / denominator
    half = z * math.sqrt((p * (1 - p) + z * z / (4 * total)) / total) / denominator
    return [max(0.0, center - half), min(1.0, center + half)]


def paired_bootstrap(deltas):
    n = len(deltas)
    if not n:
        return {"pairs": 0, "B_minus_A": None, "ci95": None}
    rng = random.Random(SEED)
    estimates = sorted(sum(rng.choices(deltas, k=n)) / n for _ in range(BOOTSTRAP_DRAWS))
    return {"pairs": n, "B_minus_A": sum(deltas) / n, "ci95": [
        estimates[math.ceil(.025 * BOOTSTRAP_DRAWS) - 1],
        estimates[math.ceil(.975 * BOOTSTRAP_DRAWS) - 1],
    ]}


def paired_binary(pairs):
    counts = Counter(pairs)
    return {
        **paired_bootstrap([int(b) - int(a) for a, b in pairs]),
        "both": counts[True, True], "A_only": counts[True, False],
        "B_only": counts[False, True], "neither": counts[False, False],
    }


def stress_replay(clips, rows):
    return {"version": 1, "fixtureSha256": FIXTURE_SHA, "observations": [
        {"route": ROUTES[r["arm"]], "id": r["clip_id"], "raw": r["raw"],
         "final": r["final"], "editSeconds": None}
        for r in rows if clips[r["clip_id"]]["cohort"] == "stress"
    ]}


def blind_packet(clips, rows):
    items, key = [], {}
    for row in rows:
        clip = clips[row["clip_id"]]
        if clip["cohort"] != "routine":
            continue
        token = secrets.token_hex(16)
        items.append({"token": token, "reference": clip["reference"], "spoken": clip["spoken"],
                      "candidate": row["final"]})
        key[token] = {"clip_id": clip["id"], "arm": row["arm"]}
    secrets.SystemRandom().shuffle(items)
    return {"version": 1, "items": items}, {"version": 1, "items": key}


def summarize(clips, rows):
    by_arm = {(r["clip_id"], r["arm"]): r for r in rows}
    timing_metrics = ("file_result_ns", "send_ready_file_ns", "decode_ns")
    report = {}
    for cohort in ("routine", "stress"):
        ids = sorted(id for id, c in clips.items() if c["cohort"] == cohort)
        arms = {}
        edit_free = {}
        for arm in ROUTES:
            results = [by_arm[id, arm] for id in ids]
            statuses = Counter(r["status"] for r in results)
            arms[arm] = {"status_counts": {status: statuses[status] for status in STATUSES}}
            for metric in timing_metrics:
                arms[arm][metric] = percentiles([r[metric] for r in results if r[metric] is not None])
            if cohort == "routine":
                for id in ids:
                    edit_free[id, arm] = by_arm[id, arm]["final"] in clips[id]["reference"]
                total = len(ids)
                passes = sum(edit_free[id, arm] for id in ids)
                arms[arm]["edit_free"] = {
                    "passes": passes, "total": total, "rate": passes / total if total else None,
                    "wilson_ci95": wilson(passes, total),
                }
        summary = {"clips": len(ids), "arms": arms}
        for metric in timing_metrics:
            pairs = [(by_arm[id, "A"][metric], by_arm[id, "B"][metric]) for id in ids]
            pairs = [(a, b) for a, b in pairs if a is not None and b is not None]
            summary[f"paired_{metric}"] = {
                **paired_bootstrap([b - a for a, b in pairs]), "excluded_pairs": len(ids) - len(pairs),
                "A": percentiles([a for a, _ in pairs]), "B": percentiles([b for _, b in pairs]),
            }
        if cohort == "routine":
            summary["paired_edit_free"] = paired_binary([(edit_free[id, "A"], edit_free[id, "B"]) for id in ids])
            summary["semantic_critical_review"] = {"status": "unavailable", "count": None}
        report[cohort] = summary
    return report


def score(bundle, capture, output, expected_run_id):
    clips, plan, plan_sha, fixtures = load_bundle(bundle)
    meta, rows = load_capture(capture, clips, plan, plan_sha, expected_run_id)
    packet, key = blind_packet(clips, rows)
    key["run_id"] = meta["runId"]
    report = {
        "scope": "Conditional on this synthetic file-input corpus and emulator run",
        "run_id": meta["runId"], "capture_status": meta["status"], "capture_error": meta.get("error"),
        "model_archive_sha256": ARCHIVE_SHA, "model_member_sha256": MODEL_MEMBERS,
        "available_processors": meta["availableProcessors"],
        "plan_sha256": plan_sha, "routes": {
            arm: {"label": label, "threads": meta["arms"][arm]["threads"]} for arm, label in ROUTES.items()
        },
        "edit_free_definition": "Exact routine reference match on a returned ASR-only result",
        "timing_definition": (
            "file_result_ns measures stream creation through result retrieval on preloaded PCM in a primed "
            "recognizer, including blank returns. send_ready_file_ns uses the same interval for nonempty results "
            "that exactly match an accepted reference. Paired send-ready timing requires an exact match in both arms. "
            "All timings are in nanoseconds."
        ),
        "human_edit_seconds": None, "time_to_usable_editor": None,
        "paired_bootstrap": {"seed": SEED, "draws": BOOTSTRAP_DRAWS, "delta": "mean of paired B minus A"},
        "cohorts": summarize(clips, rows),
        "stress_quality": {
            "status": "scored_separately_by_425_replay", "fixture_sha256": FIXTURE_SHA,
            "case_count_per_arm": len(fixtures), "required_usable_per_arm": len(fixtures),
            "allowed_critical_cases_per_arm": 0,
            "critical_labels": {case["id"]: case["criticalLabel"] for case in fixtures},
        },
    }
    if output.exists():
        raise ValueError(f"output exists: {output}")
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent, prefix=".score434-") as tmp:
        staged = Path(tmp) / "output"
        staged.mkdir()
        dump(staged / "summary.json", report)
        dump(staged / "attempts.json", rows)
        dump(staged / "stress-observations.json", stress_replay(clips, rows))
        dump(staged / "blind-review.json", packet)
        dump(staged / "blind-key.json", key)
        staged.rename(output)
    print(f"Validated {len(rows)} attempts ({meta['status']}); report in {output}")
    return 0 if meta["status"] == "complete" else 1


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--bundle", type=Path, required=True)
    parser.add_argument("--capture", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--run-id", help="Independently recorded run ID to check capture freshness")
    args = parser.parse_args()
    try:
        raise SystemExit(score(args.bundle, args.capture, args.output, args.run_id))
    except (OSError, ValueError, KeyError, TypeError) as error:
        parser.exit(2, f"Evidence error: {error}\n")
