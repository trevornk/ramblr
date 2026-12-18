"""Offline validation against the installed Hermes scheduler. See docs/model-source-monitor.md."""

import argparse
from datetime import datetime
import importlib.util
import json
import os
from pathlib import Path
import shutil
import socket
import stat
from textwrap import dedent
from types import SimpleNamespace
from unittest.mock import patch

HERE = Path(__file__).resolve().parent
ROOM = "!ramblrModelMonitorFixture:example.org"


def forbidden(*args, **kwargs):
    raise AssertionError("unexpected network, adapter, or cron mutation")


def main():
    home_input = Path(os.environ.get("HERMES_HOME", ""))
    home = home_input.resolve()
    if (home_input != home or os.environ.get("HOME") != str(home) or
            not home.is_dir() or
            home.stat().st_uid != os.getuid() or stat.S_IMODE(home.stat().st_mode) != 0o700 or
            any(home.iterdir())):
        raise SystemExit("Use a new empty mode-0700 directory as both HOME and HERMES_HOME.")
    with patch.object(socket.socket, "connect", forbidden), patch.object(socket.socket, "connect_ex", forbidden):
        run(home)


def run(home):
    from cron import jobs, jobs_time, scheduler, scheduler_delivery as delivery
    from cron.scheduler_script import _get_script_timeout, _resolve_script_path
    from gateway.config import GatewayConfig
    from gateway.platform_registry import PlatformEntry, platform_registry
    from hermes_cli.subcommands.cron import build_cron_parser
    import cron
    import monitor
    from test_monitor import BODY, DIGEST

    budget = monitor.METADATA_SECONDS + monitor.CANARY_SECONDS
    timeout = _get_script_timeout()
    assert timeout > budget + 10, (timeout, budget)
    print(f"Native script timeout: {timeout}s. Network budget: {budget}s plus local overhead.")

    definition = json.loads((HERE / "hermes-job.json").read_text())
    script_dir = home / "scripts" / Path(definition["script"]).parent
    script_dir.mkdir(parents=True)
    for name in ("monitor.py", "catalog.py", "test_monitor.py"):
        shutil.copyfile(HERE / name, script_dir / name)
    # Stage canned upstream observations and run them in a real Hermes script subprocess.
    fixture = script_dir / "fixture.py"
    fixture.write_text(dedent("""
        import sys

        def forbid_network(event, args):
            if event.startswith("socket.") or event in {
                "subprocess.Popen", "os.system", "os.exec", "os.posix_spawn",
            }:
                raise AssertionError("unexpected network or process launch in scheduler fixture")

        sys.addaudithook(forbid_network)

        import hashlib
        from collections import Counter, defaultdict
        from dataclasses import replace
        from datetime import datetime
        from functools import partial
        from pathlib import Path
        from unittest.mock import patch
        import monitor as m
        from test_monitor import FakeHTTP, OTHER, REVISION, api, download as fixture_download

        scenario = Path("scenario").read_text()
        pins = m.parse_catalog(m.CATALOG_PATH.read_text())
        # The synthetic plain blobs have the production sizes and fixture SHA-256 values.
        token_text = b"alpha 0\\nbeta 1\\n"
        plain = {p.url: (token_text * (p.size // len(token_text) + 1))[:p.size]
                 for p in pins if p.path == "tokens.txt"}
        pins = [replace(p, digest=hashlib.sha256(plain[p.url]).hexdigest())
                if p.url in plain else p for p in pins]
        github = [p for p in pins if p.kind == "github"]
        assert len({(p.repo, p.revision) for p in github}) == 1
        release_url = f"https://api.github.com/repos/{github[0].repo}/releases/tags/{github[0].revision}"

        def hf_request(pin):
            if pin.kind == "hf-head":
                return ("HEAD", pin.url)
            assert pin.kind == "hf-tree", pin.kind
            parent = pin.path.rpartition("/")[0]
            tree = f"https://huggingface.co/api/models/{pin.repo}/tree/{pin.revision}"
            return ("GET", f"{tree}/{parent}" if parent else tree)

        hf_requests = defaultdict(list)
        for pin in pins:
            if pin.kind != "github":
                hf_requests[hf_request(pin)].append(pin)
        assert sorted(map(len, hf_requests.values())) == [1, 1, 3, 4, 4, 4]
        subject, = [p for p in pins if p.archive == "lfm2.5-350m-q4_0"]
        calls = Counter()

        def request(method, url, *, download=False):
            calls[method, url] += 1
            if download:
                assert method == "GET"
                if url in plain:
                    observation = fixture_download(plain[url])
                else:
                    assert scenario == "sunday" and url == subject.url
                    observation = fixture_download()
            elif method == "GET" and url == release_url:
                assets = [
                    dict(name=p.path, digest="sha256:" + (OTHER if i == 0 and scenario == "changed" else p.digest),
                         size=p.size or 999, updated_at="2026-12-14T03:57:53Z", state="uploaded")
                    for i, p in enumerate(github)
                ]
                observation = api(dict(id=123, tag_name=github[0].revision, draft=False, assets=assets))
            else:
                assert (method, url) in hf_requests, (method, url)
                group = hf_requests[method, url]
                if subject in group and scenario == "unknown":
                    observation = api({}, code=503)
                else:
                    entries = []
                    for pin in group:
                        assert pin.kind == "hf-tree", pin.kind
                        if pin == subject and scenario == "missing":
                            continue
                        size = pin.size or 999
                        entry = dict(type="file", oid=REVISION, path=pin.path, size=size)
                        if pin.url not in plain:
                            entry["lfs"] = {"oid": pin.digest, "size": size}
                        entries.append(entry)
                    observation = api(entries)
            return FakeHTTP(observation)(method, url)

        with (
            patch.object(m, "parse_catalog", return_value=pins),
            patch.object(m, "probe", partial(m.probe, request=request)),
            patch.object(m, "canary", partial(m.canary, request=request)),
            patch.object(m, "datetime") as clock,
        ):
            clock.now.return_value = datetime(2026, 12, 20 if scenario == "sunday" else 17)
            code = m.main([])

        expected = Counter([("GET", release_url), *hf_requests, *(("GET", url) for url in plain)])
        if scenario == "unknown":
            expected[hf_request(subject)] += 1
        if scenario == "sunday":
            expected["GET", subject.url] = 1
        assert calls == expected, (calls, expected)
        raise SystemExit(code)
    """).lstrip())
    definition["workdir"] = str(home)
    parser = argparse.ArgumentParser()
    build_cron_parser(parser.add_subparsers(), cmd_cron=forbidden)
    cli = ["cron", "create", definition["schedule"], "--no-agent", "--no-wrap-response"]
    for key in ("name", "timezone", "grace_minutes", "script", "interpreter", "deliver", "failure_deliver", "workdir"):
        cli += ["--" + key.replace("_", "-"), str(definition[key])]
    parsed = vars(parser.parse_args(cli))
    parsed["grace_minutes"] = jobs_time.normalize_grace_minutes(parsed["grace_minutes"])
    for key, value in definition.items():
        assert parsed[key] == value, (key, parsed[key], value)
    job = {**definition, "id": "fixture", "schedule": jobs.parse_schedule(definition["schedule"])}
    zone = jobs_time.normalize_timezone(definition["timezone"])
    for day, expected in (("2026-12-20", "-06:00"), ("2027-03-14", "-05:00"), ("2027-11-07", "-06:00")):
        actual = jobs.compute_next_run(job["schedule"], day + "T05:00:00+00:00", timezone=zone)
        # At 05 UTC in winter the date can still be the prior day in Chicago.
        assert datetime.fromisoformat(actual).isoformat() == day + "T03:17:00" + expected, actual
        print(f"Native next occurrence: {actual}")
    path, error = _resolve_script_path(job["script"])
    assert path == script_dir / "monitor.py" and error is None, (path, error)
    print(f"Native script resolution: scripts/{job['script']}")

    # Load only the installed Matrix target syntax module, without importing the plugin adapter.
    syntax_file = Path(cron.__file__).parent.parent / "plugins/platforms/matrix/send_targets.py"
    spec = importlib.util.spec_from_file_location("matrix_target_syntax", syntax_file)
    syntax = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(syntax)
    platform_registry.register(PlatformEntry(
        name="matrix", label="Matrix fixture", adapter_factory=forbidden, check_fn=lambda: False,
        **syntax.SEND_ENTRY_KWARGS,
    ))
    fixture_root = home / "fixture-catalog"
    catalog = fixture_root / monitor.CATALOG_PATH
    catalog.parent.mkdir(parents=True)
    shutil.copyfile(HERE.parents[1] / monitor.CATALOG_PATH, catalog)
    fixture_job = {**job, "script": str(Path(job["script"]).with_name(fixture.name)),
                   "workdir": str(fixture_root)}
    rendered = []

    def capture(target, message, *args, **kwargs):
        rendered.append((target, message))
        return True

    # Keep native script execution and rendering. Stub preflight, credentials, and the send boundary.
    with (
        patch.object(scheduler, "prepare_no_agent_delivery", lambda *args: None),
        patch.object(jobs, "create_job", forbidden),
        patch.object(jobs, "update_job", forbidden),
        patch("gateway.outbound.send.prepare_send_message_platforms", lambda: None),
        patch("gateway.config.load_gateway_config", return_value=GatewayConfig()),
        patch.object(scheduler, "load_config", return_value={}),
        patch.object(delivery, "_prepare_target_delivery", side_effect=lambda _job, target, **kw:
                     SimpleNamespace(live_adapter_ready=False, target=target)),
        patch.object(delivery, "_deliver_via_live_adapter", forbidden),
        patch.object(delivery, "_deliver_standalone", side_effect=capture),
    ):
        scenario_file = fixture_root / "scenario"
        scenario_file.write_text("healthy")
        success, _, content, error = scheduler._run_no_agent_job(fixture_job, job["id"], job["name"], None)
        assert success and content == scheduler.SILENT_MARKER and error is None, (content, error)
        print("Healthy fixture: silent")

        subject, = [p for p in monitor.parse_catalog(catalog.read_text()) if p.archive == "lfm2.5-350m-q4_0"]
        label = f"{subject.archive}/{subject.path}"
        missing = ("file absent from complete HF tree" if subject.kind == "hf-tree"
                   else "HF reported missing file or revision")
        for scenario, prefix, evidence in (
            ("changed", "metadata mismatch", "Pin differs."),
            ("missing", f"metadata missing {label}", f"{missing} (attempt 1)"),
            ("unknown", f"metadata unknown {label}", "HTTP 503 (attempt 2)"),
            ("sunday", f"canary mismatch {label}", f"observed sha256={DIGEST} bytes={len(BODY)} (full download)"),
        ):
            scenario_file.write_text(scenario)
            success, _, content, error = scheduler._run_no_agent_job(fixture_job, job["id"], job["name"], None)
            assert success and error is None and content.startswith(prefix) and evidence in content, (content, error)
            verdicts = [line for line in content.splitlines() if line.startswith(("metadata ", "canary "))]
            assert len(verdicts) == 1, verdicts
            assert delivery._deliver_result(job, content) is None
            assert rendered[-1][0].target["chat_id"] == ROOM
            assert rendered[-1][1] == content
            print(f"Normal route matrix:{ROOM}\n{content}")

        # Main entry point, real interpreter and catalog failure. No upstream requests are possible.
        success, _, content, error = scheduler._run_no_agent_job(job, job["id"], job["name"], None)
        assert not success and "Script exited with code 2" in error, (content, error)
        assert delivery._deliver_result({**job, "deliver": "local"}, content, for_failure=True) is None
        assert rendered[-1][0].target["chat_id"] == ROOM
        assert rendered[-1][1] == content
        print(f"Failure override matrix:{ROOM}\n{content}")

    assert len(rendered) == 5
    assert not (home / "cron" / "jobs.json").exists()


if __name__ == "__main__":
    main()
