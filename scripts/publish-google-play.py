#!/usr/bin/env python3
"""Upload a signed Android App Bundle, ProGuard mapping, and native symbols to Google Play.

    publish-google-play.py --aab app-release.aab [--mapping mapping.txt] [--symbols app-release-symbols.zip]

Uses Python standard library only (zero external packages). Authenticates via
keyless Google Cloud Workload Identity Federation (GitHub Actions OIDC ->
Google STS -> IAM Credentials generateAccessToken) or an explicit access token,
then uploads the AAB and optional R8/ProGuard mapping and native debug symbols
with Google's chunked resumable upload protocol before updating the target track
and committing the edit.
"""

from __future__ import annotations

import argparse
import codecs
import hashlib
import http.client
import importlib.util
import json
import os
import pathlib
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from typing import Any

SCRIPT_DIR = pathlib.Path(__file__).resolve().parent
ROOT_DIR = SCRIPT_DIR.parent

ANDROID_PUBLISHER_SCOPE = "https://www.googleapis.com/auth/androidpublisher"
CLOUD_PLATFORM_SCOPE = "https://www.googleapis.com/auth/cloud-platform"
DEFAULT_STS_URL = "https://sts.googleapis.com/v1/token"
DEFAULT_IAM_BASE_URL = "https://iamcredentials.googleapis.com"
DEFAULT_API_BASE_URL = "https://androidpublisher.googleapis.com"

RESUMABLE_CHUNK_QUANTUM = 256 * 1024  # Google resumable uploads require 256 KiB multiples.
DEFAULT_CHUNK_SIZE = 16 * 1024 * 1024  # 16 MiB chunks (~29 requests for a 453 MB AAB).
DEFAULT_TIMEOUT = 120.0
DEFAULT_MAX_RETRIES = 5
DEFAULT_RETRY_DELAY = 2.0

VALID_TRACKS = ("production", "beta", "alpha", "internal")
VALID_STATUSES = ("draft", "completed", "inProgress", "halted")
VALID_REVIEW_MODES = ("false", "true", "auto")

WIF_PROVIDER_RE = re.compile(
    r"^projects/[0-9]+/locations/global/workloadIdentityPools/[A-Za-z0-9._-]+/providers/[A-Za-z0-9._-]+$"
)
SERVICE_ACCOUNT_RE = re.compile(r"^[A-Za-z0-9._-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}$")
RANGE_HEADER_RE = re.compile(r"^bytes=0-(\d+)$")
GRADLE_VERSION_CODE_RE = re.compile(r"^[ \t]*versionCode = ([0-9]+)[ \t]*(?://.*)?$", re.M)
GRADLE_VERSION_NAME_RE = re.compile(r'^[ \t]*versionName = "([^"]*)"[ \t]*(?://.*)?$', re.M)


class PlayUploadError(RuntimeError):
    """Raised when validation, authentication, or a Google Play API call fails."""


class _NoRedirectHandler(urllib.request.HTTPRedirectHandler):
    """Prevent urllib from treating HTTP 308 Resume Incomplete as a redirect."""

    def redirect_request(self, req, fp, code, msg, headers, newurl):  # type: ignore[override]
        return None


def _load_whatsnew_module():
    path = SCRIPT_DIR / "check-play-whatsnew.py"
    spec = importlib.util.spec_from_file_location("check_play_whatsnew", path)
    if spec is None or spec.loader is None:
        raise PlayUploadError(f"Could not load {path}")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def normalize_wif_provider(raw: str) -> str:
    """Normalize and validate a GCP Workload Identity Provider resource path."""
    cleaned = raw.strip()
    for prefix in ("https://iam.googleapis.com/", "//iam.googleapis.com/", "/"):
        if cleaned.startswith(prefix):
            cleaned = cleaned[len(prefix):]
    cleaned = cleaned.rstrip("/")
    if not WIF_PROVIDER_RE.fullmatch(cleaned):
        raise PlayUploadError(
            "GCP_WIF_PROVIDER must match "
            "'projects/<number>/locations/global/workloadIdentityPools/<pool>/providers/<provider>'"
        )
    return cleaned


def validate_service_account(raw: str) -> str:
    cleaned = raw.strip()
    if not SERVICE_ACCOUNT_RE.fullmatch(cleaned):
        raise PlayUploadError("GCP_PLAY_SERVICE_ACCOUNT must be a valid service account email address")
    return cleaned


def _sha256_file(path: pathlib.Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as fh:
        while True:
            block = fh.read(1024 * 1024)
            if not block:
                break
            digest.update(block)
    return digest.hexdigest()


def read_gradle_version(path: pathlib.Path) -> tuple[str, int]:
    """Read exact literal `(versionName, versionCode)` declarations from app/build.gradle.kts."""
    if not path.is_file():
        raise PlayUploadError(f"Gradle file not found: {path}")
    text = path.read_text(encoding="utf-8")
    names = GRADLE_VERSION_NAME_RE.findall(text)
    codes = GRADLE_VERSION_CODE_RE.findall(text)
    if len(names) != 1 or not names[0]:
        raise PlayUploadError(f"Expected exactly one literal versionName declaration in {path} (found {len(names)})")
    if len(codes) != 1:
        raise PlayUploadError(f"Expected exactly one literal versionCode declaration in {path} (found {len(codes)})")
    code = int(codes[0])
    if code <= 0:
        raise PlayUploadError(f"Invalid versionCode {code} in {path}")
    return names[0], code


def validate_aab(path: pathlib.Path) -> int:
    if not path.is_file():
        raise PlayUploadError(f"AAB file not found: {path}")
    size = path.stat().st_size
    if size <= 0:
        raise PlayUploadError(f"AAB file is empty: {path}")
    try:
        with zipfile.ZipFile(path, "r") as zf:
            names = set(zf.namelist())
    except zipfile.BadZipFile as exc:
        raise PlayUploadError(f"AAB is not a valid ZIP archive: {path} ({exc})") from exc
    required = {"BundleConfig.pb", "base/manifest/AndroidManifest.xml"}
    missing = sorted(required - names)
    if missing:
        raise PlayUploadError(f"AAB is missing required bundle entries {missing}: {path}")
    return size


def validate_symbols_zip(path: pathlib.Path) -> int:
    if not path.is_file():
        raise PlayUploadError(f"Native symbols file not found: {path}")
    size = path.stat().st_size
    if size <= 0:
        raise PlayUploadError(f"Native symbols file is empty: {path}")
    try:
        with zipfile.ZipFile(path, "r") as zf:
            names = zf.namelist()
    except zipfile.BadZipFile as exc:
        raise PlayUploadError(f"Native symbols archive is not a valid ZIP: {path} ({exc})") from exc
    if not names:
        raise PlayUploadError(f"Native symbols archive contains no entries: {path}")
    return size


def validate_mapping_file(path: pathlib.Path) -> int:
    if not path.is_file():
        raise PlayUploadError(f"ProGuard mapping file not found: {path}")
    size = path.stat().st_size
    if size <= 0:
        raise PlayUploadError(f"ProGuard mapping file is empty: {path}")
    decoder = codecs.getincrementaldecoder("utf-8")()
    has_non_whitespace = False
    first_chunk = True
    try:
        with path.open("rb") as fh:
            while True:
                raw = fh.read(1024 * 1024)
                if not raw:
                    break
                if first_chunk:
                    first_chunk = False
                    if raw.startswith(b"PK\x03\x04"):
                        raise PlayUploadError(
                            f"ProGuard mapping file appears to be a ZIP archive, not plain text: {path}"
                        )
                if b"\x00" in raw:
                    raise PlayUploadError(f"ProGuard mapping file contains NUL bytes: {path}")
                text = decoder.decode(raw)
                if not has_non_whitespace and text.strip():
                    has_non_whitespace = True
            tail = decoder.decode(b"", final=True)
            if not has_non_whitespace and tail.strip():
                has_non_whitespace = True
    except UnicodeDecodeError as exc:
        raise PlayUploadError(f"ProGuard mapping file is not valid UTF-8 text: {path} ({exc})") from exc
    if not has_non_whitespace:
        raise PlayUploadError(f"ProGuard mapping file contains only whitespace: {path}")
    return size


def _format_error_body(body_bytes: bytes) -> str:
    text = body_bytes.decode("utf-8", errors="replace").strip()
    if not text:
        return "<empty body>"
    try:
        parsed = json.loads(text)
    except json.JSONDecodeError:
        return text[:1000]
    if isinstance(parsed, dict):
        err = parsed.get("error")
        if isinstance(err, dict):
            msg = err.get("message") or err.get("status")
            if msg:
                return str(msg)[:1000]
        if "error_description" in parsed:
            return str(parsed["error_description"])[:1000]
    return text[:1000]


def _http_raw(
    opener: urllib.request.OpenerDirector,
    method: str,
    url: str,
    headers: dict[str, str] | None = None,
    data: bytes | None = None,
    timeout: float = DEFAULT_TIMEOUT,
) -> tuple[int, Any, bytes]:
    """Perform an HTTP request and return `(status_code, headers, body_bytes)` without following redirects."""
    req = urllib.request.Request(url, data=data, method=method)
    for key, value in (headers or {}).items():
        req.add_header(key, value)
    try:
        with opener.open(req, timeout=timeout) as resp:
            return resp.status, resp.headers, resp.read()
    except urllib.error.HTTPError as exc:
        try:
            body = exc.read()
        finally:
            exc.close()
        return exc.code, exc.headers, body


def _json_request(
    opener: urllib.request.OpenerDirector,
    method: str,
    url: str,
    headers: dict[str, str] | None = None,
    payload: dict[str, Any] | None = None,
    timeout: float = DEFAULT_TIMEOUT,
    label: str = "API request",
) -> dict[str, Any]:
    req_headers = dict(headers or {})
    data: bytes | None = None
    if payload is not None:
        data = json.dumps(payload).encode("utf-8")
        req_headers.setdefault("Content-Type", "application/json; charset=UTF-8")
        req_headers["Content-Length"] = str(len(data))
    elif method in ("POST", "PUT"):
        data = b""
        req_headers["Content-Length"] = "0"

    try:
        status, _, body = _http_raw(opener, method, url, req_headers, data=data, timeout=timeout)
    except (urllib.error.URLError, TimeoutError, OSError, http.client.HTTPException) as exc:
        raise PlayUploadError(f"{label} failed due to network error: {exc}") from exc

    if status < 200 or status >= 300:
        detail = _format_error_body(body)
        raise PlayUploadError(f"{label} failed with HTTP {status}: {detail}")

    if not body.strip():
        return {}
    try:
        parsed = json.loads(body.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise PlayUploadError(f"{label} returned invalid JSON: {exc}") from exc
    if not isinstance(parsed, dict):
        raise PlayUploadError(f"{label} returned unexpected JSON type: {type(parsed).__name__}")
    return parsed


def mint_access_token_via_wif(
    opener: urllib.request.OpenerDirector,
    wif_provider: str,
    service_account: str,
    oidc_request_url: str,
    oidc_request_token: str,
    sts_url: str = DEFAULT_STS_URL,
    iam_base_url: str = DEFAULT_IAM_BASE_URL,
    timeout: float = DEFAULT_TIMEOUT,
) -> str:
    """Exchange GitHub Actions OIDC JWT for a Google OAuth2 access token via WIF."""
    provider_path = normalize_wif_provider(wif_provider)
    sa_email = validate_service_account(service_account)

    if not oidc_request_url or not oidc_request_token:
        raise PlayUploadError(
            "ACTIONS_ID_TOKEN_REQUEST_URL and ACTIONS_ID_TOKEN_REQUEST_TOKEN are required for "
            "Workload Identity Federation (ensure the workflow job grants `id-token: write`)."
        )

    oidc_audience = f"https://iam.googleapis.com/{provider_path}"
    separator = "&" if "?" in oidc_request_url else "?"
    token_url = f"{oidc_request_url}{separator}audience={urllib.parse.quote(oidc_audience, safe='')}"

    oidc_data = _json_request(
        opener,
        "GET",
        token_url,
        headers={
            "Authorization": f"Bearer {oidc_request_token}",
            "Accept": "application/json; api-version=2.0",
        },
        timeout=timeout,
        label="GitHub OIDC token request",
    )
    github_jwt = oidc_data.get("value")
    if not isinstance(github_jwt, str) or not github_jwt:
        raise PlayUploadError("GitHub OIDC endpoint returned no JWT value")

    sts_data = _json_request(
        opener,
        "POST",
        sts_url,
        payload={
            "audience": f"//iam.googleapis.com/{provider_path}",
            "grantType": "urn:ietf:params:oauth:grant-type:token-exchange",
            "requestedTokenType": "urn:ietf:params:oauth:token-type:access_token",
            "scope": CLOUD_PLATFORM_SCOPE,
            "subjectTokenType": "urn:ietf:params:oauth:token-type:jwt",
            "subjectToken": github_jwt,
        },
        timeout=timeout,
        label="Google STS token exchange",
    )
    federated_token = sts_data.get("access_token")
    if not isinstance(federated_token, str) or not federated_token:
        raise PlayUploadError("Google STS returned no federated access_token")

    iam_url = (
        f"{iam_base_url.rstrip('/')}/v1/projects/-/serviceAccounts/"
        f"{urllib.parse.quote(sa_email, safe='')}:generateAccessToken"
    )
    iam_data = _json_request(
        opener,
        "POST",
        iam_url,
        headers={"Authorization": f"Bearer {federated_token}"},
        payload={
            "scope": [ANDROID_PUBLISHER_SCOPE],
            "lifetime": "3600s",
        },
        timeout=timeout,
        label="IAM service account impersonation",
    )
    access_token = iam_data.get("accessToken")
    if not isinstance(access_token, str) or not access_token:
        raise PlayUploadError("IAM Credentials API returned no accessToken")
    return access_token


def _parse_range_end(headers: Any) -> int | None:
    if headers is None:
        return None
    range_header = headers.get("Range")
    if not range_header:
        return None
    match = RANGE_HEADER_RE.fullmatch(range_header.strip())
    if not match:
        raise PlayUploadError(f"Unexpected Range header from upload server: {range_header!r}")
    return int(match.group(1))


def resumable_upload(
    opener: urllib.request.OpenerDirector,
    init_url: str,
    file_path: pathlib.Path,
    file_size: int,
    access_token: str,
    label: str,
    chunk_size: int = DEFAULT_CHUNK_SIZE,
    timeout: float = DEFAULT_TIMEOUT,
    max_retries: int = DEFAULT_MAX_RETRIES,
    retry_delay: float = DEFAULT_RETRY_DELAY,
) -> dict[str, Any]:
    """Upload a file using Google's chunked resumable upload protocol with retry and resume."""
    if chunk_size <= 0 or chunk_size % RESUMABLE_CHUNK_QUANTUM != 0:
        raise PlayUploadError(
            f"chunk_size must be a positive multiple of {RESUMABLE_CHUNK_QUANTUM} bytes (got {chunk_size})"
        )

    init_headers = {
        "Authorization": f"Bearer {access_token}",
        "X-Upload-Content-Type": "application/octet-stream",
        "X-Upload-Content-Length": str(file_size),
        "Content-Length": "0",
    }
    try:
        status, resp_headers, body = _http_raw(
            opener, "POST", init_url, headers=init_headers, data=b"", timeout=timeout
        )
    except (urllib.error.URLError, TimeoutError, OSError, http.client.HTTPException) as exc:
        raise PlayUploadError(f"{label} session init failed due to network error: {exc}") from exc

    if status < 200 or status >= 300:
        raise PlayUploadError(
            f"{label} session init failed with HTTP {status}: {_format_error_body(body)}"
        )

    location = resp_headers.get("Location")
    if not location:
        raise PlayUploadError(f"{label} session init returned HTTP {status} without a Location header")
    upload_url = urllib.parse.urljoin(init_url, location)

    offset = 0
    consecutive_errors = 0
    chunk_num = 0
    total_chunks = (file_size + chunk_size - 1) // chunk_size

    with file_path.open("rb") as fh:
        while offset < file_size:
            fh.seek(offset)
            chunk = fh.read(min(chunk_size, file_size - offset))
            if not chunk:
                raise PlayUploadError(f"{label} hit unexpected EOF at byte {offset}/{file_size}")
            end = offset + len(chunk) - 1
            chunk_num = (offset // chunk_size) + 1
            put_headers = {
                "Authorization": f"Bearer {access_token}",
                "Content-Type": "application/octet-stream",
                "Content-Length": str(len(chunk)),
                "Content-Range": f"bytes {offset}-{end}/{file_size}",
            }

            retryable_reason: str | None = None
            try:
                status, resp_headers, body = _http_raw(
                    opener, "PUT", upload_url, headers=put_headers, data=chunk, timeout=timeout
                )
            except (urllib.error.URLError, TimeoutError, OSError, http.client.HTTPException) as exc:
                status = 0
                resp_headers = None
                body = b""
                retryable_reason = f"network error: {exc}"

            if status in (200, 201):
                print(
                    f"  uploaded {label}: {file_size / (1024 * 1024):.1f} MiB "
                    f"({chunk_num}/{total_chunks} chunks)"
                )
                if not body.strip():
                    return {}
                try:
                    parsed = json.loads(body.decode("utf-8"))
                except (UnicodeDecodeError, json.JSONDecodeError) as exc:
                    raise PlayUploadError(f"{label} completed with invalid JSON: {exc}") from exc
                if not isinstance(parsed, dict):
                    raise PlayUploadError(f"{label} returned unexpected JSON type")
                return parsed

            if status == 308:
                acked = _parse_range_end(resp_headers)
                next_offset = (acked + 1) if acked is not None else (end + 1)
                if next_offset <= offset:
                    retryable_reason = f"server acknowledged no forward progress (offset {offset})"
                else:
                    offset = next_offset
                    consecutive_errors = 0
                    if total_chunks > 1 and (chunk_num == 1 or chunk_num % 5 == 0 or offset >= file_size):
                        pct = (offset * 100.0) / file_size
                        print(f"  uploading {label}: {pct:.1f}% ({offset}/{file_size} bytes)")
                    continue

            elif status in (408, 429) or 500 <= status < 600:
                retryable_reason = f"HTTP {status}: {_format_error_body(body)}"
            elif retryable_reason is None:
                raise PlayUploadError(
                    f"{label} failed at bytes {offset}-{end}/{file_size} "
                    f"with HTTP {status}: {_format_error_body(body)}"
                )

            consecutive_errors += 1
            if consecutive_errors > max_retries:
                raise PlayUploadError(
                    f"{label} failed after {max_retries} retries at byte {offset}/{file_size}: "
                    f"{retryable_reason}"
                )

            wait_s = min(30.0, retry_delay * (2 ** (consecutive_errors - 1)))
            print(
                f"  warning: {label} chunk failed ({retryable_reason}); "
                f"querying resume offset in {wait_s:.2f}s (retry {consecutive_errors}/{max_retries})",
                file=sys.stderr,
            )
            time.sleep(wait_s)

            # Ask the server where to resume so partial chunks are never duplicated or skipped.
            probe_headers = {
                "Authorization": f"Bearer {access_token}",
                "Content-Length": "0",
                "Content-Range": f"bytes */{file_size}",
            }
            try:
                probe_status, probe_resp_headers, probe_body = _http_raw(
                    opener, "PUT", upload_url, headers=probe_headers, data=b"", timeout=timeout
                )
            except (urllib.error.URLError, TimeoutError, OSError, http.client.HTTPException) as exc:
                print(f"  warning: resume probe failed ({exc}); retrying from byte {offset}", file=sys.stderr)
                continue

            if probe_status in (200, 201):
                print(f"  uploaded {label}: completed during resume verification")
                if not probe_body.strip():
                    return {}
                try:
                    parsed = json.loads(probe_body.decode("utf-8"))
                except (UnicodeDecodeError, json.JSONDecodeError) as exc:
                    raise PlayUploadError(f"{label} resume completed with invalid JSON: {exc}") from exc
                if not isinstance(parsed, dict):
                    raise PlayUploadError(f"{label} resume returned unexpected JSON type")
                return parsed
            if probe_status == 308:
                acked = _parse_range_end(probe_resp_headers)
                offset = (acked + 1) if acked is not None else 0
                continue
            if probe_status in (404, 410):
                raise PlayUploadError(
                    f"{label} resumable upload session expired (HTTP {probe_status})"
                )
            if probe_status < 500 and probe_status not in (408, 429):
                raise PlayUploadError(
                    f"{label} resume probe failed with HTTP {probe_status}: "
                    f"{_format_error_body(probe_body)}"
                )

    raise PlayUploadError(f"{label} finished loop without receiving HTTP 200 completion response")


def _commit_edit(
    opener: urllib.request.OpenerDirector,
    api_base: str,
    package: str,
    edit_id: str,
    access_token: str,
    changes_not_sent_for_review: str,
    timeout: float,
) -> tuple[dict[str, Any], bool]:
    """Commit a Play edit, handling `changesNotSentForReview` per policy."""
    base_commit = (
        f"{api_base}/androidpublisher/v3/applications/"
        f"{urllib.parse.quote(package, safe='')}/edits/{urllib.parse.quote(edit_id, safe='')}:commit"
    )
    auth_headers = {"Authorization": f"Bearer {access_token}"}

    if changes_not_sent_for_review == "true":
        result = _json_request(
            opener,
            "POST",
            f"{base_commit}?changesNotSentForReview=true",
            headers=auth_headers,
            timeout=timeout,
            label="Play edit commit (changesNotSentForReview=true)",
        )
        return result, True

    try:
        status, _, body = _http_raw(
            opener,
            "POST",
            base_commit,
            headers={**auth_headers, "Content-Length": "0"},
            data=b"",
            timeout=timeout,
        )
    except (urllib.error.URLError, TimeoutError, OSError, http.client.HTTPException) as exc:
        raise PlayUploadError(f"Play edit commit failed due to network error: {exc}") from exc
    if 200 <= status < 300:
        if not body.strip():
            return {}, False
        try:
            parsed = json.loads(body.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError) as exc:
            raise PlayUploadError(f"Play edit commit returned invalid JSON: {exc}") from exc
        if not isinstance(parsed, dict):
            raise PlayUploadError("Play edit commit returned unexpected JSON type")
        return parsed, False

    detail = _format_error_body(body)
    needs_flag = (
        status == 400
        and "changesnotsentforreview" in detail.lower()
        and "must not be set" not in detail.lower()
    )
    if changes_not_sent_for_review == "auto" and needs_flag:
        print(
            "  note: Play Console requires changesNotSentForReview=true for this draft edit; "
            "retrying commit with changesNotSentForReview=true",
            file=sys.stderr,
        )
        result = _json_request(
            opener,
            "POST",
            f"{base_commit}?changesNotSentForReview=true",
            headers=auth_headers,
            timeout=timeout,
            label="Play edit commit retry (changesNotSentForReview=true)",
        )
        return result, True

    hint = ""
    if needs_flag:
        hint = " (re-run with --changes-not-sent-for-review=true)"
    raise PlayUploadError(f"Play edit commit failed with HTTP {status}: {detail}{hint}")


def _delete_edit_best_effort(
    opener: urllib.request.OpenerDirector,
    api_base: str,
    package: str,
    edit_id: str,
    access_token: str,
    timeout: float,
) -> None:
    url = (
        f"{api_base}/androidpublisher/v3/applications/"
        f"{urllib.parse.quote(package, safe='')}/edits/{urllib.parse.quote(edit_id, safe='')}"
    )
    try:
        status, _, _ = _http_raw(
            opener,
            "DELETE",
            url,
            headers={"Authorization": f"Bearer {access_token}"},
            timeout=min(timeout, 30.0),
        )
        if 200 <= status < 300:
            print(f"  cleaned up uncommitted Play edit {edit_id}", file=sys.stderr)
    except Exception:
        pass


def _write_step_summary(summary_data: dict[str, Any]) -> None:
    summary_path = os.environ.get("GITHUB_STEP_SUMMARY")
    if not summary_path:
        return
    lines = [
        "### Google Play Upload",
        "",
        f"- **Package:** `{summary_data['package']}`",
        f"- **Track:** `{summary_data['track']}`",
        f"- **Status:** `{summary_data['status']}`",
        f"- **Version code:** `{summary_data['versionCode']}`",
    ]
    if summary_data.get("releaseName"):
        lines.append(f"- **Release name:** `{summary_data['releaseName']}`")
    if summary_data.get("userFraction") is not None:
        lines.append(f"- **Rollout fraction:** `{summary_data['userFraction']}`")
    lines.append(f"- **Release notes locales:** `{', '.join(summary_data['locales'])}`")
    lines.append(f"- **Bundle reused (sha256 verified):** `{'yes' if summary_data.get('bundleReused') else 'no'}`")
    lines.append(f"- **ProGuard mapping uploaded:** `{'yes' if summary_data.get('mappingUploaded') else 'no'}`")
    lines.append(f"- **Native symbols uploaded:** `{'yes' if summary_data['symbolsUploaded'] else 'no'}`")
    lines.append(
        f"- **Changes not sent for review:** `{'true' if summary_data['changesNotSentForReview'] else 'false'}`"
    )
    lines.append(f"- **Edit ID:** `{summary_data['editId']}`")
    lines.append("")
    with pathlib.Path(summary_path).open("a", encoding="utf-8") as fh:
        fh.write("\n".join(lines) + "\n")


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Upload a signed Android App Bundle and native symbols to Google Play Console."
    )
    parser.add_argument("--package", default="com.vscodroid", help="Android applicationId (default: com.vscodroid)")
    parser.add_argument("--aab", required=True, type=pathlib.Path, help="Path to signed .aab file")
    parser.add_argument(
        "--mapping",
        type=pathlib.Path,
        default=None,
        help="Optional path to R8/ProGuard ReTrace mapping.txt",
    )
    parser.add_argument("--symbols", type=pathlib.Path, default=None, help="Optional path to native symbols .zip")
    parser.add_argument(
        "--whatsnew-dir",
        type=pathlib.Path,
        default=ROOT_DIR / "whatsnew",
        help="Directory holding whatsnew-<locale> release note files (default: whatsnew/)",
    )
    parser.add_argument("--track", choices=VALID_TRACKS, default="production", help="Target Google Play track")
    parser.add_argument("--status", choices=VALID_STATUSES, default="draft", help="Release status on the track")
    parser.add_argument(
        "--user-fraction",
        type=float,
        default=None,
        help="Staged rollout fraction (0 < f < 1); required when --status=inProgress, forbidden otherwise",
    )
    parser.add_argument("--release-name", default=None, help="Play Console release name (e.g. 1.14.1)")
    parser.add_argument(
        "--expected-version-code",
        type=int,
        default=None,
        help="Abort before commit if Play reports a different versionCode for the uploaded AAB",
    )
    parser.add_argument(
        "--gradle-file",
        type=pathlib.Path,
        default=None,
        help="Optional app/build.gradle.kts to derive expected versionCode and verify --release-name",
    )
    parser.add_argument(
        "--reuse-existing-bundle",
        action="store_true",
        help=(
            "If Google Play already holds expected versionCode with the exact same AAB SHA-256, "
            "reuse it instead of re-uploading the AAB"
        ),
    )
    parser.add_argument(
        "--changes-not-sent-for-review",
        choices=VALID_REVIEW_MODES,
        default="false",
        help="Whether to pass changesNotSentForReview=true on commit ('auto' is allowed only with --status=draft)",
    )
    parser.add_argument(
        "--wif-provider",
        default=None,
        help="GCP Workload Identity Provider resource name (defaults to $GCP_WIF_PROVIDER)",
    )
    parser.add_argument(
        "--service-account",
        default=None,
        help="GCP service account email to impersonate (defaults to $GCP_PLAY_SERVICE_ACCOUNT)",
    )
    parser.add_argument(
        "--access-token",
        default=None,
        help="Pre-minted OAuth2 access token (defaults to $GOOGLE_PLAY_ACCESS_TOKEN; skips WIF when set)",
    )
    parser.add_argument("--sts-url", default=DEFAULT_STS_URL, help=argparse.SUPPRESS)
    parser.add_argument("--iam-base-url", default=DEFAULT_IAM_BASE_URL, help=argparse.SUPPRESS)
    parser.add_argument("--api-base-url", default=DEFAULT_API_BASE_URL, help=argparse.SUPPRESS)
    parser.add_argument("--chunk-size", type=int, default=DEFAULT_CHUNK_SIZE, help=argparse.SUPPRESS)
    parser.add_argument("--timeout", type=float, default=DEFAULT_TIMEOUT, help=argparse.SUPPRESS)
    parser.add_argument("--max-retries", type=int, default=DEFAULT_MAX_RETRIES, help=argparse.SUPPRESS)
    parser.add_argument("--retry-delay", type=float, default=DEFAULT_RETRY_DELAY, help=argparse.SUPPRESS)
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="Validate inputs, AAB, symbols, and release notes locally without contacting Google Play",
    )
    return parser


def run(args: argparse.Namespace) -> dict[str, Any]:
    # 1. Validate arguments and local files before touching auth or the network.
    if args.status == "inProgress":
        if args.user_fraction is None or not (0.0 < args.user_fraction < 1.0):
            raise PlayUploadError("--user-fraction must be strictly between 0 and 1 when --status=inProgress")
    elif args.user_fraction is not None:
        raise PlayUploadError("--user-fraction is only valid when --status=inProgress")

    if args.changes_not_sent_for_review == "auto" and args.status != "draft":
        raise PlayUploadError("--changes-not-sent-for-review=auto is only permitted with --status=draft")

    if args.expected_version_code is not None and args.expected_version_code <= 0:
        raise PlayUploadError("--expected-version-code must be a positive integer")

    expected_version_code = args.expected_version_code
    release_name = args.release_name
    if args.gradle_file is not None:
        gradle_name, gradle_code = read_gradle_version(args.gradle_file)
        if expected_version_code is not None and expected_version_code != gradle_code:
            raise PlayUploadError(
                f"--expected-version-code {expected_version_code} disagrees with {args.gradle_file} ({gradle_code})"
            )
        expected_version_code = gradle_code
        if release_name is not None and release_name != gradle_name:
            raise PlayUploadError(
                f"--release-name {release_name!r} disagrees with {args.gradle_file} ({gradle_name!r})"
            )
        if release_name is None:
            release_name = gradle_name

    if args.chunk_size <= 0 or args.chunk_size % RESUMABLE_CHUNK_QUANTUM != 0:
        raise PlayUploadError(
            f"--chunk-size must be a positive multiple of {RESUMABLE_CHUNK_QUANTUM} bytes"
        )

    aab_size = validate_aab(args.aab)
    local_aab_sha256 = _sha256_file(args.aab)
    mapping_size = validate_mapping_file(args.mapping) if args.mapping is not None else None
    symbols_size = validate_symbols_zip(args.symbols) if args.symbols is not None else None

    whatsnew_mod = _load_whatsnew_module()
    release_notes, note_errors = whatsnew_mod.load_release_notes(args.whatsnew_dir, release_name)
    if note_errors:
        joined = "; ".join(note_errors)
        raise PlayUploadError(f"Invalid Play Store release notes in {args.whatsnew_dir}: {joined}")

    if args.dry_run:
        plan = {
            "dryRun": True,
            "package": args.package,
            "aab": str(args.aab),
            "aabBytes": aab_size,
            "mapping": str(args.mapping) if args.mapping else None,
            "mappingBytes": mapping_size,
            "symbols": str(args.symbols) if args.symbols else None,
            "symbolsBytes": symbols_size,
            "track": args.track,
            "status": args.status,
            "userFraction": args.user_fraction,
            "releaseName": release_name,
            "expectedVersionCode": expected_version_code,
            "changesNotSentForReview": args.changes_not_sent_for_review,
            "locales": [n["language"] for n in release_notes],
        }
        print(json.dumps(plan, indent=2))
        return plan

    # 2. Authenticate (pre-minted token or keyless WIF OIDC).
    opener = urllib.request.build_opener(_NoRedirectHandler())
    access_token = args.access_token or os.environ.get("GOOGLE_PLAY_ACCESS_TOKEN")
    if not access_token:
        wif_provider = args.wif_provider or os.environ.get("GCP_WIF_PROVIDER", "")
        service_account = args.service_account or os.environ.get("GCP_PLAY_SERVICE_ACCOUNT", "")
        if not wif_provider:
            raise PlayUploadError("Missing GCP_WIF_PROVIDER (or --wif-provider / --access-token)")
        if not service_account:
            raise PlayUploadError("Missing GCP_PLAY_SERVICE_ACCOUNT (or --service-account / --access-token)")
        access_token = mint_access_token_via_wif(
            opener=opener,
            wif_provider=wif_provider,
            service_account=service_account,
            oidc_request_url=os.environ.get("ACTIONS_ID_TOKEN_REQUEST_URL", ""),
            oidc_request_token=os.environ.get("ACTIONS_ID_TOKEN_REQUEST_TOKEN", ""),
            sts_url=args.sts_url,
            iam_base_url=args.iam_base_url,
            timeout=args.timeout,
        )
        print("  authenticated to Google Play API via Workload Identity Federation")

    api_base = args.api_base_url.rstrip("/")
    pkg_quoted = urllib.parse.quote(args.package, safe="")
    auth_headers = {"Authorization": f"Bearer {access_token}"}

    # 3. Create edit, upload bundle (+ symbols), update track, commit.
    edit = _json_request(
        opener,
        "POST",
        f"{api_base}/androidpublisher/v3/applications/{pkg_quoted}/edits",
        headers=auth_headers,
        payload={},
        timeout=args.timeout,
        label="Create Play edit",
    )
    edit_id = edit.get("id")
    if not isinstance(edit_id, str) or not edit_id:
        raise PlayUploadError("Google Play edits.insert returned no edit id")
    edit_quoted = urllib.parse.quote(edit_id, safe="")
    print(f"  created Play edit {edit_id} for {args.package}")

    committed = False
    try:
        reused_existing_bundle = False
        version_code: int | None = None

        if args.reuse_existing_bundle and expected_version_code is not None:
            existing_resp = _json_request(
                opener,
                "GET",
                f"{api_base}/androidpublisher/v3/applications/{pkg_quoted}/edits/{edit_quoted}/bundles",
                headers=auth_headers,
                timeout=args.timeout,
                label="List existing Play bundles",
            )
            existing_bundles = existing_resp.get("bundles") or []
            matched_bundle = next(
                (
                    b
                    for b in existing_bundles
                    if isinstance(b, dict)
                    and b.get("versionCode") is not None
                    and int(b["versionCode"]) == expected_version_code
                ),
                None,
            )
            if matched_bundle is not None:
                remote_sha256 = str(matched_bundle.get("sha256") or "").strip().lower()
                if not remote_sha256:
                    raise PlayUploadError(
                        f"Google Play already lists versionCode {expected_version_code} without a sha256 digest; "
                        "refusing to reuse unverified bundle"
                    )
                if remote_sha256 != local_aab_sha256:
                    raise PlayUploadError(
                        f"Google Play already holds versionCode {expected_version_code} with sha256 "
                        f"{remote_sha256}, which differs from local AAB {local_aab_sha256}; "
                        "bump versionCode before uploading"
                    )
                version_code = expected_version_code
                reused_existing_bundle = True
                print(
                    f"  reusing existing Play bundle versionCode {version_code} "
                    f"(sha256 verified: {local_aab_sha256[:12]}...)"
                )

        if not reused_existing_bundle:
            bundle_resp = resumable_upload(
                opener=opener,
                init_url=(
                    f"{api_base}/upload/androidpublisher/v3/applications/{pkg_quoted}/"
                    f"edits/{edit_quoted}/bundles?uploadType=resumable"
                ),
                file_path=args.aab,
                file_size=aab_size,
                access_token=access_token,
                label=args.aab.name,
                chunk_size=args.chunk_size,
                timeout=args.timeout,
                max_retries=args.max_retries,
                retry_delay=args.retry_delay,
            )
            raw_version_code = bundle_resp.get("versionCode")
            if raw_version_code is None:
                raise PlayUploadError("Google Play bundles.upload returned no versionCode")
            try:
                version_code = int(raw_version_code)
            except (TypeError, ValueError) as exc:
                raise PlayUploadError(f"Invalid versionCode returned by Play: {raw_version_code!r}") from exc

            if expected_version_code is not None and version_code != expected_version_code:
                raise PlayUploadError(
                    f"Uploaded AAB has versionCode {version_code}, expected {expected_version_code}; "
                    "aborting without committing"
                )
            uploaded_sha256 = str(bundle_resp.get("sha256") or "").strip().lower()
            if uploaded_sha256 and uploaded_sha256 != local_aab_sha256:
                raise PlayUploadError(
                    f"Uploaded AAB sha256 mismatch (Play reported {uploaded_sha256}, local {local_aab_sha256}); "
                    "aborting without committing"
                )
            print(f"  Play accepted AAB as versionCode {version_code}")

        assert version_code is not None

        mapping_uploaded = False
        if args.mapping is not None and mapping_size is not None:
            if reused_existing_bundle:
                print(
                    f"  skipping ProGuard mapping upload for reused bundle versionCode {version_code} "
                    "(Google Play only allows attaching deobfuscation files in the edit that adds the bundle)"
                )
            else:
                resumable_upload(
                    opener=opener,
                    init_url=(
                        f"{api_base}/upload/androidpublisher/v3/applications/{pkg_quoted}/"
                        f"edits/{edit_quoted}/apks/{version_code}/deobfuscationFiles/proguard"
                        f"?uploadType=resumable"
                    ),
                    file_path=args.mapping,
                    file_size=mapping_size,
                    access_token=access_token,
                    label=args.mapping.name,
                    chunk_size=args.chunk_size,
                    timeout=args.timeout,
                    max_retries=args.max_retries,
                    retry_delay=args.retry_delay,
                )
                mapping_uploaded = True

        symbols_uploaded = False
        if args.symbols is not None and symbols_size is not None:
            if reused_existing_bundle:
                print(
                    f"  skipping native symbols upload for reused bundle versionCode {version_code} "
                    "(Google Play only allows attaching deobfuscation files in the edit that adds the bundle)"
                )
            else:
                resumable_upload(
                    opener=opener,
                    init_url=(
                        f"{api_base}/upload/androidpublisher/v3/applications/{pkg_quoted}/"
                        f"edits/{edit_quoted}/apks/{version_code}/deobfuscationFiles/nativeCode"
                        f"?uploadType=resumable"
                    ),
                    file_path=args.symbols,
                    file_size=symbols_size,
                    access_token=access_token,
                    label=args.symbols.name,
                    chunk_size=args.chunk_size,
                    timeout=args.timeout,
                    max_retries=args.max_retries,
                    retry_delay=args.retry_delay,
                )
                symbols_uploaded = True

        release_entry: dict[str, Any] = {
            "versionCodes": [str(version_code)],
            "status": args.status,
            "releaseNotes": release_notes,
        }
        if release_name:
            release_entry["name"] = release_name
        if args.user_fraction is not None:
            release_entry["userFraction"] = args.user_fraction

        track_payload = {
            "track": args.track,
            "releases": [release_entry],
        }
        _json_request(
            opener,
            "PUT",
            f"{api_base}/androidpublisher/v3/applications/{pkg_quoted}/edits/{edit_quoted}/"
            f"tracks/{urllib.parse.quote(args.track, safe='')}",
            headers=auth_headers,
            payload=track_payload,
            timeout=args.timeout,
            label=f"Update Play track {args.track!r}",
        )
        print(
            f"  staged track {args.track!r} ({args.status}) for versionCode {version_code} "
            f"with locales {', '.join(n['language'] for n in release_notes)}"
        )

        _, used_not_sent_flag = _commit_edit(
            opener=opener,
            api_base=api_base,
            package=args.package,
            edit_id=edit_id,
            access_token=access_token,
            changes_not_sent_for_review=args.changes_not_sent_for_review,
            timeout=args.timeout,
        )
        committed = True

        result = {
            "package": args.package,
            "editId": edit_id,
            "versionCode": version_code,
            "track": args.track,
            "status": args.status,
            "userFraction": args.user_fraction,
            "releaseName": release_name,
            "locales": [n["language"] for n in release_notes],
            "bundleReused": reused_existing_bundle,
            "mappingUploaded": mapping_uploaded,
            "symbolsUploaded": symbols_uploaded,
            "changesNotSentForReview": used_not_sent_flag,
        }
        print(
            f"  ok     committed Play edit {edit_id}: {args.package} versionCode {version_code} "
            f"on track {args.track!r} ({args.status})"
        )
        _write_step_summary(result)
        return result
    except Exception:
        if not committed:
            _delete_edit_best_effort(opener, api_base, args.package, edit_id, access_token, args.timeout)
        raise


def main(argv: list[str] | None = None) -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(line_buffering=True)
    parser = build_parser()
    args = parser.parse_args(argv)
    try:
        run(args)
    except PlayUploadError as exc:
        print(f"::error::{exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
