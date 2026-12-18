#!/usr/bin/env python3
"""Summarize one separately captured Ramblr route/cohort JSONL file."""

import argparse
import json
import math
from collections import Counter

OUTCOMES = ("DELIVERED", "CANCELLED", "FAILED", "CLIPBOARD", "PREVIEW_DWELL", "TIMEOUT", "UNKNOWN")
METRICS = (
    "lastAudioOffsetMs", "stopToDrainMs", "recognitionDoneMs", "cleanupDoneMs",
    "injectionAttemptMs", "transportDoneMs", "destinationChangedMs", "destinationPreDrawMs",
    "previewDwellMs", "terminalMs", "localModelReadyMs", "localModelLoadLockMs",
    "localRecognizerReadLockMs", "localVadSetupMs", "localPcmAndVadMs", "localDecodeMs",
    "cleanupStartMs",
)
DURATIONS = {
    "cleanupDurationMs": ("cleanupStartMs", "cleanupDoneMs"),
    "transportDurationMs": ("injectionAttemptMs", "transportDoneMs"),
    "dispatchToMutationMs": ("injectionAttemptMs", "destinationChangedMs"),
}


def percentiles(values):
    values = sorted(values)
    n = len(values)
    return {
        "n": n,
        "p50": values[math.ceil(0.50 * n) - 1] if n else None,
        "p95": values[math.ceil(0.95 * n) - 1] if n else None,
    }


def summarize(lines, route, cohort, origin, expected):
    seen = set()
    outcomes = Counter()
    samples = {field: [] for field in (*METRICS, *DURATIONS)}
    mutations = []
    duplicates = invalid = 0
    for line in lines:
        try:
            row = json.loads(line)
        except json.JSONDecodeError:
            invalid += 1
            continue
        if not isinstance(row, dict) or "pipeline" not in row:
            invalid += 1
            continue
        stage = row["pipeline"]
        if stage is None:
            continue
        if not isinstance(stage, dict):
            invalid += 1
            continue
        if stage.get("route") != route:
            continue
        if origin is not None and stage.get("stopOrigin") != origin:
            continue
        key = row.get("correlationId")
        outcome = stage.get("outcome")
        if not isinstance(key, str) or outcome not in OUTCOMES:
            invalid += 1
            continue
        if key in seen:
            duplicates += 1
            continue
        seen.add(key)
        outcomes[outcome] += 1
        mutation = stage.get("destinationChangedMs")
        if type(mutation) is int:
            mutations.append(mutation)
        elif outcome == "DELIVERED":
            invalid += 1
        if outcome == "DELIVERED":
            for field in METRICS:
                value = stage.get(field)
                if type(value) is int:
                    samples[field].append(value)
            for field, (start, end) in DURATIONS.items():
                a, b = stage.get(start), stage.get(end)
                if type(a) is int and type(b) is int:
                    samples[field].append(b - a)

    observed = len(seen)
    return {
        "route": route,
        "cohort": cohort,
        "stopOrigin": origin,
        "expected": expected,
        "observed": observed,
        "failures": observed - outcomes["DELIVERED"],
        "missing": max(expected - observed, 0),
        "duplicate_records": duplicates,
        "invalid_records": invalid,
        "outcomes": {outcome: outcomes[outcome] for outcome in OUTCOMES},
        "observed_mutations": percentiles(mutations),
        "metrics": {field: percentiles(values) for field, values in samples.items()},
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jsonl", type=argparse.FileType(encoding="utf-8"))
    parser.add_argument("--route", required=True, choices=("IME", "OVERLAY"))
    parser.add_argument("--cohort", required=True, choices=("cold", "warm"))
    parser.add_argument("--origin", choices=("USER", "SILENCE", "DURATION_CAP_DRAIN", "RECORDER_ERROR", "DEBUG_REPLAY"))
    parser.add_argument("--expected", type=int, default=30)
    args = parser.parse_args()
    if args.expected <= 0:
        parser.error("--expected must be positive")
    with args.jsonl:
        report = summarize(args.jsonl, args.route, args.cohort, args.origin, args.expected)
    print(json.dumps(report, indent=2))
    return int(report["observed"] != args.expected or report["duplicate_records"] > 0 or report["invalid_records"] > 0)


if __name__ == "__main__":
    raise SystemExit(main())
