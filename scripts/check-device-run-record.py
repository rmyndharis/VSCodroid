#!/usr/bin/env python3
"""Require device runs on both the minimum and target Android API levels.

    check-device-run-record.py              fail unless DEVICE_RUN_RECORD certifies this commit
    check-device-run-record.py --tag        also require a [minified] run certifying this tree
    check-device-run-record.py --packages   fail unless resolved package TSVs match DEVICE_RUN_PACKAGES
    check-device-run-record.py --self-test  hand the checker and the writer what they must refuse
    check-device-run-record.py --write ...  record a run (scripts/device-test.sh --instrumented, nobody else)
    check-device-run-record.py --write-minified ...  record a minified APK run (device-test.sh --minified)

CI compiles the instrumented suite. The hosted runners tested cannot start an arm64 Android
guest (see android/app/src/androidTest/README.md), so maintainers run it locally before release.

DEVICE_RUN_RECORD sits at the root alongside DEVICE_RUN_PACKAGES. Each [run] section identifies
one API level and holds:

  * the git TREE/BLOB/glob ids of android/app/src/main, android/app/src/androidTest,
    android/app/build.gradle.kts, android/gradle/libs.versions.toml, scripts/*.c,
    scripts/exec-table-row.h, scripts/termux-exec.patch, scripts/download-extensions.sh,
    scripts/download-npm.sh, wheelhouse.json and the files of PACKAGING. Git object
    ids, unlike a commit id, survive a squash merge, so a record made on a branch holds on
    main when those inputs did not change;
  * the server the run was made against: the name and sha256 of the tarball in server/, which
    has to be the one SERVER_SHA256 pins, the one the release will ship;
  * the sha256 of DEVICE_RUN_PACKAGES, which records the resolved Termux and musl packages;
  * the counts the run produced, the API level, the ABI, the device and the date.

One digest covers every section. A fresh run replaces the same level and keeps only a matching
run from the other level. Both levels come from the app's Gradle configuration.

Only `--write` makes it, and it refuses unless the run was clean and whole: Gradle exited 0
(device-test.sh asks for no record otherwise), no test failed or errored, the number of tests is
the number of `@Test` in the sources (the count check-instrumented-inventory.py keeps), no more
than the two tests that skip by design skipped and any skipped test the results name is one of
them, the device is arm64, nothing it certifies is uncommitted (staged, unstaged or
untracked: the APK that ran is built from the working tree, the record names the commit), and
the server in server/ is the pinned one and is what the packaged assets were copied from.
It is not a signature. A person set on lying can write the file; what it stops is the release
that was never run, and the record left behind after the code moved on.

The check, run first by release.yml on a tag and on a dispatched run alike, fails when any of
that no longer holds, and says what to run. It is not run on pull requests or on pushes to
main: until a record exists every one of them would be red, and the record is made last, on the
tree that is to be released.
"""

import argparse
import fnmatch
import hashlib
import importlib.util
import os
import re
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path, PurePosixPath

ROOT = Path(__file__).resolve().parent.parent
SCRIPTS = Path(__file__).resolve().parent
RECORD = "DEVICE_RUN_RECORD"
PACKAGES = "DEVICE_RUN_PACKAGES"
GRADLE = "android/app/build.gradle.kts"
KEEP_RULES = "android/app/proguard-rules.pro"
HEADER = "# VSCodroid device run record. Written by scripts/device-test.sh --instrumented. Do not edit."
# What else the APK is packaged from. The server tree is not named: the record holds its digest.
PACKAGING = (
    "VSCODE_LOC_COMMIT", "android/*.kts", "android/gradle.properties", "android/gradle/wrapper/*", "licenses/*",
    "scripts/build-*.sh", "scripts/build-nls-bundles.py", "scripts/download-*.sh", "scripts/fetch-vscode-oss.sh",
    "scripts/gen-*.py", "scripts/lib/*.sh", "scripts/package-assets.sh", "scripts/patch-*.py",
)
# The git objects the record certifies: what the debug APK is built from, and what is run against it.
TREES = (
    ("main-tree", "android/app/src/main"),
    ("androidtest-tree", "android/app/src/androidTest"),
    ("app-build", "android/app/build.gradle.kts"),
    ("versions", "android/gradle/libs.versions.toml"),
    ("scripts-c", "scripts/*.c"),
    ("exec-table-row-h", "scripts/exec-table-row.h"),
    ("termux-exec-patch", "scripts/termux-exec.patch"),
    ("download-extensions", "scripts/download-extensions.sh"),
    ("download-npm", "scripts/download-npm.sh"),
    ("wheelhouse", "wheelhouse.json"),
    ("packaging", PACKAGING),
)
MINIFIED_TREES = (
    ("main-tree", "android/app/src/main"),
    ("app-build", "android/app/build.gradle.kts"),
    ("versions", "android/gradle/libs.versions.toml"),
    ("keep-rules", KEEP_RULES),
    ("scripts-c", "scripts/*.c"),
    ("exec-table-row-h", "scripts/exec-table-row.h"),
    ("termux-exec-patch", "scripts/termux-exec.patch"),
    ("download-extensions", "scripts/download-extensions.sh"),
    ("download-npm", "scripts/download-npm.sh"),
    ("wheelhouse", "wheelhouse.json"),
)
BASE_PACKAGE_TSVS = (
    "toolchains/termux-packages/resolved-termux-tools.tsv",
    "toolchains/termux-packages/resolved-python.tsv",
    "toolchains/termux-packages/resolved-node.tsv",
    "toolchains/musl/resolved-musl.tsv",
)
NUMBERS = ("tests", "failures", "errors", "skipped", "api")
FIELDS = ("main-tree", "androidtest-tree", "app-build", "versions",
          "scripts-c", "exec-table-row-h", "termux-exec-patch",
          "download-extensions", "download-npm", "wheelhouse", "packaging",
          "server-name", "server-sha256",
          "packages-sha256", "tests", "failures", "errors", "skipped", "api", "abi", "device", "date", "commit")
MINIFIED_FIELDS = ("main-tree", "app-build", "versions", "keep-rules",
                   "scripts-c", "exec-table-row-h", "termux-exec-patch",
                   "download-extensions", "download-npm", "wheelhouse",
                   "server-sha256", "packages-sha256",
                   "apk-sha256", "api", "device", "date")
MINIFIED_NUMBERS = ("api",)
# The tests that skip by design on every device: both read an assumption that the script never
# satisfies (a visual checkpoint token, an isolated filesystem). Nothing else in androidTest
# assumes anything. A third skip is a test that did not run, and is refused until it is named here.
EXPECTED_SKIPS = (
    ("com.vscodroid.keyboard.WebViewVisualArrowInstrumentedTest", "nativeHorizontalArrowsKeepTheirVisualMovement"),
    ("com.vscodroid.setup.ExtractionOnDeviceTest", "aFetchedExtensionWhoseUnpackRanOutOfSpaceIsRetriedNotSkipped"),
)
RERUN = ("Run scripts/device-test.sh --instrumented --device <serial> on a throwaway arm64 AVD for each "
         "missing level (minSdk and targetSdk) with the pinned server fetched and packaged. "
         f"Check the complete {RECORD} before committing {RECORD} and {PACKAGES} together and alone.")
RERUN_MINIFIED = ("Run scripts/device-test.sh --minified --apk <file> --device <serial> on a throwaway "
                  f"arm64 AVD and commit {RECORD} alone before tagging.")


def load(name):
    """A sibling script as a module, for the one definition of what it counts or pins."""
    spec = importlib.util.spec_from_file_location(name.replace("-", "_"), SCRIPTS / f"{name}.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def git(root, *args):
    """git's output, or None when it fails."""
    done = subprocess.run(["git", "-C", str(root), *args], capture_output=True, text=True)
    return done.stdout.strip() if done.returncode == 0 else None


def resolve_tree_id(root, target):
    """Resolve a committed git tree, blob, glob target, or a tuple of blobs and globs deterministically."""
    if isinstance(target, str) and "*" not in target and "?" not in target and "[" not in target:
        return git(root, "rev-parse", f"HEAD:{target}")
    patterns = [PurePosixPath(part).parts for part in ((target,) if isinstance(target, str) else target)]
    listing = git(root, "ls-tree", "-r", "HEAD")
    if listing is None:
        return None
    rows = []
    for raw in listing.splitlines():
        if not raw:
            continue
        meta, _, rel = raw.partition("\t")
        rel_parts = PurePosixPath(rel).parts
        if not any(len(rel_parts) == len(parts) and all(map(fnmatch.fnmatchcase, rel_parts, parts))
                   for parts in patterns):
            continue
        parts = meta.split()
        if len(parts) != 3:
            continue
        mode, obj_type, sha = parts
        rows.append((rel, f"{mode} {obj_type} {sha} {rel}\n"))
    if not rows:
        return None
    rows.sort(key=lambda item: item[0])
    payload = "".join(line for _, line in rows)
    return hashlib.sha256(payload.encode("utf-8")).hexdigest()


def dirty_status(root, entries, extra_paths):
    """Return porcelain status for tracked trees, blobs, globs, and extra paths."""
    paths = [path for _, target in entries for path in ((target,) if isinstance(target, str) else target)]
    paths += extra_paths
    specs = [
        f":(glob){p}" if any(ch in p for ch in "*?[") else p
        for p in paths
    ]
    # Every untracked file by name, whatever status.showUntrackedFiles says on this machine.
    return paths, git(root, "status", "--porcelain", "--untracked-files=all", "--", *specs)


def version_of(root):
    """`(version, problem)` from VSCODE_VERSION, which names the tarball the record is held to."""
    try:
        return (root / "VSCODE_VERSION").read_text().strip(), None
    except (OSError, UnicodeDecodeError) as error:
        return None, f"VSCODE_VERSION cannot be read ({error}), so the server the run was made against cannot be named"


def required_levels(root):
    """Read the two literal SDK settings. Refuse an ambiguous or computed value."""
    try:
        source = (root / GRADLE).read_text(encoding="utf-8")
    except (OSError, UnicodeError) as error:
        return (), [f"cannot read {GRADLE}: {error}"]
    levels = []
    for key in ("minSdk", "targetSdk"):
        values = re.findall(rf"^[ \t]*{key}[ \t]*=([^\n]*)", source, re.M)
        if len(values) != 1 or not re.fullmatch(r"\s*[1-9][0-9]{0,2}\s*(?://.*)?", values[0]):
            return (), [f"expected one literal {key} in {GRADLE}"]
        levels.append(int(values[0].split("//")[0]))
    if levels[0] > levels[1]:
        return (), [f"minSdk exceeds targetSdk in {GRADLE}"]
    return set(levels), []


def render(runs, minified=None):
    """One digest covers the ordered sections, including a partial first run and optional [minified]."""
    body = HEADER + "\n"
    for fields in runs:
        body += "[run]\n" + "".join(f"{name} {fields[name]}\n" for name in FIELDS)
    if minified is not None:
        body += "[minified]\n" + "".join(f"{name} {minified[name]}\n" for name in MINIFIED_FIELDS)
    return body + f"digest {hashlib.sha256(body.encode()).hexdigest()}\n"


def parse_record(text):
    """Return `(runs, minified, problems)`. Never carry a run over from a damaged record."""
    lines = text.splitlines(keepends=True)
    if not lines or not lines[-1].startswith("digest ") or not lines[-1].endswith("\n"):
        return [], None, ["the last line is not a `digest` line"]
    body = "".join(lines[:-1])
    if lines[-1] != f"digest {hashlib.sha256(body.encode()).hexdigest()}\n":
        return [], None, ["the digest line does not match the lines above it"]
    if lines[0] != HEADER + "\n":
        return [], None, ["the first line is not the header the script writes"]
    if len(lines) < 3 or lines[1] not in ("[run]\n", "[minified]\n"):
        return [], None, ["the old single-run record must be regenerated at minSdk and targetSdk"]
    runs = []
    minified = None
    current = None
    current_fields = ()
    current_numbers = ()
    for line in lines[1:-1]:
        if line == "[run]\n":
            current = {}
            runs.append(current)
            current_fields = FIELDS
            current_numbers = NUMBERS
            continue
        if line == "[minified]\n":
            if minified is not None:
                return [], None, ["[minified] section appears twice"]
            minified = {}
            current = minified
            current_fields = MINIFIED_FIELDS
            current_numbers = MINIFIED_NUMBERS
            continue
        name, _, value = line.rstrip("\n").partition(" ")
        if name not in current_fields:
            return [], None, [f"unknown field {name!r}"]
        if name in current:
            return [], None, [f"field {name!r} appears twice"]
        if not value.strip():
            return [], None, [f"field {name!r} is empty"]
        if name in current_numbers:
            if not re.fullmatch(r"[0-9]{1,9}", value):
                return [], None, [f"{name} is {value!r}, not a number"]
            value = int(value)
        current[name] = value
    seen = set()
    for fields in runs:
        for name in FIELDS:
            if name not in fields:
                return [], None, [f"field {name!r} is missing"]
        if fields["api"] in seen:
            return [], None, [f"API {fields['api']} appears twice"]
        seen.add(fields["api"])
    if minified is not None:
        for name in MINIFIED_FIELDS:
            if name not in minified:
                return [], None, [f"field {name!r} is missing"]
        for name in ("apk-sha256", "server-sha256", "packages-sha256"):
            if not re.fullmatch(r"[0-9a-f]{64}", minified[name]):
                return [], None, [f"minified {name!r} is not 64 lowercase hex digits"]
    return runs, minified, []


def parse(text):
    runs, _, problems = parse_record(text)
    return runs, problems


def read_record_full(path):
    try:
        return parse_record(path.read_bytes().decode("utf-8"))
    except (OSError, UnicodeError) as error:
        return [], None, [f"cannot read {RECORD}: {error}"]


def read_record(path):
    runs, _, problems = read_record_full(path)
    return runs, problems


def run_problems(fields, expected):
    problems = []
    if fields["failures"] or fields["errors"]:
        problems.append(f"the run recorded {fields['failures']} failure(s) and {fields['errors']} error(s)")
    if fields["skipped"] > len(EXPECTED_SKIPS) or fields["skipped"] > fields["tests"]:
        problems.append(f"{fields['skipped']} tests skipped; only the {len(EXPECTED_SKIPS)} that skip by design may")
    if not fields["abi"].startswith("arm64"):
        problems.append(f"the device's ABI was {fields['abi']}; the app ships arm64 only")
    if fields["tests"] != expected:
        problems.append(f"the run counted {fields['tests']} tests and the sources hold {expected}")
    return problems


def check(root=ROOT, tag=False):
    """Check each run independently against HEAD and the pinned server."""
    path = root / RECORD
    if not path.is_file():
        return [f"{RECORD} does not exist, so no run of the on-device suite is recorded for this commit"], []
    runs, minified, problems = read_record_full(path)
    if problems:
        return problems, []
    levels, problems = required_levels(root)
    if problems:
        return problems, []
    seen = {run["api"] for run in runs}
    problems.extend(f"missing run for API {level}" for level in sorted(levels - seen))
    problems.extend(f"unexpected run for API {level}" for level in sorted(seen - levels))
    notes = []
    for name, tree in TREES:
        head = resolve_tree_id(root, tree)
        if head is None:
            problems.append(f"git cannot name HEAD:{tree}")
        else:
            for run in runs:
                if head != run[name]:
                    what = tree if isinstance(tree, str) else f"one of {', '.join(tree)}"
                    problems.append(f"API {run['api']}: {what} is not the tree the run saw: the record holds "
                                    f"{run[name][:12]}, HEAD has {head[:12]}")
    expected = sum(load("check-instrumented-inventory").count_tests(root / "android/app/src/androidTest").values())
    if not expected:
        problems.append("no @Test found under android/app/src/androidTest, so the count has nothing to be held to")
    for run in runs:
        problems.extend(f"API {run['api']}: {message}" for message in run_problems(run, expected))
        notes.append(f"API {run['api']}, {run['abi']}, {run['date']}: {run['tests']} tests, "
                     f"{run['failures']} failures, {run['errors']} errors, {run['skipped']} skipped")
    if minified is not None:
        notes.append(f"minified API {minified['api']}, {minified['date']}: apk {minified['apk-sha256'][:12]}")
    if tag:
        if minified is None:
            problems.append(
                f"missing [minified] section; run scripts/device-test.sh --minified --apk <file> --device <serial> "
                f"and commit {RECORD} before tagging"
            )
        else:
            if not (min(levels) <= minified["api"] <= max(levels)):
                problems.append(
                    f"minified: API {minified['api']} is outside [{min(levels)}, {max(levels)}]"
                )
            for name, tree in MINIFIED_TREES:
                head = resolve_tree_id(root, tree)
                if head is None:
                    problems.append(f"git cannot name HEAD:{tree}")
                elif head != minified[name]:
                    problems.append(f"minified: {tree} is not what the minified run saw: the record holds "
                                    f"{minified[name][:12]}, HEAD has {head[:12]}")
    published = load("check-server-published")
    version, problem = version_of(root)
    if problem:
        return problems + [problem], notes
    pinned, problem = published.committed_digest(version, root)
    if problem:
        return problems + [problem], notes
    for run in runs:
        if run["server-name"] != published.tarball_name(version) or run["server-sha256"] != pinned:
            problems.append(f"API {run['api']} used {run['server-name']} {run['server-sha256'][:12]}; "
                            f"{published.PIN} pins {pinned[:12]}, the server this release ships")
    if tag and minified is not None and minified["server-sha256"] != pinned:
        problems.append(
            f"minified: server {minified['server-sha256'][:12]} does not match "
            f"{published.PIN} ({pinned[:12]})"
        )
    pkg_path = root / PACKAGES
    if not pkg_path.is_file():
        problems.append(f"{PACKAGES} does not exist, so the resolved packages the run saw are not recorded")
    else:
        pkg_digest = sha256_of(pkg_path)
        for run in runs:
            if run["packages-sha256"] != pkg_digest:
                problems.append(
                    f"API {run['api']}: {PACKAGES} is not the package list the run saw: the record holds "
                    f"{run['packages-sha256'][:12]}, {PACKAGES} has {pkg_digest[:12]}"
                )
        if tag and minified is not None and minified["packages-sha256"] != pkg_digest:
            problems.append(
                f"minified: {PACKAGES} is not the package list the minified run saw: the record holds "
                f"{minified['packages-sha256'][:12]}, {PACKAGES} has {pkg_digest[:12]}"
            )
    return problems, notes


def resolved_packages(root: Path = ROOT) -> list[str]:
    """Sorted tab-separated rows of the 4 base resolved Termux and musl TSVs under toolchains/."""
    rows = []
    for rel in BASE_PACKAGE_TSVS:
        tsv_path = root / rel
        if not tsv_path.is_file():
            raise ValueError(f"missing resolved package TSV: {rel}")
        file_rows = []
        for line in tsv_path.read_text(encoding="utf-8").splitlines():
            stripped = line.strip()
            if not stripped or stripped.startswith("#"):
                continue
            fields = stripped.split()
            file_rows.append("\t".join([tsv_path.name, *fields]))
        if not file_rows:
            raise ValueError(f"empty resolved package TSV: {rel}")
        rows.extend(file_rows)
    return sorted(rows)


def resolved_packages_checked(root: Path = ROOT) -> tuple[list[str], list[str]]:
    """Return `(rows, problems)` from `resolved_packages(root)` without raising on missing/unreadable TSVs."""
    try:
        return resolved_packages(root), []
    except (ValueError, OSError, UnicodeError) as error:
        return [], [str(error)]


def check_packages(root: Path = ROOT):
    """Compare resolved package TSVs on disk against DEVICE_RUN_PACKAGES."""
    resolved, pkg_problems = resolved_packages_checked(root)
    if pkg_problems:
        return pkg_problems, []
    if not resolved:
        return ["no resolved package TSVs found; run scripts/build-all.sh first"], []
    pkg_path = root / PACKAGES
    if not pkg_path.is_file():
        return [f"{PACKAGES} does not exist"], []
    try:
        recorded = [line for line in pkg_path.read_text(encoding="utf-8").splitlines() if line.strip()]
    except (OSError, UnicodeError) as error:
        return [f"cannot read {PACKAGES}: {error}"], []
    recorded_sorted = sorted(recorded)
    if resolved == recorded_sorted:
        return [], [f"{PACKAGES} matches {len(resolved)} resolved package(s)"]
    res_counts = Counter(resolved)
    rec_counts = Counter(recorded_sorted)
    diffs = [f"recorded only: {line}" for line in sorted((rec_counts - res_counts).elements())]
    diffs.extend(f"resolved only: {line}" for line in sorted((res_counts - rec_counts).elements()))
    return [f"{PACKAGES} does not match resolved package TSVs"] + diffs, []


def results_of(directory):
    """`(counts, problems)` from the XML Gradle wrote for one run of the instrumented suite.

    The XML is the evidence, not Gradle's exit status: a run that never reached the tests writes
    none and still exits non-zero for reasons that read the same as a failure. Every testcase is
    read, and each count is the larger of what the file states and what its testcases show. A
    file may state that tests skipped without naming them, so the skips are counted and the names
    that are there are kept apart.
    """
    files = sorted(Path(directory).rglob("*.xml"))
    if not files:
        return None, [f"no result files under {directory}: the suite wrote nothing, so it did not run"]
    counts = {"tests": 0, "failures": 0, "errors": 0, "skipped": 0, "named_skips": []}
    problems = []
    seen = set()
    for path in files:
        try:
            root = ET.parse(path).getroot()
        except (OSError, ET.ParseError) as error:
            problems.append(f"{path.name} cannot be read: {error}")
            continue
        cases = list(root.iter("testcase"))
        for case in cases:
            key = (case.get("classname"), case.get("name"))
            if not all(key):
                problems.append(f"{path.name} has an unnamed testcase")
            elif key in seen:
                problems.append(f"{path.name} has a duplicate testcase {key[0]}.{key[1]}")
            seen.add(key)
        try:
            stated = {key: int(root.get(key, "0")) for key in ("tests", "failures", "errors", "skipped")}
        except ValueError:
            problems.append(f"{path.name} has a nonnumeric count")
            continue
        if min(stated.values()) < 0 or stated["skipped"] > len(cases):
            problems.append(f"{path.name} has impossible result counts")
        failed = sum(case.find("failure") is not None for case in cases)
        errored = sum(case.find("error") is not None for case in cases)
        named = [(case.get("classname", ""), case.get("name", "")) for case in cases
                 if case.find("skipped") is not None]
        if stated["tests"] != len(cases):
            problems.append(f"{path.name} states {stated['tests']} tests and holds {len(cases)} testcases")
        counts["tests"] += len(cases)
        counts["failures"] += max(failed, stated["failures"])
        counts["errors"] += max(errored, stated["errors"])
        counts["skipped"] += max(stated["skipped"], len(named))
        counts["named_skips"] += named
    return (None if problems else counts), problems


def sha256_of(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for block in iter(lambda: handle.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def write(root, results, api, abi, device, now=None):
    """Write the record for the run whose XML is under `results`: `(status, message)`.

    Status 0 is a record written. Status 1 is a run that was not clean and whole, whatever
    Gradle said, and 2 a run that was but that no record can be made of: something it ran
    against is not committed, or is not the pinned server. Nothing is written unless every
    problem is gone, and all of them are reported at once.
    """
    problems = []
    counts, bad = results_of(results)
    problems += bad
    suite = load("check-instrumented-inventory").count_tests(root / "android/app/src/androidTest")
    if counts:
        if counts["failures"] or counts["errors"]:
            problems.append(f"{counts['failures']} test(s) failed and {counts['errors']} errored")
        if counts["tests"] != sum(suite.values()):
            problems.append(f"{counts['tests']} tests ran and the sources hold {sum(suite.values())}: "
                            f"a record certifies the whole suite")
        if counts["skipped"] > len(EXPECTED_SKIPS):
            problems.append(f"{counts['skipped']} tests skipped; only the {len(EXPECTED_SKIPS)} that skip by design may")
        unexpected = [f"{cls}.{name}" for cls, name in counts["named_skips"] if (cls, name) not in EXPECTED_SKIPS]
        if unexpected:
            problems.append(f"tests that were not run, and are not among the two that skip by design: "
                            f"{', '.join(unexpected)}")
    if not str(abi).startswith("arm64"):
        problems.append(f"the device's ABI is {abi!r}; the app ships arm64 only")
    if not re.fullmatch(r"[1-9][0-9]{0,2}", str(api)):
        problems.append(f"the API level {api!r} is not a number")
    unclean = list(problems)

    levels, bad = required_levels(root)
    problems += bad
    if not unclean and levels and int(api) not in levels:
        problems.append(f"API {api} is outside the required levels {sorted(levels)}")
    published = load("check-server-published")
    paths, status = dirty_status(root, TREES, [published.PIN, "VSCODE_VERSION"])
    trees = {name: resolve_tree_id(root, tree) for name, tree in TREES}
    if status is None or None in trees.values():
        problems.append("git cannot read the status or the trees here, so what the run saw cannot be named")
    elif status:
        shown = status.splitlines()
        problems.append(f"{len(shown)} uncommitted change(s) under {', '.join(paths)}, which the APK that ran was "
                        f"built from, so the record could not say which commit it certifies: "
                        f"{'; '.join(shown[:5])}{' ...' if len(shown) > 5 else ''}. Commit them and run again")

    packages, pkg_problems = resolved_packages_checked(root)
    if pkg_problems:
        problems.extend(pkg_problems)
    elif not packages:
        problems.append("no resolved package TSVs found; run scripts/build-all.sh first")

    version, problem = version_of(root)
    if problem:
        return (1 if unclean else 2), "; ".join(problems + [problem])
    name = published.tarball_name(version)
    pinned, problem = published.committed_digest(version, root)
    if problem:
        problems.append(problem)
    tarball = root / "server" / name
    digest = ""
    if not tarball.is_file():
        problems.append(f"server/{name} is missing: run scripts/fetch-vscode-oss.sh, then scripts/package-assets.sh, "
                        f"so the run is made against the server the release ships")
    else:
        digest = sha256_of(tarball)
        if pinned and digest != pinned:
            problems.append(f"server/{name} is {digest[:12]}, and {published.PIN} pins {pinned[:12]}: fetch the "
                            f"pinned server (scripts/fetch-vscode-oss.sh) and package it again")
    for member in ("product.json", "vscodroid-patches.json"):
        fetched = root / "server/vscode-reh" / member
        packaged = root / "android/app/src/main/assets/vscode-reh" / member
        if not fetched.is_file() or not packaged.is_file() or fetched.read_bytes() != packaged.read_bytes():
            problems.append(f"the packaged assets/vscode-reh/{member} is not the one in server/vscode-reh: the "
                            f"tree that ran is not the one fetched, so run scripts/package-assets.sh and the "
                            f"build scripts again before the suite")
    if problems:
        return (1 if unclean else 2), "; ".join(problems)

    when = (now or datetime.now(timezone.utc)).strftime("%Y-%m-%dT%H:%M:%SZ")
    one_line = " ".join(str(device).split())[:200] or "unknown"
    target = root / RECORD
    packages_target = root / PACKAGES
    previous, prev_minified, _ = read_record_full(target)
    with tempfile.TemporaryDirectory(dir=root) as directory:
        scratch_pkg = Path(directory) / PACKAGES
        scratch_pkg.write_text("\n".join(packages) + "\n", encoding="utf-8")
        packages_sha256 = sha256_of(scratch_pkg)
        preserved_minified = None
        if prev_minified is not None:
            minified_heads = {key: resolve_tree_id(root, tree) for key, tree in MINIFIED_TREES}
            if (
                None not in minified_heads.values()
                and all(prev_minified[key] == head for key, head in minified_heads.items())
                and prev_minified["server-sha256"] == digest
                and prev_minified["packages-sha256"] == packages_sha256
                and min(levels) <= prev_minified["api"] <= max(levels)
            ):
                preserved_minified = prev_minified
        fields = {**trees,
                  "server-name": name, "server-sha256": digest, "packages-sha256": packages_sha256,
                  "tests": counts["tests"], "failures": counts["failures"], "errors": counts["errors"],
                  "skipped": counts["skipped"], "api": int(api), "abi": abi, "device": one_line,
                  "date": when, "commit": git(root, "rev-parse", "--short=12", "HEAD") or "unknown"}
        runs = {fields["api"]: fields}
        for run in previous:
            level = run["api"]
            if (level in levels and level not in runs and not run_problems(run, fields["tests"])
                    and all(run[key] == value for key, value in trees.items())
                    and run["server-name"] == name and run["server-sha256"] == digest
                    and run["packages-sha256"] == packages_sha256):
                runs[level] = run
        scratch_rec = Path(directory) / RECORD
        scratch_rec.write_text(render([runs[level] for level in sorted(runs)], preserved_minified), encoding="utf-8")
        os.replace(scratch_pkg, packages_target)
        os.replace(scratch_rec, target)
    missing = sorted(levels - runs.keys())
    next_step = (f"Still needed: API {', '.join(str(level) for level in missing)}" if missing
                 else f"All levels recorded. Commit {RECORD} and {PACKAGES} together and alone")
    return 0, (f"{RECORD} written: {fields['tests']} tests, {fields['skipped']} skipped, API {api}, {abi}, "
               f"trees {trees['main-tree'][:12]} and {trees['androidtest-tree'][:12]}, server "
               f"{digest[:12]}. {next_step}")


def write_minified(root, apk, api, abi, device, now=None):
    """Write or update the [minified] section of DEVICE_RUN_RECORD: `(status, message)`."""
    problems = []
    apk_path = Path(apk) if apk else None
    apk_sha256 = ""
    if not apk_path or not apk_path.is_file():
        problems.append(f"release APK {apk!r} is missing or not a regular file")
    else:
        apk_sha256 = sha256_of(apk_path)
    if not str(abi).startswith("arm64"):
        problems.append(f"the device's ABI is {abi!r}; the app ships arm64 only")
    if not re.fullmatch(r"[1-9][0-9]{0,2}", str(api)):
        problems.append(f"the API level {api!r} is not a number")

    levels, bad = required_levels(root)
    problems.extend(bad)
    if re.fullmatch(r"[1-9][0-9]{0,2}", str(api)) and levels and not (min(levels) <= int(api) <= max(levels)):
        problems.append(f"API {api} is outside [{min(levels)}, {max(levels)}]")

    published = load("check-server-published")
    version, problem = version_of(root)
    server_sha256 = ""
    if problem:
        problems.append(problem)
    else:
        pinned, problem = published.committed_digest(version, root)
        if problem:
            problems.append(problem)
        else:
            server_sha256 = pinned
            tarball = root / "server" / published.tarball_name(version)
            if tarball.is_file():
                tarball_digest = sha256_of(tarball)
                if tarball_digest != pinned:
                    problems.append(
                        f"server/{tarball.name} is {tarball_digest[:12]}, and {published.PIN} pins "
                        f"{pinned[:12]}: fetch the pinned server before recording a minified run"
                    )

    pkg_path = root / PACKAGES
    packages_sha256 = ""
    if not pkg_path.is_file():
        problems.append(f"{PACKAGES} is missing; run scripts/device-test.sh --instrumented first")
    else:
        packages_sha256 = sha256_of(pkg_path)

    paths, status = dirty_status(
        root, MINIFIED_TREES, ["android/app/src/androidTest", "VSCODE_VERSION", published.PIN, PACKAGES]
    )
    trees = {name: resolve_tree_id(root, tree) for name, tree in MINIFIED_TREES}
    run_trees = {name: resolve_tree_id(root, tree) for name, tree in TREES}
    if status is None or None in trees.values() or None in run_trees.values():
        problems.append("git cannot read the status or the trees here, so what the minified run saw cannot be named")
    elif status:
        shown = status.splitlines()
        problems.append(f"{len(shown)} uncommitted change(s) under {', '.join(paths)}, which the release APK was "
                        f"built from, so the record could not say which commit it certifies: "
                        f"{'; '.join(shown[:5])}{' ...' if len(shown) > 5 else ''}. Commit them and run again")

    expected = sum(load("check-instrumented-inventory").count_tests(root / "android/app/src/androidTest").values())
    if not expected:
        problems.append("no @Test found under android/app/src/androidTest, so the count has nothing to be held to")

    target = root / RECORD
    runs = []
    if target.exists() or target.is_symlink():
        previous, _, prev_problems = read_record_full(target)
        if prev_problems:
            problems.append(f"existing {RECORD} cannot be parsed: {'; '.join(prev_problems)}")
        elif not problems:
            server_name = published.tarball_name(version)
            by_level = {}
            for run in previous:
                level = run["api"]
                if (
                    level in levels
                    and level not in by_level
                    and not run_problems(run, expected)
                    and all(run[key] == head for key, head in run_trees.items())
                    and run["server-name"] == server_name
                    and run["server-sha256"] == server_sha256
                    and run["packages-sha256"] == packages_sha256
                ):
                    by_level[level] = run
            runs = [by_level[level] for level in sorted(by_level)]

    if problems:
        return 1, "; ".join(problems)

    when = (now or datetime.now(timezone.utc)).strftime("%Y-%m-%dT%H:%M:%SZ")
    one_line = " ".join(str(device).split())[:200] or "unknown"
    minified = {
        **trees,
        "server-sha256": server_sha256,
        "packages-sha256": packages_sha256,
        "apk-sha256": apk_sha256,
        "api": int(api),
        "device": one_line,
        "date": when,
    }
    with tempfile.TemporaryDirectory(dir=root) as directory:
        scratch_rec = Path(directory) / RECORD
        scratch_rec.write_text(render(runs, minified), encoding="utf-8")
        os.replace(scratch_rec, target)
    missing_runs = sorted(levels - {run["api"] for run in runs})
    next_step = (f"Still needed: [run] for API {', '.join(str(level) for level in missing_runs)}"
                 if missing_runs else f"Commit {RECORD} alone")
    return 0, (f"{RECORD} updated with [minified]: API {api}, {abi}, apk {apk_sha256[:12]}, "
               f"keep-rules {trees['keep-rules'][:12]}. {next_step}")


def self_test() -> int:
    """Exercise the writer and checker with both API levels in throwaway repositories."""
    isolated = dict(os.environ, GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1")
    identity = ["-c", "user.name=fixture", "-c", "user.email=fixture@example.invalid", "-c", "commit.gpgsign=false"]
    version, tarball_bytes = "1.2.3", b"a server tarball\n"
    published = load("check-server-published")
    tarball = published.tarball_name(version)
    skip_class, skip_method = EXPECTED_SKIPS[0]
    scratch = tempfile.TemporaryDirectory(prefix="vscodroid-device-record-")
    counter = [0]

    def sh(root, *args):
        subprocess.run(["git", *identity, "-C", str(root), *args], env=isolated, check=True, capture_output=True)

    def put(root, name, content):
        path = root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(content) if isinstance(content, bytes) else path.write_text(content)

    def commit(root, message, *paths):
        sh(root, "add", "--", *paths)
        sh(root, "commit", "-q", "-m", message)

    def results(root, cases=None, attrs=None):
        """The XML of a run: three testcases, the third skipped as it is by design."""
        cases = cases if cases is not None else [("com.example.ATest", "one", ""), ("com.example.ATest", "two", ""),
                                                  (skip_class, skip_method, "<skipped />")]
        stated = attrs or (f'tests="{len(cases)}" failures="0" errors="0" '
                           f'skipped="{sum("skipped" in inner for _, _, inner in cases)}"')
        body = "".join(f'<testcase name="{name}" classname="{cls}">{inner}</testcase>' for cls, name, inner in cases)
        put(root, "android/app/build/outputs/androidTest-results/connected/debug/TEST-device.xml",
            f'<?xml version="1.0"?><testsuites {stated}><testsuite name="x" {stated}>{body}</testsuite></testsuites>')

    def fixture():
        """A repository with the tracked build inputs, a pin, a fetched and packaged server, resolved TSVs and clean XML."""
        counter[0] += 1
        root = Path(scratch.name) / f"repo{counter[0]}"
        root.mkdir()
        sh(root, "init", "-q")
        put(root, ".gitignore", "/server/\n/toolchains/\nandroid/app/src/main/assets/vscode-reh/\n")
        put(root, "VSCODE_VERSION", version + "\n")
        put(root, "android/app/build.gradle.kts", "minSdk = 29\ntargetSdk = 36\n")
        put(root, "android/gradle/libs.versions.toml", '[versions]\nagp = "9.3.1"\n')
        put(root, "android/app/proguard-rules.pro", "-keep class com.vscodroid.** { *; }\n")
        put(root, "SERVER_SHA256", f"{hashlib.sha256(tarball_bytes).hexdigest()}  {tarball}\n")
        put(root, "android/app/src/main/Main.kt", "class Main\n")
        put(root, "android/app/src/androidTest/kotlin/ATest.kt", ATEST)
        put(root, "scripts/shim.c", "int main(void) { return 0; }\n")
        put(root, "scripts/exec-table-row.h", "#define EXEC_TABLE_ROW_H 1\n")
        put(root, "scripts/termux-exec.patch", "diff --git a/a b/a\n")
        put(root, "scripts/download-extensions.sh", "#!/bin/bash\nexit 0\n")
        put(root, "scripts/download-npm.sh", "#!/bin/bash\nexit 0\n")
        put(root, "wheelhouse.json", '{"wheels": []}\n')
        commit(root, "fixture", ".gitignore", "VSCODE_VERSION", "SERVER_SHA256",
               "android/app", "android/gradle", "scripts", "wheelhouse.json")
        put(root, f"server/{tarball}", tarball_bytes)
        for member, text in (("product.json", '{"version": "1.2.3"}\n'), ("vscodroid-patches.json", "{}\n")):
            put(root, f"server/vscode-reh/{member}", text)
            put(root, f"android/app/src/main/assets/vscode-reh/{member}", text)
        put(root, "toolchains/termux-packages/resolved-termux-tools.tsv",
            f"bash pool/main/b/bash/bash_5.3.20_aarch64.deb {'1' * 64}\n")
        put(root, "toolchains/termux-packages/resolved-python.tsv",
            f"python pool/main/p/python/python_3.12.9_aarch64.deb {'3' * 64}\n")
        put(root, "toolchains/termux-packages/resolved-node.tsv",
            f"nodejs-lts pool/main/n/nodejs-lts/nodejs-lts_24.22.3_aarch64.deb {'4' * 64}\n")
        put(root, "toolchains/musl/resolved-musl.tsv",
            f"musl\t1.2.5-r24\t{'2' * 64}\n")
        results(root)
        return root

    nameless = [part for part in PACKAGING if resolve_tree_id(ROOT, part) is None]
    if nameless:
        print(f"  FAIL   self-test: PACKAGING names what is not in this repository: {', '.join(nameless)}")
        return 1

    def record(root, api="29", abi="arm64-v8a"):
        return write(root, root / "android/app/build/outputs/androidTest-results/connected", api, abi,
                     "fixture/device:16")

    def pair(root):
        for api in ("29", "36"):
            status, message = record(root, api)
            if status:
                raise AssertionError(message)

    def fields_of(root):
        return read_record(root / RECORD)[0][0]

    def signed(root, body):
        put(root, RECORD, body + f"digest {hashlib.sha256(body.encode()).hexdigest()}\n")

    def alter(root, **changes):
        """The record with fields replaced and its digest made right again, so only the content is wrong."""
        runs, _ = read_record(root / RECORD)
        runs[0].update(changes)
        put(root, RECORD, render(runs))

    def lines_of(root):
        return (root / RECORD).read_text().rsplit("digest ", 1)[0]

    def refused(label, root, wanted):
        problems = check(root)[0]
        if not any(wanted in problem for problem in problems):
            print(f"  FAIL   self-test: {label}: expected a problem naming {wanted!r}, got {problems}")
            return False
        return True

    ATEST = ("class ATest {\n    @Test fun one() {}\n    @Test fun two() {}\n    @Test fun three() {}\n}\n")
    # Both orderings and a repeat must work. Replacing one run preserves the other one.
    root = fixture()
    status, message = record(root, "36")
    if status or not refused("target alone", root, "API 29"):
        print(f"  FAIL   self-test: the target alone must leave the floor missing: {message}")
        return 1
    if record(root, "36")[0] or not refused("target twice", root, "API 29"):
        return 1
    status, message = record(root)
    if status or check(root)[0] or (fields_of(root)["tests"], fields_of(root)["skipped"],
                                    fields_of(root)["api"], fields_of(root)["abi"]) != (3, 1, 29, "arm64-v8a"):
        print(f"  FAIL   self-test: a clean run was not recorded and accepted: {message} {check(root)[0]}")
        return 1
    commit(root, "the record", RECORD)
    if check(root)[0]:
        print(f"  FAIL   self-test: committing the record made it fail: {check(root)[0]}")
        return 1
    text = (root / RECORD).read_text()
    if record(root, "33")[0] != 2 or (root / RECORD).read_text() != text:
        print("  FAIL   self-test: an unrelated API level overwrote the record")
        return 1
    alter(root, **{"main-tree": "d" * 40})
    if record(root, "36")[0] or not refused("old floor", root, "missing run for API 29"):
        return 1
    if record(root)[0] or check(root)[0]:
        print("  FAIL   self-test: a fresh run at the floor did not restore the pair")
        return 1

    # Ways the record itself is wrong.
    def edit_in_place(old, new):
        return lambda r: put(r, RECORD, text.replace(old, new))

    def extra_field(r):
        signed(r, lines_of(r) + "colour red\n")

    def repeated_field(r):
        signed(r, lines_of(r) + "tests 3\n")

    def field_missing(r):
        signed(r, lines_of(r).replace("abi arm64-v8a\n", ""))

    def not_a_number(r):
        signed(r, lines_of(r).replace("tests 3\n", "tests many\n"))

    def no_packages_sha256(r):
        signed(r, re.sub(r"^packages-sha256 [^\n]*\n", "", lines_of(r), flags=re.M))

    cases = (
        ("no record", "does not exist", lambda r: (r / RECORD).unlink()),
        ("legacy record", "old single-run",
         lambda r: signed(r, lines_of(r).replace("[run]\n", "", 1).split("[run]\n")[0])),
        ("duplicate level", "API 36 appears twice", lambda r: alter(r, api=36)),
        ("unrelated level", "unexpected run for API 33", lambda r: alter(r, api=33)),
        ("only the floor", "missing run for API 36", lambda r: signed(r, lines_of(r).rsplit("[run]\n", 1)[0])),
        ("target changed by hand", "does not match the lines above", edit_in_place("api 36", "api 35")),
        ("target no longer clean", "API 36: the run recorded 1 failure",
         lambda r: signed(r, "failures 1".join(lines_of(r).rsplit("failures 0", 1)))),
        ("new target", "missing run for API 37", lambda r: put(r, GRADLE, "minSdk = 29\ntargetSdk = 37\n")),
        ("no target", "literal targetSdk", lambda r: put(r, GRADLE, "minSdk = 29\n")),
        ("computed floor", "literal minSdk", lambda r: put(r, GRADLE, "minSdk = 28 + 1\ntargetSdk = 36\n")),
        ("ambiguous target", "literal targetSdk",
         lambda r: put(r, GRADLE, "minSdk = 29\ntargetSdk = 36\ntargetSdk = 35\n")),
        ("a value edited by hand", "does not match the lines above", edit_in_place("api 29", "api 36")),
        ("a digest replaced by another", "does not match the lines above",
         lambda r: put(r, RECORD, text.rsplit("digest ", 1)[0] + "digest " + "0" * 64 + "\n")),
        ("the digest line cut off", "not a `digest` line", lambda r: put(r, RECORD, text.rsplit("digest ", 1)[0])),
        ("a field nobody defined", "unknown field", extra_field),
        ("a field twice", "appears twice", repeated_field),
        ("a field missing", "'abi' is missing", field_missing),
        ("a count that is not a number", "not a number", not_a_number),
        ("failures recorded", "1 failure", lambda r: alter(r, failures=1)),
        ("errors recorded", "1 error", lambda r: alter(r, errors=1)),
        ("a third skip", "skip by design", lambda r: alter(r, skipped=3)),
        ("a device that is not arm64", "arm64 only", lambda r: alter(r, abi="x86_64")),
        ("a count other than the suite's", "sources hold 3", lambda r: alter(r, tests=2)),
        ("a server other than the pinned one", "pins", lambda r: alter(r, **{"server-sha256": "b" * 64})),
        ("a server of another version", "pins",
         lambda r: alter(r, **{"server-name": "vscode-reh-web-linux-arm64-1.0.0.tar.gz"})),
        ("a tree that is not the app's", "android/app/src/main is not the tree",
         lambda r: alter(r, **{"main-tree": "c" * 40})),
        ("a build file other than the app's", "android/app/build.gradle.kts is not the tree",
         lambda r: alter(r, **{"app-build": "c" * 40})),
        ("a version catalog other than the app's", "android/gradle/libs.versions.toml is not the tree",
         lambda r: alter(r, **{"versions": "c" * 40})),
        ("C shims other than the app's", "scripts/*.c is not the tree",
         lambda r: alter(r, **{"scripts-c": "c" * 64})),
        ("an exec-table-row header other than the app's", "scripts/exec-table-row.h is not the tree",
         lambda r: alter(r, **{"exec-table-row-h": "c" * 40})),
        ("a termux-exec patch other than the app's", "scripts/termux-exec.patch is not the tree",
         lambda r: alter(r, **{"termux-exec-patch": "c" * 40})),
        ("an extension downloader other than the app's", "scripts/download-extensions.sh is not the tree",
         lambda r: alter(r, **{"download-extensions": "c" * 40})),
        ("an npm downloader other than the app's", "scripts/download-npm.sh is not the tree",
         lambda r: alter(r, **{"download-npm": "c" * 40})),
        ("a wheelhouse manifest other than the app's", "wheelhouse.json is not the tree",
         lambda r: alter(r, **{"wheelhouse": "c" * 40})),
        ("a record with no packages-sha256", "'packages-sha256' is missing", no_packages_sha256),
        ("no VSCODE_VERSION to name the server by", "VSCODE_VERSION cannot be read",
         lambda r: (r / "VSCODE_VERSION").unlink()),
    )
    for label, wanted, edit in cases:
        broken = fixture()
        pair(broken)
        edit(broken)
        if not refused(label, broken, wanted):
            return 1

    # Ways the code moves on after the run.
    def moves_on(path, content, message="after the run"):
        def edit(r):
            commit(r, "the record", RECORD)
            put(r, path, content)
            commit(r, message, path)
        return edit

    later = (
        ("a change under src/main", "android/app/src/main is not the tree",
         moves_on("android/app/src/main/Main.kt", "class Main2\n")),
        ("a change under src/androidTest", "android/app/src/androidTest is not the tree",
         moves_on("android/app/src/androidTest/kotlin/ATest.kt", ATEST + "// edited\n")),
        ("a change to scripts/*.c", "scripts/*.c is not the tree",
         moves_on("scripts/shim.c", "int main(void) { return 1; }\n")),
        ("a new C shim under scripts/", "scripts/*.c is not the tree",
         moves_on("scripts/extra-shim.c", "int helper(void) { return 2; }\n")),
        ("a change to scripts/exec-table-row.h", "scripts/exec-table-row.h is not the tree",
         moves_on("scripts/exec-table-row.h", "#define EXEC_TABLE_ROW_H 2\n")),
        ("a change to scripts/termux-exec.patch", "scripts/termux-exec.patch is not the tree",
         moves_on("scripts/termux-exec.patch", "diff --git a/b b/b\n")),
        ("a change to scripts/download-extensions.sh", "scripts/download-extensions.sh is not the tree",
         moves_on("scripts/download-extensions.sh", "#!/bin/bash\nexit 1\n")),
        ("a change to scripts/download-npm.sh", "scripts/download-npm.sh is not the tree",
         moves_on("scripts/download-npm.sh", "#!/bin/bash\nexit 1\n")),
        ("a change to wheelhouse.json", "wheelhouse.json is not the tree",
         moves_on("wheelhouse.json", '{"wheels": ["demo"]}\n')),
        *((f"a change to {path}", "scripts/patch-*.py is not the tree", moves_on(path, "changed after the run\n"))
          for path in ("scripts/build-native-addons.sh", "scripts/patch-default-shell.py", "android/gradle.properties")),
        ("a test added", "sources hold 4",
         moves_on("android/app/src/androidTest/kotlin/BTest.kt", "class BTest {\n    @Test fun four() {}\n}\n")),
        ("a server republished and pinned again", "pins",
         moves_on("SERVER_SHA256", f"{'d' * 64}  {tarball}\n")),
        ("a pin that went missing", "cannot be read", lambda r: (commit(r, "the record", RECORD),
                                                                   sh(r, "rm", "-q", "--", "SERVER_SHA256"),
                                                                   sh(r, "commit", "-q", "-m", "drop the pin"))),
    )
    for label, wanted, edit in later:
        moved = fixture()
        pair(moved)
        edit(moved)
        if not refused(label, moved, wanted):
            return 1
    # What lies outside both trees leaves the record standing.
    moved = fixture()
    pair(moved)
    put(moved, "CHANGELOG.md", "released\n")
    commit(moved, "outside the trees", "CHANGELOG.md")
    if check(moved)[0]:
        print(f"  FAIL   self-test: a change outside both trees broke the record: {check(moved)[0]}")
        return 1
    print(f"  ok     self-test: a clean run is recorded and accepted; {len(cases) + len(later)} ways a record "
          f"stops describing the commit it is checked at are refused, and a change outside both trees is not one")

    # The writer: nothing is written for a run that was not clean and whole.
    failing = [("com.example.ATest", "one", "<failure message='x'/>"), ("com.example.ATest", "two", ""),
               (skip_class, skip_method, "<skipped />")]
    erroring = [("com.example.ATest", "one", "<error message='x'/>"), ("com.example.ATest", "two", ""),
                (skip_class, skip_method, "<skipped />")]
    third_skip = [("com.example.ATest", "one", ""), ("com.example.ATest", "two", "<skipped />"),
                  (skip_class, skip_method, "<skipped />")]
    unnamed_skips = [("com.example.ATest", "one", ""), ("com.example.ATest", "two", ""), (skip_class, skip_method, "")]

    def unlink_results(r):
        (r / "android/app/build/outputs/androidTest-results/connected/debug/TEST-device.xml").unlink()

    # Status 1: the run itself was not clean and whole. Status 2: it was, and no record can be made of it.
    refusals = (
        ("a failing test", "1 test(s) failed", lambda r: results(r, failing), {}, 1),
        ("an erroring test", "1 errored", lambda r: results(r, erroring), {}, 1),
        ("fewer tests than the sources hold", "the sources hold 3", lambda r: results(r, failing[1:]), {}, 1),
        ("one test counted twice", "duplicate testcase",
         lambda r: results(r, [unnamed_skips[0], unnamed_skips[0], unnamed_skips[2]]), {}, 1),
        ("missing test name", "unnamed testcase",
         lambda r: results(r, [*unnamed_skips[:2], (skip_class, "", "")]), {}, 1),
        ("a skip that is not by design", "not among the two that skip by design",
         lambda r: results(r, third_skip), {}, 1),
        ("more skips stated than the two by design, none of them named", "3 tests skipped",
         lambda r: results(r, unnamed_skips, attrs='tests="3" failures="0" errors="0" skipped="3"'), {}, 1),
        ("totals that count tests the file does not hold", "states 4 tests and holds 3",
         lambda r: results(r, attrs='tests="4" failures="0" errors="0" skipped="1"'), {}, 1),
        ("a failure only the totals admit", "1 test(s) failed",
         lambda r: results(r, attrs='tests="3" failures="1" errors="0" skipped="1"'), {}, 1),
        ("negative skips", "impossible result counts",
         lambda r: results(r, attrs='tests="3" failures="0" errors="0" skipped="-1"'), {}, 1),
        ("nonnumeric skips", "nonnumeric count",
         lambda r: results(r, attrs='tests="3" failures="0" errors="0" skipped="two"'), {}, 1),
        ("no result files", "the suite wrote nothing", unlink_results, {}, 1),
        ("a device that is not arm64", "arm64 only", lambda r: None, {"abi": "x86_64"}, 1),
        ("an API level that is not a number", "not a number", lambda r: None, {"api": "R"}, 1),
        ("an uncommitted change in the app", "uncommitted change",
         lambda r: put(r, "android/app/src/main/Main.kt", "class Edited\n"), {}, 2),
        ("an uncommitted new file in the tests", "uncommitted change",
         lambda r: put(r, "android/app/src/androidTest/kotlin/NewTest.kt", "class NewTest\n"), {}, 2),
        ("a staged change in the tests", "uncommitted change",
         lambda r: (put(r, "android/app/src/androidTest/kotlin/ATest.kt", ATEST + "// staged\n"),
                    sh(r, "add", "--", "android/app/src/androidTest/kotlin/ATest.kt")), {}, 2),
        ("a new test file, under a git set not to show untracked files", "uncommitted change",
         lambda r: (sh(r, "config", "status.showUntrackedFiles", "no"),
                    put(r, "android/app/src/androidTest/kotlin/HiddenTest.kt", "class HiddenTest\n")), {}, 2),
        ("dirty SERVER_SHA256", "uncommitted change",
         lambda r: put(r, "SERVER_SHA256", f"{'0' * 64}  {tarball}\n"), {}, 2),
        ("dirty VSCODE_VERSION", "uncommitted change",
         lambda r: put(r, "VSCODE_VERSION", "9.9.9\n"), {}, 2),
        ("untracked C shim under scripts/", "uncommitted change",
         lambda r: put(r, "scripts/untracked-shim.c", "int x(void) { return 0; }\n"), {}, 2),
        ("dirty scripts/exec-table-row.h", "uncommitted change",
         lambda r: put(r, "scripts/exec-table-row.h", "#define EXEC_TABLE_ROW_H 9\n"), {}, 2),
        ("dirty scripts/termux-exec.patch", "uncommitted change",
         lambda r: put(r, "scripts/termux-exec.patch", "dirty patch\n"), {}, 2),
        ("dirty scripts/download-extensions.sh", "uncommitted change",
         lambda r: put(r, "scripts/download-extensions.sh", "#!/bin/bash\necho dirty\n"), {}, 2),
        ("dirty scripts/download-npm.sh", "uncommitted change",
         lambda r: put(r, "scripts/download-npm.sh", "#!/bin/bash\necho dirty\n"), {}, 2),
        ("dirty wheelhouse.json", "uncommitted change",
         lambda r: put(r, "wheelhouse.json", '{"dirty": true}\n'), {}, 2),
        ("a build script that is not committed", "uncommitted change",
         lambda r: put(r, "scripts/build-native-addons.sh", "#!/bin/bash\n"), {}, 2),
        ("no VSCODE_VERSION", "VSCODE_VERSION cannot be read", lambda r: (r / "VSCODE_VERSION").unlink(), {}, 2),
        ("no server tarball", "is missing: run scripts/fetch-vscode-oss.sh",
         lambda r: (r / f"server/{tarball}").unlink(), {}, 2),
        ("another server than the pinned one", "pins",
         lambda r: put(r, f"server/{tarball}", b"another tarball\n"), {}, 2),
        ("assets packaged from another server", "is not the one in server/vscode-reh",
         lambda r: put(r, "android/app/src/main/assets/vscode-reh/vscodroid-patches.json", '{"0001": "x"}\n'), {}, 2),
        ("a server nobody pinned", "cannot be read", lambda r: (r / "SERVER_SHA256").unlink(), {}, 2),
    )
    for label, wanted, setup, settings, expected in refusals:
        root = fixture()
        setup(root)
        status, message = record(root, **settings)
        if status != expected or (root / RECORD).exists() or wanted not in message:
            print(f"  FAIL   self-test: {label}: status={status} (wanted {expected}) message={message!r}")
            return 1
    print(f"  ok     self-test: {len(refusals)} runs that failed, skipped what they should not, or were made on an "
          f"uncommitted tree or another server leave no record")

    # A file that states its skips without naming them is taken at its count, which the two by design bound.
    root = fixture()
    results(root, unnamed_skips, attrs='tests="3" failures="0" errors="0" skipped="2"')
    status, message = record(root)
    if status or fields_of(root)["skipped"] != 2:
        print(f"  FAIL   self-test: a file stating two skips without naming them was not recorded: {message}")
        return 1
    print("  ok     self-test: two skips stated without names are recorded as two")

    def run_packages(repo):
        put(repo, "scripts/check-device-run-record.py", Path(__file__).read_text(encoding="utf-8"))
        done = subprocess.run(
            [sys.executable, str(repo / "scripts/check-device-run-record.py"), "--packages"],
            capture_output=True, text=True,
        )
        return done.returncode, done.stdout + done.stderr

    pkg_repo = fixture()
    pair(pkg_repo)
    put(pkg_repo, "toolchains/termux-packages/resolved-cpp.tsv",
        f"clang pool/main/c/clang/clang_20.0.0_aarch64.deb {'5' * 64}\n")
    rc, output = run_packages(pkg_repo)
    if rc != 0:
        print(f"  FAIL   self-test: matching resolved packages (with optional pack TSV) were refused by --packages: rc={rc} {output!r}")
        return 1

    mismatched = fixture()
    pair(mismatched)
    put(mismatched, "toolchains/termux-packages/resolved-termux-tools.tsv",
        f"bash pool/main/b/bash/bash_5.3.21_aarch64.deb {'3' * 64}\n")
    rc, output = run_packages(mismatched)
    if rc == 0 or "bash" not in output or "5.3.20" not in output or "5.3.21" not in output:
        print(f"  FAIL   self-test: --packages did not refuse version drift naming both versions: rc={rc} {output!r}")
        return 1

    no_tsvs = fixture()
    pair(no_tsvs)
    (no_tsvs / "toolchains/termux-packages/resolved-termux-tools.tsv").unlink()
    rc, output = run_packages(no_tsvs)
    if rc == 0 or "missing resolved package TSV" not in output:
        print(f"  FAIL   self-test: --packages did not refuse missing base TSV: rc={rc} {output!r}")
        return 1

    empty_tsv = fixture()
    pair(empty_tsv)
    put(empty_tsv, "toolchains/termux-packages/resolved-node.tsv", "\n")
    rc, output = run_packages(empty_tsv)
    if rc == 0 or "empty resolved package TSV" not in output:
        print(f"  FAIL   self-test: --packages did not refuse empty base TSV: rc={rc} {output!r}")
        return 1
    print("  ok     self-test: --packages checks the 4 base TSVs, ignores optional packs, and refuses drift, missing, or empty TSVs")

    # Minified run record and --tag enforcement.
    def run_cli(repo, *cli_args):
        for script_name in ("check-device-run-record.py", "check-instrumented-inventory.py",
                            "check-server-published.py"):
            put(repo, f"scripts/{script_name}", (SCRIPTS / script_name).read_text(encoding="utf-8"))
        done = subprocess.run(
            [sys.executable, str(repo / "scripts/check-device-run-record.py"), *cli_args],
            capture_output=True, text=True,
        )
        return done.returncode, done.stdout + done.stderr

    min_repo = fixture()
    pair(min_repo)
    apk_file = Path(scratch.name) / "app-release.apk"
    apk_file.write_bytes(b"signed release apk bytes\n")

    # Dirty DEVICE_RUN_PACKAGES (untracked) or dirty SERVER_SHA256 must be refused by write_minified.
    status, message = write_minified(min_repo, apk_file, "36", "arm64-v8a", "fixture/device:16")
    if status == 0 or "uncommitted change" not in message:
        print(f"  FAIL   self-test: write_minified accepted uncommitted {PACKAGES}: status={status} {message!r}")
        return 1
    commit(min_repo, "record packages", PACKAGES)

    saved_pin = (min_repo / "SERVER_SHA256").read_text()
    put(min_repo, "SERVER_SHA256", f"{'0' * 64}  {tarball}\n")
    status, message = write_minified(min_repo, apk_file, "36", "arm64-v8a", "fixture/device:16")
    if status == 0 or "uncommitted change" not in message:
        print(f"  FAIL   self-test: write_minified accepted dirty SERVER_SHA256: status={status} {message!r}")
        return 1
    put(min_repo, "SERVER_SHA256", saved_pin)

    # Dirty android/app/src/androidTest or VSCODE_VERSION must fail write_minified without wiping existing [run] entries.
    saved_record = (min_repo / RECORD).read_text()
    put(min_repo, "android/app/src/androidTest/kotlin/ExtraTest.kt", "class ExtraTest {\n    @Test fun four() {}\n}\n")
    status, message = write_minified(min_repo, apk_file, "36", "arm64-v8a", "fixture/device:16")
    if status == 0 or "uncommitted change" not in message or (min_repo / RECORD).read_text() != saved_record:
        print(f"  FAIL   self-test: write_minified accepted dirty androidTest or modified {RECORD}: "
              f"status={status} {message!r}")
        return 1
    (min_repo / "android/app/src/androidTest/kotlin/ExtraTest.kt").unlink()

    saved_version = (min_repo / "VSCODE_VERSION").read_text()
    put(min_repo, "VSCODE_VERSION", "9.9.9\n")
    status, message = write_minified(min_repo, apk_file, "36", "arm64-v8a", "fixture/device:16")
    if status == 0 or "uncommitted change" not in message or (min_repo / RECORD).read_text() != saved_record:
        print(f"  FAIL   self-test: write_minified accepted dirty VSCODE_VERSION or modified {RECORD}: "
              f"status={status} {message!r}")
        return 1
    put(min_repo, "VSCODE_VERSION", saved_version)

    if check(min_repo, tag=False)[0]:
        print(f"  FAIL   self-test: record without [minified] was refused without --tag: {check(min_repo, tag=False)[0]}")
        return 1
    if not any("missing [minified]" in p for p in check(min_repo, tag=True)[0]):
        print(f"  FAIL   self-test: record without [minified] was not refused by --tag: {check(min_repo, tag=True)[0]}")
        return 1
    rc, output = run_cli(min_repo, "--tag")
    if rc == 0 or "missing [minified]" not in output or "--instrumented" in output or RERUN in output or "--minified" not in output:
        print(f"  FAIL   self-test: CLI --tag hint wrong for missing [minified]: rc={rc} {output!r}")
        return 1

    status, message = write_minified(min_repo, apk_file, "36", "arm64-v8a", "fixture/device:16")
    if status or check(min_repo, tag=False)[0] or check(min_repo, tag=True)[0]:
        print(f"  FAIL   self-test: --write-minified record was not accepted: status={status} {message} "
              f"check={check(min_repo, tag=True)[0]}")
        return 1
    rc, output = run_cli(min_repo, "--tag")
    if rc != 0:
        print(f"  FAIL   self-test: CLI --tag refused valid [minified] record: rc={rc} {output!r}")
        return 1

    # Duplicate [minified] section is refused.
    dup_min = fixture()
    pair(dup_min)
    commit(dup_min, "record packages", PACKAGES)
    write_minified(dup_min, apk_file, "36", "arm64-v8a", "fixture/device:16")
    min_body = "[minified]\n" + lines_of(dup_min).split("[minified]\n", 1)[1]
    signed(dup_min, lines_of(dup_min) + min_body)
    if not refused("duplicate [minified]", dup_min, "[minified] section appears twice"):
        return 1

    # Stale keep-rules or main-tree in [minified] is accepted without --tag, refused with --tag.
    stale_keep = fixture()
    pair(stale_keep)
    commit(stale_keep, "record packages", PACKAGES)
    write_minified(stale_keep, apk_file, "36", "arm64-v8a", "fixture/device:16")
    commit(stale_keep, "the record", RECORD)
    put(stale_keep, KEEP_RULES, "-keep class com.vscodroid.** { *; }\n-keep class extra.** { *; }\n")
    commit(stale_keep, "edit keep rules", KEEP_RULES)
    if check(stale_keep, tag=False)[0]:
        print(f"  FAIL   self-test: changed keep-rules was refused without --tag: {check(stale_keep, tag=False)[0]}")
        return 1
    if not any(KEEP_RULES in p for p in check(stale_keep, tag=True)[0]):
        print(f"  FAIL   self-test: changed keep-rules was not refused by --tag: {check(stale_keep, tag=True)[0]}")
        return 1
    rc, output = run_cli(stale_keep, "--tag")
    if rc == 0 or KEEP_RULES not in output or "--instrumented" in output or RERUN in output or "--minified" not in output:
        print(f"  FAIL   self-test: CLI --tag hint wrong for stale [minified]: rc={rc} {output!r}")
        return 1
    # A fresh --write drops the stale [minified] section rather than carrying it over.
    if record(stale_keep, "29")[0] or read_record_full(stale_keep / RECORD)[1] is not None:
        print("  FAIL   self-test: --write preserved a stale [minified] section")
        return 1

    stale_main = fixture()
    pair(stale_main)
    commit(stale_main, "record packages", PACKAGES)
    write_minified(stale_main, apk_file, "36", "arm64-v8a", "fixture/device:16")
    runs_m, min_m, _ = read_record_full(stale_main / RECORD)
    min_m["main-tree"] = "e" * 40
    put(stale_main, RECORD, render(runs_m, min_m))
    if check(stale_main, tag=False)[0]:
        print(f"  FAIL   self-test: stale [minified] main-tree was refused without --tag: {check(stale_main, tag=False)[0]}")
        return 1
    if not any("android/app/src/main is not what the minified run saw" in p for p in check(stale_main, tag=True)[0]):
        print(f"  FAIL   self-test: stale [minified] main-tree was not refused by --tag: {check(stale_main, tag=True)[0]}")
        return 1

    # Stale scripts/*.c, exec-table-row.h, termux-exec.patch, download-extensions.sh, download-npm.sh, or wheelhouse.json invalidates [minified] under --tag.
    for changed_path, content in (
        ("scripts/shim.c", "int main(void) { return 2; }\n"),
        ("scripts/exec-table-row.h", "#define EXEC_TABLE_ROW_H 3\n"),
        ("scripts/termux-exec.patch", "diff --git a/c b/c\n"),
        ("scripts/download-extensions.sh", "#!/bin/bash\necho changed\n"),
        ("scripts/download-npm.sh", "#!/bin/bash\necho changed\n"),
        ("wheelhouse.json", '{"wheels": ["v2"]}\n'),
    ):
        stale_input = fixture()
        pair(stale_input)
        commit(stale_input, "record packages", PACKAGES)
        write_minified(stale_input, apk_file, "36", "arm64-v8a", "fixture/device:16")
        commit(stale_input, "the record", RECORD)
        put(stale_input, changed_path, content)
        commit(stale_input, f"edit {changed_path}", changed_path)
        probs = check(stale_input, tag=True)[0]
        if not any(f"minified: {changed_path if not changed_path.endswith('.c') else 'scripts/*.c'} is not what the minified run saw" in p for p in probs):
            print(f"  FAIL   self-test: changed {changed_path} was not refused for [minified] by --tag: {probs}")
            return 1
        # Dirty/untracked scripts/*.c or wheelhouse.json is refused by write_minified.
    put(min_repo, "scripts/untracked-min.c", "int m(void) { return 0; }\n")
    rc, output = run_cli(min_repo, "--write-minified", "--apk", str(apk_file), "--api", "29", "--abi", "arm64-v8a")
    if rc == 0 or "uncommitted change" not in output:
        print(f"  FAIL   self-test: --write-minified accepted untracked scripts/*.c: rc={rc} {output!r}")
        return 1
    (min_repo / "scripts/untracked-min.c").unlink()
    put(min_repo, "wheelhouse.json", '{"dirty": true}\n')
    rc, output = run_cli(min_repo, "--write-minified", "--apk", str(apk_file), "--api", "29", "--abi", "arm64-v8a")
    if rc == 0 or "uncommitted change" not in output:
        print(f"  FAIL   self-test: --write-minified accepted dirty wheelhouse.json: rc={rc} {output!r}")
        return 1
    put(min_repo, "wheelhouse.json", '{"wheels": []}\n')

    # --write-minified preserves existing [run] sections and refuses dirty keep-rules, missing APK,
    # out-of-range API, or corrupt existing DEVICE_RUN_RECORD.
    rc, output = run_cli(min_repo, "--write-minified", "--apk", str(apk_file), "--api", "29", "--abi", "arm64-v8a",
                         "--device", "fixture/device:10")
    if rc != 0 or "Commit DEVICE_RUN_RECORD alone" not in output or check(min_repo, tag=True)[0]:
        print(f"  FAIL   self-test: CLI --write-minified failed: rc={rc} {output!r} {check(min_repo, tag=True)[0]}")
        return 1
    put(min_repo, KEEP_RULES, "-keep class dirty.** { *; }\n")
    rc, output = run_cli(min_repo, "--write-minified", "--apk", str(apk_file), "--api", "29", "--abi", "arm64-v8a")
    if rc == 0 or "uncommitted change" not in output:
        print(f"  FAIL   self-test: --write-minified accepted dirty proguard-rules.pro: rc={rc} {output!r}")
        return 1
    rc, output = run_cli(min_repo, "--write-minified", "--apk", str(apk_file.with_name("missing.apk")),
                         "--api", "29", "--abi", "arm64-v8a")
    if rc == 0 or "missing or not a regular file" not in output:
        print(f"  FAIL   self-test: --write-minified accepted missing APK: rc={rc} {output!r}")
        return 1
    rc, output = run_cli(min_repo, "--write-minified", "--apk", str(apk_file), "--api", "28", "--abi", "arm64-v8a")
    if rc == 0 or "outside [29, 36]" not in output:
        print(f"  FAIL   self-test: --write-minified accepted out-of-range API: rc={rc} {output!r}")
        return 1

    # Corrupt DEVICE_RUN_RECORD is refused by write_minified rather than silently erasing [run] entries.
    corrupt_rec = fixture()
    pair(corrupt_rec)
    commit(corrupt_rec, "record packages", PACKAGES)
    put(corrupt_rec, RECORD, "corrupt\n")
    status, message = write_minified(corrupt_rec, apk_file, "36", "arm64-v8a", "fixture/device:16")
    if status == 0 or "cannot be parsed" not in message or (corrupt_rec / RECORD).read_text() != "corrupt\n":
        print(f"  FAIL   self-test: write_minified overwrote corrupt record: status={status} {message!r}")
        return 1

    # Incomplete [run] entries cause write_minified to report Still needed: [run] for API ...
    partial_min = fixture()
    record(partial_min, "29")
    commit(partial_min, "record packages", PACKAGES)
    status, message = write_minified(partial_min, apk_file, "29", "arm64-v8a", "fixture/device:10")
    if status != 0 or "Still needed: [run] for API 36" not in message:
        print(f"  FAIL   self-test: write_minified did not report missing [run] level: status={status} {message!r}")
        return 1

    # Stale or invalid carried-over [run] entries are dropped by write_minified and never reported as complete.
    stale_runs_repo = fixture()
    pair(stale_runs_repo)
    commit(stale_runs_repo, "record packages", PACKAGES)
    runs_sr, _, _ = read_record_full(stale_runs_repo / RECORD)
    runs_sr[0]["main-tree"] = "e" * 40
    put(stale_runs_repo, RECORD, render(runs_sr))
    status, message = write_minified(stale_runs_repo, apk_file, "36", "arm64-v8a", "fixture/device:16")
    if status != 0 or "Still needed: [run] for API 29" not in message or "Commit DEVICE_RUN_RECORD alone" in message:
        print(f"  FAIL   self-test: write_minified carried over stale [run]: status={status} {message!r}")
        return 1
    kept_runs, kept_min, _ = read_record_full(stale_runs_repo / RECORD)
    if [r["api"] for r in kept_runs] != [36] or kept_min is None:
        print(f"  FAIL   self-test: write_minified kept stale [run] or lost [minified]: kept={kept_runs}")
        return 1

    # [minified] binds to server-sha256, packages-sha256, api range, and 64-hex digests; missing PACKAGES under --tag does not crash.
    bad_min = fixture()
    pair(bad_min)
    commit(bad_min, "record packages", PACKAGES)
    write_minified(bad_min, apk_file, "36", "arm64-v8a", "fixture/device:16")
    runs_m, min_m, _ = read_record_full(bad_min / RECORD)
    bad_hex = dict(min_m, **{"apk-sha256": "not-hex"})
    put(bad_min, RECORD, render(runs_m, bad_hex))
    if not refused("invalid minified apk-sha256", bad_min, "not 64 lowercase hex digits"):
        return 1

    bad_srv = fixture()
    pair(bad_srv)
    commit(bad_srv, "record packages", PACKAGES)
    write_minified(bad_srv, apk_file, "36", "arm64-v8a", "fixture/device:16")
    runs_m, min_m, _ = read_record_full(bad_srv / RECORD)
    put(bad_srv, RECORD, render(runs_m, dict(min_m, **{"server-sha256": "f" * 64})))
    if not any("does not match SERVER_SHA256" in p for p in check(bad_srv, tag=True)[0]):
        print(f"  FAIL   self-test: --tag accepted mismatched minified server-sha256: {check(bad_srv, tag=True)[0]}")
        return 1

    bad_pkg = fixture()
    pair(bad_pkg)
    commit(bad_pkg, "record packages", PACKAGES)
    write_minified(bad_pkg, apk_file, "36", "arm64-v8a", "fixture/device:16")
    runs_m, min_m, _ = read_record_full(bad_pkg / RECORD)
    put(bad_pkg, RECORD, render(runs_m, dict(min_m, **{"packages-sha256": "f" * 64})))
    if not any("is not the package list the minified run saw" in p for p in check(bad_pkg, tag=True)[0]):
        print(f"  FAIL   self-test: --tag accepted mismatched minified packages-sha256: {check(bad_pkg, tag=True)[0]}")
        return 1
    (bad_pkg / PACKAGES).unlink()
    if not any(f"{PACKAGES} does not exist" in p for p in check(bad_pkg, tag=True)[0]):
        print(f"  FAIL   self-test: --tag did not handle missing {PACKAGES}: {check(bad_pkg, tag=True)[0]}")
        return 1

    bad_api = fixture()
    pair(bad_api)
    commit(bad_api, "record packages", PACKAGES)
    write_minified(bad_api, apk_file, "36", "arm64-v8a", "fixture/device:16")
    runs_m, min_m, _ = read_record_full(bad_api / RECORD)
    put(bad_api, RECORD, render(runs_m, dict(min_m, api=28)))
    if not any("API 28 is outside [29, 36]" in p for p in check(bad_api, tag=True)[0]):
        print(f"  FAIL   self-test: --tag accepted out-of-range minified api: {check(bad_api, tag=True)[0]}")
        return 1

    # Fresh write() drops stale [minified] when packages change.
    pkg_drift = fixture()
    pair(pkg_drift)
    commit(pkg_drift, "record packages", PACKAGES)
    write_minified(pkg_drift, apk_file, "36", "arm64-v8a", "fixture/device:16")
    put(pkg_drift, "toolchains/termux-packages/resolved-termux-tools.tsv",
        f"bash pool/main/b/bash/bash_5.3.21_aarch64.deb {'9' * 64}\n")
    if record(pkg_drift, "29")[0] or read_record_full(pkg_drift / RECORD)[1] is not None:
        print("  FAIL   self-test: --write preserved a stale [minified] section after packages changed")
        return 1
    print("  ok     self-test: [minified] and --tag enforce release APK certification on tags without blocking non-tag checks")
    return 0


def main(argv) -> int:
    parser = argparse.ArgumentParser(description="Check, or write, the record of a device run.")
    parser.add_argument("--self-test", action="store_true")
    parser.add_argument("--tag", action="store_true",
                        help="require a [minified] run certifying this tree (for release tags)")
    parser.add_argument("--packages", action="store_true",
                        help="compare resolved package TSVs against DEVICE_RUN_PACKAGES")
    parser.add_argument("--write", action="store_true", help="record a run (device-test.sh --instrumented only)")
    parser.add_argument("--write-minified", action="store_true",
                        help="record a minified APK run (device-test.sh --minified only)")
    parser.add_argument("--results", help="directory of the XML the run wrote")
    parser.add_argument("--apk", help="path to the signed release APK (with --write-minified)")
    # An API level or an ABI the device did not answer arrives empty and is refused by write() as an
    # unclean run (status 1); argparse's own failure is status 2, which means something else here.
    parser.add_argument("--api", default="")
    parser.add_argument("--abi", default="")
    parser.add_argument("--device", default="unknown")
    args = parser.parse_args(argv)
    if args.self_test:
        return self_test()
    if args.packages:
        problems, notes = check_packages(ROOT)
        for note in notes:
            print(f"  ok     {note}")
        if problems:
            for problem in problems:
                print(f"::error::{problem}")
            return 1
        return 0
    if args.write:
        if not args.results:
            parser.error("--write needs --results")
        status, message = write(ROOT, args.results, args.api, args.abi, args.device)
        print(f"  {'ok    ' if status == 0 else 'FAIL  '} {message if status == 0 else 'no record written: ' + message}")
        return status
    if args.write_minified:
        if not args.apk:
            parser.error("--write-minified needs --apk")
        status, message = write_minified(ROOT, args.apk, args.api, args.abi, args.device)
        print(f"  {'ok    ' if status == 0 else 'FAIL  '} {message if status == 0 else 'no minified record written: ' + message}")
        return status
    problems, notes = check(ROOT, tag=args.tag)
    for note in notes:
        print(f"  run    {note}")
    if problems:
        for problem in problems:
            print(f"::error::{problem}")
        if args.tag and not check(ROOT, tag=False)[0]:
            print(f"  FAILED  {RECORD} does not certify a minified release APK for this commit. {RERUN_MINIFIED}")
        else:
            print(f"  FAILED  {RECORD} does not certify this commit. {RERUN}")
        return 1
    print(f"  ok     {RECORD} certifies this commit")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
