import hashlib
import io
import json
import unittest
from dataclasses import replace
from contextlib import contextmanager, redirect_stdout
from datetime import date, timedelta
from email.message import Message
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

import monitor as m
from catalog import CatalogError, parse_catalog

HERE = Path(__file__).resolve().parent
CHECKED_OUT_CATALOG = HERE.parents[1] / m.CATALOG_PATH
STAGED = HERE / "fixtures/parakeet-v3.kt"
BODY = b"actual model bytes"
DIGEST = hashlib.sha256(BODY).hexdigest()
OTHER = "d" * 64
REVISION = "a" * 40
HF = "https://huggingface.co/owner/model/resolve/"
ASSET = "model.tar.bz2"
BASE = "https://github.com/owner/repo/releases/download/models"


def github_pin(size=len(BODY)):
    return m.Pin("model", BASE + "/" + ASSET, DIGEST, size, "github", "owner/repo", "models", ASSET)


def hf_pin(revision="main", path="weight.gguf", size=len(BODY)):
    kind = "hf-head" if revision == "main" else "hf-tree"
    return m.Pin("model", HF + revision + "/" + path, DIGEST, size, kind, "owner/model", revision, path)


def release(**overrides):
    asset = dict(name=ASSET, digest=f"sha256:{DIGEST}", size=len(BODY),
                 updated_at="2026-12-14T03:57:53Z", state="uploaded")
    asset.update(overrides)
    return dict(id=123, tag_name="models", draft=False, assets=[asset])


def fake_response(code, fields, body):
    headers = Message()
    for name, value in (fields.items() if isinstance(fields, dict) else fields):
        headers[name] = str(value)
    response = io.BytesIO(body)
    response.status = code
    response.headers = headers
    return response


class FakeHTTP:
    def __init__(self, *responses):
        self.responses = list(responses)
        self.calls = []

    @contextmanager
    def __call__(self, method, url, **kwargs):
        self.calls.append((method, url, kwargs))
        with fake_response(*self.responses.pop(0)) as body:
            yield m.Response(body.status, body.headers, body)


def api(data, headers=None, code=200):
    body = json.dumps(data).encode()
    return code, {"Content-Length": len(body), **(headers or {})}, body


def download(body=BODY, **fields):
    return 200, {"Content-Length": len(body), **fields}, body


class CatalogTests(unittest.TestCase):
    def test_exact_size_before_named_models_with_visibility(self):
        for modifier in ("", "private ", "internal ", "public ", "protected "):
            with self.subTest(modifier=modifier):
                scope = "class Models {\n" if modifier == "protected " else ""
                source = f'''{scope}val FIRST = Model("First", "first", 1, "Test",
    sha256 = "{DIGEST}", sourceUrl = "{BASE}/first.tar.bz2")
// exact 12,345-byte tar.bz2
{modifier}val TEST = Model("Test", "model", 1, "Test",
    sha256 = "{DIGEST}", sourceUrl = "{BASE}/{ASSET}")
val MODEL_CATALOG = listOf(FIRST, TEST)
{'}' if scope else ''}
'''
                first, pin = parse_catalog(source, staged=True)
                self.assertIsNone(first.size)
                self.assertEqual(pin.size, 12345)

    def test_unsupported_named_model_modifiers_fail_closed(self):
        for prefix in ("public final", "final private", "override", "@Marker", '@pkg.Marker("value")',
                       '@get:[Marker Other("value")]'):
            with self.subTest(prefix=prefix), self.assertRaises(CatalogError):
                parse_catalog(f'''// exact 12,345-byte tar.bz2
{prefix}
val TEST = Model("Test", "model", 1, "Test",
    sha256 = "{DIGEST}", sourceUrl = "{BASE}/{ASSET}")
val MODEL_CATALOG = listOf(TEST)
''', staged=True)

    def test_model_token_at_start_does_not_use_last_token_as_predecessor(self):
        source = f'''Model()
val MODEL_CATALOG = listOf(Model("Test", "model", 1, "Test",
    sha256 = "{DIGEST}", sourceUrl = "{BASE}/{ASSET}"))
; class
'''
        with self.assertRaisesRegex(CatalogError, "unrecognized Model construction"):
            parse_catalog(source, staged=True)

    def test_base_url_token_at_start_does_not_use_last_token_as_predecessor(self):
        source = f'''BASE_URL
val MODEL_CATALOG = listOf(Model("Test", "model", 1, "Test",
    sha256 = "{DIGEST}", sourceUrl = "{BASE}/{ASSET}"))
; val
'''
        pin, = parse_catalog(source, staged=True)
        self.assertEqual(pin.url, f"{BASE}/{ASSET}")

    def test_checked_out_and_staged_coverage(self):
        pins = parse_catalog(CHECKED_OUT_CATALOG.read_text())
        # Runtime pins recorded from the owner's byte-parity evidence, independently of the parser.
        expected = []
        companion_sets = (
            ("sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8",
             "csukuangfj", "47ae16ffe8296c615b38407145d645adf5f9e8c0", (
                ("encoder.int8.onnx", 653312901,
                 "269c3819b33395c9a85b68afa6378d76cb52ccb2f38cb9e657285c23e0a1ebe8"),
                ("decoder.int8.onnx", 11845274,
                 "0222a86147299d4dee90edf95b6d13827edb42ad8b7c9cf0b2582f030937c0b5"),
                ("joiner.int8.onnx", 6355277,
                 "cbd02f3696e9944970111fb439d9c3fd365a80374565f13f2b9c7007d253fc98"),
                ("tokens.txt", 93939,
                 "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d"),
            )),
            ("sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8",
             "csukuangfj", "9077164e0d3dd1d5353743e89ceaa1d3a770838c", (
                ("encoder.int8.onnx", 132678643,
                 "7a75b4e2a5857a6dcc0819503bbe3fad66943db4a3ccf21d3f27c633667d303f"),
                ("decoder.int8.onnx", 74437848,
                 "e41a2ab9c0c2fe81a1e8ade5a45fb02a74bc4db7d1f91b89a54a25e2cf79cba2"),
                ("tokens.txt", 53555,
                 "2dae6fc7815f9640645e0c765522b278ee0cef49b482d91f6913e334628d3e77"),
            )),
            ("sherpa-onnx-streaming-zipformer-en-kroko-2025-08-06",
             "csukuangfj", "572aaf4e2e0c603c3fc2a574d096e755a178faa1", (
                ("encoder.onnx", 70092599,
                 "d4881c57449d581e0770fd53fa66c2fdc6cd167d92ece7c715e603defc96d9d4"),
                ("decoder.onnx", 617488,
                 "455ba38466fce8d5a57e7db68a323b684079ca4d9e1dd93a740d9b2429aae3b1"),
                ("joiner.onnx", 336817,
                 "d406f616736350e2a7df3e39398b78eb2fc1a2ca6973a19d3853fa3227e25b52"),
                ("tokens.txt", 6310,
                 "396dbeb5f4858875690716084f54e90d339679d0ba3e6b5b584f3d7589254d2d"),
            )),
            ("sherpa-onnx-nemo-parakeet-unified-en-0.6b-int8-non-streaming",
             "csukuangfj2", "8c3a10fb13408c7a7054f6898958bf1c64a8d6c7", (
                ("encoder.int8.onnx", 654040552,
                 "6716910b7a0833997fec7a410494c995d70124001a0e9b66d6370d6aced577e0"),
                ("decoder.int8.onnx", 7257753,
                 "a5e223392c90e75f8144cdb5eb95af7625db389e39edef2bd1a9c872b3298fe6"),
                ("joiner.int8.onnx", 1735860,
                 "869f43f7d24595c55581ad3bf249a935fb8a71389fbdaa7504b9f46f93140f8a"),
                ("tokens.txt", 8952,
                 "dc0b4584ab2e4ddbf888425c076c61b736e7356a015250db7d307e6f1a8188ff"),
            )),
        )
        for archive, owner, revision, files in companion_sets:
            for name, size, digest in files:
                expected.append((archive, "hf-tree",
                                 f"https://huggingface.co/{owner}/{archive}/resolve/{revision}/{name}",
                                 digest, size))

        github = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models"
        hf = "https://huggingface.co"
        expected.extend([
            ("sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8", "github",
             f"{github}/sherpa-onnx-nemo-parakeet_tdt_ctc_110m-en-36000-int8.tar.bz2",
             "17f945007b52ccd8b7200ffc7c5652e9e8e961dfdf479cefcabd06cf5703630b", None),
            ("silero-vad", "github", f"{github}/silero_vad.onnx",
             "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6", 643854),
            ("mumble-cleanup-2stage-q4_0", "hf-tree",
             f"{hf}/trevornk/mumble-cleanup-2stage-GGUF/resolve/"
             "8df53d19ed2578c42b5909b9970a288c841d47ee/mumble-cleanup-2stage-q4_0.gguf",
             "000efc700d74636bc3885afe1d8f32dbb3fe813b8198dea79d8fd73efcc2c711", 352154912),
            ("lfm2.5-350m-q4_0", "hf-tree",
             f"{hf}/LiquidAI/LFM2.5-350M-GGUF/resolve/"
             "657e078c94084481950a2d555a941481f715536b/LFM2.5-350M-Q4_0.gguf",
             "85e32858daafad55b7bcd6b97a1343ee0661188e8036f9862d14d6b563142f50", None),
        ])
        self.assertCountEqual([(p.archive, p.kind, p.url, p.digest, p.size) for p in pins], expected)
        staged = parse_catalog(STAGED.read_text(), staged=True)
        self.assertEqual(len(staged), 4)
        self.assertEqual({p.kind for p in staged}, {"hf-tree"})
        self.assertEqual(len({p.revision for p in staged}), 1)

    def test_rejects_unsupported_shapes(self):
        source = CHECKED_OUT_CATALOG.read_text()
        for bad in [
            source.replace("listOf(STREAMING_MODEL)", "buildList { add(STREAMING_MODEL) }"),
            source.replace("listOf(STREAMING_MODEL)", "listOf(STREAMING_MODEL) + extra"),
            source.replace("listOf(STREAMING_MODEL)", "listOf(STREAMING_MODEL, UNKNOWN)"),
            source.replace("streamingModelType = ", "newSource = ", 1),
            source.replace("https://huggingface.co/LiquidAI", "https://unknown.invalid/LiquidAI"),
            source + "\nval EXTRA_CATALOG = listOf(STREAMING_MODEL)\n",
            source + '\nval MISSED = Model("Other", "other", 1, "Other")\n',
        ]:
            with self.subTest(bad=bad[-95:]), self.assertRaises(CatalogError):
                parse_catalog(bad)
        with self.assertRaises(CatalogError):
            parse_catalog(STAGED.read_text().replace("47ae16ffe8296c615b38407145d645adf5f9e8c0", "main"), staged=True)


class ProbeTests(unittest.TestCase):
    def test_json_and_canary_share_response_framing_rules(self):
        body = api(release())[2]
        pin = github_pin(len(body))
        pin = replace(pin, digest=hashlib.sha256(body).hexdigest())
        length = ("Content-Length", len(body))
        chunked = ("Transfer-Encoding", "chunked")
        for fields, status in [
            ([length], "ok"),
            ([length, ("Content-Encoding", "Identity")], "ok"),
            ([("Transfer-Encoding", "Chunked"), ("Content-Encoding", "identity")], "ok"),
            ([], "unknown"),
            ([("Content-Length", len(body) + 1)], "unknown"),
            ([("Content-Length", f"{len(body)}, {len(body)}")], "unknown"),
            ([("Content-Length", "0")], "unknown"),
            ([("Content-Length", "")], "unknown"),
            ([("Content-Length", ""), chunked], "unknown"),
            ([length, ("Transfer-Encoding", "")], "unknown"),
            ([length, chunked], "unknown"),
            ([("Transfer-Encoding", "gzip")], "unknown"),
            ([("Transfer-Encoding", "identity, chunked")], "unknown"),
            ([length, ("Content-Encoding", "gzip")], "unknown"),
            ([length, ("Content-Encoding", "")], "unknown"),
            ([length, ("Content-Encoding", "identity, identity")], "unknown"),
            ([length, ("Content-Range", "bytes 0-1/2")], "unknown"),
            ([length, ("Content-Range", "")], "unknown"),
            ([length, ("content-length", len(body))], "unknown"),
            ([chunked, ("transfer-encoding", "chunked")], "unknown"),
            ([length, ("Content-Encoding", "identity"), ("content-encoding", "identity")], "unknown"),
            ([length, ("Content-Range", ""), ("content-range", "")], "unknown"),
        ]:
            with self.subTest(fields=fields):
                fixture = (200, fields, body)
                http = FakeHTTP(fixture, fixture)
                result, = m.probe([github_pin()], http)
                self.assertEqual((result.status, m.canary(pin, FakeHTTP(fixture)).status), (status, status))
                self.assertEqual(len(http.calls), 1 if status == "ok" else 2)

    def test_json_rejects_missing_invalid_or_oversized_length_before_reading(self):
        for fields in ({}, {"Content-Length": ""}, {"Content-Length": m.API_BYTES + 1}):
            with self.subTest(fields=fields):
                with fake_response(200, fields, b"{}") as body, patch.object(
                    body, "read", side_effect=AssertionError("unexpected body read")
                ) as read:
                    with self.assertRaises(m.ProbeError):
                        m.read_json(m.Response(body.status, body.headers, body))
                    read.assert_not_called()

    def test_duplicate_api_fields_stay_unknown(self):
        code, fields, body = api(release())
        next_link = '<https://example.invalid>; rel="next"'
        duplicate_id = body.replace(b'"id": 123', b'"id": 123, "id": 123')
        duplicate_state = body.replace(b'"state": "uploaded"', b'"state": "uploaded", "state": "uploaded"')
        fixtures = [
            (code, [*fields.items(), ("Link", next_link), ("link", next_link)], body),
            (code, {"Content-Length": len(duplicate_id)}, duplicate_id),
            (code, {"Content-Length": len(duplicate_state)}, duplicate_state),
        ]
        for response in fixtures:
            with self.subTest(response=response):
                result, = m.probe([github_pin()], FakeHTTP(response, response))
                self.assertEqual(result.status, "unknown")
                self.assertIn("attempt 2", result.detail)

        linked = [("X-Linked-ETag", f'"{DIGEST}"'), ("X-Linked-Size", len(BODY)), ("X-Repo-Commit", REVISION)]
        for name, value in linked + [("X-Error-Code", "EntryNotFound")]:
            with self.subTest(header=name):
                code = 404 if name == "X-Error-Code" else 302
                fields = [] if code == 404 else [(key, val) for key, val in linked if key != name]
                response = code, fields + [(name, value), (name.lower(), value)], b""
                result, = m.probe([hf_pin()], FakeHTTP(response, response))
                self.assertEqual(result.status, "unknown")
                self.assertIn("duplicate response header", result.detail)

    def test_json_byte_cap_includes_chunked_bodies(self):
        code, _, body = api(release())
        fields = {"Transfer-Encoding": "chunked"}
        for padding, status in [(b"", "ok"), (b" ", "unknown")]:
            with self.subTest(padding=padding), patch.object(m, "API_BYTES", len(body)):
                response = code, fields, body + padding
                result, = m.probe([github_pin()], FakeHTTP(response, response))
                self.assertEqual(result.status, status)

    def test_stdlib_decodes_chunked_body_and_reports_incomplete_stream(self):
        body = b"{}"
        pin = replace(github_pin(len(body)), digest=hashlib.sha256(body).hexdigest())
        for ending, status in ((b"0\r\n\r\n", "ok"), (b"", "unknown")):
            with self.subTest(complete=bool(ending)):
                wire = b"HTTP/1.1 200 OK\r\nTransfer-Encoding: Chunked\r\n\r\n2\r\n" + body + b"\r\n" + ending

                @contextmanager
                def request(method, url, **kwargs):
                    socket = SimpleNamespace(makefile=lambda mode: io.BytesIO(wire))
                    with m.http.client.HTTPResponse(socket) as response:
                        response.begin()
                        yield m.Response(response.status, response.headers, response)

                self.assertEqual(m.canary(pin, request).status, status)
                with request("GET", pin.url) as response:
                    if ending:
                        self.assertEqual(m.read_json(response), {})
                    else:
                        with self.assertRaises(m.http.client.IncompleteRead):
                            m.read_json(response)

    def test_metadata_deadline_preserves_verified_results(self):
        clock = SimpleNamespace(monotonic=lambda: now)
        now = 0
        github = github_pin()
        absent = replace(github, path="other.tar.bz2", url=BASE + "/other.tar.bz2")
        http = FakeHTTP(api(release()))
        budgets = []

        @contextmanager
        def elapsed(seconds):
            nonlocal now
            budgets.append(seconds)
            yield
            now = m.METADATA_SECONDS

        with patch.object(m, "time", clock), patch.object(m, "time_limit", elapsed):
            verified, blocked, later = m.probe([github, absent, hf_pin()], http)
        self.assertEqual(verified.status, "ok")
        for result in (blocked, later):
            self.assertEqual(result.status, "unknown")
            self.assertEqual(result.detail, "metadata run budget exceeded (attempt 1)")
        self.assertEqual(budgets, [m.API_SECONDS])
        self.assertEqual(len(http.calls), 1)

    def test_tiny_remaining_budget_arms_a_minimum_effective_timer(self):
        with patch.object(m.time, "monotonic", return_value=0), patch.object(m.signal, "setitimer") as timer:
            with m.api_budget(1e-9):
                timer.assert_called_once_with(m.signal.ITIMER_REAL, 1e-6)
            self.assertEqual(timer.call_count, 2)
            timer.assert_called_with(m.signal.ITIMER_REAL, 0)

    def test_release_healthy_wrong_digest_wrong_exact_size_and_timestamp(self):
        for data, status in [
            (release(), "ok"),
            (release(digest="sha256:" + OTHER), "mismatch"),
            (release(size=99), "mismatch"),
            (release(updated_at="arbitrary upstream text"), "unknown"),
            (release(digest=None), "unknown"),
        ]:
            with self.subTest(status=status, asset=data["assets"][0]):
                http = FakeHTTP(api(data), api(data))
                result = m.probe([github_pin()], http)[0]
                self.assertEqual(result.status, status)
                self.assertEqual(len(http.calls), 2 if status == "unknown" else 1)
                self.assertNotIn("arbitrary upstream text", result.detail)
        result = m.probe([github_pin(None)], FakeHTTP(api(release(size=99))))[0]
        self.assertEqual(result.status, "ok")
        self.assertIn("2026-12-14T03:57:53Z", result.detail)

    def test_complete_listing_vs_partial_or_api_failure(self):
        empty = release()
        empty["assets"] = []
        for responses, status in [
            ([api([])], "missing"),
            ([api([], {"Link": "<https://unknown.invalid>; rel=\"next\""}), api({}, code=503),
              api(empty), api({}, code=503)], "unknown"),
            ([api({"message": "Not Found"}, code=404)], "unknown"),
        ]:
            initial = [api(empty)] if responses[0][0] == 200 else []
            http = FakeHTTP(*(initial + responses + responses))
            self.assertEqual(m.probe([github_pin()], http)[0].status, status)

    def test_partial_asset_pages_preserve_verified_entries(self):
        current = github_pin()
        absent = replace(current, path="other.tar.bz2", url=BASE + "/other.tar.bz2")
        next_page = {"Link": '<https://example.invalid>; rel="next"'}
        http = FakeHTTP(api(release()), api([], next_page), api({}, code=503),
                        api(release()), api([], next_page), api({}, code=503))
        self.assertEqual([r.status for r in m.probe([current, absent], http)], ["ok", "unknown"])
        self.assertEqual(len(http.calls), 6)
        self.assertTrue(all(url.startswith("https://api.github.com/") for _, url, _ in http.calls))

    def test_asset_page_limit_keeps_unresolved_pin_unknown(self):
        empty = {**release(), "assets": []}
        page = api([], {"Link": '<https://example.invalid>; rel="next"'})
        http = FakeHTTP(*([api(empty)] + [page] * 10) * 2)
        result, = m.probe([github_pin()], http)
        self.assertEqual(result.status, "unknown")
        self.assertEqual(result.detail, "release asset pagination exceeded limit (attempt 2)")
        expected = [f"?per_page=100&page={page}" for page in range(1, 11)]
        self.assertEqual([url[url.index("?"):] for _, url, _ in http.calls if "?" in url], expected * 2)

    def test_head_retry_and_authoritative_missing(self):
        headers = {"X-Linked-ETag": f'"{DIGEST}"', "X-Linked-Size": len(BODY), "X-Repo-Commit": REVISION}
        for responses, status, calls in [
            ([(503, {}, b""), (302, headers, b"")], "ok", 2),
            ([(404, {"X-Error-Code": "EntryNotFound"}, b"")], "missing", 1),
            ([(404, {"X-Error-Code": "RepoNotFound"}, b"")] * 2, "unknown", 2),
            ([(302, {**headers, "X-Linked-ETag": '"broken"'}, b"")] * 2, "unknown", 2),
            ([(302, {**headers, "X-Linked-ETag": f'"{OTHER}"'}, b"")], "mismatch", 1),
        ]:
            http = FakeHTTP(*responses)
            self.assertEqual(m.probe([hf_pin()], http)[0].status, status)
            self.assertEqual(len(http.calls), calls)

    def test_immutable_tree_with_lfs_and_plain_file(self):
        lfs = hf_pin(REVISION)
        plain = hf_pin(REVISION, "tokens.txt")
        tree = [
            dict(type="file", oid=REVISION, path=lfs.path, size=len(BODY),
                 lfs={"oid": DIGEST, "size": len(BODY)}),
            dict(type="file", oid=REVISION, path=plain.path, size=len(BODY)),
        ]
        http = FakeHTTP(api(tree), download())
        self.assertEqual([v.status for v in m.probe([lfs, plain], http)], ["ok", "ok"])
        self.assertIn(f"/tree/{REVISION}", http.calls[0][1])
        self.assertEqual(http.calls[1][:2], ("GET", plain.url))
        for responses, status in [
            ([api(tree[:1])], "missing"),
            ([api(tree[:1], {"Link": '<https://evil.invalid>; rel="next"'})] * 2, "unknown"),
            ([api([{"type": "unexpected"}])] * 2, "unknown"),
        ]:
            self.assertEqual(m.probe([plain], FakeHTTP(*responses))[0].status, status)

    def test_canary_hashes_complete_bytes_and_refuses_partial(self):
        pin = github_pin()
        for response, verdict in [
            (download(), "ok"),
            (download(b"x" * len(BODY)), "mismatch"),
            (download(BODY[:-1], **{"Content-Length": str(len(BODY))}), "unknown"),
            ((206, {"Content-Length": len(BODY)}, BODY), "unknown"),
            (download(**{"Content-Length": m.CANARY_BYTES + 1}), "unknown"),
            ((200, {"Transfer-Encoding": "chunked"}, BODY), "ok"),
            (download(**{"Transfer-Encoding": "chunked"}), "unknown"),
            ((200, {}, BODY), "unknown"),
        ]:
            http = FakeHTTP(response)
            result = m.canary(pin, http)
            self.assertEqual(result.status, verdict)
            self.assertEqual(http.calls[0][:2], ("GET", pin.url))
        self.assertIn(DIGEST, m.canary(pin, FakeHTTP(download())).detail)

    def test_streamed_byte_caps_propagate_unknown(self):
        pin = hf_pin(REVISION, "tokens.txt")
        row = dict(type="file", oid=REVISION, path=pin.path, size=len(BODY))
        overflow = (200, {"Transfer-Encoding": "chunked"}, BODY + b"x")
        with patch.object(m, "CANARY_BYTES", len(BODY)), patch.object(m, "SMALL_BLOB_BYTES", len(BODY)):
            canary = m.canary(pin, FakeHTTP(overflow))
            metadata, = m.probe([pin], FakeHTTP(api([row]), overflow, api([row]), overflow))
        self.assertEqual(canary.status, "unknown")
        self.assertEqual(canary.detail, "download exceeds byte budget")
        self.assertEqual(metadata.status, "unknown")
        self.assertEqual(metadata.detail, "download exceeds byte budget (attempt 2)")

    def test_canary_deadline_propagates_unknown(self):
        @contextmanager
        def timed_out(*args, **kwargs):
            m._alarm(None, None)
            yield

        with patch.object(m, "time_limit", wraps=m.time_limit) as limit:
            result = m.canary(github_pin(), timed_out)
        limit.assert_called_once_with(m.CANARY_SECONDS)
        self.assertEqual((result.status, result.detail), ("unknown", "time budget exceeded"))

    @contextmanager
    def https_responses(self, *fixtures):
        calls, responses = [], iter(fixtures)

        class Connection:
            def __init__(self, host, timeout):
                self.host = host

            def request(self, method, target, headers):
                calls.append((self.host, method, target, headers))
                self.response = fake_response(*next(responses))

            def getresponse(self):
                return self.response

            def close(self):
                self.response.close()

        with patch.object(m.http.client, "HTTPSConnection", Connection):
            yield calls

    def test_download_redirect_scope_and_fixed_anonymous_headers(self):
        cdn = "https://us.aws.cdn.hf.co/item?signature=discard"
        cache = "/api/resolve-cache/models/owner/model/main/weight.gguf"
        gh_cdn = "https://release-assets.githubusercontent.com/fixture"
        for pin, location, final, hosts, status in [
            (hf_pin(), cdn, download(), ["huggingface.co", "us.aws.cdn.hf.co"], "ok"),
            (hf_pin(), cache, download(), ["huggingface.co", "huggingface.co"], "ok"),
            (github_pin(), gh_cdn, download(), ["github.com", "release-assets.githubusercontent.com"], "ok"),
            (hf_pin(), cache + ".other", None, ["huggingface.co"], "unknown"),
            (hf_pin(), "https://us.aws.cdn.hf.co.example.invalid/fixture", None, ["huggingface.co"], "unknown"),
            (hf_pin(), "http://us.aws.cdn.hf.co/fixture", None, ["huggingface.co"], "unknown"),
            (hf_pin(), gh_cdn, None, ["huggingface.co"], "unknown"),
            (github_pin(), cdn, None, ["github.com"], "unknown"),
            (hf_pin(), cdn, (302, {"Location": cdn}, b""), ["huggingface.co", "us.aws.cdn.hf.co"], "unknown"),
            (hf_pin(), [("Location", cdn), ("location", cdn)], None, ["huggingface.co"], "unknown"),
        ]:
            with self.subTest(pin=pin.kind, location=location, final=final):
                fields = {"Location": location} if isinstance(location, str) else location
                fixtures = [(302, fields, b"")] + ([final] if final is not None else [])
                with self.https_responses(*fixtures) as calls:
                    verdict = m.canary(pin)
                self.assertEqual(verdict.status, status)
                self.assertEqual([host for host, _, _, _ in calls], hosts)
                self.assertNotIn("discard", verdict.detail)
                for _, method, _, headers in calls:
                    self.assertEqual(method, "GET")
                    self.assertEqual(headers, {"User-Agent": "Ramblr-model-monitor/1", "Accept": "*/*",
                                               "Accept-Encoding": "identity", "Cache-Control": "no-cache"})
                if location == cache:
                    self.assertEqual(calls[-1][2], cache)

    def test_metadata_does_not_follow_redirects(self):
        fields = {"Location": "https://us.aws.cdn.hf.co/fixture", "X-Linked-ETag": f'"{DIGEST}"',
                  "X-Linked-Size": len(BODY), "X-Repo-Commit": REVISION}
        redirect = 302, fields, b""
        with self.https_responses(redirect) as calls:
            result, = m.probe([hf_pin()])
        self.assertEqual(result.status, "ok")
        self.assertEqual([call[:3] for call in calls], [("huggingface.co", "HEAD", "/owner/model/resolve/main/weight.gguf")])
        with self.https_responses(redirect, redirect) as calls:
            result, = m.probe([github_pin()])
        self.assertEqual((result.status, result.detail), ("unknown", "HTTP 302 (attempt 2)"))
        self.assertEqual([call[:2] for call in calls], [("api.github.com", "GET")] * 2)

    def test_rotation_and_output(self):
        pins = [github_pin(), hf_pin(), hf_pin(REVISION)]
        first = date(2026, 12, 20)
        picks = [m.weekly_pick(pins, first + timedelta(weeks=i)) for i in range(4)]
        self.assertEqual(len(set(picks[:3])), 3)
        self.assertEqual(picks[0], picks[3])
        self.assertIsNone(m.weekly_pick(pins, first + timedelta(days=1)))
        healthy = io.StringIO()
        with redirect_stdout(healthy):
            code = m.emit([m.Result(pins[0], "ok", "fixture")], None, report=False)
        self.assertEqual((code, healthy.getvalue()), (0, ""))
        alert = io.StringIO()
        with redirect_stdout(alert):
            code = m.emit([m.Result(pins[0], "mismatch", "expected digest")], None, report=False)
        self.assertEqual(code, 0)
        self.assertIn("repin", alert.getvalue().lower())


if __name__ == "__main__":
    unittest.main()
