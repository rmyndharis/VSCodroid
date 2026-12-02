#!/usr/bin/env bash
# Write, sign, verify, check, and self-test the toolchain digest manifest toolchains.sha256 and its
# ECDSA P-256 signature.
#
# Usage:
#   scripts/sign-toolchain-manifest.sh --generate-key <private-key.pem> [--public-out <public-key.pem>] [--force]
#   scripts/sign-toolchain-manifest.sh --sign <private-key.pem> <manifest-file> [signature-out]
#   scripts/sign-toolchain-manifest.sh --verify <public-key-pem-or-spki-base64> <manifest-file> <signature-file>
#   scripts/sign-toolchain-manifest.sh --manifest <zip-dir> [<release-tag>]
#   scripts/sign-toolchain-manifest.sh --release-sign <zip-dir>
#   scripts/sign-toolchain-manifest.sh --release-check <zip-dir> [<release-tag>]
#   scripts/sign-toolchain-manifest.sh --embedded-spki [<verifier-source>]
#   scripts/sign-toolchain-manifest.sh --self-test
#
# Uses standard OpenSSL primitives (prime256v1 / secp256r1, SHA-256 DER ECDSA) compatible with
# Android's JCA SHA256withECDSA verifier in ToolchainManifestVerifier.kt.
#
# The release workflow runs these three on the directory holding the toolchain ZIPs:
#   --manifest       writes <zip-dir>/toolchains.sha256: a first line "# release <tag>" naming the release it
#                    belongs to, then one sha256sum line per ZIP. The tag defaults to v<versionName> from
#                    android/app/build.gradle.kts, which is the tag the app computes for itself. Removes a
#                    toolchains.sha256.sig left over from an earlier manifest.
#   --release-sign   signs it with the key in $TOOLCHAIN_SIGNING_KEY_PEM and checks the signature under the
#                    public key ToolchainManifestVerifier.kt embeds. Fails when the secret is set and no key
#                    is embedded, when the two keys differ, and when a key is embedded and the secret is not.
#   --release-check  fails unless the manifest's first line names the tag and, when a key is embedded, the
#                    signature is present and verifies under it. Run on what the release job downloaded, with
#                    the tag it is publishing.
# --embedded-spki prints the base64 key ToolchainManifestVerifier.kt embeds (nothing when it is blank): the
# one place that reads it, used by the two release modes above and by the unit tests.
# The app reads the first line as the release it was pinned to and refuses a signed manifest that names
# another, so a signed set copied from an older release into a newer one is not installed.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(dirname "$SCRIPT_DIR")"
VERIFIER_SOURCE="$ROOT_DIR/android/app/src/main/kotlin/com/vscodroid/setup/ToolchainManifestVerifier.kt"
GRADLE_FILE="$ROOT_DIR/android/app/build.gradle.kts"

# Exact 27-byte ASN.1 DER SubjectPublicKeyInfo prefix for an uncompressed NIST P-256 public key
# (SEQUENCE 89, AlgorithmIdentifier id-ecPublicKey + prime256v1, BIT STRING 66, 0x04 uncompressed).
readonly P256_SPKI_DER_LEN=91
readonly P256_SPKI_DER_PREFIX_HEX="3059301306072a8648ce3d020106082a8648ce3d03010703420004"

# The first line of a manifest, as releaseFromManifest in ToolchainHelpers.kt reads it. Older apps skip it
# as a comment.
readonly RELEASE_LINE_PREFIX="# release "

CLEANUP_DIRS=()
cleanup() {
    local d
    for d in "${CLEANUP_DIRS[@]+"${CLEANUP_DIRS[@]}"}"; do
        [ -n "$d" ] && rm -rf "$d"
    done
}
trap cleanup EXIT

# Creates a temporary directory and registers it for cleanup in the caller's shell.
# Must be called directly (`make_temp_dir var_name`), never inside a command substitution.
make_temp_dir() {
    local __var="$1"
    local __dir
    __dir="$(mktemp -d)"
    CLEANUP_DIRS+=("$__dir")
    printf -v "$__var" '%s' "$__dir"
}

usage() {
    sed -n '2,/^[^#]/{ /^#/s/^# \{0,1\}//p; }' "$0"
}

die() {
    echo "error: $*" >&2
    exit 1
}

require_openssl() {
    command -v openssl >/dev/null 2>&1 || die "openssl is required but not installed"
}

validate_p256_spki_der() {
    local der_file="$1"
    local label="${2:-public key}"
    [ -f "$der_file" ] || die "$label DER file missing"

    local size prefix
    size="$(wc -c < "$der_file" | tr -d '[:space:]')"
    if [ "$size" -ne "$P256_SPKI_DER_LEN" ]; then
        die "$label is not an uncompressed NIST P-256 SPKI key (expected $P256_SPKI_DER_LEN bytes, got $size)"
    fi

    prefix="$(head -c 27 "$der_file" | od -An -tx1 | tr -d ' \t\r\n' | tr 'A-F' 'a-f')"
    if [ "$prefix" != "$P256_SPKI_DER_PREFIX_HEX" ]; then
        die "$label is not a NIST P-256 (prime256v1 / secp256r1) public key"
    fi

    openssl pkey -pubin -inform DER -in "$der_file" -noout >/dev/null 2>&1 \
        || die "$label failed OpenSSL public key validation"
}

validate_der_ecdsa_signature_framing() {
    local sig_file="$1"
    local size tag len_hex seq_len
    size="$(wc -c < "$sig_file" | tr -d '[:space:]')"
    if [ "$size" -lt 8 ] || [ "$size" -gt 512 ]; then
        die "invalid DER ECDSA signature size: $size bytes"
    fi
    tag="$(head -c 1 "$sig_file" | od -An -tx1 | tr -d ' \t\r\n' | tr 'A-F' 'a-f')"
    if [ "$tag" != "30" ]; then
        die "signature is not a DER SEQUENCE"
    fi
    len_hex="$(dd if="$sig_file" bs=1 skip=1 count=1 2>/dev/null | od -An -tx1 | tr -d ' \t\r\n')"
    seq_len=$(( 16#$len_hex ))
    if [ "$seq_len" -ge 128 ] || [ $((seq_len + 2)) -ne "$size" ]; then
        die "signature has invalid DER length or trailing bytes (declared $((seq_len + 2)), actual $size)"
    fi
}

spki_base64_from_key() {
    local key_pem="$1"
    openssl pkey -in "$key_pem" -pubout -outform DER 2>/dev/null | base64 | tr -d '\r\n'
}

cmd_generate_key() {
    local key_out=""
    local pub_out=""
    local force=false

    while [ $# -gt 0 ]; do
        case "$1" in
            --public-out)
                [ $# -ge 2 ] || die "--public-out requires a path"
                pub_out="$2"
                shift 2
                ;;
            --force)
                force=true
                shift
                ;;
            -*)
                die "unknown option for --generate-key: $1"
                ;;
            *)
                if [ -z "$key_out" ]; then
                    key_out="$1"
                    shift
                else
                    die "unexpected argument for --generate-key: $1"
                fi
                ;;
        esac
    done

    [ -n "$key_out" ] || die "--generate-key requires an output path for the private key PEM"
    if [ -e "$key_out" ] && ! $force; then
        die "refusing to overwrite existing key: $key_out (pass --force to replace)"
    fi
    if [ -n "$pub_out" ] && [ -e "$pub_out" ] && ! $force; then
        die "refusing to overwrite existing public key: $pub_out (pass --force to replace)"
    fi

    mkdir -p "$(dirname "$key_out")"
    # Unlink before creating under umask 077 so --force never writes key material into an existing 0644 inode.
    rm -f "$key_out"
    (
        umask 077
        openssl ecparam -name prime256v1 -genkey -noout -out "$key_out"
    )
    chmod 600 "$key_out"

    if [ -n "$pub_out" ]; then
        mkdir -p "$(dirname "$pub_out")"
        rm -f "$pub_out"
        openssl pkey -in "$key_out" -pubout -out "$pub_out"
    fi

    local tmp
    make_temp_dir tmp
    openssl pkey -in "$key_out" -pubout -outform DER -out "$tmp/pub.der"
    validate_p256_spki_der "$tmp/pub.der" "generated key"

    local spki_b64
    spki_b64="$(spki_base64_from_key "$key_out")"
    [ -n "$spki_b64" ] || die "failed to extract SPKI Base64 from generated key"

    echo "Generated ECDSA P-256 private key: $key_out (mode 600)"
    if [ -n "$pub_out" ]; then
        echo "Wrote public key PEM: $pub_out"
    fi
    echo "SPKI Base64 (for TOOLCHAIN_MANIFEST_PUBLIC_KEY_SPKI_BASE64):"
    echo "$spki_b64"
}

cmd_sign() {
    [ $# -ge 2 ] && [ $# -le 3 ] || die "--sign requires <private-key.pem> <manifest-file> [signature-out]"
    local key_pem="$1"
    local manifest="$2"
    local sig_out="${3:-${manifest}.sig}"

    [ -f "$key_pem" ] || die "private key not found: $key_pem"
    [ -f "$manifest" ] || die "manifest file not found: $manifest"

    local tmp
    make_temp_dir tmp

    openssl pkey -in "$key_pem" -pubout -outform DER -out "$tmp/pub.der" 2>/dev/null \
        || die "could not parse private key: $key_pem"
    validate_p256_spki_der "$tmp/pub.der" "signing key"

    mkdir -p "$(dirname "$sig_out")"
    openssl dgst -sha256 -sign "$key_pem" -out "$sig_out" "$manifest"
    validate_der_ecdsa_signature_framing "$sig_out"

    openssl pkey -pubin -inform DER -in "$tmp/pub.der" -out "$tmp/pub.pem"
    openssl dgst -sha256 -verify "$tmp/pub.pem" -signature "$sig_out" "$manifest" >/dev/null

    echo "Signed $manifest -> $sig_out (self-verified OK)"
}

cmd_verify() {
    [ $# -eq 3 ] || die "--verify requires <public-key-pem-or-spki-base64> <manifest-file> <signature-file>"
    local pub_spec="$1"
    local manifest="$2"
    local sig_file="$3"

    [ -f "$manifest" ] || die "manifest file not found: $manifest"
    [ -f "$sig_file" ] || die "signature file not found: $sig_file"

    local tmp
    make_temp_dir tmp

    if [ -f "$pub_spec" ]; then
        if grep -q "BEGIN PUBLIC KEY" "$pub_spec" 2>/dev/null; then
            openssl pkey -pubin -in "$pub_spec" -outform DER -out "$tmp/pub.der" 2>/dev/null \
                || die "could not parse PEM public key: $pub_spec"
        elif grep -q "BEGIN.*PRIVATE KEY" "$pub_spec" 2>/dev/null; then
            openssl pkey -in "$pub_spec" -pubout -outform DER -out "$tmp/pub.der" 2>/dev/null \
                || die "could not parse PEM private key: $pub_spec"
        else
            cp "$pub_spec" "$tmp/pub.der"
        fi
    else
        local stripped
        stripped="$(printf '%s' "$pub_spec" | tr -d '[:space:]')"
        [ -n "$stripped" ] || die "empty public key specification"
        case "$stripped" in
            *[!A-Za-z0-9+/=]*) die "invalid Base64 public key" ;;
        esac
        printf '%s' "$stripped" | openssl base64 -d -A > "$tmp/pub.der" 2>/dev/null \
            || die "invalid Base64 public key"
    fi

    validate_p256_spki_der "$tmp/pub.der" "verification key"
    validate_der_ecdsa_signature_framing "$sig_file"

    openssl pkey -pubin -inform DER -in "$tmp/pub.der" -out "$tmp/pub.pem"
    openssl dgst -sha256 -verify "$tmp/pub.pem" -signature "$sig_file" "$manifest"
}

# A tag a release can carry: v followed by the version. Stricter than what the app reads, so a tag written
# without its v, which the app would never compare equal to, is refused here.
valid_release_tag() {
    [[ "$1" =~ ^v[0-9][A-Za-z0-9._-]*$ ]]
}

# v<versionName>, read out of the Gradle file the way release.yml's tag gate reads it: the first line that
# starts `versionName = `, and only a plain string literal on it. Anything else is refused rather than guessed.
gradle_release_tag() {
    [ -f "$GRADLE_FILE" ] || die "cannot read the app version: $GRADLE_FILE not found"
    local name
    name="$(grep -m1 -E '^[[:space:]]*versionName = ' "$GRADLE_FILE" \
        | sed -n -E 's@^[[:space:]]*versionName = "([^"]*)"[[:space:]]*(//.*)?$@\1@p' || true)"
    [ -n "$name" ] || die "could not read versionName from $GRADLE_FILE; the declaration moved or changed shape"
    valid_release_tag "v$name" || die "versionName \"$name\" in $GRADLE_FILE does not make a release tag"
    printf 'v%s\n' "$name"
}

# The base64 key ToolchainManifestVerifier.kt embeds, whitespace removed; empty when the constant is blank.
# The one place that reads it: release.yml used to carry this extraction three times. Comments are blanked
# before the declaration is looked for, so a mention of the name in a KDoc, or a declaration in a comment, is
# not one, and the file has to hold exactly one.
embedded_spki() {
    local source="${1:-$VERIFIER_SOURCE}"
    [ -f "$source" ] || die "verifier source not found: $source"
    command -v python3 >/dev/null 2>&1 || die "python3 is required to read $source"
    python3 - "$source" <<'PY' || exit 1
import pathlib, re, sys
src = pathlib.Path(sys.argv[1]).read_text(encoding="utf-8")
code = re.sub(
    r'"(?:\\.|[^"\\])*"|/\*.*?\*/|//[^\n]*',
    lambda m: m.group(0) if m.group(0).startswith('"') else ' ',
    src,
    flags=re.S,
)
matches = re.findall(
    r'\bconst\s+val\s+TOOLCHAIN_MANIFEST_PUBLIC_KEY_SPKI_BASE64(?:\s*:\s*String)?\s*=\s*"([^"]*)"',
    code,
)
if len(matches) != 1:
    sys.exit(f"error: expected exactly 1 TOOLCHAIN_MANIFEST_PUBLIC_KEY_SPKI_BASE64 declaration in {sys.argv[1]}, found {len(matches)}")
print("".join(matches[0].split()))
PY
}

cmd_embedded_spki() {
    [ $# -le 1 ] || die "--embedded-spki takes at most <verifier-source>"
    embedded_spki "$@"
}

sha256_hex() {
    openssl dgst -sha256 -r "$1" | awk '{print $1}'
}

cmd_manifest() {
    [ $# -ge 1 ] && [ $# -le 2 ] || die "--manifest requires <zip-dir> [<release-tag>]"
    local dir="$1"
    local tag="${2:-}"
    [ -d "$dir" ] || die "not a directory: $dir"
    if [ -z "$tag" ]; then
        tag="$(gradle_release_tag)"
    fi
    valid_release_tag "$tag" || die "not a release tag (v followed by the version, such as v1.11.1): $tag"

    local zips=()
    local zip
    for zip in "$dir"/*.zip; do
        if [ -f "$zip" ]; then
            zips+=("$zip")
        fi
    done
    [ ${#zips[@]} -gt 0 ] || die "no .zip files in $dir; there is nothing for the manifest to vouch for"

    # All lines are made before the file is touched: a failed hash then leaves no half manifest behind.
    local lines=""
    local digest
    for zip in "${zips[@]}"; do
        digest="$(sha256_hex "$zip")"
        [[ "$digest" =~ ^[0-9a-f]{64}$ ]] || die "could not hash $zip"
        lines+="$digest  $(basename "$zip")"$'\n'
    done
    printf '%s%s\n%s' "$RELEASE_LINE_PREFIX" "$tag" "$lines" > "$dir/toolchains.sha256"
    # A signature belongs to the manifest it was made over, not to this one.
    rm -f "$dir/toolchains.sha256.sig"
    echo "Wrote $dir/toolchains.sha256 for $tag (${#zips[@]} ZIPs)"
}

cmd_release_sign() {
    [ $# -eq 1 ] || die "--release-sign requires <zip-dir>"
    local dir="$1"
    local manifest="$dir/toolchains.sha256"
    local sig="$dir/toolchains.sha256.sig"
    [ -f "$manifest" ] || die "manifest not found: $manifest"

    local spki
    spki="$(embedded_spki)"
    if [ -n "${TOOLCHAIN_SIGNING_KEY_PEM:-}" ]; then
        [ -n "$spki" ] || die "TOOLCHAIN_SIGNING_KEY_PEM is configured, but TOOLCHAIN_MANIFEST_PUBLIC_KEY_SPKI_BASE64 in $VERIFIER_SOURCE is empty"
        local tmp
        make_temp_dir tmp
        (
            umask 077
            printf '%s\n' "$TOOLCHAIN_SIGNING_KEY_PEM" > "$tmp/key.pem"
        )
        cmd_sign "$tmp/key.pem" "$manifest" "$sig"
        # The signature has to verify under the key the app carries: that is what a device checks, and it is
        # stronger than comparing two encodings of a key.
        if ! bash "$0" --verify "$spki" "$manifest" "$sig" >/dev/null 2>&1; then
            rm -f "$sig"
            die "the signature does not verify under the key $VERIFIER_SOURCE embeds, so TOOLCHAIN_SIGNING_KEY_PEM is not that key"
        fi
        echo "Verified $sig under the key embedded in $VERIFIER_SOURCE"
    elif [ -n "$spki" ]; then
        die "$VERIFIER_SOURCE embeds a manifest signing public key, but the TOOLCHAIN_SIGNING_KEY_PEM secret is not configured"
    else
        echo "::notice::TOOLCHAIN_SIGNING_KEY_PEM is not configured; skipping toolchains.sha256.sig generation."
        rm -f "$sig"
    fi
}

cmd_release_check() {
    [ $# -ge 1 ] && [ $# -le 2 ] || die "--release-check requires <zip-dir> [<release-tag>]"
    local dir="$1"
    local tag="${2:-}"
    local manifest="$dir/toolchains.sha256"
    local sig="$dir/toolchains.sha256.sig"
    [ -f "$manifest" ] || die "manifest not found: $manifest"
    if [ -z "$tag" ]; then
        tag="$(gradle_release_tag)"
    fi
    valid_release_tag "$tag" || die "not a release tag (v followed by the version, such as v1.11.1): $tag"

    local first
    first="$(head -n 1 "$manifest")"
    [ "$first" = "$RELEASE_LINE_PREFIX$tag" ] \
        || die "the first line of $manifest is '$first', not '$RELEASE_LINE_PREFIX$tag': the app refuses a signed manifest that does not name its release"

    local spki
    spki="$(embedded_spki)"
    if [ -n "$spki" ]; then
        [ -f "$sig" ] || die "$sig is missing, but $VERIFIER_SOURCE embeds a manifest signing public key"
        bash "$0" --verify "$spki" "$manifest" "$sig" >/dev/null 2>&1 \
            || die "$sig does not verify against $manifest under the key $VERIFIER_SOURCE embeds"
        echo "ok: $manifest names $tag and $sig verifies under the embedded key"
    else
        echo "ok: $manifest names $tag (no signing key is embedded, so no signature is required)"
    fi
}

cmd_self_test() {
    # No secret reaches a test, whatever the caller exported: a case that means to sign sets its own key.
    unset TOOLCHAIN_SIGNING_KEY_PEM
    local tmp
    make_temp_dir tmp

    local key_a="$tmp/key-a.pem"
    local pub_a="$tmp/pub-a.pem"
    local key_b="$tmp/key-b.pem"
    local pub_b="$tmp/pub-b.pem"
    local manifest="$tmp/toolchains.sha256"
    local sig="$tmp/sub/toolchains.sha256.sig"

    cmd_generate_key "$key_a" --public-out "$pub_a" >/dev/null
    cmd_generate_key "$key_b" --public-out "$pub_b" >/dev/null

    # --force over an existing 0644 file must recreate a 0600 file.
    local forced_key="$tmp/forced-key.pem"
    printf 'stale\n' > "$forced_key"
    chmod 644 "$forced_key"
    cmd_generate_key "$forced_key" --force >/dev/null
    local forced_mode
    forced_mode="$(ls -ld "$forced_key" | awk '{print substr($1, 1, 10)}')"
    [ "$forced_mode" = "-rw-------" ] || die "self-test: --force key mode was $forced_mode, expected -rw-------"
    echo "  ok     --force unlinks existing file and writes private key with mode 0600"

    local spki_a
    spki_a="$(spki_base64_from_key "$key_a")"
    [ -n "$spki_a" ] || die "self-test: empty SPKI Base64"

    printf '9f2fcc7c90de090d6b87cd7e9718c1ea6cb21118fc2d5de9f97e5db6ac1e9c10  toolchain_ruby.zip\n' > "$manifest"

    cmd_sign "$key_a" "$manifest" "$sig" >/dev/null
    [ -s "$sig" ] || die "self-test: signature file is empty"

    cmd_verify "$pub_a" "$manifest" "$sig" >/dev/null || die "self-test: valid PEM verification failed"
    echo "  ok     valid signature verifies against public PEM"

    cmd_verify "$spki_a" "$manifest" "$sig" >/dev/null || die "self-test: valid SPKI Base64 verification failed"
    echo "  ok     valid signature verifies against SPKI Base64"

    # Tampered manifest must fail.
    local tampered_manifest="$tmp/toolchains-tampered.sha256"
    printf '0f2fcc7c90de090d6b87cd7e9718c1ea6cb21118fc2d5de9f97e5db6ac1e9c10  toolchain_ruby.zip\n' > "$tampered_manifest"
    if bash "$0" --verify "$pub_a" "$tampered_manifest" "$sig" >/dev/null 2>&1; then
        die "self-test: tampered manifest was unexpectedly accepted"
    fi
    echo "  ok     tampered manifest is rejected"

    # Tampered signature byte inside DER body must fail.
    local tampered_sig="$tmp/toolchains-tampered.sig"
    local sig_size last_hex flipped_dec
    sig_size="$(wc -c < "$sig" | tr -d '[:space:]')"
    dd if="$sig" of="$tampered_sig" bs=1 count=$((sig_size - 1)) 2>/dev/null
    last_hex="$(tail -c 1 "$sig" | od -An -tx1 | tr -d '[:space:]')"
    flipped_dec=$(( 0x$last_hex ^ 0x01 ))
    printf "\\$(printf '%03o' "$flipped_dec")" >> "$tampered_sig"
    if bash "$0" --verify "$pub_a" "$manifest" "$tampered_sig" >/dev/null 2>&1; then
        die "self-test: tampered signature was unexpectedly accepted"
    fi
    echo "  ok     tampered signature is rejected"

    # Trailing garbage byte after a valid DER signature must fail.
    local trailing_sig="$tmp/toolchains-trailing.sig"
    cp "$sig" "$trailing_sig"
    printf '\000' >> "$trailing_sig"
    if bash "$0" --verify "$pub_a" "$manifest" "$trailing_sig" >/dev/null 2>&1; then
        die "self-test: signature with trailing garbage byte was unexpectedly accepted"
    fi
    echo "  ok     trailing garbage byte after DER signature is rejected"

    # Wrong P-256 key must fail.
    if bash "$0" --verify "$pub_b" "$manifest" "$sig" >/dev/null 2>&1; then
        die "self-test: signature verified against a different key"
    fi
    echo "  ok     signature is rejected under a different P-256 key"

    # Non-P-256 EC key (secp384r1) must be rejected by both --sign and --verify.
    local key_p384="$tmp/key-p384.pem"
    local pub_p384="$tmp/pub-p384.pem"
    local sig_p384="$tmp/sig-p384.sig"
    openssl ecparam -name secp384r1 -genkey -noout -out "$key_p384" 2>/dev/null
    openssl pkey -in "$key_p384" -pubout -out "$pub_p384" 2>/dev/null
    openssl dgst -sha256 -sign "$key_p384" -out "$sig_p384" "$manifest" 2>/dev/null
    if bash "$0" --sign "$key_p384" "$manifest" "$tmp/out-p384.sig" >/dev/null 2>&1; then
        die "self-test: secp384r1 key was unexpectedly accepted by --sign"
    fi
    if bash "$0" --verify "$pub_p384" "$manifest" "$sig_p384" >/dev/null 2>&1; then
        die "self-test: secp384r1 key was unexpectedly accepted by --verify"
    fi
    echo "  ok     secp384r1 EC key is rejected by --sign and --verify"

    # RSA-2048 key must be rejected by both --sign and --verify.
    local key_rsa="$tmp/key-rsa.pem"
    local pub_rsa="$tmp/pub-rsa.pem"
    local sig_rsa="$tmp/sig-rsa.sig"
    openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$key_rsa" 2>/dev/null
    openssl pkey -in "$key_rsa" -pubout -out "$pub_rsa" 2>/dev/null
    openssl dgst -sha256 -sign "$key_rsa" -out "$sig_rsa" "$manifest" 2>/dev/null
    if bash "$0" --sign "$key_rsa" "$manifest" "$tmp/out-rsa.sig" >/dev/null 2>&1; then
        die "self-test: RSA-2048 key was unexpectedly accepted by --sign"
    fi
    if bash "$0" --verify "$pub_rsa" "$manifest" "$sig_rsa" >/dev/null 2>&1; then
        die "self-test: RSA-2048 key was unexpectedly accepted by --verify"
    fi
    echo "  ok     RSA-2048 key is rejected by --sign and --verify"

    # Invalid Base64 must fail cleanly without leaking platform base64 flag errors.
    local bad_b64_err
    bad_b64_err="$(bash "$0" --verify "%%%not-base64%%%" "$manifest" "$sig" 2>&1 || true)"
    case "$bad_b64_err" in
        *"invalid option"*) die "self-test: invalid Base64 leaked base64 option error: $bad_b64_err" ;;
    esac
    echo "  ok     invalid Base64 fails cleanly across platforms"

    # Sub-invocations (both succeeding and failing) must clean up all temp directories on EXIT.
    local probe_tmp="$tmp/leak-probe"
    mkdir -p "$probe_tmp"
    TMPDIR="$probe_tmp" bash "$0" --generate-key "$tmp/probe-key.pem" --public-out "$tmp/probe-pub.pem" >/dev/null
    TMPDIR="$probe_tmp" bash "$0" --sign "$tmp/probe-key.pem" "$manifest" "$tmp/probe.sig" >/dev/null
    TMPDIR="$probe_tmp" bash "$0" --verify "$tmp/probe-pub.pem" "$manifest" "$tmp/probe.sig" >/dev/null
    TMPDIR="$probe_tmp" bash "$0" --verify "$pub_rsa" "$manifest" "$sig_rsa" >/dev/null 2>&1 || true
    if [ -n "$(ls -A "$probe_tmp")" ]; then
        die "self-test: leaked temp directories in TMPDIR: $(ls -A "$probe_tmp")"
    fi
    echo "  ok     zero temporary directories leaked after --generate-key, --sign, and --verify"

    self_test_release "$tmp" "$key_a" "$key_b"
}

# Runs the command and dies when it succeeds: the case that must be refused.
must_fail() {
    local what="$1"
    shift
    if "$@" >/dev/null 2>&1; then
        die "self-test: $what was unexpectedly accepted"
    fi
}

# A verifier source holding one declaration of the embedded key (the second argument, possibly blank), with
# the same name in a KDoc and in a line comment, as the real file mentions it.
write_fixture_verifier() {
    printf '%s\n' \
        'internal object ToolchainManifestVerifier {' \
        '    /** Paste the key into [TOOLCHAIN_MANIFEST_PUBLIC_KEY_SPKI_BASE64]. */' \
        '    // const val TOOLCHAIN_MANIFEST_PUBLIC_KEY_SPKI_BASE64 = "comment"' \
        "    internal const val TOOLCHAIN_MANIFEST_PUBLIC_KEY_SPKI_BASE64: String = \"$2\"" \
        '}' > "$1"
}

# The release modes, run on a copy of this script inside a throwaway tree laid out like the repository. The
# script takes the Kotlin source and the Gradle file from where it sits, so those are fixtures written here.
self_test_release() {
    local tmp="$1" key_a="$2" key_b="$3"
    local tree="$tmp/tree"
    local copy="$tree/scripts/sign-toolchain-manifest.sh"
    local verifier="$tree/android/app/src/main/kotlin/com/vscodroid/setup/ToolchainManifestVerifier.kt"
    local gradle="$tree/android/app/build.gradle.kts"
    local zips="$tree/zips"
    mkdir -p "$tree/scripts" "$(dirname "$verifier")" "$zips"
    cp "$0" "$copy"
    printf '%s\n' 'android {' '    defaultConfig {' '        // versionName = "9.9.9"' \
        '        versionName = "4.5.6" // "ignored"' '        versionCode = 7' '    }' '}' > "$gradle"
    printf 'alpha' > "$zips/toolchain_a.zip"
    printf 'bravo' > "$zips/toolchain_b.zip"
    printf 'not a toolchain' > "$zips/notes.txt"

    local spki_a spki_b
    spki_a="$(spki_base64_from_key "$key_a")"
    spki_b="$(spki_base64_from_key "$key_b")"
    local key_p384="$tmp/tree-key-p384.pem"
    openssl ecparam -name secp384r1 -genkey -noout -out "$key_p384" 2>/dev/null

    # --embedded-spki: the declaration, not the mentions of its name.
    write_fixture_verifier "$verifier" "$spki_a"
    [ "$(bash "$copy" --embedded-spki)" = "$spki_a" ] || die "self-test: --embedded-spki did not print the embedded key"
    [ "$(bash "$0" --embedded-spki "$verifier")" = "$spki_a" ] || die "self-test: --embedded-spki ignored its path"
    write_fixture_verifier "$verifier" ""
    [ -z "$(bash "$copy" --embedded-spki)" ] || die "self-test: --embedded-spki printed a key for a blank constant"
    write_fixture_verifier "$verifier" "$spki_a"
    printf '%s\n' '    const val TOOLCHAIN_MANIFEST_PUBLIC_KEY_SPKI_BASE64 = "second"' >> "$verifier"
    must_fail "two declarations of the embedded key" bash "$copy" --embedded-spki
    printf '%s\n' 'internal object ToolchainManifestVerifier {}' > "$verifier"
    must_fail "a source with no declaration of the embedded key" bash "$copy" --embedded-spki
    echo "  ok     --embedded-spki reads the one declaration, blank or not, and refuses none or two"

    # --manifest: the release line first, then one sha256sum line per ZIP and nothing else.
    local expected="$tmp/tree-expected.sha256"
    printf '# release v1.2.3\n%s  toolchain_a.zip\n%s  toolchain_b.zip\n' \
        8ed3f6ad685b959ead7022518e1af76cd816f8e8ec7ccdda1ed4018e8f2223f8 \
        f144a6907dc4284d1f9fe6a7d9b9ff53c02c1d07ba68f24d413d7ff7f757a782 > "$expected"
    printf 'stale' > "$zips/toolchains.sha256.sig"
    bash "$copy" --manifest "$zips" v1.2.3 >/dev/null
    cmp -s "$expected" "$zips/toolchains.sha256" || die "self-test: --manifest did not write the release line and the digests"
    [ ! -e "$zips/toolchains.sha256.sig" ] || die "self-test: --manifest left a signature made over an earlier manifest"
    echo "  ok     --manifest writes the release line and the digests, and drops a stale signature"

    bash "$copy" --manifest "$zips" >/dev/null
    [ "$(head -n 1 "$zips/toolchains.sha256")" = "# release v4.5.6" ] || die "self-test: --manifest did not take the tag from versionName"
    echo "  ok     --manifest takes v<versionName> from the Gradle file when no tag is given"

    local bad_tag
    mkdir -p "$tree/refused"
    printf 'alpha' > "$tree/refused/toolchain_a.zip"
    for bad_tag in "1.2.3" "v" "vx" "v1.2.3 x" "v1/2" $'v1.2.3\nv2'; do
        must_fail "the tag '$bad_tag'" bash "$copy" --manifest "$tree/refused" "$bad_tag"
        [ ! -e "$tree/refused/toolchains.sha256" ] || die "self-test: --manifest wrote a manifest for the tag '$bad_tag'"
    done
    mkdir -p "$tree/empty"
    must_fail "a directory with no ZIPs" bash "$copy" --manifest "$tree/empty" v1.2.3
    must_fail "a missing directory" bash "$copy" --manifest "$tree/missing" v1.2.3
    local gradle_line
    for gradle_line in 'versionName = "1.5.0" + "-test"' 'versionName = rootProject.ext["v"]' 'versionName = ""' 'name = "1.5.0"'; do
        printf '%s\n' "$gradle_line" > "$gradle"
        must_fail "the Gradle line '$gradle_line'" bash "$copy" --manifest "$tree/refused"
    done
    rm -f "$gradle"
    must_fail "a missing Gradle file" bash "$copy" --manifest "$tree/refused"
    printf 'versionName = "4.5.6"\n' > "$gradle"
    echo "  ok     --manifest refuses a tag without its v, no ZIPs, and a version it cannot read exactly"

    # --release-sign: fail closed on every disagreement between the secret and the embedded key.
    local out
    write_fixture_verifier "$verifier" "$spki_a"
    bash "$copy" --manifest "$zips" v1.2.3 >/dev/null
    out="$(env TOOLCHAIN_SIGNING_KEY_PEM="$(cat "$key_a")" bash "$copy" --release-sign "$zips" 2>&1)" \
        || die "self-test: --release-sign failed for the embedded key: $out"
    case "$out" in
        *"PRIVATE KEY"*) die "self-test: --release-sign printed the private key" ;;
    esac
    bash "$0" --verify "$spki_a" "$zips/toolchains.sha256" "$zips/toolchains.sha256.sig" >/dev/null \
        || die "self-test: the signature --release-sign wrote does not verify under the embedded key"
    echo "  ok     --release-sign signs with the secret and the result verifies under the embedded key"

    write_fixture_verifier "$verifier" "$spki_b"
    bash "$copy" --manifest "$zips" v1.2.3 >/dev/null
    must_fail "a secret that is not the embedded key" env TOOLCHAIN_SIGNING_KEY_PEM="$(cat "$key_a")" bash "$copy" --release-sign "$zips"
    [ ! -e "$zips/toolchains.sha256.sig" ] || die "self-test: --release-sign left a signature the embedded key does not verify"
    write_fixture_verifier "$verifier" ""
    must_fail "a secret with no key embedded" env TOOLCHAIN_SIGNING_KEY_PEM="$(cat "$key_a")" bash "$copy" --release-sign "$zips"
    [ ! -e "$zips/toolchains.sha256.sig" ] || die "self-test: --release-sign signed with no key embedded"
    write_fixture_verifier "$verifier" "$spki_a"
    must_fail "a secret that is not P-256" env TOOLCHAIN_SIGNING_KEY_PEM="$(cat "$key_p384")" bash "$copy" --release-sign "$zips"
    must_fail "an embedded key and no secret" env -u TOOLCHAIN_SIGNING_KEY_PEM bash "$copy" --release-sign "$zips"
    printf '%s\n' '    const val TOOLCHAIN_MANIFEST_PUBLIC_KEY_SPKI_BASE64 = "second"' >> "$verifier"
    must_fail "two declarations of the embedded key" env TOOLCHAIN_SIGNING_KEY_PEM="$(cat "$key_a")" bash "$copy" --release-sign "$zips"
    write_fixture_verifier "$verifier" ""
    printf 'stale' > "$zips/toolchains.sha256.sig"
    env -u TOOLCHAIN_SIGNING_KEY_PEM bash "$copy" --release-sign "$zips" >/dev/null \
        || die "self-test: --release-sign failed with neither a secret nor an embedded key"
    [ ! -e "$zips/toolchains.sha256.sig" ] || die "self-test: --release-sign kept a signature while skipping signing"
    echo "  ok     --release-sign refuses a secret and a key that disagree, and signs nothing when neither is set"

    local probe="$tmp/tree-leak-probe"
    mkdir -p "$probe"
    write_fixture_verifier "$verifier" "$spki_a"
    TMPDIR="$probe" TOOLCHAIN_SIGNING_KEY_PEM="$(cat "$key_a")" bash "$copy" --release-sign "$zips" >/dev/null
    TMPDIR="$probe" bash "$copy" --release-check "$zips" v1.2.3 >/dev/null
    TMPDIR="$probe" TOOLCHAIN_SIGNING_KEY_PEM="$(cat "$key_b")" bash "$copy" --release-sign "$zips" >/dev/null 2>&1 || true
    if [ -n "$(ls -A "$probe")" ]; then
        die "self-test: the signing key was left in TMPDIR: $(ls -A "$probe")"
    fi
    echo "  ok     --release-sign leaves no key material in the temporary directory, on success or failure"

    # --release-check: what the release job runs on what it downloaded.
    bash "$copy" --manifest "$zips" v1.2.3 >/dev/null
    env TOOLCHAIN_SIGNING_KEY_PEM="$(cat "$key_a")" bash "$copy" --release-sign "$zips" >/dev/null
    bash "$copy" --release-check "$zips" v1.2.3 >/dev/null || die "self-test: --release-check refused a good manifest"
    must_fail "a manifest that names another release" bash "$copy" --release-check "$zips" v1.2.4
    must_fail "a tag without its v" bash "$copy" --release-check "$zips" 1.2.3
    must_fail "a release check of the default tag against a manifest of another" bash "$copy" --release-check "$zips"
    bash "$copy" --manifest "$zips" >/dev/null
    env TOOLCHAIN_SIGNING_KEY_PEM="$(cat "$key_a")" bash "$copy" --release-sign "$zips" >/dev/null
    bash "$copy" --release-check "$zips" >/dev/null || die "self-test: --release-check refused the default tag it was written with"
    cp "$zips/toolchains.sha256" "$tmp/tree-signed.sha256"
    printf '%s  toolchain_c.zip\n' 8ed3f6ad685b959ead7022518e1af76cd816f8e8ec7ccdda1ed4018e8f2223f8 >> "$zips/toolchains.sha256"
    must_fail "a manifest changed after it was signed" bash "$copy" --release-check "$zips" v4.5.6
    cp "$tmp/tree-signed.sha256" "$zips/toolchains.sha256"
    mv "$zips/toolchains.sha256.sig" "$tmp/tree-signed.sig"
    must_fail "a missing signature while a key is embedded" bash "$copy" --release-check "$zips" v4.5.6
    printf 'junk' > "$zips/toolchains.sha256.sig"
    must_fail "a signature that is not one" bash "$copy" --release-check "$zips" v4.5.6
    echo "  ok     --release-check refuses another release, a changed manifest, and a missing or bad signature"

    # A set from before manifests named their release: validly signed, and refused by name. The same set
    # with the line below the digests is refused too, because only the first line counts.
    printf '%s  toolchain_a.zip\n' 8ed3f6ad685b959ead7022518e1af76cd816f8e8ec7ccdda1ed4018e8f2223f8 > "$zips/toolchains.sha256"
    env TOOLCHAIN_SIGNING_KEY_PEM="$(cat "$key_a")" bash "$copy" --release-sign "$zips" >/dev/null
    must_fail "a signed manifest of the shape before releases were named" bash "$copy" --release-check "$zips" v4.5.6
    printf '%s  toolchain_a.zip\n# release v4.5.6\n' 8ed3f6ad685b959ead7022518e1af76cd816f8e8ec7ccdda1ed4018e8f2223f8 > "$zips/toolchains.sha256"
    env TOOLCHAIN_SIGNING_KEY_PEM="$(cat "$key_a")" bash "$copy" --release-sign "$zips" >/dev/null
    must_fail "a release line below the digests" bash "$copy" --release-check "$zips" v4.5.6
    echo "  ok     --release-check refuses a signed manifest that names no release on its first line"

    write_fixture_verifier "$verifier" ""
    bash "$copy" --manifest "$zips" >/dev/null
    bash "$copy" --release-check "$zips" >/dev/null || die "self-test: --release-check required a signature with no key embedded"
    echo "  ok     --release-check asks for no signature while no key is embedded"
}

main() {
    require_openssl
    [ $# -ge 1 ] || { usage; exit 1; }
    local mode="$1"
    shift
    case "$mode" in
        --generate-key) cmd_generate_key "$@" ;;
        --sign)         cmd_sign "$@" ;;
        --verify)       cmd_verify "$@" ;;
        --manifest)     cmd_manifest "$@" ;;
        --release-sign) cmd_release_sign "$@" ;;
        --release-check) cmd_release_check "$@" ;;
        --embedded-spki) cmd_embedded_spki "$@" ;;
        --self-test)    cmd_self_test "$@" ;;
        -h|--help)      usage ;;
        *)              die "unknown mode: $mode (use --help)" ;;
    esac
}

main "$@"
