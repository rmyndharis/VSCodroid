#!/usr/bin/env python3
"""A release may ship only a tree that a device has run.

    check-device-run-record.py              fail unless DEVICE_RUN_RECORD certifies this commit
    check-device-run-record.py --self-test  hand the checker and the writer what they must refuse
    check-device-run-record.py --write ...  record a run (scripts/device-test.sh --instrumented, nobody else)

Nothing but a person runs the instrumented suite: no runner GitHub offers can start an arm64
Android guest (android/app/src/androidTest/README.md carries the measurements), so CI compiles
it and stops. It is the one check of the exec policy, the native relay, the descriptor-checked
resource serving and the shell and setup flows on a real Android, and nothing tied a release to
a run of it: the last recorded run was a sentence in that README, dated 2026-11-21, of 140 of
the 147 tests the suite holds now.

DEVICE_RUN_RECORD is that tie. It sits at the root, outside everything it certifies, and holds:

  * the git TREE ids of android/app/src/main and android/app/src/androidTest. A tree id, unlike
    a commit id, survives a squash merge, so a record made on a branch holds on main when the
    two trees did not change;
  * the server the run was made against: the name and sha256 of the tarball in server/, which
    has to be the one SERVER_SHA256 pins, the one the release will ship;
  * the counts the run produced, the API level, the ABI, the device and the date;
  * a digest of every line above it, so that an edit by hand shows.

Only `--write` makes it, and it refuses unless the run was clean and whole: Gradle exited 0
(device-test.sh asks for no record otherwise), no test failed or errored, the number of tests is
the number of `@Test` in the sources (the count check-instrumented-inventory.py keeps), no more
than the two tests that skip by design skipped and any skipped test the results name is one of
them, the device is arm64, nothing under the two trees is uncommitted (staged, unstaged or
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
import hashlib
import importlib.util
import os
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SCRIPTS = Path(__file__).resolve().parent
RECORD = "DEVICE_RUN_RECORD"
HEADER = "# VSCodroid device run record. Written by scripts/device-test.sh --instrumented. Do not edit."
# The trees the record certifies: what the debug APK is built from, and what is run against it.
TREES = (("main-tree", "android/app/src/main"), ("androidtest-tree", "android/app/src/androidTest"))
NUMBERS = ("tests", "failures", "errors", "skipped", "api")
FIELDS = ("main-tree", "androidtest-tree", "server-name", "server-sha256", "tests", "failures", "errors",
          "skipped", "api", "abi", "device", "date", "commit")
# The tests that skip by design on every device: both read an assumption that the script never
# satisfies (a visual checkpoint token, an isolated filesystem). Nothing else in androidTest
# assumes anything. A third skip is a test that did not run, and is refused until it is named here.
EXPECTED_SKIPS = (
    ("com.vscodroid.keyboard.WebViewVisualArrowInstrumentedTest", "nativeHorizontalArrowsKeepTheirVisualMovement"),
    ("com.vscodroid.setup.ExtractionOnDeviceTest", "aFetchedExtensionWhoseUnpackRanOutOfSpaceIsRetriedNotSkipped"),
)
RERUN = (f"Run scripts/device-test.sh --instrumented --device <serial> on a throwaway arm64 AVD, with the server "
         f"fetched and packaged (scripts/fetch-vscode-oss.sh, then scripts/package-assets.sh), and commit the "
         f"{RECORD} it writes.")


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


def version_of(root):
    """`(version, problem)` from VSCODE_VERSION, which names the tarball the record is held to."""
    try:
        return (root / "VSCODE_VERSION").read_text().strip(), None
    except (OSError, UnicodeDecodeError) as error:
        return None, f"VSCODE_VERSION cannot be read ({error}), so the server the run was made against cannot be named"


def render(fields):
    """The text of a record, digest line last."""
    body = HEADER + "\n" + "".join(f"{name} {fields[name]}\n" for name in FIELDS)
    return body + f"digest {hashlib.sha256(body.encode()).hexdigest()}\n"


def parse(text):
    """`(fields, problems)` for the text of a record."""
    lines = text.splitlines(keepends=True)
    if not lines or not lines[-1].startswith("digest ") or not lines[-1].endswith("\n"):
        return None, ["the last line is not a `digest` line"]
    body = "".join(lines[:-1])
    if hashlib.sha256(body.encode()).hexdigest() != lines[-1][len("digest "):].strip():
        return None, ["the digest line does not match the lines above it: the record was edited after the "
                      "script wrote it"]
    fields, problems = {}, []
    if lines[0] != HEADER + "\n":
        problems.append("the first line is not the header the script writes")
    for line in lines[1:-1]:
        name, _, value = line.rstrip("\n").partition(" ")
        if name not in FIELDS:
            problems.append(f"unknown field {name!r}")
        elif name in fields:
            problems.append(f"field {name!r} appears twice")
        else:
            fields[name] = value
    problems += [f"field {name!r} is missing" for name in FIELDS if name not in fields]
    for name in NUMBERS:
        if name in fields:
            try:
                fields[name] = int(fields[name])
            except ValueError:
                problems.append(f"{name} is {fields[name]!r}, not a number")
    return (None if problems else fields), problems


def check(root=ROOT):
    """`(problems, notes)` for the record at the root of a checkout."""
    path = root / RECORD
    if not path.is_file():
        return [f"{RECORD} does not exist, so no run of the on-device suite is recorded for this commit"], []
    fields, problems = parse(path.read_text(encoding="utf-8"))
    if problems:
        return problems, []
    notes = []
    for name, tree in TREES:
        head = git(root, "rev-parse", f"HEAD:{tree}")
        if head is None:
            problems.append(f"git cannot name HEAD:{tree}")
        elif head != fields[name]:
            problems.append(f"{tree} is not the tree the run saw: the record holds {fields[name][:12]}, "
                            f"HEAD has {head[:12]}")
        else:
            notes.append(f"{tree} is the tree the run saw ({head[:12]})")
    if fields["failures"] or fields["errors"]:
        problems.append(f"the run recorded {fields['failures']} failure(s) and {fields['errors']} error(s)")
    if fields["skipped"] > len(EXPECTED_SKIPS):
        problems.append(f"{fields['skipped']} tests skipped; only the {len(EXPECTED_SKIPS)} that skip by design may")
    if not fields["abi"].startswith("arm64"):
        problems.append(f"the device's ABI was {fields['abi']}; the app ships arm64 only")
    suite = load("check-instrumented-inventory").count_tests(root / "android/app/src/androidTest")
    expected = sum(suite.values())
    if not expected:
        problems.append("no @Test found under android/app/src/androidTest, so the count has nothing to be held to")
    elif fields["tests"] != expected:
        problems.append(f"the run counted {fields['tests']} tests and the sources hold {expected}")
    else:
        notes.append(f"{expected} tests, {fields['failures']} failures, {fields['errors']} errors, "
                     f"{fields['skipped']} skipped, API {fields['api']}, {fields['abi']}, {fields['date']}")
    published = load("check-server-published")
    version, problem = version_of(root)
    if problem:
        return problems + [problem], notes
    pinned, problem = published.committed_digest(version, root)
    if problem:
        problems.append(problem)
    elif fields["server-name"] != published.tarball_name(version) or fields["server-sha256"] != pinned:
        problems.append(f"the run was made against {fields['server-name']} {fields['server-sha256'][:12]}; "
                        f"{published.PIN} pins {pinned[:12]}, the server this release ships")
    else:
        notes.append(f"the server it ran against is the one {published.PIN} pins ({pinned[:12]})")
    return problems, notes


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
    for path in files:
        try:
            root = ET.parse(path).getroot()
        except (OSError, ET.ParseError) as error:
            problems.append(f"{path.name} cannot be read: {error}")
            continue
        cases = list(root.iter("testcase"))
        stated = {key: int(root.get(key, "0") or 0) for key in ("tests", "failures", "errors", "skipped")}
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
    if not str(api).isdigit():
        problems.append(f"the API level {api!r} is not a number")
    unclean = list(problems)

    paths = [tree for _, tree in TREES]
    # Every untracked file by name, whatever status.showUntrackedFiles says on this machine.
    status = git(root, "status", "--porcelain", "--untracked-files=all", "--", *paths)
    trees = {name: git(root, "rev-parse", f"HEAD:{tree}") for name, tree in TREES}
    if status is None or None in trees.values():
        problems.append("git cannot read the status or the trees here, so what the run saw cannot be named")
    elif status:
        shown = status.splitlines()
        problems.append(f"{len(shown)} uncommitted change(s) under {' and '.join(paths)}, which the APK that ran was "
                        f"built from, so the record could not say which commit it certifies: "
                        f"{'; '.join(shown[:5])}{' ...' if len(shown) > 5 else ''}. Commit them and run again")

    published = load("check-server-published")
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
    fields = {"main-tree": trees["main-tree"], "androidtest-tree": trees["androidtest-tree"],
              "server-name": name, "server-sha256": digest, "tests": counts["tests"],
              "failures": counts["failures"], "errors": counts["errors"], "skipped": counts["skipped"],
              "api": api, "abi": abi, "device": one_line, "date": when,
              "commit": git(root, "rev-parse", "--short=12", "HEAD") or "unknown"}
    target = root / RECORD
    scratch = target.with_name(RECORD + ".tmp")
    scratch.write_text(render(fields), encoding="utf-8")
    os.replace(scratch, target)
    return 0, (f"{RECORD} written: {fields['tests']} tests, {fields['skipped']} skipped, API {api}, {abi}, "
               f"trees {trees['main-tree'][:12]} and {trees['androidtest-tree'][:12]}, server "
               f"{digest[:12]}. Commit it, alone")


def self_test() -> int:
    """The writer and the checker against throwaway repositories: one clean run, then each way it goes wrong."""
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
        """A repository with the two trees, a pin, a fetched and packaged server and the XML of a clean run."""
        counter[0] += 1
        root = Path(scratch.name) / f"repo{counter[0]}"
        root.mkdir()
        sh(root, "init", "-q")
        put(root, ".gitignore", "/server/\nandroid/app/src/main/assets/vscode-reh/\n")
        put(root, "VSCODE_VERSION", version + "\n")
        put(root, "SERVER_SHA256", f"{hashlib.sha256(tarball_bytes).hexdigest()}  {tarball}\n")
        put(root, "android/app/src/main/Main.kt", "class Main\n")
        put(root, "android/app/src/androidTest/kotlin/ATest.kt", ATEST)
        commit(root, "fixture", ".")
        put(root, f"server/{tarball}", tarball_bytes)
        for member, text in (("product.json", '{"version": "1.2.3"}\n'), ("vscodroid-patches.json", "{}\n")):
            put(root, f"server/vscode-reh/{member}", text)
            put(root, f"android/app/src/main/assets/vscode-reh/{member}", text)
        results(root)
        return root

    def record(root, api="29", abi="arm64-v8a"):
        return write(root, root / "android/app/build/outputs/androidTest-results/connected", api, abi,
                     "fixture/device:16")

    def fields_of(root):
        return parse((root / RECORD).read_text())[0]

    def signed(root, body):
        put(root, RECORD, body + f"digest {hashlib.sha256(body.encode()).hexdigest()}\n")

    def alter(root, **changes):
        """The record with fields replaced and its digest made right again, so only the content is wrong."""
        put(root, RECORD, render({**fields_of(root), **changes}))

    def lines_of(root):
        return HEADER + "\n" + "".join(f"{name} {fields_of(root)[name]}\n" for name in FIELDS)

    def refused(label, root, wanted):
        problems = check(root)[0]
        if not any(wanted in problem for problem in problems):
            print(f"  FAIL   self-test: {label}: expected a problem naming {wanted!r}, got {problems}")
            return False
        return True

    ATEST = ("class ATest {\n    @Test fun one() {}\n    @Test fun two() {}\n    @Test fun three() {}\n}\n")
    # A clean run is recorded and the record is accepted, committed or not.
    root = fixture()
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

    cases = (
        ("no record", "does not exist", lambda r: (r / RECORD).unlink()),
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
        ("no VSCODE_VERSION to name the server by", "VSCODE_VERSION cannot be read",
         lambda r: (r / "VSCODE_VERSION").unlink()),
    )
    for label, wanted, edit in cases:
        broken = fixture()
        record(broken)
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
        record(moved)
        edit(moved)
        if not refused(label, moved, wanted):
            return 1
    # What lies outside both trees leaves the record standing.
    moved = fixture()
    record(moved)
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
        ("a skip that is not by design", "not among the two that skip by design",
         lambda r: results(r, third_skip), {}, 1),
        ("more skips stated than the two by design, none of them named", "3 tests skipped",
         lambda r: results(r, unnamed_skips, attrs='tests="3" failures="0" errors="0" skipped="3"'), {}, 1),
        ("totals that count tests the file does not hold", "states 4 tests and holds 3",
         lambda r: results(r, attrs='tests="4" failures="0" errors="0" skipped="1"'), {}, 1),
        ("a failure only the totals admit", "1 test(s) failed",
         lambda r: results(r, attrs='tests="3" failures="1" errors="0" skipped="1"'), {}, 1),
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
    return 0


def main(argv) -> int:
    parser = argparse.ArgumentParser(description="Check, or write, the record of a device run.")
    parser.add_argument("--self-test", action="store_true")
    parser.add_argument("--write", action="store_true", help="record a run (device-test.sh --instrumented only)")
    parser.add_argument("--results", help="directory of the XML the run wrote")
    # An API level or an ABI the device did not answer arrives empty and is refused by write() as an
    # unclean run (status 1); argparse's own failure is status 2, which means something else here.
    parser.add_argument("--api", default="")
    parser.add_argument("--abi", default="")
    parser.add_argument("--device", default="unknown")
    args = parser.parse_args(argv)
    if args.self_test:
        return self_test()
    if args.write:
        if not args.results:
            parser.error("--write needs --results")
        status, message = write(ROOT, args.results, args.api, args.abi, args.device)
        print(f"  {'ok    ' if status == 0 else 'FAIL  '} {message if status == 0 else 'no record written: ' + message}")
        return status
    problems, notes = check()
    for note in notes:
        print(f"  ok     {note}")
    if problems:
        for problem in problems:
            print(f"::error::{problem}")
        print(f"  FAILED  {RECORD} does not certify this commit. {RERUN}")
        return 1
    print(f"  ok     {RECORD} certifies this commit")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
