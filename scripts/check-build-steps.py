#!/usr/bin/env python3
"""Keep what CI runs in agreement with what this repository declares.

    check-build-steps.py

Fifteen assertions, nearly all about scripts nobody notices are missing until an
app is built without them, or shipped without them having run:

  * every shell script a workflow runs is mentioned in CONTRIBUTING.md, so
    following the documentation produces the tree CI produces;
  * every shell script the PR build's asset-preparation job runs is also run by
    build-all.sh, so the "run them all at once" shortcut is not a shorter path
    to a different tree. Scoped to that one job on purpose: other jobs in the
    same workflow run things -- a device test harness, for one -- that
    build-all.sh has no business invoking;
  * every shell script that job runs is also run by release.yml's build-release
    job, so the build that gets signed and published is not a thinner version of
    the one every pull request gets. One direction: the release path runs more,
    on purpose;
  * every scripts/test-*.js and scripts/test-*.py runs in both lint.yml and
    release.yml, so a self-check cannot be added to the tree and then run by
    nothing;
  * lint.yml runs them on the Node major the APK ships, the one
    build-native-addons.sh pairs the addons against, so a self-check green on
    a runner is a self-check green on the device's runtime;
  * build.yml and release.yml set up the same NDK, so the native pieces a
    release ships are built by the compiler every pull request was measured
    against;
  * the user guide names the npm major download-npm.sh ships, so the version
    its Bundled Tools list promises is the one the terminal has;
  * every scripts/check-*.py is invoked by something -- a workflow, a build
    script or the Gradle build. Not "by both workflows", which is right for the
    self-checks and wrong here: two of the no-argument checkers deliberately run
    in build.yml rather than lint.yml because they read an assets tree lint does
    not build, and the rest are invoked with arguments from a script or from
    Gradle. The answerable question for this family is whether anything runs
    them at all. A scripts/check-*.js is asked the same question;
  * build.yml's assets cache key hashes every script that shapes the server
    tree, every licence notice the build job copies into the cached tree, and
    every input in codeoss-build.yml's server cache key, and both build.yml's
    and release.yml's downloads cache keys hash every codeoss-build.yml server
    cache input, so an edit to one cannot meet an exact hit and ship the cached
    copy.

A workflow step or job only counts as running what it names when it can run
and fail: one under an `if:` that LIVE_CONDITIONS does not list for its
workflow, or allowed to fail by `continue-on-error`, counts as running nothing.

The first three are about `.sh` and say so. The JavaScript rule is deliberately
not folded into them: those three pair four sources, build.yml, release.yml,
build-all.sh and CONTRIBUTING.md, and the JavaScript self-checks have no
build-all.sh equivalent, so widening the shell pattern to reach them would leave
that rule vacuous for them while the output went on claiming a coverage it was no
longer performing. A two-set comparison over a glob is the shape of the omission,
so it is written as one.

The lists are read from the files rather than restated here. A hand-maintained
fourth copy would be one more thing to drift, which is the defect this exists to
catch: the documentation lost download-musl-loader.sh and build-glibc-shim.sh
while both ran in CI, and the resulting APK built cleanly and shipped a Claude
Code CLI that could not start.

Scripts that only prepare optional extras may be documented without being in
build-all.sh -- the direction that matters is that nothing CI needs is absent.
"""

import fnmatch
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
WORKFLOWS = ROOT / ".github/workflows"
CONTRIBUTING = ROOT / "CONTRIBUTING.md"
BUILD_ALL = ROOT / "scripts/build-all.sh"

# `bash scripts/foo.sh` in a workflow and `"$SCRIPT_DIR/foo.sh"` in build-all.sh
# both name a script being run. CONTRIBUTING.md is matched on the bare name
# instead: some of these are described in the script table without ever being a
# command a contributor types -- build-vscode-oss.sh takes twelve minutes or more on an
# arm64 runner -- and demanding an invocation line would document a step nobody
# should follow.
IN_WORKFLOW = re.compile(r"bash\s+scripts/([\w-]+\.sh)")
IN_BUILD_ALL = re.compile(r"\$SCRIPT_DIR/([\w-]+\.sh)")

# A LIVE invocation, not a mention and not a disabled one. CONTRIBUTING.md is
# matched on the bare name above because being described there is the whole point;
# a workflow has to actually run the thing. Two ways that went wrong, both
# measured, both on the same script -- lint.yml carries a paragraph explaining why
# test-dns-proxy.js matters, so a substring test called it covered with its `node`
# line deleted; and matching raw text called it covered with the line commented
# out. executable_lines() closes the second, this pattern the first.
RUNS_SELFCHECK = re.compile(r"(?:node|python3)\s+scripts/(test-[\w.-]+\.(?:js|py))")

# Every checker in the tree has to be run by something. The rule above asks
# whether a named self-check is wired; this one asks the prior question -- whether
# anything at all would notice the file existing. Measured: a scripts/check-*.py
# could be added, or have its only invocations deleted, with nothing going red,
# because no rule in this file looked at that family.
#
# Deliberately NOT "both lint.yml and release.yml", which is what the .js rule
# requires. Where a checker runs follows what it reads, and the family does not
# split evenly: most take no arguments and run from lint.yml and release.yml,
# but check-library-attribution.py and check-welcome-claims.py read the assets
# tree, which lint.yml does not build -- it writes stubs -- so they run from
# build.yml and release.yml instead, and the ones that take arguments are
# invoked from a download script or from Gradle rather than from a workflow at
# all. Demanding any one job would fail a checker that is correctly placed
# elsewhere, so the honest requirement is that something runs each of them.
RUNNERS_OF_CHECKERS = (".github/workflows/*.yml", "scripts/*.sh",
                       "android/app/build.gradle.kts")

# Both, not either. lint.yml runs on pull requests and on pushes to main, and
# release.yml builds what a tag publishes, so a self-check in only one of them is
# unrun on the path it is absent from -- and the release is what reaches a user.
SELFCHECK_WORKFLOWS = ("lint.yml", "release.yml")

# The Node the self-checks run under has to be the major that ships. The device
# runtime is the Termux nodejs-lts that build-native-addons.sh names in
# NODE_VERSION, and the JavaScript under test (server.js, process-monitor.js,
# dns-proxy.js and the bundled extensions) runs on nothing else, so a self-check
# green on another major says nothing about the device: lint.yml ran the ten
# on 20 while every APK carried 24. The major only, for the reason
# build-native-addons.sh compares majors: the patch level is Termux's to move.
#
# All three workflows that set up Node: lint.yml and release.yml run the
# self-checks, and build.yml and release.yml run the download scripts and
# build-native-addons.sh through npm, so one major across all of them.
NODE_MAJOR_SOURCE = ROOT / "scripts/build-native-addons.sh"
NODE_MAJOR_WORKFLOWS = ("lint.yml", "build.yml", "release.yml")
SHIPPED_NODE = re.compile(r'^NODE_VERSION="\$\{NODE_VERSION:-(\d+)\.', re.M)
PINNED_NODE = re.compile(r'node-version:\s*"?(\d+)')

# The NDK is pinned in two workflows and nothing paired them. build.yml compiles
# the addons, the glibc shim, the trampoline and the Claude shim on a pull
# request; release.yml compiles them again for the APK and AAB that get signed.
# A version bumped in one file alone ships binaries no gate ever ran over, and
# both builds stay green, because each is internally consistent.
#
# Every literal version in the file, whether it is the job's `env:` pin or a
# version written into `sdkmanager "ndk;..."` directly, so a second literal added
# beside the pin is caught in the same file rather than only across the two.
NDK_WORKFLOWS = ("build.yml", "release.yml")

# The guide's Bundled Tools list tells a person which npm the terminal has, and
# nothing held it to the npm that ships. npm is not a Termux package, so the
# release's build manifest, which the other tools in that list are compared
# with, does not record it: download-npm.sh declares it in NPM_VERSION and
# asserts the Node tarball carries exactly that. The major only, as the guide
# gives it.
NPM_SOURCE = ROOT / "scripts/download-npm.sh"
GUIDE = ROOT / "docs/USER_GUIDE.md"
SHIPPED_NPM = re.compile(r'^NPM_VERSION="(\d+)\.', re.M)
GUIDED_NPM = re.compile(r"^npm -v\s+# npm (\d+)\.x$", re.M)
PINNED_NDK = re.compile(r'(?:NDK_VERSION:\s*"?|ndk[;/])(\d[\w.]*)')


class Unreadable(Exception):
    """A file this script must read cannot be read or decoded."""


def executable_lines(path) -> str:
    """The file's text with whole-line comments dropped.

    A workflow's `run:` blocks are shell, and a line whose first non-space
    character is `#` is a comment in both YAML and shell; `//` covers the Gradle
    build. Matching raw text counted a DISABLED invocation as a live one, which is
    the likelier of the two failures this rule guards -- measured: replacing
    `node scripts/test-dns-proxy.js` with
    `# node scripts/test-dns-proxy.js  (disabled: flaky)` left the rule green,
    while deleting the line correctly turned it red. Silencing a check in place
    with a note is what happens to one that has started failing.

    A trailing `# note` after a real command is deliberately left alone: that line
    still runs.

    Returns None, and says why, for a file that cannot be read or decoded. The
    checker rule reads every shell script and the Gradle build, which this script
    never touched before, so it now meets files it had no exposure to: a binary-ish
    .sh, or one saved in a non-UTF-8 encoding. Returning "" instead would make such
    a file look empty and mark its invocations missing, which is a lie in the other
    direction.
    """
    try:
        text = path.read_text()
    except (OSError, UnicodeDecodeError) as e:
        raise Unreadable(f"{path} could not be read  {e}") from e
    kept = [line for line in text.splitlines()
            if not line.lstrip().startswith(("#", "//"))]
    if path.parent == WORKFLOWS:
        kept = drop_disabled_steps(kept, LIVE_CONDITIONS.get(path.name, ()), path.name)
    return "\n".join(kept)


# The `if:` a step or a job may carry and still count as run, by workflow, exactly as
# the workflow writes it. Every other condition, and any `continue-on-error` that is
# not `false`, takes the step or the job out of what the rules here count: a
# self-check under `if: ${{ false }}`, under an event its workflow never sees, or
# allowed to fail, is unrun or toothless while its `run:` line still reads as wired.
# Measured before this table existed: `if: ${{ false }}` on lint.yml's
# JavaScript runtime step left every rule here green. Whether a listed condition
# holds on the path that matters is a judgement made when it is added: a step
# skipped on an exact assets cache hit is covered by that key, and a tag-only step
# runs on every tag. Per workflow, because the same words mean different things in
# two files: `github.event_name == 'push'` is every tag in release.yml and would be
# no pull request at all in lint.yml.
LIVE_CONDITIONS = {
    "build.yml": {"steps.cache-assets.outputs.cache-hit != 'true'"},
    "codeoss-build.yml": {"${{ !inputs.fresh }}", "steps.cache.outputs.cache-hit != 'true'",
                          "always()"},
    "lint.yml": {"always()"},
    "pages.yml": {"github.event_name != 'workflow_run' || "
                  "github.event.workflow_run.conclusion == 'success'"},
    "r8.yml": {"always()"},
    "release.yml": {"github.event_name == 'push'", "github.event_name == 'workflow_dispatch'",
                    "github.event_name == 'push' && startsWith(github.ref, 'refs/tags/v')",
                    "always()"},
}

# The layout every workflow here is written in: jobs at two spaces, their keys at
# four, step bullets at six and step keys at eight. Read by position rather than
# parsed, because this script needs no PyYAML; a workflow written another way is
# refused rather than read wrong, since a step this reader cannot place is a step
# whose condition it cannot see.
JOB = re.compile(r"^  [A-Za-z_][\w-]*:\s*$")
JOB_KEY = re.compile(r"^    (if|continue-on-error):(.*)$")
STEPS = re.compile(r"^(\s*)steps:\s*$")
STEP = re.compile(r"^      - ")
STEP_KEY = re.compile(r"^(?:      - |        )(if|continue-on-error):(.*)$")


def switched_off(block, key, live):
    """Whether a job or step block carries a condition that keeps it from counting."""
    for line in block:
        found = key.match(line)
        if not found:
            continue
        name, value = found.group(1), found.group(2).strip()
        if name == "if" and value not in live:
            return True
        if name == "continue-on-error" and value != "false":
            return True
    return False


def drop_disabled_steps(lines: list, live=(), name="workflow") -> list:
    """Remove the jobs and steps of a workflow that cannot run, or cannot fail.

    Commenting a command out is one canonical way to silence a CI step; a condition
    is the other, and it leaves the `run:` line untouched, so a rule that only
    strips comments still counts a step GitHub Actions will skip. `if: false` was
    the one form caught here, and `if: ${{ false }}`, an event the workflow never
    sees, or `continue-on-error: true` all passed. So the test is now the other way
    round: a condition counts only if LIVE_CONDITIONS lists it for this workflow,
    which needs no evaluation of GitHub's expression language. A job block runs from
    its name to the next job; a step block from its bullet to the next bullet or the
    end of its job.
    """
    for i, line in enumerate(lines):
        steps = STEPS.match(line)
        first = next((l for l in lines[i + 1:] if l.strip()), "") if steps else ""
        if steps and (len(steps.group(1)) != 4 or not STEP.match(first)):
            raise Unreadable(f"{name}: a steps: list this reader cannot place (key at "
                             f"{len(steps.group(1))} spaces, first step {first.strip()[:40]!r}); "
                             "it expects the key at 4 and each step's bullet at 6")

    # Jobs first: a job's own condition takes every step in it along.
    jobs, job, in_jobs = [], None, False
    for line in lines:
        if re.match(r"^\S", line):
            in_jobs, job = line.startswith("jobs:"), None
            jobs.append((False, [line]))
        elif in_jobs and JOB.match(line):
            job = [line]
            jobs.append((True, job))
        elif job is not None:
            job.append(line)
        else:
            jobs.append((False, [line]))

    out = []
    for is_job, block in jobs:
        if is_job and switched_off(block, JOB_KEY, live):
            continue
        step = None
        for line in block + ["\x00end"]:
            ends = line == "\x00end" or STEP.match(line) or re.match(r"^ {0,7}\S", line)
            if step is not None and ends:
                if not switched_off(step, STEP_KEY, live):
                    out.extend(step)
                step = None
            if line == "\x00end":
                break
            if STEP.match(line):
                step = [line]
            elif step is not None:
                step.append(line)
            else:
                out.append(line)
    return out


def named_by(pattern, path):
    return set(pattern.findall(executable_lines(path)))


def job_body(path, job):
    """The lines of one job in a workflow, by indentation.

    Only the job that prepares assets is compared against build-all.sh. Reading
    the whole file was the first version of this and it was too broad: the same
    workflow also runs a device test harness, which build-all.sh has no business
    invoking, and the check failed on a change that was correct. Scoping to the
    job is the fix; exempting the script by name would have muted the rule
    instead of correcting it.
    """
    # Comment-stripped, like every other reader in this file. It was the one that
    # was not, and the asymmetry was a false failure waiting: `built` came from
    # named_by() and so ignored a commented-out line in build-all.sh, while ci_pr
    # came from this raw text and still counted the matching commented-out line in
    # the workflow. Disabling a step consistently in BOTH files therefore reported
    # "scripts the PR build runs that build-all.sh does not" -- measured, on
    # download-python.sh.
    lines = executable_lines(path).splitlines()
    start = next((i for i, line in enumerate(lines)
                  if line.startswith(f"  {job}:")), None)
    if start is None:
        return None
    end = next((i for i in range(start + 1, len(lines))
                if re.match(r"^  \w[\w-]*:", lines[i])), len(lines))
    return "\n".join(lines[start:end])


def mentioned_in(path, names):
    text = path.read_text()
    return {name for name in names if name in text}


def report(label, missing, where, fix):
    print(f"  FAIL   {label}")
    for name in sorted(missing):
        print(f"           {name}")
    print(f"         Add it to {where}. {fix}")


def main() -> int:
    # One place to turn an unreadable input into a stated failure. Every reader in
    # this file goes through executable_lines(), so a file that cannot be decoded
    # reports which file rather than a traceback from inside a comprehension.
    try:
        return _main()
    except Unreadable as e:
        print(f"  FAIL   {e}")
        return 1


def live_hashfiles_args(path: pathlib.Path, key_prefix: str) -> str:
    """Return the argument list inside hashFiles(...) on a live `key:` line."""
    pattern = re.compile(rf"^\s*key:\s*{re.escape(key_prefix)}[^\n]*?\bhashFiles\(([^)]*)\)")
    for line in executable_lines(path).splitlines():
        match = pattern.match(line)
        if match:
            return match.group(1)
    return ""


def _main() -> int:
    if not WORKFLOWS.is_dir():
        print(f"  FAIL   no workflows at {WORKFLOWS}")
        return 1

    per_workflow = {
        wf.name: named_by(IN_WORKFLOW, wf)
        for wf in sorted(WORKFLOWS.glob("*.yml"))
    }
    ci_all = set().union(*per_workflow.values()) if per_workflow else set()
    # The asset-preparation job specifically, not the whole workflow.
    build_job = job_body(WORKFLOWS / "build.yml", "build")
    if build_job is None:
        print("  FAIL   no 'build' job in build.yml; the job layout changed")
        return 1
    ci_pr = set(IN_WORKFLOW.findall(build_job))
    if not ci_pr:
        print("  FAIL   no scripts found in build.yml's build job; "
              "the pattern stopped matching")
        return 1

    # Its counterpart on the tag path. The two prepare the same assets and are
    # maintained by hand as two lists, which is the arrangement that drifts.
    release_job = job_body(WORKFLOWS / "release.yml", "build-release")
    if release_job is None:
        print("  FAIL   no 'build-release' job in release.yml; the job layout changed")
        return 1
    ci_release = set(IN_WORKFLOW.findall(release_job))
    if not ci_release:
        print("  FAIL   no scripts found in release.yml's build-release job; "
              "the pattern stopped matching")
        return 1

    # An empty left-hand side would make both assertions below vacuously true,
    # which is the failure this whole script exists to prevent -- a check that
    # cannot fail reads exactly like a check that passed.
    if not ci_all:
        print("  FAIL   no scripts found in any workflow; the pattern stopped matching")
        return 1

    documented = mentioned_in(CONTRIBUTING, ci_all)
    built = named_by(IN_BUILD_ALL, BUILD_ALL)

    failed = False

    undocumented = ci_all - documented
    if undocumented:
        report("scripts CI runs that CONTRIBUTING.md never mentions",
               undocumented, "CONTRIBUTING.md",
               "Following the documentation must produce the tree CI produces.")
        failed = True
    else:
        print(f"  ok     all {len(ci_all)} scripts CI runs are documented")

    unbuilt = ci_pr - built
    if unbuilt:
        report("scripts the PR build runs that build-all.sh does not",
               unbuilt, "scripts/build-all.sh",
               "The shortcut must not produce a different tree.")
        failed = True
    else:
        print(f"  ok     build-all.sh runs all {len(ci_pr)} scripts the PR build runs")

    # The third consumer of the same list, and nothing paired it with the first
    # two. Every rule above compares a workflow against a document or against
    # build-all.sh, so a step present in one workflow and absent from the other
    # satisfied all of them: measured by deleting the download-python.sh step from
    # release.yml alone, which left every line green because build.yml still named
    # the script and CONTRIBUTING.md still documented it. What ships from that is
    # a signed APK with no Python in it, discovered by the first user who types
    # python3.
    #
    # One direction only, and the asymmetry is real rather than an omission: the
    # release job legitimately runs more, the toolchain downloads and the ZIP
    # packaging have no place on a pull request, so requiring equality would
    # need a hand-written exemption list, which is the fourth copy this file
    # exists to avoid. What escapes: a script that only ever ran on the tag path
    # being dropped from it. Nothing else names that set, so nothing can tell.
    unreleased = ci_pr - ci_release
    if unreleased:
        report("scripts the PR build runs that the release build does not",
               unreleased, "release.yml's build-release job",
               "A tag must not produce a thinner tree than a pull request.")
        failed = True
    else:
        print(f"  ok     the release build runs all {len(ci_pr)} scripts the PR "
              f"build runs, plus {len(ci_release - ci_pr)} of its own")

    # A self-check that nothing runs is indistinguishable from no self-check, and
    # costs more, because its presence in the tree reads as coverage. The glob is
    # the left-hand side here, so an empty one would make the comparison below
    # vacuously true in exactly the way the ci_all guard above exists to prevent:
    # "all covered" prints identically whether every script is wired or the glob
    # matched nothing at all.
    selfchecks = {p.name for kind in ("js", "py") for p in (ROOT / "scripts").glob(f"test-*.{kind}")}
    if not selfchecks:
        print("  FAIL   no scripts/test-*.js or test-*.py matched; the glob stopped matching")
        return 1

    unrun = {}
    for wf_name in SELFCHECK_WORKFLOWS:
        wf = WORKFLOWS / wf_name
        if not wf.is_file():
            print(f"  FAIL   {wf_name} is missing; the workflow layout changed")
            return 1
        missing = selfchecks - set(RUNS_SELFCHECK.findall(executable_lines(wf)))
        if missing:
            unrun[wf_name] = missing

    if unrun:
        for wf_name, missing in sorted(unrun.items()):
            report(f"self-checks {wf_name} does not run",
                   missing, wf_name,
                   "A self-check nothing runs is the same as no self-check.")
        failed = True
    else:
        print(f"  ok     all {len(selfchecks)} self-checks run in "
              f"{' and '.join(SELFCHECK_WORKFLOWS)}")

    shipped = SHIPPED_NODE.search(NODE_MAJOR_SOURCE.read_text())
    if not shipped:
        print(f"  FAIL   {NODE_MAJOR_SOURCE.name} no longer names NODE_VERSION; "
              "the pattern stopped matching")
        return 1
    for wf_name in NODE_MAJOR_WORKFLOWS:
        pinned = PINNED_NODE.findall(executable_lines(WORKFLOWS / wf_name))
        # Every pin in the file, not the first: the self-checks run in one job
        # today and a second setup-node on another major would be the drift
        # this asks about, arriving one job over.
        wrong = sorted(set(pinned) - {shipped.group(1)})
        if not pinned or wrong:
            print(f"  FAIL   {wf_name} sets up Node "
                  f"{', '.join(wrong) or 'nothing it pins'}, and the APK ships Node "
                  f"{shipped.group(1)} ({NODE_MAJOR_SOURCE.name} NODE_VERSION). "
                  f"Pin setup-node there to the major that ships.")
            failed = True
        else:
            print(f"  ok     {wf_name} sets up Node {shipped.group(1)}, the major that ships")

    shipped_npm = SHIPPED_NPM.search(NPM_SOURCE.read_text())
    guided_npm = GUIDED_NPM.findall(GUIDE.read_text())
    if not shipped_npm or len(guided_npm) != 1:
        print(f"  FAIL   could not read npm's major from {NPM_SOURCE.name} NPM_VERSION and from the "
              "one `npm -v` line of the guide's Bundled Tools list; the pattern stopped matching")
        return 1
    if guided_npm[0] != shipped_npm.group(1):
        print(f"  FAIL   docs/USER_GUIDE.md says npm {guided_npm[0]}.x, and the APK ships npm "
              f"{shipped_npm.group(1)} ({NPM_SOURCE.name} NPM_VERSION). Correct the guide's Bundled Tools list.")
        failed = True
    else:
        print(f"  ok     the user guide names npm {shipped_npm.group(1)}.x, the major that ships")

    pinned_ndk = {}
    for wf_name in NDK_WORKFLOWS:
        found = set(PINNED_NDK.findall(executable_lines(WORKFLOWS / wf_name)))
        if not found:
            print(f"  FAIL   {wf_name} pins no NDK version; the pattern stopped matching, "
                  "so this rule was about to pass by reading nothing")
            return 1
        pinned_ndk[wf_name] = found
    versions = set().union(*pinned_ndk.values())
    if len(versions) != 1:
        print("  FAIL   the NDK version differs between workflows: "
              + "; ".join(f"{k} pins {', '.join(sorted(v))}" for k, v in sorted(pinned_ndk.items()))
              + ". A release compiled by another NDK than the one every pull request "
                "was measured against ships binaries no gate ran over.")
        failed = True
    else:
        print(f"  ok     {' and '.join(NDK_WORKFLOWS)} both set up NDK {versions.pop()}")

    # The JavaScript checkers as well: check-editcontext-ime.js reads a patched
    # source tree, which lint.yml does not have, so it cannot be a test-*.js
    # self-check and only its place in build-vscode-oss.sh runs it.
    checkers = {p.name for kind in ("py", "js") for p in (ROOT / "scripts").glob(f"check-*.{kind}")}
    if not checkers:
        print("  FAIL   no scripts/check-*.py or check-*.js matched; the glob stopped matching")
        return 1

    runners = [p for pattern in RUNNERS_OF_CHECKERS
               for p in sorted(ROOT.glob(pattern)) if p.is_file()]
    if not runners:
        print("  FAIL   nothing to search for invocations; the layout changed")
        return 1

    wired = set()
    for runner in runners:
        text = executable_lines(runner)
        # An invocation, not a mention -- the same distinction the self-check rule
        # above is built on, and it was missing here. A plain `name in text` counted
        # a checker as wired when its only appearance was inside a hashFiles cache
        # key: measured, a checker with zero invocations reported "all 9 invoked".
        # Requiring `python3` on the same line covers all three real forms --
        # `python3 scripts/x.py` in a workflow, `python3 "$SCRIPT_DIR/x.py"` in a
        # shell script, and `"python3", "scripts/x.py"` in the Gradle build -- and
        # excludes a bare filename in a key, a comment or a doc string. A
        # JavaScript checker is run by `node` in the same way; the word has to
        # stand alone, because a cache key names download-node.sh.
        wired |= {name for name in checkers
                  for line in text.splitlines()
                  if name in line and ("python3" in line if name.endswith(".py")
                                       else re.search(r"(?<![\w-])node\s", line))}

    # Every script the server build runs, Python or JavaScript, has to be in the
    # cache key that decides whether the cached asset tree is taken again.
    #
    # The `assets-` key deliberately hashes files no step in the job reads: on an
    # exact hit the server is neither downloaded nor fetched, so the key is the
    # only thing that can notice a change to a script that shapes it. A script
    # that shapes the tree and is missing from the key means a build that edits
    # only that script keeps the old tree and passes every gate: the patch
    # manifest still matches, because it hashes `patches/*.patch` and nothing
    # else, and a tree check that counts what the script writes is satisfied by
    # the copy already there.
    build_sh = ROOT / "scripts" / "build-vscode-oss.sh"
    workflow = WORKFLOWS / "build.yml"
    release_wf = WORKFLOWS / "release.yml"
    codeoss_wf = WORKFLOWS / "codeoss-build.yml"
    for required in (build_sh, workflow, release_wf, codeoss_wf):
        if not required.is_file():
            print(f"  FAIL   {required.relative_to(ROOT)} is missing; cannot verify cache keys")
            return 1

    assets_hash_args = live_hashfiles_args(workflow, "assets-")
    assets_inputs = re.findall(r"'([^']+)'", assets_hash_args)
    if not assets_inputs:
        print("  FAIL   could not read hashFiles() inputs from build.yml's live assets- key; "
              "the pattern stopped matching")
        return 1

    shapers = set(re.findall(r'\$SCRIPT_DIR/([\w.-]+\.(?:py|js))', executable_lines(build_sh)))
    if not shapers:
        print("  FAIL   no scripts matched $SCRIPT_DIR/... in scripts/build-vscode-oss.sh; "
              "the pattern stopped matching, so this rule was about to pass by reading nothing")
        return 1
    keyed = {
        m.group(1)
        for inp in assets_inputs
        if (m := re.fullmatch(r"scripts/([\w.-]+\.(?:py|js))", inp))
    }
    missing_from_key = shapers - keyed
    if missing_from_key:
        report("scripts that shape the server tarball but are not in the assets cache key",
               missing_from_key,
               ".github/workflows/build.yml, the assets- hashFiles list",
               "On a cache hit the cached tree is used as it is, so the key is the only"
               " thing that can notice a change to a script that shapes it.")
        failed = True
    else:
        print(f"  ok     all {len(shapers)} scripts that shape the server tree are in "
              "the assets cache key")

    # The same question of what the build job's scripts copy in from the repository
    # itself rather than produce. download-termux-tools.sh and
    # download-musl-loader.sh place licenses/LICENSE.ICU and licenses/COPYRIGHT.musl
    # under assets/usr/share/doc, which the assets cache restores whole, so an edit
    # to either text alone met an exact hit and the debug APK kept the old notice.
    notices = set()
    for script in sorted(ci_pr):
        path = ROOT / "scripts" / script
        if path.is_file():
            notices |= set(re.findall(r"\$ROOT_DIR/(licenses/[\w.+-]+)", executable_lines(path)))
    unkeyed = {n for n in notices if not any(fnmatch.fnmatchcase(n, g) for g in assets_inputs)}
    if not notices:
        print("  FAIL   no build job script names a file under licenses/; the pattern "
              "stopped matching, so this rule was about to pass by reading nothing")
        return 1
    if unkeyed:
        report("licence notices the build job copies into the cached tree but the assets "
               "cache key does not hash", unkeyed,
               ".github/workflows/build.yml, the assets- hashFiles list",
               "On an exact hit the cached copy ships, whatever the file says now.")
        failed = True
    else:
        print(f"  ok     all {len(notices)} licence notices the build job copies into the "
              "cached tree are in the assets cache key")

    codeoss_hash_args = live_hashfiles_args(codeoss_wf, "codeoss-")
    codeoss_inputs = set(re.findall(r"'([^']+)'", codeoss_hash_args))
    if not codeoss_inputs:
        print("  FAIL   could not read hashFiles() inputs from codeoss-build.yml; "
              "the pattern stopped matching")
        return 1

    build_downloads_args = live_hashfiles_args(workflow, "downloads-")
    build_downloads_inputs = set(re.findall(r"'([^']+)'", build_downloads_args))
    if not build_downloads_inputs:
        print("  FAIL   could not read hashFiles() inputs from build.yml's live downloads- key; "
              "the pattern stopped matching")
        return 1

    release_downloads_args = live_hashfiles_args(release_wf, "downloads-")
    release_downloads_inputs = set(re.findall(r"'([^']+)'", release_downloads_args))
    if not release_downloads_inputs:
        print("  FAIL   could not read hashFiles() inputs from release.yml's live downloads- key; "
              "the pattern stopped matching")
        return 1

    for label, target_inputs, where, why in (
        ("the assets cache key", set(assets_inputs),
         ".github/workflows/build.yml, the assets- hashFiles list",
         "On an assets cache hit the cached tree ships as it is, so every server build input "
         "must invalidate the assets cache too."),
        ("build.yml's downloads cache key", build_downloads_inputs,
         ".github/workflows/build.yml, the downloads- hashFiles list",
         "On a downloads cache hit stale intermediates stay around, so every server build input "
         "must invalidate the downloads cache too."),
        ("release.yml's downloads cache key", release_downloads_inputs,
         ".github/workflows/release.yml, the downloads- hashFiles list",
         "On a downloads cache hit stale intermediates stay around, so every server build input "
         "must invalidate the downloads cache too."),
    ):
        missing_codeoss = codeoss_inputs - target_inputs
        if missing_codeoss:
            report(f"codeoss-build cache inputs missing from {label}",
                   missing_codeoss, where, why)
            failed = True
        else:
            print(f"  ok     all {len(codeoss_inputs)} codeoss-build cache inputs are in {label}")

    unwired = checkers - wired
    if unwired:
        report("checkers in scripts/ that nothing invokes", unwired,
               "a workflow, a build script, or android/app/build.gradle.kts",
               "A checker nothing runs is the same as no checker, and costs more:"
               " its presence in the tree reads as coverage.")
        failed = True
    else:
        print(f"  ok     all {len(checkers)} scripts/check-*.py and check-*.js are invoked, "
              f"across {len(runners)} files that could run one")

    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
