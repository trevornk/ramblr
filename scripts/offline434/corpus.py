"""Build a local #434 bundle from the versioned synthetic text and audio recipes."""

import argparse
import csv
import hashlib
import json
import random
import re
import struct
import subprocess
import tempfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
QUALITY = HERE.parents[1] / "app/src/test/resources/transcription_eval/quality-v1.json"
FIXTURE_SHA = "25b76d7c1c46fabbc9ed97b2ba5c30d7a1be9a80d3177cb40f9c7dbdbbce77df"
SAMPLE_RATE = 16000
SEED = 434
VOICES = ("Samantha", "Fred", "Kathy", "Ralph")
RATES = (150, 175, 195)
STRESS_AUDIO = {
    "silence": {"kind": "digital-silence", "samples": 32000},
    "noise": {"kind": "speech-plus-seeded-noise", "seed": SEED, "peak_pcm": 700},
    "mixed": {"kind": "mixed-language-speech"},
    "long-pause": {"kind": "speech-with-inserted-pause", "split_after": "May 12", "pause_samples": 19200},
    "uncertainty": {"kind": "short-speech"},
}


def sha(data):
    return hashlib.sha256(data).hexdigest()


def dump(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2, allow_nan=False) + "\n", encoding="utf-8")


def read_tsv(name):
    with (HERE / name).open(encoding="utf-8", newline="") as stream:
        return list(csv.DictReader(stream, delimiter="\t", quoting=csv.QUOTE_NONE))


def load_sources():
    raw = QUALITY.read_bytes()
    if sha(raw) != FIXTURE_SHA or QUALITY.with_suffix(".sha256").read_text().strip() != FIXTURE_SHA:
        raise ValueError("#425 fixture pin mismatch")
    fixtures = json.loads(raw)["cases"]
    routine, stress = read_tsv("routine.tsv"), read_tsv("stress.tsv")
    if [c["id"] for c in routine] != [f"r434-{i:03}" for i in range(1, 109)]:
        raise ValueError("unexpected routine IDs or order")
    if [(c["id"], c["spoken"] or None) for c in stress] != [
        (c["id"], c["rawReference"]) for c in fixtures
    ]:
        raise ValueError("stress text or IDs differ from pinned #425 fixture")
    clips = []
    for i, row in enumerate(routine + stress):
        id, spoken = row["id"], row["spoken"]
        is_stress = i >= len(routine)
        recipe = STRESS_AUDIO.get(id, {"kind": "speech"})
        if is_stress and row["audio"] != recipe["kind"]:
            raise ValueError(f"{id}: unexpected recipe")
        if not re.fullmatch(r"[a-z0-9-]+", id) or (not is_stress and not (spoken and row["reference"])):
            raise ValueError(f"{id}: invalid corpus row")
        ref = fixtures[i - len(routine)]["acceptedFinal"] if is_stress else [row["reference"]]
        clips.append({
            "id": id, "cohort": "stress" if is_stress else "routine",
            "spoken": spoken or None, "reference": ref,
            "audio": recipe["kind"], "recipe": recipe,
            "voice": VOICES[i % len(VOICES)] if spoken else None,
            "rate_wpm": RATES[(i // len(VOICES)) % len(RATES)] if spoken else None,
            "provenance": "#425 pinned quality-v1 fixture" if is_stress else
                          "Fictional dictation from the saved Gemini gemini-4-neon-medium design",
        })
    return clips, fixtures


def plan_order(clips):
    rng = random.Random(SEED)
    ids = sorted(c["id"] for c in clips)
    stress = {c["id"] for c in clips if c["cohort"] == "stress"}
    # Reject shuffles that would skew the alternating first arm within a cohort.
    while True:
        rng.shuffle(ids)
        if sum(id in stress for id in ids[::2]) == (len(stress) + 1) // 2:
            return [(id, "AB"[i % 2]) for i, id in enumerate(ids)]


def add_noise(pcm, seed, peak=700):
    rng = random.Random(seed)
    return b"".join(struct.pack("<h", max(-32768, min(32767, x + rng.randint(-peak, peak))))
                    for (x,) in struct.iter_unpack("<h", pcm))


def speech(text, voice, rate, tmp, ffmpeg):
    aiff = tmp / "speech.aiff"
    aiff.unlink(missing_ok=True)
    subprocess.run(["/usr/bin/say", "-v", voice, "-r", str(rate), "-o", str(aiff), text], check=True)
    pcm = subprocess.check_output([
        ffmpeg, "-nostdin", "-v", "error", "-protocol_whitelist", "file,pipe",
        "-i", str(aiff), "-ac", "1", "-ar", str(SAMPLE_RATE), "-f", "s16le", "pipe:1",
    ])
    if not pcm or len(pcm) % 2 or not any(pcm):
        raise ValueError(f"{voice}: invalid or silent speech PCM")
    return pcm


def render(clip, tmp, ffmpeg):
    recipe = clip["recipe"]
    if clip["audio"] == "digital-silence":
        return bytes(2 * recipe["samples"])
    text = clip["spoken"]
    voice, rate = clip["voice"], clip["rate_wpm"]
    if clip["audio"] == "speech-with-inserted-pause":
        before, after = text.split(recipe["split_after"], 1)
        return (speech(before + recipe["split_after"], voice, rate, tmp, ffmpeg)
                + bytes(2 * recipe["pause_samples"]) + speech(after.strip(), voice, rate, tmp, ffmpeg))
    pcm = speech(text, voice, rate, tmp, ffmpeg)
    if clip["audio"] == "speech-plus-seeded-noise":
        pcm = add_noise(pcm, recipe["seed"], recipe["peak_pcm"])
    return pcm


def generate(output, ffmpeg):
    if output.exists():
        raise ValueError(f"output exists: {output}")
    clips, _ = load_sources()
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent, prefix=".offline434-") as work:
        tmp = Path(work)
        bundle = tmp / "bundle"
        (bundle / "pcm").mkdir(parents=True)
        probe_text = "Please bring the notebook to the meeting on Friday."
        probes = {voice: sha(speech(probe_text, voice, 175, tmp, ffmpeg)) for voice in VOICES}
        if len(set(probes.values())) != len(VOICES):
            raise ValueError("voice probes yielded identical PCM; check installed macOS voices")
        ffmpeg_version = subprocess.check_output([ffmpeg, "-version"], text=True).splitlines()[0]
        for clip in clips:
            pcm = render(clip, tmp, ffmpeg)
            (bundle / "pcm" / (clip["id"] + ".pcm")).write_bytes(pcm)
            clip.update(sha256=sha(pcm), samples=len(pcm) // 2)
        hashes = {clip["id"]: clip["sha256"] for clip in clips}
        plan = "".join(f"{id}\t{hashes[id]}\t{arm}\n" for id, arm in plan_order(clips)).encode()
        (bundle / "plan.tsv").write_bytes(plan)
        dump(bundle / "manifest.json", {
            "version": 1, "encoding": "s16le", "channels": 1, "sample_rate": SAMPLE_RATE,
            "plan_seed": SEED, "plan_sha256": sha(plan), "fixture_sha256": FIXTURE_SHA,
            "text_sha256": {name: sha((HERE / name).read_bytes()) for name in ("routine.tsv", "stress.tsv")},
            "generator": {
                "say": "/usr/bin/say",
                "macos_build": subprocess.check_output(["/usr/bin/sw_vers", "-buildVersion"], text=True).strip(),
                "ffmpeg": ffmpeg_version, "probe_text": probe_text,
                "probe_rate_wpm": 175, "probe_pcm_sha256": probes,
            },
            "clips": clips,
        })
        bundle.rename(output)
    print(f"Generated {len(clips)} clips and plan.tsv in {output}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output", type=Path)
    parser.add_argument("--ffmpeg", default="ffmpeg")
    args = parser.parse_args()
    try:
        generate(args.output.resolve(), args.ffmpeg)
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"Corpus error: {error}\n")
