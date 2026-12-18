"""Anonymous upstream checks for Ramblr's local model sources. Python 3.9+, POSIX."""

from __future__ import annotations

import argparse
from contextlib import contextmanager
from dataclasses import dataclass
from datetime import date, datetime
import hashlib
import http.client
import json
from pathlib import Path
import re
import signal
import sys
import time
from urllib.parse import urljoin, urlsplit
from zoneinfo import ZoneInfo

from catalog import CatalogError, Pin, REV, SHA, parse_catalog

CATALOG_PATH = Path("app/src/main/kotlin/com/trevornk/ramblr/ModelDownloader.kt")
CATALOG_BYTES = 512 * 1024
API_BYTES = 3 * 1024 * 1024
API_SECONDS = 8
METADATA_SECONDS = 120
CANARY_BYTES = 768 * 1024 * 1024
CANARY_SECONDS = 180
SMALL_BLOB_BYTES = 256 * 1024
SOCKET_SECONDS = 6
TZ = "America/Chicago"
ROTATION_START = date(2026, 12, 20)
CDNS = {
    "github.com": {"release-assets.githubusercontent.com", "objects.githubusercontent.com"},
    "huggingface.co": {"us.aws.cdn.hf.co", "cas-bridge.xethub.hf.co", "cdn-lfs.hf.co", "cdn-lfs-us-1.hf.co",
                       "cdn-lfs-eu-1.hf.co", "cdn-lfs.huggingface.co"},
}
REDIRECTS = {301, 302, 303, 307, 308}
PAGE_LINK = re.compile(r'<[^<>]+>; rel="(next|prev|first|last)"')


@dataclass(frozen=True)
class Result:
    pin: Pin
    status: str
    detail: str


@dataclass
class Response:
    status: int
    headers: object
    body: object


class ProbeError(Exception):
    """Only fixed diagnostic text or validated metadata may cross into reports."""


def _alarm(_signum, _frame):
    raise ProbeError("time budget exceeded")


@contextmanager
def time_limit(seconds):
    old = signal.signal(signal.SIGALRM, _alarm)
    try:
        # setitimer uses microsecond precision. A zero interval disarms it.
        signal.setitimer(signal.ITIMER_REAL, max(1e-6, seconds))
        yield
    finally:
        signal.setitimer(signal.ITIMER_REAL, 0)
        signal.signal(signal.SIGALRM, old)


def header(response, name, *, default=""):
    values = response.headers.get_all(name, [])
    if len(values) > 1:
        raise ProbeError("duplicate response header")
    return values[0] if values else default


def url_parts(url):
    if any(ord(c) <= 32 or ord(c) >= 127 for c in url) or len(url) > 8192:
        raise ProbeError("unsafe redirect or URL")
    parts = urlsplit(url)
    if parts.scheme != "https" or parts.netloc != parts.hostname or parts.fragment:
        raise ProbeError("unsafe redirect or URL")
    return parts


@contextmanager
def public_http(method, url, *, download=False):
    """Use direct HTTPS with fixed headers. CDN URLs are used only for byte fetches."""
    original = url_parts(url)
    if original.hostname not in {"api.github.com", "github.com", "huggingface.co"}:
        raise ProbeError("unsupported upstream")
    for hop in range(2):
        parts = url_parts(url)
        connection = http.client.HTTPSConnection(parts.hostname, timeout=SOCKET_SECONDS)
        try:
            target = parts.path + (f"?{parts.query}" if parts.query else "")
            connection.request(method, target, headers={
                "User-Agent": "Ramblr-model-monitor/1",
                "Accept": "application/vnd.github+json" if parts.hostname == "api.github.com" else "*/*",
                "Accept-Encoding": "identity",
                "Cache-Control": "no-cache",
            })
            body = connection.getresponse()
            response = Response(body.status, body.headers, body)
            if not download or body.status not in REDIRECTS:
                yield response
                return
            location = header(response, "Location")
            if hop or not location:
                raise ProbeError("unexpected download redirect")
            url = urljoin(url, location)
            redirected = url_parts(url)
            if redirected.hostname in CDNS.get(original.hostname, ()):
                continue
            if original.hostname == redirected.hostname == "huggingface.co":
                before, after = original.path.split("/resolve/", 1)
                if redirected.path == f"/api/resolve-cache/models{before}/{after}":
                    continue
            raise ProbeError("unsupported download redirect")
        finally:
            connection.close()


def transport_error(exc):
    if isinstance(exc, ProbeError):
        return str(exc)
    if isinstance(exc, (TimeoutError, OSError, http.client.HTTPException)):
        return "network or incomplete HTTP response"
    return "malformed upstream metadata"


NETWORK_ERRORS = (ProbeError, OSError, http.client.HTTPException, ValueError, RecursionError)


def positive_number(text):
    if not re.fullmatch(r"[1-9][0-9]{0,11}", text):
        raise ProbeError("missing or invalid byte count")
    return int(text)


def json_object(pairs):
    record = {}
    for key, value in pairs:
        if key in record:
            raise ValueError("duplicate JSON key")
        record[key] = value
    return record


def response_length(response):
    """Return the declared byte count, or None for a chunked response."""
    encoding = header(response, "Content-Encoding", default=None)
    if encoding is not None and encoding.lower() != "identity":
        raise ProbeError("unexpected response encoding")
    if header(response, "Content-Range", default=None) is not None:
        raise ProbeError("unexpected ranged response")
    length = header(response, "Content-Length", default=None)
    transfer = header(response, "Transfer-Encoding", default=None)
    if length is not None and transfer is None:
        return positive_number(length)
    if length is None and transfer is not None and transfer.lower() == "chunked":
        return None
    raise ProbeError("unexpected response framing")


def read_json(response):
    length = response_length(response)
    if length is not None and length > API_BYTES:
        raise ProbeError("metadata exceeds byte budget")
    body = response.body.read(API_BYTES + 1)
    if len(body) > API_BYTES or length is not None and len(body) != length:
        raise ProbeError("oversized or partial metadata response")
    return json.loads(body, object_pairs_hook=json_object)


def api_budget(deadline):
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise ProbeError("metadata run budget exceeded")
    return time_limit(min(remaining, API_SECONDS))


def get_json(request, url, deadline):
    with api_budget(deadline), request("GET", url) as response:
        if response.status != 200:
            raise ProbeError(f"HTTP {response.status}")
        return read_json(response), header(response, "Link")


def valid_size(size):
    return type(size) is int and 0 < size < 10**12


def compare(pin, digest, size, extra=""):
    detail = f"sha256={digest} bytes={size}{extra}"
    if digest != pin.digest or pin.size is not None and size != pin.size:
        expected = f"sha256={pin.digest}"
        if pin.size is not None:
            expected += f" bytes={pin.size}"
        return Result(pin, "mismatch", f"expected {expected}; observed {detail}")
    if pin.size is None:
        detail += " (no exact size pin)"
    return Result(pin, "ok", detail)


def asset_index(assets, index):
    if not isinstance(assets, list):
        raise ProbeError("malformed release asset list")
    for asset in assets:
        if not isinstance(asset, dict) or not isinstance(asset.get("name"), str) or not asset["name"]:
            raise ProbeError("malformed release asset entry")
        name = asset["name"]
        if name in index:
            raise ProbeError("duplicate release asset across listing")
        index[name] = asset


def github(request, pins, deadline):
    pin = pins[0]
    api = f"https://api.github.com/repos/{pin.repo}/releases"
    release, _ = get_json(request, f"{api}/tags/{pin.revision}", deadline)
    if (not isinstance(release, dict) or release.get("tag_name") != pin.revision
            or release.get("draft") is not False or not valid_size(release.get("id"))):
        raise ProbeError("malformed or unpublished GitHub release")
    assets = {}
    asset_index(release.get("assets"), assets)
    return github_assets(request, pins, deadline, f"{api}/{release['id']}/assets", assets)


def github_assets(request, pins, deadline, endpoint, embedded):
    # The embedded tag response can establish presence. Prove absence via the asset pages.
    missing = {p.path for p in pins if p.path not in embedded}
    listed = {}
    failure = None
    if missing:
        failure = "release asset pagination exceeded limit"
        for page in range(1, 11):
            try:
                rows, link = get_json(request, f"{endpoint}?per_page=100&page={page}", deadline)
                current = {}
                asset_index(rows, current)
                if current.keys() & listed.keys():
                    raise ProbeError("duplicate release asset across pages")
                links = [PAGE_LINK.fullmatch(part) for part in link.split(", ")] if link else []
                if not all(links):
                    raise ProbeError("malformed release pagination")
                relations = {match[1] for match in links}
                listed.update(current)
            except NETWORK_ERRORS as exc:
                failure = transport_error(exc)
                break
            if missing <= listed.keys() or "next" not in relations:
                failure = None
                break
    return [
        Result(p, "unknown", failure) if failure and p.path not in listed and p.path not in embedded
        else github_asset(p, listed.get(p.path, embedded.get(p.path)))
        for p in pins
    ]


def github_asset(pin, asset):
    if asset is None:
        return Result(pin, "missing", "absent from complete published release asset listing")
    stamp, size, digest = asset.get("updated_at"), asset.get("size"), asset.get("digest")
    if asset.get("state") != "uploaded" or not valid_size(size):
        return Result(pin, "unknown", "asset upload or exact size unavailable")
    if not isinstance(digest, str) or not re.fullmatch(f"sha256:{SHA}", digest):
        return Result(pin, "unknown", "asset SHA-256 missing or malformed")
    if not isinstance(stamp, str) or not re.fullmatch(r"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ", stamp, re.ASCII):
        return Result(pin, "unknown", "asset timestamp missing or malformed")
    try:
        datetime.fromisoformat(stamp[:-1] + "+00:00")
    except ValueError:
        return Result(pin, "unknown", "asset timestamp malformed")
    return compare(pin, digest[7:], size, f" updated_at={stamp}")


def hf_missing(response):
    return response.status == 404 and header(response, "X-Error-Code") in {"EntryNotFound", "RevisionNotFound"}


def hf_head(request, pin, deadline):
    with api_budget(deadline), request("HEAD", pin.url) as response:
        if hf_missing(response):
            return Result(pin, "missing", "HF reported missing file or revision")
        if response.status != 200 and response.status not in REDIRECTS:
            raise ProbeError(f"HTTP {response.status}")
        match = re.fullmatch(f'"({SHA})"', header(response, "X-Linked-ETag"))
        revision = header(response, "X-Repo-Commit")
        if not match or not re.fullmatch(REV, revision):
            raise ProbeError("linked SHA-256 or resolved revision missing or malformed")
        return compare(pin, match[1], positive_number(header(response, "X-Linked-Size")), f" revision={revision}")


def hf_tree(request, pins, deadline):
    pin = pins[0]
    parent = pin.path.rpartition("/")[0]
    url = f"https://huggingface.co/api/models/{pin.repo}/tree/{pin.revision}"
    if parent:
        url += f"/{parent}"
    with api_budget(deadline), request("GET", url) as response:
        if hf_missing(response):
            return [Result(p, "missing", "HF reported missing tree or revision") for p in pins]
        if response.status != 200:
            raise ProbeError(f"HTTP {response.status}")
        rows = read_json(response)
        partial = bool(header(response, "Link"))
    if not isinstance(rows, list):
        raise ProbeError("malformed HF tree")
    index = {}
    for row in rows:
        if (not isinstance(row, dict) or row.get("type") not in {"file", "directory"}
                or not isinstance(row.get("path"), str) or row["path"] in index
                or row["path"].rpartition("/")[0] != parent):
            raise ProbeError("malformed or duplicate HF tree entry")
        index[row["path"]] = row
    return [tree_file(request, p, index.get(p.path), partial, deadline) for p in pins]


def tree_file(request, pin, row, partial, deadline):
    if row is None:
        if partial:
            return Result(pin, "unknown", "file absent from partial HF tree")
        return Result(pin, "missing", "file absent from complete HF tree")
    size, git_oid = row.get("size"), row.get("oid")
    if row["type"] != "file" or not valid_size(size) or not isinstance(git_oid, str) or not re.fullmatch(REV, git_oid):
        return Result(pin, "unknown", "malformed HF tree file")
    extra = f" revision={pin.revision}"
    if "lfs" not in row:
        # The tree's Git blob SHA-1 cannot establish the SHA-256 of a plain file.
        if size > SMALL_BLOB_BYTES or pin.size is not None and pin.size > SMALL_BLOB_BYTES:
            return Result(pin, "unknown", "plain HF blob exceeds metadata byte budget")
        try:
            with api_budget(deadline):
                digest, count = stream_hash(request, pin, SMALL_BLOB_BYTES)
            if count != size:
                return Result(pin, "unknown", "plain blob length disagrees with HF tree")
            return compare(pin, digest, count, extra + " (hashed plain blob)")
        except NETWORK_ERRORS as exc:
            return Result(pin, "unknown", transport_error(exc))
    lfs = row["lfs"]
    if not isinstance(lfs, dict) or not valid_size(lfs.get("size")) or lfs["size"] != size:
        return Result(pin, "unknown", "inconsistent HF LFS size")
    digest = lfs.get("oid")
    if not isinstance(digest, str) or not re.fullmatch(SHA, digest):
        return Result(pin, "unknown", "malformed HF LFS SHA-256")
    return compare(pin, digest, size, extra)


def probe(pins, request=public_http):
    deadline = time.monotonic() + METADATA_SECONDS
    groups = {}
    for pin in pins:
        key = (pin.kind, pin.repo, pin.revision)
        if pin.kind == "hf-head":
            key += (pin.path,)
        elif pin.kind == "hf-tree":
            key += (pin.path.rpartition("/")[0],)
        groups.setdefault(key, []).append(pin)
    results = {}
    for group in groups.values():
        pending = group
        for attempt in (1, 2):
            try:
                kind = pending[0].kind
                if kind == "github":
                    found = github(request, pending, deadline)
                elif kind == "hf-tree":
                    found = hf_tree(request, pending, deadline)
                else:
                    found = [hf_head(request, pending[0], deadline)]
            except NETWORK_ERRORS as exc:
                found = [Result(p, "unknown", transport_error(exc)) for p in pending]
            for result in found:
                results[result.pin] = Result(result.pin, result.status, f"{result.detail} (attempt {attempt})")
            pending = [r.pin for r in found if r.status == "unknown"]
            if not pending or time.monotonic() >= deadline:
                break
    return [results[p] for p in pins]


def stream_hash(request, pin, limit):
    digest = hashlib.sha256()
    count = 0
    with request("GET", pin.url, download=True) as response:
        if response.status != 200:
            raise ProbeError(f"HTTP {response.status}")
        expected = response_length(response)
        if expected is not None and expected > limit:
            raise ProbeError("download exceeds byte budget")
        while True:
            chunk = response.body.read(min(256 * 1024, limit - count + 1))
            if not chunk:
                break
            count += len(chunk)
            if count > limit:
                raise ProbeError("download exceeds byte budget")
            digest.update(chunk)
        if not count or expected is not None and count != expected:
            raise ProbeError("incomplete download")
    return digest.hexdigest(), count


def canary(pin, request=public_http):
    try:
        with time_limit(CANARY_SECONDS):
            digest, count = stream_hash(request, pin, CANARY_BYTES)
        return compare(pin, digest, count, " (full download)")
    except NETWORK_ERRORS as exc:
        return Result(pin, "unknown", transport_error(exc))


def weekly_pick(pins, day):
    if day.weekday() != 6:
        return None
    ordered = sorted(pins, key=lambda pin: (pin.archive, pin.path))
    return ordered[((day - ROTATION_START).days // 7) % len(ordered)]


ACTIONS = {
    "mismatch": "Pin differs. Investigate upstream; repin only after verifying the replacement.",
    "missing": "Source confirmed missing. Investigate availability and review a replacement source.",
    "unknown": "Verification incomplete. Investigate upstream/API health before changing pins.",
}


def emit(results, canary_result, *, report):
    if report:
        print(f"Metadata coverage: {len({r.pin.archive for r in results})} models, {len(results)} sources")
    adverse = False
    items = [(r, "metadata") for r in results]
    if canary_result is not None:
        items.append((canary_result, "canary"))
    for result, mode in items:
        if result.status != "ok":
            adverse = True
        if report or result.status != "ok":
            pin = result.pin
            print(f"{mode} {result.status} {pin.archive}/{pin.path}: {result.detail}")
            if result.status in {"missing", "unknown"}:
                size = f", {pin.size} bytes" if pin.size is not None else ""
                print(f"Expected sha256={pin.digest}{size}.")
            if result.status != "ok":
                print(ACTIONS[result.status])
    if report and canary_result is None:
        print("canary not scheduled")
    return int(adverse) if report else 0


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--catalog", type=Path, default=CATALOG_PATH)
    parser.add_argument("--staged", action="store_true", help="read an explicitly staged Kotlin catalog")
    parser.add_argument("--report", action="store_true", help="print coverage, including healthy sources")
    parser.add_argument("--canary", metavar="ARCHIVE[/PATH]", help="run a specific full-byte canary in report mode")
    args = parser.parse_args(argv)
    if (args.canary or args.staged) and not args.report:
        parser.error("--staged and --canary require --report")
    try:
        with args.catalog.open("rb") as file:
            source = file.read(CATALOG_BYTES + 1)
        if len(source) > CATALOG_BYTES:
            raise CatalogError("catalog exceeds input limit")
        pins = parse_catalog(source.decode("utf-8"), staged=args.staged)
        selected = weekly_pick(pins, datetime.now(ZoneInfo(TZ)).date())
        if args.canary:
            matches = [p for p in pins if args.canary in (p.archive, f"{p.archive}/{p.path}")]
            if len(matches) != 1:
                raise CatalogError("canary selector must identify exactly one catalog source")
            selected = matches[0]
    except CatalogError as exc:
        print(f"Ramblr model catalog rejected: {exc}", file=sys.stderr)
        return 2
    except (OSError, UnicodeError):
        print("Ramblr model catalog could not be read as UTF-8.", file=sys.stderr)
        return 2
    results = probe(pins)
    full = canary(selected) if selected else None
    return emit(results, full, report=args.report)


if __name__ == "__main__":
    sys.exit(main())
