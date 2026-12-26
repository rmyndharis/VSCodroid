#!/usr/bin/env python3
"""Validate Google Play Store release notes under whatsnew/.

    check-play-whatsnew.py [--self-test | [dir [version]]]

Google Play rejects an edit commit if any localized release note exceeds
500 characters, uses an unsupported BCP-47 locale tag (such as `id-ID`
instead of `id`), or is empty. Checking `whatsnew/` in lint.yml and
release.yml catches those mistakes before the 450+ MB bundle upload runs.

The first line of every note names the version it is of. It is compared with
`version`, and without arguments with the versionName of build.gradle.kts, so a
release never goes out with the notes of the one before it.

Also exposes `load_release_notes()` so `scripts/publish-google-play.py`
reads and validates the exact same files with the exact same rules.
"""

from __future__ import annotations

import pathlib
import re
import sys
import tempfile

ROOT = pathlib.Path(__file__).resolve().parent.parent
DEFAULT_DIR = ROOT / "whatsnew"
GRADLE = ROOT / "android/app/build.gradle.kts"
MAX_CHARS = 500
REQUIRED_LOCALE = "en-US"
FILE_PREFIX = "whatsnew-"

# Banned Unicode dashes (same codepoints enforced by check-plain-punctuation.py).
BANNED_DASHES = {
    chr(0x2013): "U+2013 EN DASH",
    chr(0x2014): "U+2014 EM DASH",
    chr(0x2015): "U+2015 HORIZONTAL BAR",
}

# Google Play Console supported BCP-47 store listing / release-note locale tags.
PLAY_LOCALES = frozenset({
    "af", "am", "ar", "az-AZ", "be", "bg", "bn-BD", "ca", "cs-CZ", "da-DK",
    "de-DE", "el-GR", "en-AU", "en-CA", "en-GB", "en-IN", "en-SG", "en-US",
    "en-ZA", "es-419", "es-ES", "es-US", "et", "eu-ES", "fa", "fa-AE",
    "fa-AF", "fa-IR", "fi-FI", "fil", "fr-CA", "fr-FR", "gl-ES", "gu",
    "hi-IN", "hr", "hu-HU", "hy-AM", "id", "is-IS", "it-IT", "iw-IL",
    "ja-JP", "ka-GE", "kk", "km-KH", "kn-IN", "ko-KR", "ky-KG", "lo-LA",
    "lt", "lv", "mk-MK", "ml-IN", "mn-MN", "mr-IN", "ms", "ms-MY", "my-MM",
    "ne-NP", "nl-NL", "no-NO", "pa", "pl-PL", "pt-BR", "pt-PT", "rm", "ro",
    "ru-RU", "si-LK", "sk", "sl", "sq", "sr", "sv-SE", "sw", "ta-IN",
    "te-IN", "th", "tr-TR", "uk", "ur", "vi", "zh-CN", "zh-HK", "zh-TW", "zu",
})


def load_release_notes(
    whatsnew_dir: pathlib.Path, version: str | None = None
) -> tuple[list[dict[str, str]], list[str]]:
    """Return `(release_notes, errors)` for all `whatsnew-<locale>` files in `whatsnew_dir`, each of `version`."""
    errors: list[str] = []
    notes: list[dict[str, str]] = []

    if not whatsnew_dir.is_dir():
        return [], [f"{whatsnew_dir}: directory does not exist"]

    entries = sorted(p for p in whatsnew_dir.iterdir() if not p.name.startswith("."))
    if not entries:
        return [], [f"{whatsnew_dir}: directory is empty (expected at least {FILE_PREFIX}{REQUIRED_LOCALE})"]

    seen_locales: set[str] = set()
    for entry in entries:
        if not entry.is_file():
            errors.append(f"{entry}: unexpected non-file entry in whatsnew directory")
            continue
        if not entry.name.startswith(FILE_PREFIX):
            errors.append(f"{entry}: filename must start with {FILE_PREFIX!r} (e.g. {FILE_PREFIX}{REQUIRED_LOCALE})")
            continue
        locale = entry.name[len(FILE_PREFIX):]
        if locale not in PLAY_LOCALES:
            errors.append(
                f"{entry}: unsupported Google Play locale {locale!r} "
                f"(use Google Play BCP-47 tags such as 'en-US' or 'id')"
            )
            continue
        if locale in seen_locales:
            errors.append(f"{entry}: duplicate locale {locale!r}")
            continue
        seen_locales.add(locale)

        try:
            raw = entry.read_text(encoding="utf-8")
        except (OSError, UnicodeDecodeError) as exc:
            errors.append(f"{entry}: could not read as UTF-8 ({exc})")
            continue

        text = raw.strip()
        if not text:
            errors.append(f"{entry}: release notes file is empty")
            continue

        title = text.splitlines()[0]
        if version and not re.search(rf"(?<![0-9.]){re.escape(version)}(?![0-9]|[.-][0-9A-Za-z])", title):
            errors.append(f"{entry}: the first line must name version {version}, not {title!r}")

        for dash, label in BANNED_DASHES.items():
            if dash in text:
                errors.append(f"{entry}: contains banned character {label}")

        length = len(text)
        if length > MAX_CHARS:
            errors.append(
                f"{entry}: {length} characters exceeds Google Play's {MAX_CHARS}-character limit "
                f"(over by {length - MAX_CHARS})"
            )
            continue

        notes.append({"language": locale, "text": text})

    if REQUIRED_LOCALE not in seen_locales:
        errors.append(
            f"{whatsnew_dir}: missing required default locale file {FILE_PREFIX}{REQUIRED_LOCALE}"
        )

    # Sort deterministically with en-US first, then alphabetical by locale.
    notes.sort(key=lambda item: (item["language"] != REQUIRED_LOCALE, item["language"]))
    return notes, errors


def self_test() -> int:
    """Verify the checker rejects malformed notes and accepts valid ones."""
    with tempfile.TemporaryDirectory(prefix="vscodroid-whatsnew-test-") as tmp:
        base = pathlib.Path(tmp)

        # 1. Valid en-US + id (exact 500-char boundary passes)
        good = base / "good"
        good.mkdir()
        (good / "whatsnew-en-US").write_text("x" * MAX_CHARS + "\n", encoding="utf-8")
        (good / "whatsnew-id").write_text("Pembaruan stabilitas.\n", encoding="utf-8")
        notes, errors = load_release_notes(good)
        if errors or [n["language"] for n in notes] != ["en-US", "id"]:
            print(f"  FAIL   self-test: valid whatsnew dir rejected: {errors}", file=sys.stderr)
            return 1

        # 2. Missing en-US
        no_en = base / "no-en"
        no_en.mkdir()
        (no_en / "whatsnew-id").write_text("Catatan rilis.\n", encoding="utf-8")
        _, errors = load_release_notes(no_en)
        if not any(REQUIRED_LOCALE in e for e in errors):
            print("  FAIL   self-test: missing whatsnew-en-US was admitted", file=sys.stderr)
            return 1

        # 3. Over 500 chars (501)
        too_long = base / "too-long"
        too_long.mkdir()
        (too_long / "whatsnew-en-US").write_text("x" * (MAX_CHARS + 1), encoding="utf-8")
        _, errors = load_release_notes(too_long)
        if not any("500" in e for e in errors):
            print("  FAIL   self-test: 501-character note was admitted", file=sys.stderr)
            return 1

        # 4. Invalid locale tag (id-ID instead of id)
        bad_locale = base / "bad-locale"
        bad_locale.mkdir()
        (bad_locale / "whatsnew-en-US").write_text("Bug fixes.\n", encoding="utf-8")
        (bad_locale / "whatsnew-id-ID").write_text("Perbaikan.\n", encoding="utf-8")
        _, errors = load_release_notes(bad_locale)
        if not any("id-ID" in e for e in errors):
            print("  FAIL   self-test: unsupported locale id-ID was admitted", file=sys.stderr)
            return 1

        # 5. Empty file
        empty = base / "empty"
        empty.mkdir()
        (empty / "whatsnew-en-US").write_text("   \n\t\n", encoding="utf-8")
        _, errors = load_release_notes(empty)
        if not any("empty" in e for e in errors):
            print("  FAIL   self-test: empty note file was admitted", file=sys.stderr)
            return 1

        # 6. Banned Unicode dash
        dashed = base / "dashed"
        dashed.mkdir()
        (dashed / "whatsnew-en-US").write_text("Fix " + chr(0x2014) + " crash\n", encoding="utf-8")
        _, errors = load_release_notes(dashed)
        if not any("U+2014" in e for e in errors):
            print("  FAIL   self-test: banned dash was admitted", file=sys.stderr)
            return 1

        # 7. Stray non-whatsnew file
        stray = base / "stray"
        stray.mkdir()
        (stray / "whatsnew-en-US").write_text("Bug fixes.\n", encoding="utf-8")
        (stray / "README.md").write_text("notes\n", encoding="utf-8")
        _, errors = load_release_notes(stray)
        if not any("README.md" in e for e in errors):
            print("  FAIL   self-test: stray file in whatsnew/ was admitted", file=sys.stderr)
            return 1

        # 8. Notes of another version
        versioned = base / "versioned"
        versioned.mkdir()
        (versioned / "whatsnew-en-US").write_text("What's new in 1.14.2:\n- Fixes since 1.14.1\n", encoding="utf-8")
        for version, named in (("1.14.2", True), ("1.14.1", False), ("1.14.20", False), ("1.14", False), ("14.2", False)):
            _, errors = load_release_notes(versioned, version)
            if named != (not errors):
                print(f"  FAIL   self-test: notes of 1.14.2 {'refused' if named else 'admitted'} for {version}", file=sys.stderr)
                return 1

    print("  ok     self-test: Play Store whatsnew checker rejects 7 bad inputs and accepts 500-char boundary")
    return 0


def main(argv: list[str]) -> int:
    if argv == ["--self-test"]:
        return self_test()
    if len(argv) > 2 or (argv and argv[0].startswith("-")):
        print("usage: check-play-whatsnew.py [--self-test | <whatsnew-dir> [version]]", file=sys.stderr)
        return 2

    target = pathlib.Path(argv[0]) if argv else DEFAULT_DIR
    if argv:
        version = argv[1] if len(argv) == 2 else None
    else:
        version = re.search(r'^\s*versionName = "([^"]+)"', GRADLE.read_text(encoding="utf-8"), re.M).group(1)
    notes, errors = load_release_notes(target, version)
    if errors:
        for err in errors:
            print(f"::error::{err}", file=sys.stderr)
        print(f"  FAIL   {len(errors)} problem(s) in {target}", file=sys.stderr)
        return 1

    summary = ", ".join(f"{n['language']} ({len(n['text'])}/{MAX_CHARS})" for n in notes)
    print(f"  ok     Play Store release notes valid: {summary}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
