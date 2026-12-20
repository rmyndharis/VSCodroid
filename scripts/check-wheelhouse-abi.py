#!/usr/bin/env python3
"""Fails the build when the wheelhouse is for a Python the APK no longer carries.

`wheelhouse.json` pins wheels tagged `cp314-...`, and the interpreter that has to
import them is chosen somewhere else entirely: `scripts/download-python.sh`
resolves the version from the Termux index at build time, so a Python minor bump
arrives because upstream moved, not because anyone here decided. When it does,
every wheel in the mirror becomes uninstallable at once.

Without this the failure is silent and remote. The APK ships, pip is pointed at a
page full of `cp314` wheels by a device running `cp315`, none of them match the
tag set, and the user sees `Could not find a version that satisfies the
requirement numpy`, which reads like a network problem. Weeks later.

It also holds the published page to the manifest: the page for this runtime
ABI, `docs/site/wheels/<python-version>/wheels.html` (OpenSSL 3) or
`docs/site/wheels/<python-version>-openssl<major>/wheels.html` (OpenSSL 4+),
must list exactly the wheels `wheelhouse.json` pins, with their digests,
tagged for that minor, on the release it names. Otherwise a one-field edit to
`python-version` or `openssl-major` satisfies the first check while the page
still offers wheels for the old runtime.

Separate from `build-wheelhouse.py`, which performs the same comparison, because
that one is run by hand when the wheelhouse is rebuilt and downloads every wheel.
This is the half that runs on every build that packages assets.

    check-wheelhouse-abi.py           compare the manifest against the asset tree and the page
"""

import json
import pathlib
import re
import sys

REPO = pathlib.Path(__file__).resolve().parent.parent
MANIFEST = REPO / "wheelhouse.json"
LIB_DIR = REPO / "android/app/src/main/assets/usr/lib"
RELEASES = "https://github.com/rmyndharis/VSCodroid/releases/download"

# Where a person looks for what pip is pointed at, and where the software VSCodroid re-hosts is credited.
DOCUMENTS = ("docs/USER_GUIDE.md", "NOTICE.md", "docs/LEGAL_NOTICES.md")


def page_slot(declared, openssl_major=None):
    if openssl_major is not None:
        raw = str(openssl_major)
        if not re.fullmatch(r"[0-9]+", raw):
            raise ValueError(f"wheelhouse.json openssl-major must be an integer, got {openssl_major!r}")
        if int(raw) >= 4:
            return f"{declared}-openssl{int(raw)}"
    return declared


def bundled_openssl_major(lib_dir=None):
    target = lib_dir if lib_dir is not None else LIB_DIR
    majors = [int(m.group(1)) for p in target.glob("libcrypto.so.*")
              if (m := re.fullmatch(r"libcrypto\.so\.([0-9]+)", p.name))]
    return str(max(majors)) if majors else None


def page_problems(manifest, declared):
    """What is wrong with the committed page for this manifest, if anything."""
    try:
        slot = page_slot(declared, manifest.get("openssl-major"))
    except ValueError as exc:
        return [str(exc)]
    page = REPO / "docs/site/wheels" / slot / "wheels.html"
    if not page.is_file():
        return [f"{page.relative_to(REPO)} is missing, so pip on a {declared} device is pointed at nothing"]
    abi = "cp" + declared.replace(".", "")
    tag = f"{abi}-{abi}-android_24_arm64_v8a"
    expected = set()
    problems = []
    packages = manifest.get("packages", [])
    if not packages:
        return ["wheelhouse.json lists no packages"]
    for package in packages:
        url = package["url"]
        built_from = package.get("built-from")
        if built_from is not None:
            script = built_from.get("script")
            if not script or not (REPO / script).is_file():
                problems.append(f"{package['name']} built-from.script {script!r} does not exist")
        if url.endswith(".deb"):
            name = re.sub(r"[-_.]+", "_", package["name"]).lower()
            filename = f"{name}-{package['version']}-{tag}.whl"
        else:
            filename = url.rsplit("/", 1)[-1]
            # The manifest's `version` is otherwise decoration for a mirrored
            # wheel: the filename comes from the URL, the digest is taken of
            # whatever that URL served, and nothing reads the wheel's own
            # metadata. A version bumped here without the URL moving would leave
            # the page, the release and this check all agreeing about a file that
            # is the older wheel.
            prefix = f"{re.sub(r'[-_.]+', '_', package['name']).lower()}-{package['version']}-"
            if not filename.endswith(".whl") or not filename.startswith(prefix):
                problems.append(
                    f"{filename} is not {package['name']} {package['version']}: the manifest's "
                    "version does not name the wheel it pins"
                )
        expected.add((f"{RELEASES}/{manifest.get('release-tag')}/{filename}", package.get("sha256")))
        notices = package.get("notices")
        if notices:
            name = re.sub(r"[-_.]+", "_", package["name"]).lower()
            expected.add((
                f"{RELEASES}/{manifest.get('release-tag')}/{name}-{package['version']}-THIRD-PARTY-NOTICES.txt",
                notices.get("sha256"),
            ))
    listed = set()
    for link in re.findall(r'href="([^"]*)"', page.read_text(encoding="utf-8")):
        href, _, fragment = link.partition("#")
        match = re.fullmatch(r"sha256=([0-9a-f]{64})", fragment)
        if match:
            listed.add((href, match.group(1)))
        else:
            problems.append(f"the page links {link} without a sha256 digest, which pip would not check")
    problems += [f"the page lists {href} ({digest[:12]}), which the manifest does not pin"
                 for href, digest in sorted(listed - expected)]
    problems += [f"the page does not list {href} ({(digest or 'no digest')[:12]})"
                 for href, digest in sorted(expected - listed)]
    problems += [f"{href} is not tagged {tag}" for href, _ in sorted(listed)
                 if href.endswith(".whl") and tag not in href.rsplit("/", 1)[-1]]
    return problems


def document_problems(manifest):
    """Every pinned wheel is named in the documents of DOCUMENTS, at the version pinned.

    The guide's list and the two notice tables were written by hand when each wheel was added, and two
    wheels reached the manifest and the page with neither: a package pip installs from this project's
    release, with its licence, was named nowhere a person reads.

    A substring test was not enough to hold them to it: "the cryptography module", a version the
    manifest had moved past, or a longer name such as `pycffi` all passed. So the guide and
    LEGAL_NOTICES.md must give the name as a whole word followed by exactly the pinned version, and
    NOTICE.md, which gives no versions, must have a table row whose first cell is the name. A version
    that ends a sentence is still that version; one followed by another digit, component or suffix is not.
    """
    problems = []
    for relative in DOCUMENTS:
        path = REPO / relative
        if not path.is_file():
            problems.append(f"{relative} is missing")
            continue
        text = path.read_text(encoding="utf-8").lower().replace("_", "-")
        for package in sorted(manifest.get("packages", []), key=lambda p: p["name"]):
            name = re.escape(package["name"].lower().replace("_", "-"))
            if relative == "NOTICE.md":
                if not re.search(rf"^\|\s*{name}\s*\|", text, re.M):
                    problems.append(f"{relative} has no table row for {package['name']}")
            elif not re.search(
                rf"(?<![\w-]){name}(?![\w-])[`\s|]*{re.escape(package['version'].lower())}(?![\w+-]|\.\w)",
                text,
            ):
                problems.append(f"{relative} does not name {package['name']} {package['version']}")
    return problems


def main() -> int:
    if not MANIFEST.is_file():
        print(f"FAIL {MANIFEST.name} is missing, so nothing pins what pip is offered", file=sys.stderr)
        return 1

    manifest = json.loads(MANIFEST.read_text(encoding="utf-8"))
    declared = manifest.get("python-version")
    if not declared:
        print(f"FAIL {MANIFEST.name} does not name a python-version", file=sys.stderr)
        return 1

    problems = page_problems(manifest, declared)
    if problems:
        print(
            "FAIL the wheelhouse page does not match wheelhouse.json:\n     "
            + "\n     ".join(problems)
            + "\n     Regenerate it with scripts/build-wheelhouse.py.",
            file=sys.stderr,
        )
        return 1

    problems = document_problems(manifest)
    if problems:
        print(
            "FAIL a wheel wheelhouse.json pins is not named where people look for it:\n     "
            + "\n     ".join(problems),
            file=sys.stderr,
        )
        return 1

    runtimes = sorted(LIB_DIR.glob("libpython3.*.so"))
    if not runtimes:
        # A build shape with no Python is legitimate, and this check has nothing
        # to compare. It is not an excuse to pass silently on a tree that simply
        # has not been built yet, so say which it was.
        print(f"  skip   no libpython in {LIB_DIR.relative_to(REPO)}; nothing to compare")
        return 0
    if len(runtimes) > 1:
        print(
            "FAIL more than one Python runtime is in the asset tree: "
            + ", ".join(p.name for p in runtimes)
            + "\n     download-python.sh removes superseded ones, so this tree was assembled\n"
            "     by something else and the version this check reads is a coin toss.",
            file=sys.stderr,
        )
        return 1

    bundled = runtimes[0].name[len("libpython"):-len(".so")]
    if bundled != declared:
        tagged = {p["name"] for p in manifest.get("packages", [])}
        print(
            f"FAIL the wheelhouse is pinned to Python {declared} and the APK carries {bundled}.\n"
            f"     Every wheel in it would install nowhere: {', '.join(sorted(tagged)) or 'none listed'}.\n"
            "     Re-pin wheelhouse.json against the new interpreter and rebuild the\n"
            "     wheelhouse release, keeping the previous version's page for devices\n"
            "     still on the older APK. docs/10-RELEASE_PLAN.md section 8.3.",
            file=sys.stderr,
        )
        return 1

    raw_openssl = manifest.get("openssl-major")
    declared_openssl = str(raw_openssl) if raw_openssl is not None else "3"
    bundled_openssl = bundled_openssl_major()
    if bundled_openssl is None:
        print(
            f"FAIL no libcrypto.so.<N> found in {LIB_DIR.relative_to(REPO)}, "
            f"so the wheelhouse OpenSSL major ({declared_openssl}) cannot be verified.",
            file=sys.stderr,
        )
        return 1
    if bundled_openssl != declared_openssl:
        print(
            f"FAIL the wheelhouse is pinned to OpenSSL {declared_openssl} and the APK carries OpenSSL {bundled_openssl}.\n"
            "     Re-pin wheelhouse.json (including openssl-major) against the new OpenSSL ABI\n"
            "     and rebuild the wheelhouse release, keeping the previous ABI's page for devices\n"
            "     still on the older APK. docs/10-RELEASE_PLAN.md section 8.3.",
            file=sys.stderr,
        )
        return 1

    print(
        f"  ok     wheelhouse pinned to Python {declared} / OpenSSL {declared_openssl}, "
        "which is what the APK carries, and its page matches"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
