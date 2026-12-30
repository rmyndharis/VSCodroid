#!/usr/bin/env python3
"""Offline tests for scripts/publish-google-play.py and scripts/check-play-whatsnew.py.

    test-publish-google-play.py

Spins up a local loopback HTTP server emulating GitHub Actions OIDC, Google STS,
IAM Credentials, and Google Play Android Developer API v3 (including multi-chunk
HTTP 308 resumable uploads, mid-upload 503 recovery via Content-Range probes,
changesNotSentForReview=auto fallback on draft edits, versionCode mismatch
rejection with uncommitted-edit cleanup, and local dry-run validation).
"""

from __future__ import annotations

import hashlib
import http.server
import importlib.util
import json
import os
import pathlib
import re
import subprocess
import sys
import tempfile
import threading
import urllib.parse
import zipfile

SCRIPT_DIR = pathlib.Path(__file__).resolve().parent
PUBLISH_SCRIPT = SCRIPT_DIR / "publish-google-play.py"
WHATSNEW_SCRIPT = SCRIPT_DIR / "check-play-whatsnew.py"

WIF_PROVIDER = (
    "projects/123456789012/locations/global/workloadIdentityPools/"
    "github-actions/providers/github-provider"
)
SERVICE_ACCOUNT = "play-publisher@example-project.iam.gserviceaccount.com"
CHUNK_SIZE = 256 * 1024  # Minimum valid Google resumable chunk size for fast multi-chunk tests.


def _make_fake_aab(path: pathlib.Path, extra_size: int = 600 * 1024) -> bytes:
    """Create a valid ZIP carrying BundleConfig.pb and base/manifest/AndroidManifest.xml."""
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_STORED) as zf:
        zf.writestr("BundleConfig.pb", b"\x08\x01")
        zf.writestr("base/manifest/AndroidManifest.xml", b"fake-manifest")
        zf.writestr("base/assets/payload.bin", os.urandom(extra_size))
    return path.read_bytes()


def _make_fake_symbols(path: pathlib.Path) -> bytes:
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_STORED) as zf:
        zf.writestr("arm64-v8a/libvscodroid.so.sym", b"SYM" * 1024)
    return path.read_bytes()


def _make_fake_mapping(path: pathlib.Path) -> bytes:
    text = (
        "# compiler: R8\n"
        "# pg_map_id: deadbeef\n"
        "com.vscodroid.MainActivity -> com.vscodroid.MainActivity:\n"
        "    1:1:void onCreate(android.os.Bundle):10:10 -> onCreate\n"
    )
    path.write_text(text, encoding="utf-8")
    return path.read_bytes()


def _make_whatsnew_dir(base: pathlib.Path) -> pathlib.Path:
    d = base / "whatsnew"
    d.mkdir(parents=True, exist_ok=True)
    (d / "whatsnew-en-US").write_text("What's new in 1.14.1:\n- Stability fixes\n", encoding="utf-8")
    (d / "whatsnew-id").write_text("Yang baru di 1.14.1:\n- Perbaikan stabilitas\n", encoding="utf-8")
    return d


class MockGoogleState:
    def __init__(self, version_code: int = 27) -> None:
        self.version_code = version_code
        self.fail_bundle_chunk_once = False
        self.require_not_sent_for_review = False
        self.fail_track_update = False
        self.existing_bundles: list[dict] = []

        self.oidc_audiences: list[str] = []
        self.sts_requests: list[dict] = []
        self.iam_requests: list[dict] = []
        self.uploaded_bundles: dict[str, bytes] = {}
        self.uploaded_mappings: dict[str, bytes] = {}
        self.uploaded_symbols: dict[str, bytes] = {}
        self.track_updates: list[tuple[str, dict]] = []
        self.commits: list[tuple[str, str]] = []
        self.deleted_edits: list[str] = []

        self._sessions: dict[str, dict] = {}
        self._next_edit = 1
        self._next_upload = 1
        self._chunk_failed_once = False


def _start_mock_server(state: MockGoogleState) -> tuple[http.server.ThreadingHTTPServer, str]:
    content_range_re = re.compile(r"^bytes (\d+)-(\d+)/(\d+)$")
    probe_range_re = re.compile(r"^bytes \*/(\d+)$")

    class Handler(http.server.BaseHTTPRequestHandler):
        def log_message(self, fmt: str, *args) -> None:
            pass

        def _send_json(self, code: int, payload: dict, extra_headers: dict[str, str] | None = None) -> None:
            raw = json.dumps(payload).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(raw)))
            for k, v in (extra_headers or {}).items():
                self.send_header(k, v)
            self.end_headers()
            self.wfile.write(raw)

        def _read_body(self) -> bytes:
            length = int(self.headers.get("Content-Length") or "0")
            return self.rfile.read(length) if length > 0 else b""

        def do_GET(self) -> None:
            parsed = urllib.parse.urlparse(self.path)
            if parsed.path == "/github/oidc":
                if self.headers.get("Authorization") != "Bearer gh-oidc-req-token":
                    self._send_json(401, {"error": {"message": "bad github request token"}})
                    return
                qs = urllib.parse.parse_qs(parsed.query)
                state.oidc_audiences.append(qs.get("audience", [""])[0])
                self._send_json(200, {"value": "fake.github.jwt"})
                return
            if re.fullmatch(
                r"/androidpublisher/v3/applications/com\.vscodroid/edits/[^/]+/bundles",
                parsed.path,
            ):
                if self.headers.get("Authorization") != "Bearer fake-play-oauth-token":
                    self._send_json(401, {"error": {"message": "bad auth on bundles.list"}})
                    return
                self._send_json(200, {"bundles": state.existing_bundles})
                return
            self._send_json(404, {"error": {"message": f"unexpected GET {self.path}"}})

        def do_POST(self) -> None:
            parsed = urllib.parse.urlparse(self.path)
            body = self._read_body()

            if parsed.path == "/sts/token":
                payload = json.loads(body.decode("utf-8"))
                state.sts_requests.append(payload)
                if payload.get("subjectToken") != "fake.github.jwt":
                    self._send_json(400, {"error_description": "wrong subjectToken"})
                    return
                self._send_json(200, {"access_token": "fake-sts-federated-token"})
                return

            if parsed.path.startswith("/v1/projects/-/serviceAccounts/") and parsed.path.endswith(":generateAccessToken"):
                if self.headers.get("Authorization") != "Bearer fake-sts-federated-token":
                    self._send_json(401, {"error": {"message": "bad sts token"}})
                    return
                payload = json.loads(body.decode("utf-8"))
                state.iam_requests.append({"path": parsed.path, "body": payload})
                self._send_json(200, {"accessToken": "fake-play-oauth-token"})
                return

            if self.headers.get("Authorization") != "Bearer fake-play-oauth-token":
                self._send_json(401, {"error": {"message": "missing or wrong play oauth token"}})
                return

            if parsed.path == "/androidpublisher/v3/applications/com.vscodroid/edits":
                edit_id = f"edit-{state._next_edit}"
                state._next_edit += 1
                self._send_json(200, {"id": edit_id, "expiryTimeSeconds": "9999999999"})
                return

            if parsed.path.startswith("/upload/androidpublisher/v3/applications/com.vscodroid/edits/"):
                qs = urllib.parse.parse_qs(parsed.query)
                if qs.get("uploadType") != ["resumable"]:
                    self._send_json(400, {"error": {"message": "expected uploadType=resumable"}})
                    return
                total_len = int(self.headers.get("X-Upload-Content-Length") or "0")
                uid = f"upload-{state._next_upload}"
                state._next_upload += 1
                if parsed.path.endswith("/bundles"):
                    kind = "bundle"
                elif parsed.path.endswith("/deobfuscationFiles/proguard"):
                    kind = "proguard"
                else:
                    kind = "symbols"
                state._sessions[uid] = {
                    "kind": kind,
                    "path": parsed.path,
                    "total": total_len,
                    "buf": bytearray(),
                }
                self.send_response(200)
                self.send_header("Location", f"/upload-session/{uid}")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return

            commit_match = re.fullmatch(
                r"/androidpublisher/v3/applications/com\.vscodroid/edits/([^/]+):commit",
                parsed.path,
            )
            if commit_match:
                edit_id = commit_match.group(1)
                state.commits.append((edit_id, parsed.query))
                if state.require_not_sent_for_review and "changesNotSentForReview=true" not in parsed.query:
                    self._send_json(
                        400,
                        {
                            "error": {
                                "message": (
                                    "Changes cannot be sent for review automatically. "
                                    "Please set the query parameter changesNotSentForReview to true."
                                )
                            }
                        },
                    )
                    return
                if not state.require_not_sent_for_review and "changesNotSentForReview=true" in parsed.query:
                    self._send_json(
                        400,
                        {"error": {"message": "The query parameter changesNotSentForReview must not be set."}},
                    )
                    return
                self._send_json(200, {"id": edit_id})
                return

            self._send_json(404, {"error": {"message": f"unexpected POST {self.path}"}})

        def do_PUT(self) -> None:
            parsed = urllib.parse.urlparse(self.path)
            body = self._read_body()

            if self.headers.get("Authorization") != "Bearer fake-play-oauth-token":
                self._send_json(401, {"error": {"message": "bad auth on PUT"}})
                return

            if parsed.path.startswith("/upload-session/"):
                uid = parsed.path.rsplit("/", 1)[-1]
                sess = state._sessions.get(uid)
                if sess is None:
                    self._send_json(404, {"error": {"message": "unknown upload session"}})
                    return
                cr = self.headers.get("Content-Range", "")
                probe = probe_range_re.fullmatch(cr)
                if probe:
                    received = len(sess["buf"])
                    self.send_response(308)
                    if received > 0:
                        self.send_header("Range", f"bytes=0-{received - 1}")
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return

                m = content_range_re.fullmatch(cr)
                if not m:
                    self._send_json(400, {"error": {"message": f"bad Content-Range {cr!r}"}})
                    return
                start, end, total = int(m.group(1)), int(m.group(2)), int(m.group(3))
                if total != sess["total"] or start != len(sess["buf"]) or (end - start + 1) != len(body):
                    self._send_json(400, {"error": {"message": "range mismatch"}})
                    return

                if (
                    sess["kind"] == "bundle"
                    and state.fail_bundle_chunk_once
                    and not state._chunk_failed_once
                    and start > 0
                ):
                    state._chunk_failed_once = True
                    # Simulate a transient 503 after accepting half the chunk or none of it.
                    self._send_json(503, {"error": {"message": "transient backend outage"}})
                    return

                sess["buf"].extend(body)
                if len(sess["buf"]) < total:
                    self.send_response(308)
                    self.send_header("Range", f"bytes=0-{len(sess['buf']) - 1}")
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return

                if sess["kind"] == "bundle":
                    state.uploaded_bundles[sess["path"]] = bytes(sess["buf"])
                    self._send_json(200, {"versionCode": state.version_code})
                elif sess["kind"] == "proguard":
                    state.uploaded_mappings[sess["path"]] = bytes(sess["buf"])
                    self._send_json(200, {"deobfuscationFile": {"symbolType": "proguard"}})
                else:
                    state.uploaded_symbols[sess["path"]] = bytes(sess["buf"])
                    self._send_json(200, {"deobfuscationFile": {"symbolType": "nativeCode"}})
                return

            track_match = re.fullmatch(
                r"/androidpublisher/v3/applications/com\.vscodroid/edits/([^/]+)/tracks/([^/]+)",
                parsed.path,
            )
            if track_match:
                if state.fail_track_update:
                    self._send_json(400, {"error": {"message": "simulated track update failure"}})
                    return
                payload = json.loads(body.decode("utf-8"))
                state.track_updates.append((track_match.group(2), payload))
                self._send_json(200, payload)
                return

            self._send_json(404, {"error": {"message": f"unexpected PUT {self.path}"}})

        def do_DELETE(self) -> None:
            parsed = urllib.parse.urlparse(self.path)
            m = re.fullmatch(r"/androidpublisher/v3/applications/com\.vscodroid/edits/([^/]+)", parsed.path)
            if m:
                state.deleted_edits.append(m.group(1))
                self.send_response(204)
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            self._send_json(404, {"error": {"message": f"unexpected DELETE {self.path}"}})

    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    host, port = server.server_address
    return server, f"http://{host}:{port}"


def _run_cli(args: list[str], extra_env: dict[str, str] | None = None) -> subprocess.CompletedProcess[str]:
    env = {
        k: v
        for k, v in os.environ.items()
        if k not in (
            "GCP_WIF_PROVIDER",
            "GCP_PLAY_SERVICE_ACCOUNT",
            "GOOGLE_PLAY_ACCESS_TOKEN",
            "ACTIONS_ID_TOKEN_REQUEST_URL",
            "ACTIONS_ID_TOKEN_REQUEST_TOKEN",
            "GITHUB_STEP_SUMMARY",
        )
    }
    if extra_env:
        env.update(extra_env)
    return subprocess.run(
        [sys.executable, str(PUBLISH_SCRIPT), *args],
        capture_output=True,
        text=True,
        env=env,
        check=False,
    )


def test_whatsnew_self_test() -> None:
    proc = subprocess.run(
        [sys.executable, str(WHATSNEW_SCRIPT), "--self-test"],
        capture_output=True,
        text=True,
        check=False,
    )
    assert proc.returncode == 0, f"check-play-whatsnew.py --self-test failed: {proc.stderr}"


def test_full_wif_resumable_upload_and_503_recovery(tmp: pathlib.Path) -> None:
    aab = tmp / "app-release.aab"
    mapping = tmp / "mapping.txt"
    symbols = tmp / "app-release-symbols.zip"
    whatsnew = _make_whatsnew_dir(tmp)
    aab_bytes = _make_fake_aab(aab, extra_size=600 * 1024)
    mapping_bytes = _make_fake_mapping(mapping)
    symbols_bytes = _make_fake_symbols(symbols)
    summary = tmp / "summary.md"

    state = MockGoogleState(version_code=27)
    state.fail_bundle_chunk_once = True
    server, base = _start_mock_server(state)
    try:
        proc = _run_cli(
            [
                "--package", "com.vscodroid",
                "--aab", str(aab),
                "--mapping", str(mapping),
                "--symbols", str(symbols),
                "--whatsnew-dir", str(whatsnew),
                "--track", "production",
                "--status", "draft",
                "--release-name", "1.14.1",
                "--expected-version-code", "27",
                "--changes-not-sent-for-review", "auto",
                "--sts-url", f"{base}/sts/token",
                "--iam-base-url", base,
                "--api-base-url", base,
                "--chunk-size", str(CHUNK_SIZE),
                "--retry-delay", "0.01",
            ],
            extra_env={
                "GCP_WIF_PROVIDER": WIF_PROVIDER,
                "GCP_PLAY_SERVICE_ACCOUNT": SERVICE_ACCOUNT,
                "ACTIONS_ID_TOKEN_REQUEST_URL": f"{base}/github/oidc?api-version=2.0",
                "ACTIONS_ID_TOKEN_REQUEST_TOKEN": "gh-oidc-req-token",
                "GITHUB_STEP_SUMMARY": str(summary),
            },
        )
        assert proc.returncode == 0, f"expected success, got {proc.returncode}:\n{proc.stdout}\n{proc.stderr}"
        assert state.oidc_audiences == [f"https://iam.googleapis.com/{WIF_PROVIDER}"]
        assert len(state.sts_requests) == 1
        assert state.sts_requests[0]["audience"] == f"//iam.googleapis.com/{WIF_PROVIDER}"
        assert state.sts_requests[0]["grantType"] == "urn:ietf:params:oauth:grant-type:token-exchange"
        assert state.sts_requests[0]["subjectTokenType"] == "urn:ietf:params:oauth:token-type:jwt"
        assert len(state.iam_requests) == 1
        assert SERVICE_ACCOUNT in urllib.parse.unquote(state.iam_requests[0]["path"])
        assert state.iam_requests[0]["body"]["scope"] == ["https://www.googleapis.com/auth/androidpublisher"]

        assert state._chunk_failed_once, "503 retry path was never triggered"
        assert list(state.uploaded_bundles.values()) == [aab_bytes], "uploaded AAB bytes mismatch"
        assert list(state.uploaded_mappings.keys()) == [
            "/upload/androidpublisher/v3/applications/com.vscodroid/edits/edit-1/apks/27/deobfuscationFiles/proguard"
        ]
        assert list(state.uploaded_mappings.values()) == [mapping_bytes], "uploaded mapping bytes mismatch"
        assert list(state.uploaded_symbols.keys()) == [
            "/upload/androidpublisher/v3/applications/com.vscodroid/edits/edit-1/apks/27/deobfuscationFiles/nativeCode"
        ]
        assert list(state.uploaded_symbols.values()) == [symbols_bytes], "uploaded symbols bytes mismatch"

        assert len(state.track_updates) == 1
        track_name, track_body = state.track_updates[0]
        assert track_name == "production"
        rel = track_body["releases"][0]
        assert rel["name"] == "1.14.1"
        assert rel["versionCodes"] == ["27"]
        assert rel["status"] == "draft"
        assert [n["language"] for n in rel["releaseNotes"]] == ["en-US", "id"]

        assert state.commits == [("edit-1", "")]
        assert state.deleted_edits == []

        # Ensure no secret token ever leaks into stdout, stderr, or job summary.
        combined = proc.stdout + proc.stderr + summary.read_text(encoding="utf-8")
        for secret in ("gh-oidc-req-token", "fake.github.jwt", "fake-sts-federated-token", "fake-play-oauth-token"):
            assert secret not in combined, f"secret token leaked into output: {secret}"
        assert "versionCode" in summary.read_text(encoding="utf-8") or "Version code" in summary.read_text(encoding="utf-8")
        assert "**ProGuard mapping uploaded:** `yes`" in summary.read_text(encoding="utf-8")
    finally:
        server.shutdown()
        server.server_close()


def test_auto_changes_not_sent_for_review_fallback(tmp: pathlib.Path) -> None:
    aab = tmp / "auto.aab"
    whatsnew = _make_whatsnew_dir(tmp)
    _make_fake_aab(aab, extra_size=1024)

    state = MockGoogleState(version_code=27)
    state.require_not_sent_for_review = True
    server, base = _start_mock_server(state)
    try:
        proc = _run_cli(
            [
                "--aab", str(aab),
                "--whatsnew-dir", str(whatsnew),
                "--track", "production",
                "--status", "draft",
                "--changes-not-sent-for-review", "auto",
                "--access-token", "fake-play-oauth-token",
                "--api-base-url", base,
                "--chunk-size", str(CHUNK_SIZE),
            ]
        )
        assert proc.returncode == 0, f"expected auto fallback to succeed:\n{proc.stdout}\n{proc.stderr}"
        assert state.commits == [("edit-1", ""), ("edit-1", "changesNotSentForReview=true")]
        assert state.deleted_edits == []
    finally:
        server.shutdown()
        server.server_close()


def test_version_code_mismatch_aborts_and_deletes_edit(tmp: pathlib.Path) -> None:
    aab = tmp / "mismatch.aab"
    whatsnew = _make_whatsnew_dir(tmp)
    _make_fake_aab(aab, extra_size=1024)

    state = MockGoogleState(version_code=99)
    server, base = _start_mock_server(state)
    try:
        proc = _run_cli(
            [
                "--aab", str(aab),
                "--whatsnew-dir", str(whatsnew),
                "--expected-version-code", "27",
                "--access-token", "fake-play-oauth-token",
                "--api-base-url", base,
                "--chunk-size", str(CHUNK_SIZE),
            ]
        )
        assert proc.returncode != 0, "versionCode mismatch should fail"
        assert "expected 27" in proc.stderr
        assert state.commits == [], "mismatched versionCode must never commit"
        assert state.deleted_edits == ["edit-1"], "uncommitted edit must be cleaned up"
    finally:
        server.shutdown()
        server.server_close()


def test_track_failure_deletes_edit(tmp: pathlib.Path) -> None:
    aab = tmp / "trackfail.aab"
    whatsnew = _make_whatsnew_dir(tmp)
    _make_fake_aab(aab, extra_size=1024)

    state = MockGoogleState(version_code=27)
    state.fail_track_update = True
    server, base = _start_mock_server(state)
    try:
        proc = _run_cli(
            [
                "--aab", str(aab),
                "--whatsnew-dir", str(whatsnew),
                "--access-token", "fake-play-oauth-token",
                "--api-base-url", base,
                "--chunk-size", str(CHUNK_SIZE),
            ]
        )
        assert proc.returncode != 0
        assert state.commits == []
        assert state.deleted_edits == ["edit-1"]
    finally:
        server.shutdown()
        server.server_close()


def test_cli_validation_and_dry_run(tmp: pathlib.Path) -> None:
    aab = tmp / "valid.aab"
    whatsnew = _make_whatsnew_dir(tmp)
    _make_fake_aab(aab, extra_size=1024)

    # 1. Dry run succeeds offline with no credentials at all.
    mapping = tmp / "dry-mapping.txt"
    mapping_bytes = _make_fake_mapping(mapping)
    proc = _run_cli(
        [
            "--aab", str(aab),
            "--mapping", str(mapping),
            "--whatsnew-dir", str(whatsnew),
            "--track", "production",
            "--status", "inProgress",
            "--user-fraction", "0.05",
            "--dry-run",
        ]
    )
    assert proc.returncode == 0, f"dry-run failed: {proc.stderr}"
    plan = json.loads(proc.stdout)
    assert plan["dryRun"] is True
    assert plan["mapping"] == str(mapping)
    assert plan["mappingBytes"] == len(mapping_bytes)
    assert plan["userFraction"] == 0.05
    assert plan["locales"] == ["en-US", "id"]

    # 1b. Empty mapping or ZIP passed as --mapping is refused.
    empty_mapping = tmp / "empty-mapping.txt"
    empty_mapping.write_text("   \n", encoding="utf-8")
    proc = _run_cli(["--aab", str(aab), "--mapping", str(empty_mapping), "--whatsnew-dir", str(whatsnew), "--dry-run"])
    assert proc.returncode != 0 and "whitespace" in proc.stderr

    zip_as_mapping = tmp / "zip-as-mapping.zip"
    _make_fake_symbols(zip_as_mapping)
    proc = _run_cli(["--aab", str(aab), "--mapping", str(zip_as_mapping), "--whatsnew-dir", str(whatsnew), "--dry-run"])
    assert proc.returncode != 0 and "ZIP archive" in proc.stderr

    # 1c. Release notes of another version than the one uploaded are refused.
    proc = _run_cli(["--aab", str(aab), "--whatsnew-dir", str(whatsnew), "--release-name", "1.14.2", "--dry-run"])
    assert proc.returncode == 1, "notes of another version were admitted"
    assert "1.14.2" in proc.stderr and "What's new in 1.14.1:" in proc.stderr, proc.stderr

    # 2. inProgress without user-fraction is refused.
    proc = _run_cli(["--aab", str(aab), "--whatsnew-dir", str(whatsnew), "--status", "inProgress", "--dry-run"])
    assert proc.returncode != 0 and "--user-fraction" in proc.stderr

    # 3. user-fraction with draft is refused.
    proc = _run_cli(
        ["--aab", str(aab), "--whatsnew-dir", str(whatsnew), "--status", "draft", "--user-fraction", "0.1", "--dry-run"]
    )
    assert proc.returncode != 0 and "--user-fraction" in proc.stderr

    # 4. auto review mode with completed status is refused.
    proc = _run_cli(
        [
            "--aab", str(aab),
            "--whatsnew-dir", str(whatsnew),
            "--status", "completed",
            "--changes-not-sent-for-review", "auto",
            "--dry-run",
        ]
    )
    assert proc.returncode != 0 and "auto" in proc.stderr

    # 5. Non-bundle ZIP is refused.
    bad_aab = tmp / "not-a-bundle.aab"
    with zipfile.ZipFile(bad_aab, "w") as zf:
        zf.writestr("hello.txt", b"nope")
    proc = _run_cli(["--aab", str(bad_aab), "--whatsnew-dir", str(whatsnew), "--dry-run"])
    assert proc.returncode != 0 and "BundleConfig.pb" in proc.stderr

    # 5b. --gradle-file derives expectedVersionCode and verifies --release-name.
    gradle = tmp / "build.gradle.kts"
    gradle.write_text('  versionCode = 27 // release\n  versionName = "1.14.1"\n', encoding="utf-8")
    proc = _run_cli(
        ["--aab", str(aab), "--whatsnew-dir", str(whatsnew), "--gradle-file", str(gradle), "--dry-run"]
    )
    assert proc.returncode == 0, f"--gradle-file dry-run failed: {proc.stderr}"
    plan = json.loads(proc.stdout)
    assert plan["expectedVersionCode"] == 27 and plan["releaseName"] == "1.14.1"
    proc = _run_cli(
        [
            "--aab", str(aab),
            "--whatsnew-dir", str(whatsnew),
            "--gradle-file", str(gradle),
            "--release-name", "9.9.9",
            "--dry-run",
        ]
    )
    assert proc.returncode != 0 and "disagrees" in proc.stderr

    # 6. normalize_wif_provider accepts full URL and bare resource name, rejects malformed ones.
    spec = importlib.util.spec_from_file_location("publish_google_play", PUBLISH_SCRIPT)
    assert spec and spec.loader
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    assert mod.normalize_wif_provider(f"https://iam.googleapis.com/{WIF_PROVIDER}") == WIF_PROVIDER
    assert mod.normalize_wif_provider(f"//{WIF_PROVIDER}".replace("//projects", "//iam.googleapis.com/projects")) == WIF_PROVIDER
    try:
        mod.normalize_wif_provider("projects/not-a-number/locations/global/workloadIdentityPools/p/providers/x")
    except mod.PlayUploadError:
        pass
    else:
        raise AssertionError("malformed WIF provider should have been rejected")


def test_reuse_existing_bundle_verified_sha256(tmp: pathlib.Path) -> None:
    aab = tmp / "existing.aab"
    mapping = tmp / "existing-mapping.txt"
    symbols = tmp / "existing-symbols.zip"
    whatsnew = _make_whatsnew_dir(tmp)
    aab_bytes = _make_fake_aab(aab, extra_size=1024)
    _make_fake_mapping(mapping)
    _make_fake_symbols(symbols)

    state = MockGoogleState(version_code=27)
    state.existing_bundles = [
        {"versionCode": 26, "sha256": "0" * 64},
        {"versionCode": 27, "sha256": hashlib.sha256(aab_bytes).hexdigest()},
    ]
    server, base = _start_mock_server(state)
    try:
        proc = _run_cli(
            [
                "--aab", str(aab),
                "--mapping", str(mapping),
                "--symbols", str(symbols),
                "--whatsnew-dir", str(whatsnew),
                "--track", "production",
                "--status", "draft",
                "--release-name", "1.14.1",
                "--expected-version-code", "27",
                "--reuse-existing-bundle",
                "--access-token", "fake-play-oauth-token",
                "--api-base-url", base,
                "--chunk-size", str(CHUNK_SIZE),
            ]
        )
        assert proc.returncode == 0, f"expected reuse to succeed:\n{proc.stdout}\n{proc.stderr}"
        assert "reusing existing Play bundle versionCode 27" in proc.stdout
        assert "skipping ProGuard mapping upload" in proc.stdout
        assert "skipping native symbols upload" in proc.stdout
        assert state.uploaded_bundles == {}, "reused bundle must not be re-uploaded"
        assert state.uploaded_mappings == {}, "ProGuard mapping cannot be modified on reused bundles"
        assert state.uploaded_symbols == {}, "deobfuscation files cannot be modified on reused bundles"
        assert state.track_updates[0][1]["releases"][0]["versionCodes"] == ["27"]
        assert state.commits == [("edit-1", "")]
        assert state.deleted_edits == []
    finally:
        server.shutdown()
        server.server_close()


def test_reuse_existing_bundle_sha256_mismatch_aborts(tmp: pathlib.Path) -> None:
    aab = tmp / "tampered.aab"
    whatsnew = _make_whatsnew_dir(tmp)
    _make_fake_aab(aab, extra_size=1024)

    state = MockGoogleState(version_code=27)
    state.existing_bundles = [{"versionCode": 27, "sha256": "f" * 64}]
    server, base = _start_mock_server(state)
    try:
        proc = _run_cli(
            [
                "--aab", str(aab),
                "--whatsnew-dir", str(whatsnew),
                "--expected-version-code", "27",
                "--reuse-existing-bundle",
                "--access-token", "fake-play-oauth-token",
                "--api-base-url", base,
                "--chunk-size", str(CHUNK_SIZE),
            ]
        )
        assert proc.returncode != 0, "sha256 mismatch must fail"
        assert "differs from local AAB" in proc.stderr
        assert state.uploaded_bundles == {}
        assert state.commits == []
        assert state.deleted_edits == ["edit-1"]
    finally:
        server.shutdown()
        server.server_close()


def main() -> int:
    test_whatsnew_self_test()
    with tempfile.TemporaryDirectory(prefix="vscodroid-play-test-") as raw_tmp:
        tmp = pathlib.Path(raw_tmp)
        test_full_wif_resumable_upload_and_503_recovery(tmp)
        test_auto_changes_not_sent_for_review_fallback(tmp)
        test_version_code_mismatch_aborts_and_deletes_edit(tmp)
        test_track_failure_deletes_edit(tmp)
        test_cli_validation_and_dry_run(tmp)
        test_reuse_existing_bundle_verified_sha256(tmp)
        test_reuse_existing_bundle_sha256_mismatch_aborts(tmp)
    print("  ok     Play Store upload helper passed all offline OIDC, resumable upload, retry, and cleanup checks")
    return 0


if __name__ == "__main__":
    sys.exit(main())
