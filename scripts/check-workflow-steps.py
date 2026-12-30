#!/usr/bin/env python3
"""Every workflow step must be a step GitHub Actions can run.

    check-workflow-steps.py

Valid YAML is not the same question as a valid workflow, and the gap between
them is where an editing mistake lives. A step carrying only a `name` parses
without complaint, loads into a dict without complaint, and is rejected by the
runner at dispatch time with "Required property is missing: uses".

Measured 2026-08-16, and the reason this file exists: an edit to
build-vscode-oss.yml left `- name: Publish the server tarball` twice, once as a
bare name and once as the real step. `yaml.safe_load` passed on all six
workflows, the pull request build was green, and nothing could have caught it,
because that workflow is `workflow_dispatch` only and runs perhaps once per VS
Code bump. The failure would have arrived a month later, on the one job whose
output every release build depends on.

Eight assertions:

  * at least one workflow, carrying at least one step, was actually read. A
    checker that finds nothing reports nothing, and CI reads the exit code
    rather than the log, so an empty glob is indistinguishable from a clean
    tree without this;
  * every step has exactly one of `uses` or `run`. Neither is the bare-name
    case above. Both at once is also rejected by the runner;
  * every external `uses` reference is pinned to a full 40-character commit SHA;
    local reusable workflows must exist and use the caller's revision. A
    floating tag is resolved at run time by whoever controls it, and these
    workflows publish the release assets, including the digest manifest that
    non-Play toolchain installs verify against;
  * a workflow that can be started by hand AND by something else must not hand
    the hand-started run a write-scoped token. See below;
  * the steps in REQUIRED_STEPS are still there, and neither they, the jobs
    that run them, nor any job those jobs need carry an `if:` or
    `continue-on-error` that ALLOWED_CONDITIONS does not list. They only check
    something, so a workflow that has lost one, or skips it, parses, loads and
    runs green, and none of the rules above can see an absence. In release.yml the
    check of the device run record has to be the step right after checkout, in the job
    of the tag and in the job of the build, so that both are refused for it before
    anything is fetched or built;
  * a publish never reads the tarball cache: build-vscode-oss.yml hands the
    shared build `fresh: true`, and that build skips its cache when given it;
  * every `apt-get update` runs under `timeout <seconds>` in a step with
    `timeout-minutes`, so a stalled mirror cannot spend a job's whole budget;
  * a concurrency block never cancels the run of a commit on a branch: see the
    last section.

Both extensions are read. GitHub Actions runs `.yml` and `.yaml` alike, and a
checker that knows only one of them would go on printing a healthy count while
the file it could not see carried exactly the defect this exists to catch.

Deliberately not a general workflow linter. `actionlint` is that, and it is a
Go binary this repository would have to fetch, pin and verify to run one check.
These questions are the ones that have actually gone wrong here.

## Why the fourth one

`release.yml` builds and signs, and then publishes: it creates the release and
attaches the toolchain ZIPs and the `toolchains.sha256` that every non-Play
install verifies against, under `releases/latest`. That pointer is read on every
sideloaded install, including by devices already carrying a toolchain, so a
release published off an arbitrary branch does not merely appear in a list. It
moves what those devices resolve.

That workflow now also takes `workflow_dispatch`, so the signed build can be
exercised without publishing one -- and the only thing separating the two is a
job-level `if:` on one job. Deleting that line is a one-character-looking edit
whose consequence is invisible until a dispatched run has published.

So: in a workflow declaring `workflow_dispatch` alongside at least one other
trigger, a job whose token can write to this repository must be gated on
`github.event_name == '<event>'`, that gate must not name `workflow_dispatch`
at all, and no `||` may stand beside the test. An allowlist, in other words,
and `!= 'workflow_dispatch'` is refused even though it is correct as written:
a denylist admits the next trigger added to the workflow without anyone
deciding to, and this is the line whose quiet loosening the rule exists to
prevent. `!= 'schedule'` and `== 'push' || true` are refused for the same
reason; both name the event and neither holds a dispatched run back.

The subject is the token scope rather than the step, because a rule that
recognised publishing by naming `softprops/action-gh-release`, or by grepping
for `gh release`, stops matching the day the same thing is written another way,
and a rule that stops matching prints exactly what a clean tree prints. Nothing
can create a release or attach an asset to one without `contents: write`.

`contents` and not any write: `pages.yml` holds `pages: write` and deploys the
documentation site from a hand-started run on purpose, which is a different
question and not this one.

A workflow whose ONLY trigger is `workflow_dispatch` is left alone, and that is
the point of the "alongside" clause rather than an exemption:
`build-vscode-oss.yml` is manual and publishing the server tarball is what it is
for. Gating it on an event it can never see would fail every run.

Gating on `github.event_name`, not on `github.ref`: a workflow_dispatch can be
aimed at a tag ref, so a ref test alone is true for a dispatched run and would
let one publish. A ref test beside the event test is fine and release.yml
carries one; a ref test instead of it is the mistake this rule refuses.

## Why the fifth and sixth

Deleting "Verify the server tarball" from codeoss-build.yml left this checker and
check-build-steps.py both passing: every remaining step still has one of `uses`
or `run`, and no script went unnamed. What the step ran over the finished
tarball, the pin, branding, tree and patch checks, was then gone, and for a
tarball restored from the cache it was the only place they ran. The same holds
for a gate in release.yml, and for the step that moves the `server-<version>`
tag to the commit it built, which check-server-published.py reads.
REQUIRED_STEPS names them. It is a list of strings on purpose: renaming a step
means renaming it there, and the failure says so, which is cheaper than a gate
that disappears without anyone noticing.

The tarball cache is keyed on the build's inputs, not on a build having run. A
dispatch of build-vscode-oss.yml therefore restored a tarball an earlier run
built and published it under notes that name the dispatched run, with the
install and build steps skipped and every job green. The caller now asks for a
fresh build and the build skips its cache when asked. Neither half is enough
alone, and a deleted `fresh: true` line changes nothing else, so both are held
here.

## Why the last one

A run that a newer run cancelled shows as unsuccessful on its commit for good.
`build.yml`, `lint.yml` and `r8.yml` grouped every push to main under one key and
cancelled in progress, so a burst of merges left a quarter of the commits on main
with a cancelled build (25 of the last 60 on the day this was written), and
`cancel-in-progress: false` alone does not help: GitHub keeps one pending run per
group, and a third push replaces it. What keeps every commit's verdict is a group
per commit.

So the group and `cancel-in-progress` of a workflow-level concurrency block are
EVALUATED for synthetic runs, not matched as text: two pushes to a branch with
different commits must land in different groups and cancel nothing, two runs of one
pull request must share a group and cancel, and a scheduled or hand-started run
cancels nothing. A workflow whose push trigger names only tags is left alone:
`release.yml` serialises a moved tag on purpose. `pages.yml` is exempt by name, as
a deploy that must end up showing the newest commit. A block this cannot evaluate
is refused rather than passed.
"""

import copy
import pathlib
import re
import sys

# PyYAML is a dependency this repository does not install anywhere, and that is
# a deliberate trade rather than an oversight. The two questions below are
# structural (jobs -> steps -> the keys of each step), and a hand-rolled reader
# for them would have to be right about block scalars: every `run: |` body in
# these workflows contains lines that look like keys, so a line-based parser
# would read a shell comment as a step. Getting that subtly wrong is worse than
# a missing module, because the failure is a checker that quietly stops seeing
# things.
#
# What is fixed here is the report. Ubuntu runner images carry python3-yaml
# (cloud-init depends on it), so this has never failed in CI, and it failed on
# a developer's machine as a traceback with no line saying what to install --
# in the one gate that enforces SHA-pinning on every `uses:`, so the gate whose
# absence is least visible was also the one that explained itself worst.
try:
    import yaml
except ModuleNotFoundError:
    print("::error::check-workflow-steps.py needs PyYAML, which is not "
          "installed. `pip install pyyaml`, or `apt-get install python3-yaml` "
          "on a Debian-family host. Nothing in this repository installs it: CI "
          "runs on images that already carry it.", file=sys.stderr)
    sys.exit(1)

ROOT = pathlib.Path(__file__).resolve().parent.parent
WORKFLOWS = ROOT / ".github/workflows"
PINNED = re.compile(r"@[0-9a-f]{40}$")
LOCAL_WORKFLOW = re.compile(r"^\./\.github/workflows/[^/]+\.ya?ml$")
# The one shape of gate the fourth rule accepts: the event named, by equality.
ALLOWLIST_GATE = re.compile(r"github\.event_name\s*==\s*'[a-z_]+'")
# The one `if:` the tarball cache may carry. A test that only found `inputs.fresh`
# in it also passed `${{ inputs.fresh }}`, which skips the cache when it should be
# read and reads it on a publish, and `${{ !inputs.fresh || true }}`.
FRESH_SKIP = re.compile(r"\$\{\{\s*!\s*inputs\.fresh\s*\}\}")
# A package index refresh that a stalled mirror cannot hold. Measured twice on one
# commit in build.yml: apt fell through to the public archive and sat there with no
# output until the job's budget was gone. codeoss-build.yml had no bound at all.
BOUNDED_REFRESH = re.compile(r"\btimeout\s+\d+\s+apt-get update\b")

# Steps that only check something, on the path that publishes the server and the
# app, matched by name in any job. Delete one and the workflow still loads and
# runs green. Renaming one means renaming it here too.
#
# lint.yml is listed as well. Most of its gates run again on a tag, so one deleted
# from lint.yml alone left every other rule green: check-build-steps.py asks only
# whether something runs a checker, and release.yml still did, while every pull
# request and every push to main had stopped running it.
TEST_REPORTS = "Upload unit test results"
SOURCE_PERMISSIONS = "Check the privacy policy and SECURITY.md match the permissions that ship"
SHIPPED_PERMISSIONS = "Check the shipped permissions against the privacy policy and SECURITY.md"
REQUIRED_STEPS = {
    "lint.yml": (
        "Check the documented build steps match the workflows",
        "Check every workflow step is runnable and pinned",
        "Check the gates still refuse what they exist to refuse",
        "Check the Gradle distribution is pinned to a digest",
        "Check Gradle dependencies are held to checksums",
        "Check the bridge API spec matches the registered signatures",
        "Check local network access survives the targetSdk in use",
        SOURCE_PERMISSIONS,
        "Check no user-facing text is stranded in Kotlin",
        "Check the lint baseline has not grown",
        "Check the tree writes plain punctuation",
        "Check the bundled extensions match the notices",
        "Check extension extraction recovers after an interrupted copy",
        "Check the Copilot compile stage leaves a complete SDK directory",
        "Check the sysroot header patcher rewrites tmpfile and the passwd entry",
        "Check toolchain argument parsing with the host compiler",
        "Check the self-exe preload library with the host compiler",
        "Check the move helper with the host compiler",
        "Check release version declarations are read exactly",
        "Check packaging and device maintenance commands offline",
        "Check Play Store release notes",
        "Check Play Store upload helper offline",
        "Check the toolchain manifest is written and signed as the app reads it",
        "Check native shim behavior",
        "Check the release refuses a server built from other inputs",
        "Check no document offers a withdrawn toolchain",
        "Check the documents quote the sizes the registry records",
        "Check the documents state the app's current version",
        "Check the device-test checklist accounts for its own rows",
        "Check every Markdown table is drawn as written",
        "Check the instrumented suite matches what documents it",
        "Check the shipped documents are not dated before their contents",
        "Check that every expected patch still exists",
        "Check every patch is still readable by git",
        "Check the device suite can still read what it asserts",
        "Check the device run record gate still refuses what it exists to refuse",
        "Check the bundled JavaScript runtime",
        "Run lint",
    ),
    "build.yml": (
        "Download the server for unit tests",
        "Fetch the server for unit tests",
        "Copy the server for unit tests",
        "Run unit tests",
        "Check unit test skips",
        TEST_REPORTS,
        "Check every shipped library is attributed",
        "Check the wheelhouse matches the bundled Python",
        "Check the bundled extensions match the notices",
        "Verify assets",
        "Check the documented binary lists match what is packaged",
        "Check the monitor recognises the language servers that ship",
        "Check the welcome screen states nothing that goes stale",
        "Refuse an asset path that is both a file and a folder",
    ),
    "codeoss-build.yml": (
        "Verify the server tarball",
    ),
    "build-vscode-oss.yml": (
        "Note the asset published before this run",
        "Guard server-<version> against silent overwrite",
        "Publish immutable commit-scoped server archive",
        "Point the tag at the commit that was built",
        "Print the line that pins this server",
    ),
    "release.yml": (
        "Check device runs at minSdk and targetSdk certify this tree",
        "Check the tag matches the app version",
        "Check the published server was built from the same inputs",
        "Check the documented build steps match the workflows",
        "Check every workflow step is runnable and pinned",
        "Check the bridge API spec matches the registered signatures",
        "Check local network access survives the targetSdk in use",
        SOURCE_PERMISSIONS,
        "Check no user-facing text is stranded in Kotlin",
        "Check the lint baseline has not grown",
        "Check the welcome screen states nothing that goes stale",
        "Check the bundled extensions match the notices",
        "Check no document offers a withdrawn toolchain",
        "Check the documents quote the sizes the registry records",
        "Check the documents state the app's current version",
        "Check the tree writes plain punctuation",
        "Check the device-test checklist accounts for its own rows",
        "Check the instrumented suite matches what documents it",
        "Check every Markdown table is drawn as written",
        "Check the Gradle distribution is pinned to a digest",
        "Check Gradle dependencies are held to checksums",
        "Check the shipped documents are not dated before their contents",
        "Check the device suite can still read what it asserts",
        "Check the device run record gate still refuses what it exists to refuse",
        "Check release version declarations are read exactly",
        "Check packaging and device maintenance commands offline",
        "Check Play Store release notes",
        "Check Play Store upload helper offline",
        "Check native shim behavior",
        "Check the bundled JavaScript runtime",
        "Check the gates still refuse what they exist to refuse",
        "Check the build helpers offline",
        "Compare recorded licences against Termux",
        "Fetch Code - OSS server",
        "Check the device runs used the packages this build resolved",
        "Check every shipped library is attributed",
        "Check the wheelhouse matches the bundled Python",
        "Verify assets",
        "Check the documented binary lists match what is packaged",
        "Check the monitor recognises the language servers that ship",
        "Run unit tests",
        "Check unit test skips",
        "Run lint",
        "Refuse a dependency Play Console would block",
        "Compile the instrumented tests",
        "Decode keystore",
        "Remove the decoded keystore",
        "Verify R8 keep rules against release mapping",
        "Check the documented core sizes against the APK",
        "Check every shipped toolchain library is attributed",
        "Refuse an asset the base module and a pack both ship",
        "Hold the user guide's tool versions to what this build resolved",
        SHIPPED_PERMISSIONS,
        "Refuse an asset path that is both a file and a folder",
        "Sign toolchain digest manifest",
        "Require every artifact, and report its size",
        "Name release downloads with tag",
        "Generate checksums",
        "Fetch the release a device ran",
        "Upload AAB and native symbols to Google Play",
    ),
}

# The `if:` a required step, a job that runs one, or a job such a job needs may
# carry, by workflow and then by step name or job id, exactly as the workflow
# writes it. Present is not the same as run: `if: ${{ false }}`, an event the
# workflow never sees, or `continue-on-error: true` on the step or on its job
# keeps every name above in place while the check never runs, or runs without
# failing anything. A skipped job skips every job that needs it, and a skipped
# job passes a required status check. `continue-on-error` is never allowed.
ALLOWED_CONDITIONS = {
    "build.yml": {TEST_REPORTS: "${{ !cancelled() }}"},
    "build-vscode-oss.yml": {
        "Publish immutable commit-scoped server archive": "steps.before.outputs.immutable_exists != 'true'",
    },
    "release.yml": {
        # A tag publishes the files of a run started by hand, which is the only one that builds.
        "tested-release": "github.event_name == 'push'",
        "build-release": "github.event_name == 'workflow_dispatch'",
        "Remove the decoded keystore": "always()",
        # The publishing job, whose gate the fourth rule asks about as well.
        "github-release": "github.event_name == 'push' && startsWith(github.ref, 'refs/tags/v')",
        "play-release": "github.event_name == 'push' && startsWith(github.ref, 'refs/tags/v')",
    },
}


def split_boolean(expr: str, operator: str):
    """Split at an operator outside groups and strings, or reject malformed input."""
    parts, start, groups, quoted, i = [], 0, [], False, 0
    while i < len(expr):
        char = expr[i]
        if char == "'":
            if quoted and i + 1 < len(expr) and expr[i + 1] == "'":
                i += 2  # GitHub expressions escape a quote by doubling it.
                continue
            quoted = not quoted
        elif not quoted:
            if char in "([":
                groups.append(char)
            elif char in ")]":
                if not groups or groups.pop() != {")": "(", "]": "["}[char]:
                    return None
            elif not groups and expr.startswith(operator, i):
                parts.append(expr[start:i])
                i += len(operator)
                start = i
                continue
        i += 1
    if quoted or groups:
        return None
    parts.append(expr[start:])
    return parts


def required_event_gate(expr: str) -> bool:
    """Require a positive event equality in an unavoidable conjunction.

    `${{ }}` may wrap the whole value and nothing else. With any text around it, a trailing
    newline of a block scalar included, GitHub reads the value as a string, which is always true,
    so such a value gates nothing and is refused here whatever it says inside.
    """
    if "${{" in expr or "}}" in expr:
        if not (expr.startswith("${{") and expr.endswith("}}") and expr.count("${{") == 1 and expr.count("}}") == 1):
            return False
        expr = expr[3:-2]
    return event_gate_expression(expr.strip())


def event_gate_expression(expr: str) -> bool:
    """[required_event_gate] for an expression with no `${{ }}` around it."""
    alternatives = split_boolean(expr, "||")
    if alternatives is None or len(alternatives) != 1:
        return False
    terms = split_boolean(expr, "&&")
    if terms is None:
        return False
    if len(terms) > 1:
        return all(term.strip() for term in terms) and any(event_gate_expression(term.strip()) for term in terms)
    if expr.startswith("(") and expr.endswith(")"):
        # Only remove a pair that encloses the whole expression.
        inner = expr[1:-1]
        if split_boolean(inner, "&&") is not None:
            return event_gate_expression(inner.strip())
    return ALLOWLIST_GATE.fullmatch(expr) is not None


def steps_of(doc):
    """Yield `(job_name, index, step)` for every step in the document."""
    for job_name, job in (doc.get("jobs") or {}).items():
        for i, step in enumerate(job.get("steps") or []):
            yield job_name, i, step


def missing_steps(doc, names):
    """The names in `names` that no step of `doc` carries."""
    present = {step.get("name") for _, _, step in steps_of(doc)}
    return [name for name in names if name not in present]


def conditioned_steps(name, doc, wanted):
    """Complaints for the steps in `wanted`, and the jobs running them, that may not run.

    `name` is the workflow's file name, the key into ALLOWED_CONDITIONS. A job that calls a
    local workflow holding required steps runs them too: skipped, it skips them and every
    job that needs it. So does a job that any of these needs, directly or through another
    job: skipped, it skips them.
    """
    allowed = ALLOWED_CONDITIONS.get(name, {})
    jobs = doc.get("jobs") or {}
    holders, queue, seen = [], [], set()
    for job_name, job in jobs.items():
        steps = [s for s in job.get("steps") or [] if s.get("name") in wanted]
        uses = str(job.get("uses", ""))
        if steps or (uses.startswith("./") and uses.rsplit("/", 1)[-1] in REQUIRED_STEPS):
            queue.append((job_name, f"job {job_name}"))
        holders += [(s["name"], f"step {s['name']!r}", s) for s in steps]
    # Every job that runs a required check is queued before any job it needs, so a job
    # that is both is named for the check it runs.
    while queue:
        job_name, label = queue.pop(0)
        if job_name in seen or job_name not in jobs:
            continue
        seen.add(job_name)
        holders.append((job_name, label, jobs[job_name]))
        needs = jobs[job_name].get("needs") or []
        queue += [(need, f"job {need}, which job {job_name} needs,")
                  for need in ([needs] if isinstance(needs, str) else needs)]
    bad = []
    for key, label, holder in holders:
        if "if" in holder and str(holder["if"]) != allowed.get(key):
            bad.append(f"{name}: {label} carries `if: {holder['if']!r}`, which ALLOWED_CONDITIONS "
                       f"does not list, so a required check may never run. If the condition is "
                       f"meant, list it there exactly as written")
        if holder.get("continue-on-error", False) is not False:
            bad.append(f"{name}: {label} sets continue-on-error, so a required check could fail "
                       f"or be skipped without failing the run")
    return bad


# The check that a device has run what is about to ship comes right after the checkout, ahead of the tag check and of
# everything that takes time, so that a tag and a dry run both go red for it before anything is built.
FIRST_GATE = "Check device runs at minSdk and targetSdk certify this tree"
FIRST_GATE_RUNS = {
    "tested-release": "python3 scripts/check-device-run-record.py --tag",
    "build-release": "python3 scripts/check-device-run-record.py",
}


def first_gate_problems(doc):
    """Complaints when FIRST_GATE is not the step after checkout in the two jobs of release.yml that start a release."""
    bad = []
    for job, expected in FIRST_GATE_RUNS.items():
        steps = ((doc.get("jobs") or {}).get(job) or {}).get("steps") or []
        if len(steps) > 1 and str(steps[0].get("uses", "")).startswith("actions/checkout@") \
                and steps[1].get("name") == FIRST_GATE:
            if steps[1] != {"name": FIRST_GATE, "run": expected}:
                bad.append(f"release.yml: job {job} must run {expected} unconditionally after checkout")
        else:
            bad.append(f"release.yml: {FIRST_GATE!r} is not the step right after checkout in job {job}, so something "
                       f"that takes time or touches a secret can run before a tag with no device run behind it is "
                       f"refused")
    return bad


def verification_problems(name, doc):
    """Steps whose name alone cannot tell whether they still check or retain the right files."""
    job = {"build.yml": "test", "lint.yml": "lint", "release.yml": "build-release"}.get(name)
    if not job:
        return []
    steps = doc.get("jobs", {}).get(job, {}).get("steps", [])
    names = [step.get("name") for step in steps]
    where = f"{name}: job {job}"
    if name in ("build.yml", "release.yml"):
        order = ["Run unit tests", "Check unit test skips"]
        skips = "python3 scripts/check-unit-test-skips.py android/app/build/test-results/testDebugUnitTest"
        if name == "build.yml":
            order.append(TEST_REPORTS)
            skips += " --allow-pack-skips"
        if [label for label in names if label in order] != order:
            return [f"{where} must run these steps once in order: {', '.join(order)}"]
        unit = steps[names.index("Run unit tests")]
        if unit.get("working-directory") != "android" or unit.get("run") != "./gradlew testDebugUnitTest --rerun":
            return [f"{where} must rerun testDebugUnitTest against the current assets"]
        if steps[names.index("Check unit test skips")].get("run") != skips:
            return [f"{where} must run {skips}"]
    if name == "build.yml":
        upload = steps[names.index(TEST_REPORTS)]
        inputs = upload.get("with") or {}
        paths = {line.strip().rstrip("/") for line in str(inputs.get("path", "")).splitlines()}
        if (not str(upload.get("uses", "")).startswith("actions/upload-artifact@")
                or upload.get("if") != ALLOWED_CONDITIONS[name][TEST_REPORTS]
                or inputs.get("name") != "unit-test-results"
                or paths != {"android/app/build/test-results/testDebugUnitTest",
                             "android/app/build/reports/tests/testDebugUnitTest"}):
            return [f"{where} must upload unit-test-results with both XML and HTML even on failure"]
        return []

    command = "python3 scripts/check-permission-claims.py"
    if names.count(SOURCE_PERMISSIONS) != 1 or steps[names.index(SOURCE_PERMISSIONS)].get("run") != command:
        return [f"{where} must run {command} on the source manifest"]
    if name == "release.yml":
        if names.count(SHIPPED_PERMISSIONS) != 1:
            return [f"{where} must check the shipped permissions once"]
        check = names.index(SHIPPED_PERMISSIONS)
        if (steps[check].get("run") != command + " --require-merged"
                or not any(step.get("run") == "./gradlew bundleRelease" for step in steps[:check])):
            return [f"{where} must check permissions with --require-merged after bundleRelease"]
    return []


def unbounded_refreshes(name, doc):
    """Complaints for each step refreshing the apt index with nothing to bound it.

    Both bounds, because each covers what the other cannot: `timeout` on the command
    lets a retry follow a stalled attempt, and `timeout-minutes` on the step stops a
    stall anywhere in it from spending the job's whole budget.
    """
    bad = []
    for job, i, step in steps_of(doc):
        # Quoted text is a message about the refresh, not a refresh.
        lines = [line for line in (re.sub(r"\"[^\"]*\"|'[^']*'", "", raw)
                                   for raw in str(step.get("run", "")).splitlines())
                 if "apt-get update" in line]
        if not lines:
            continue
        if "timeout-minutes" not in step or not all(BOUNDED_REFRESH.search(line) for line in lines):
            bad.append(f"{name}: job {job}, step {i} ({step.get('name')!r}) runs apt-get update "
                       f"without both `timeout <seconds>` on the command and `timeout-minutes` on "
                       f"the step, so a stalled mirror can hold it until the job's budget is gone")
    return bad


def without_step(doc, name):
    """A copy of `doc` with every step called `name` deleted, as an edit that drops a gate would."""
    cut = copy.deepcopy(doc)
    for job in (cut.get("jobs") or {}).values():
        if "steps" in job:
            job["steps"] = [s for s in job["steps"] if s.get("name") != name]
    return cut


def publish_builds_fresh(docs):
    """Complaints when a publish could be served from the tarball cache.

    Two halves, neither enough alone: build-vscode-oss.yml has to ask for a fresh
    build, and the shared build has to skip its cache when asked. `docs` maps
    workflow file names to parsed documents.
    """
    bad = []
    steps = steps_of(docs.get("codeoss-build.yml") or {})
    cache = next((step for _, _, step in steps if step.get("id") == "cache"), {})
    if not FRESH_SKIP.fullmatch(str(cache.get("if", ""))):
        bad.append("codeoss-build.yml: the step with id `cache` does not carry exactly "
                   "`if: ${{ !inputs.fresh }}`, so a fresh build could still restore a cached tarball")
    jobs = (docs.get("build-vscode-oss.yml") or {}).get("jobs") or {}
    if ((jobs.get("build") or {}).get("with") or {}).get("fresh") is not True:
        bad.append("build-vscode-oss.yml: job build does not pass `fresh: true`, so a publish "
                   "could republish a cached tarball under notes that name this run")
    return bad


def valid_job_reference(ref):
    """Local workflows use the caller's revision; external workflows need a SHA."""
    if ref.startswith("./"):
        return bool(LOCAL_WORKFLOW.fullmatch(ref))
    return bool(PINNED.search(ref))


def triggers_of(doc):
    """The trigger names a workflow declares.

    `on` is the one key that cannot be read by its name here. YAML 1.1 resolves
    a bare `on` to the boolean True, which is what `yaml.safe_load` returns and
    what GitHub's own schema tolerates, so `doc.get("on")` finds nothing on
    every workflow in this tree. Both spellings are read rather than one, since
    a quoted `"on":` in a future file would come back under the string.
    """
    raw = doc.get("on", doc.get(True))
    if isinstance(raw, dict):
        return set(raw)
    if isinstance(raw, list):
        return set(raw)
    return {str(raw)} if raw else set()


def writes_contents(doc, job) -> bool:
    """Whether this job's GITHUB_TOKEN can write to the repository.

    Job-level `permissions` replaces the workflow-level block outright rather
    than merging with it, so the job's own is read first and the workflow's only
    when the job declares none.

    Neither declaring one is reported as write-capable, and that is the useful
    reading rather than the strict one: with no block anywhere the scope is
    whatever the repository's default workflow permissions happen to be, which
    is a setting outside the file and outside review. Every workflow here
    declares one, so this costs nothing today and starts acting the moment one
    stops.

    `contents` specifically. A job holding `pages: write` and nothing else can
    deploy a site and cannot touch a release, and pages.yml deploys the docs
    from a hand-started run on purpose.
    """
    perms = job.get("permissions", doc.get("permissions"))
    if perms is None:
        return True
    if isinstance(perms, str):          # `permissions: write-all` / `read-all`
        return perms != "read-all"
    return perms.get("contents") == "write"


def ungated_writers(path, doc):
    """`(complaints, write-capable jobs examined)` for one workflow.

    Jobs in `doc` that could write to the repository from a manual run.

    Only asked of a workflow that takes `workflow_dispatch` together with some
    other trigger. With that as its only trigger, writing is what the workflow
    is for: `build-vscode-oss.yml` is manual and publishing the server tarball
    is the whole of its job.

    The question is asked of the token scope rather than of the steps, and that
    is deliberate. A rule that recognised publishing by naming the action, or by
    grepping for `gh release`, goes quiet the day the mechanism is written a
    different way, and quiet is indistinguishable from clean. Nothing can create
    a release or attach an asset without `contents: write`, so the capability is
    the thing to look at.

    It does not cover a step reaching for a personal access token out of a
    secret, which needs no declared permission at all. Nothing here does that,
    and no structural check of this shape could see it.
    """
    triggers = triggers_of(doc)
    if "workflow_dispatch" not in triggers or len(triggers) < 2:
        return [], 0

    others = sorted(triggers - {"workflow_dispatch"})
    bad, writers = [], 0
    for job_name, job in (doc.get("jobs") or {}).items():
        if not writes_contents(doc, job):
            continue
        writers += 1
        gate = str(job.get("if") or "")
        # The event has to be named by equality, workflow_dispatch must not
        # appear at all, and no `||` may stand beside the test -- an allowlist
        # (`== 'push'`), never a denylist (`!= 'workflow_dispatch'`, or
        # `!= 'schedule'`, which names the event and holds nothing back). Both
        # read as correct today and they part company the moment a third
        # trigger is added above: the allowlist keeps refusing everything it
        # does not name, while the denylist admits the new one silently, which
        # is the shape of edit this rule exists for. It was a substring test
        # for `github.event_name`, which `!= 'schedule'` and `== 'push' || true`
        # both satisfy while admitting a dispatched run.
        if "workflow_dispatch" in gate or not required_event_gate(gate):
            bad.append(
                f"{path.name}: job {job_name} can write to this repository "
                f"(contents: write), and the workflow can be started by hand "
                f"({', '.join(others)} and workflow_dispatch). Its job-level "
                f"`if:` is {gate!r}, which does not hold a dispatched run back. "
                f"Gate it on `github.event_name == '<event>'` with no `||` "
                f"beside it, or drop the write scope; a github.ref test cannot "
                f"stand in, because a dispatch can be aimed at a tag ref"
            )
    return bad, writers


# A deploy shows the newest commit and nothing else: an older run finishing after a newer one
# would put the older site back, so superseding is what pages.yml wants.
SUPERSEDING_WORKFLOWS = {"pages.yml"}
# The three names a concurrency block may read, which is all the blocks here use.
CONTEXT_NAMES = ("github.event_name", "github.ref", "github.sha")
STRING_LITERAL = re.compile(r"'((?:[^']|'')*)'")


def truthy(value) -> bool:
    """GitHub's truthiness: false, 0, null and the empty string are the falsy values."""
    return value not in (False, None, "", 0)


def expression_value(expr: str, context: dict):
    """The value of a GitHub Actions expression over github.event_name, github.ref and github.sha.

    String literals, those names, `==`, `!=`, `&&`, `||` and groups, which is what a concurrency
    block here needs. `&&` and `||` return an operand, as in Actions: `a && b || c` is b when a and
    b are truthy and c otherwise. Anything else raises ValueError, so a block this cannot read is
    refused and never passed.
    """
    expr = expr.strip()
    for operator in ("||", "&&"):
        parts = split_boolean(expr, operator)
        if parts is None:
            raise ValueError(expr)
        if len(parts) > 1:
            # `||` stops at the first truthy operand, `&&` at the first falsy one.
            for part in parts[:-1]:
                value = expression_value(part, context)
                if truthy(value) == (operator == "||"):
                    return value
            return expression_value(parts[-1], context)
    for operator in ("==", "!="):
        parts = split_boolean(expr, operator)
        if parts is None or len(parts) > 2:
            raise ValueError(expr)
        if len(parts) == 2:
            same = (str(expression_value(parts[0], context)).lower()
                    == str(expression_value(parts[1], context)).lower())
            return same == (operator == "==")
    if expr.startswith("(") and expr.endswith(")") and split_boolean(expr[1:-1], "&&") is not None:
        return expression_value(expr[1:-1], context)
    if STRING_LITERAL.fullmatch(expr):
        return expr[1:-1].replace("''", "'")
    if expr in CONTEXT_NAMES:
        return context[expr]
    if expr in ("true", "false", "null"):
        return {"true": True, "false": False, "null": None}[expr]
    raise ValueError(expr)


def expanded(text, context: dict):
    """A workflow value with each `${{ }}` replaced by what GitHub would put there."""
    if not isinstance(text, str):
        return text

    def one(match):
        value = expression_value(match.group(1), context)
        if isinstance(value, bool):
            return "true" if value else "false"
        return "" if value is None else str(value)
    return re.sub(r"\$\{\{(.*?)\}\}", one, text)


def keystore_cleanup_problems(doc):
    """Verify the decoded signing keystore is always removed after signing steps."""
    bad = []
    decode_job = None
    decode_index = None
    cleanup_index = None
    cleanup_step = None
    last_signing_index = -1
    for job_name, i, step in steps_of(doc):
        name = step.get("name")
        if name == "Decode keystore":
            decode_job = job_name
            decode_index = i
        elif name == "Remove the decoded keystore" and job_name == decode_job:
            cleanup_index = i
            cleanup_step = step
        if job_name == decode_job and name in ("Build signed APK", "Build signed AAB"):
            last_signing_index = max(last_signing_index, i)
    if decode_job is None or decode_index is None:
        return bad
    if cleanup_step is None or cleanup_index is None:
        bad.append(f"release.yml: job {decode_job} decodes the signing keystore without a matching 'Remove the decoded keystore' cleanup step")
        return bad
    if cleanup_index <= decode_index or cleanup_index <= last_signing_index:
        bad.append(f"release.yml: job {decode_job}, step {cleanup_index} ('Remove the decoded keystore') must run after keystore decoding and all signed build steps")
    cond = str(cleanup_step.get("if", "")).strip()
    if cond != "always()":
        bad.append(f"release.yml: job {decode_job}, step {cleanup_index} ('Remove the decoded keystore') carries if: {cond!r} instead of 'always()', so a failed build would leave the keystore on disk")
    run = str(cleanup_step.get("run", ""))
    if not re.search(r"\brm\s+-[a-zA-Z]*f[a-zA-Z]*\s+android/keystore\.jks\b", run):
        bad.append(f"release.yml: job {decode_job}, step {cleanup_index} ('Remove the decoded keystore') does not remove android/keystore.jks")
    return bad


def play_publish_gate_problems(doc):
    """Verify release.yml's play-release job cannot run on workflow_dispatch dry runs."""
    bad = []
    job = (doc.get("jobs") or {}).get("play-release")
    if not isinstance(job, dict):
        return bad
    gate = str(job.get("if") or "")
    expected = ALLOWED_CONDITIONS["release.yml"]["play-release"]
    if "workflow_dispatch" in gate or not required_event_gate(gate) or gate != expected:
        bad.append(
            f"release.yml: job play-release carries if: {gate!r} instead of {expected!r}, "
            "so a dispatched dry run could upload to Google Play"
        )
    if job.get("environment") != "release":
        bad.append("release.yml: job play-release must run in environment: release")
    perms = job.get("permissions")
    if not isinstance(perms, dict) or perms.get("id-token") != "write" or perms.get("contents") == "write":
        bad.append(
            "release.yml: job play-release must declare permissions with id-token: write and without contents: write"
        )
    needs = job.get("needs") or []
    needs_set = {needs} if isinstance(needs, str) else set(needs)
    if not {"tested-release", "github-release"} <= needs_set:
        bad.append("release.yml: job play-release must need both tested-release and github-release")
    return bad


def pushes_to_branches(doc) -> bool:
    """Whether the workflow runs for a push to a branch, not only for a pushed tag."""
    raw = doc.get("on", doc.get(True))
    if isinstance(raw, str):  # `on: push`, every branch
        return raw == "push"
    if not isinstance(raw, (dict, list)) or "push" not in raw:
        return False
    config = raw["push"] if isinstance(raw, dict) else None
    if not isinstance(config, dict):
        return True
    if "branches" in config or "branches-ignore" in config:
        return True
    return "tags" not in config and "tags-ignore" not in config


def concurrency_problems(name, doc):
    """Complaints about the concurrency blocks of one workflow.

    The workflow-level block is evaluated for synthetic runs (see the end of this file's header):
    a commit pushed to a branch must have a group of its own and never be cancelled, a pull
    request must supersede its own earlier run, and nothing started by a schedule or by hand
    cancels anything. A job-level block must not cancel either: its group is built from job
    outputs this cannot evaluate, so it has to say `cancel-in-progress: false` outright.
    """
    if name in SUPERSEDING_WORKFLOWS:
        return []
    bad = []
    for job_name, job in (doc.get("jobs") or {}).items():
        block = job.get("concurrency")
        if isinstance(block, dict) and str(block.get("cancel-in-progress", False)).strip().lower() != "false":
            bad.append(f"{name}: job {job_name} sets `cancel-in-progress` to something other than false, which "
                       f"can cancel the run of an earlier commit that is still in that job")
    block = doc.get("concurrency")
    if block is None:
        return bad
    if isinstance(block, str):
        block = {"group": block}
    triggers = triggers_of(doc)

    def run(event, ref, sha):
        context = {"github.event_name": event, "github.ref": ref, "github.sha": sha}
        try:
            cancels = expanded(block.get("cancel-in-progress", False), context)
            return str(expanded(block.get("group", ""), context)), \
                cancels is True or str(cancels).strip().lower() == "true"
        except (ValueError, KeyError) as error:
            raise ValueError(f"{name}: cannot evaluate the concurrency block ({error}); write the group "
                             f"and cancel-in-progress with github.event_name, github.ref and github.sha "
                             f"only, so that this check can tell what they do") from None

    try:
        for event in sorted(triggers & {"push", "schedule", "workflow_dispatch"}):
            if run(event, "refs/heads/main", "a" * 40)[1]:
                bad.append(f"{name}: a {event} run cancels in progress, so a newer run takes the verdict of "
                           f"the one before it. Only a pull_request run may")
        if pushes_to_branches(doc):
            first, second = run("push", "refs/heads/main", "a" * 40)[0], run("push", "refs/heads/main", "b" * 40)[0]
            if first == second:
                bad.append(f"{name}: two pushes to one branch share the group {first!r}. With cancelling the "
                           f"newer one cancels the older, without it GitHub keeps one pending run per group "
                           f"and a third push drops one: either way a commit is left with a cancelled run. "
                           f"Put github.sha in the group for a push")
        if "pull_request" in triggers:
            first, cancels = run("pull_request", "refs/pull/7/merge", "a" * 40)
            second = run("pull_request", "refs/pull/7/merge", "b" * 40)[0]
            if first != second or not cancels:
                bad.append(f"{name}: a pull request must share one group between its runs and cancel in "
                           f"progress, so that a new push supersedes the run it replaces (group {first!r} "
                           f"then {second!r}, cancels: {cancels})")
    except ValueError as error:
        bad.append(str(error))
    return bad


def self_test() -> int:
    """Hand the fourth rule the gates it exists to refuse, and two it must admit.

    release.yml's gate is correct, so the refusal has no workflow in the tree
    to fire on, and a rule that has stopped firing prints what a clean tree
    prints. Each refused shape here was one the rule once admitted.
    """
    for ref, wanted in (
        ("./.github/workflows/codeoss-build.yml", True),
        ("./.github/workflows/codeoss-build.yaml", True),
        ("owner/repo/.github/workflows/build.yml@" + "a" * 40, True),
        ("owner/repo/.github/workflows/build.yml@main", False),
        ("./.github/workflows/nested/build.yml", False),
        ("./.github/workflows/../build.yml", False),
    ):
        if valid_job_reference(ref) != wanted:
            print(f"  FAIL   self-test: reusable workflow reference {ref!r}")
            return 1
    print("  ok     self-test: reusable workflows require a local path or full SHA")

    def workflow(gate):
        return {"on": {"push": {"tags": ["v*"]}, "workflow_dispatch": None},
                "permissions": {"contents": "write"},
                "jobs": {"publish": {"if": gate, "steps": []}}}

    refused = (
        "",
        "startsWith(github.ref, 'refs/tags/v')",
        "github.event_name != 'workflow_dispatch'",
        "github.event_name != 'schedule' && startsWith(github.ref, 'refs/tags/v')",
        "github.event_name == 'push' || true",
        "github.event_name == 'push' || github.event_name != 'schedule'",
        "(github.event_name == 'push' || true)",
        "((github.event_name == 'push' || true)) && success()",
        "!(github.event_name == 'push') && success()",
        "contains('github.event_name == ''push''', 'push')",
        "fromJSON('[true]')[true && github.event_name == 'push' && true]",
        "github.event_name == 'push' && success())",
        "${{ github.event_name == 'push' }} && startsWith(github.ref, 'refs/tags/v')",
        "startsWith(github.ref, 'refs/tags/v') && ${{ github.event_name == 'push' }}",
        "${{ github.event_name == 'push' && startsWith(github.ref, 'refs/tags/v') }}\n",
        "${{ github.event_name == 'push' }} ${{ success() }}",
    )
    admitted = (
        "github.event_name == 'push' && startsWith(github.ref, 'refs/tags/v')",
        "github.event_name == 'push' && (startsWith(github.ref, 'refs/tags/v') "
        "|| startsWith(github.ref, 'refs/tags/server-'))",
        "(github.event_name == 'push') && (success() || failure())",
        "((github.event_name == 'push') && success())",
        "${{ (github.event_name == 'push') && (success() || failure()) }}",
        "github.event_name == 'push' && contains('a)b', ')')",
    )
    for gate in refused:
        bad, _ = ungated_writers(pathlib.Path("self-test.yml"), workflow(gate))
        if not bad:
            print(f"  FAIL   self-test: {gate!r} was admitted as a dispatch gate")
            return 1
    for gate in admitted:
        bad, _ = ungated_writers(pathlib.Path("self-test.yml"), workflow(gate))
        if bad:
            print(f"  FAIL   self-test: {gate!r} was refused: {bad[0]}")
            return 1
    print(f"  ok     self-test: {len(refused)} denylist gates refused, "
          f"{len(admitted)} allowlist gates admitted")

    # The real workflows, with one step deleted at a time. Everything that is left
    # still loads, so only the table can notice, and a name that no longer matches
    # anything would be a row that never fires.
    docs = {name: yaml.safe_load((WORKFLOWS / name).read_text())
            for name in {*REQUIRED_STEPS, "codeoss-build.yml", "build-vscode-oss.yml"}}
    cut = 0
    for name, wanted in REQUIRED_STEPS.items():
        if missing_steps(docs[name], wanted):
            print(f"  FAIL   self-test: {name} lacks steps REQUIRED_STEPS lists")
            return 1
        for step in wanted:
            if missing_steps(without_step(docs[name], step), wanted) != [step]:
                print(f"  FAIL   self-test: deleting {step!r} from {name} was not noticed")
                return 1
            cut += 1
    print(f"  ok     self-test: deleting any of {cut} required steps is refused")

    # Still there, and kept from running or from failing the run.
    def step_named(doc, wanted):
        return next(step for _, _, step in steps_of(doc) if step.get("name") == wanted)

    for name, wanted in REQUIRED_STEPS.items():
        if conditioned_steps(name, docs[name], wanted):
            print(f"  FAIL   self-test: the conditions in {name} were refused as they stand")
            return 1

    def with_gate(holder, needs, gates):
        """`holder` comes to need `needs`; `gates` maps each added job id to its own keys."""
        def edit(doc):
            doc["jobs"].update({job: {"runs-on": "ubuntu-latest", "steps": [{"run": "true"}], **keys}
                                for job, keys in gates.items()})
            doc["jobs"][holder]["needs"] = needs
        return edit

    tag_check = "Check the tag matches the app version"
    skipped = (
        ("a step under `if: ${{ false }}`", "build.yml",
         lambda doc: step_named(doc, "Run unit tests").update({"if": "${{ false }}"})),
        ("a step under an event the workflow never sees", "build.yml",
         lambda doc: step_named(doc, "Run unit tests").update({"if": "github.event_name == 'schedule'"})),
        ("a lint step under `if: ${{ false }}`", "lint.yml",
         lambda doc: step_named(doc, "Check the bundled JavaScript runtime").update({"if": "${{ false }}"})),
        ("the lint job under `if: ${{ false }}`", "lint.yml",
         lambda doc: doc["jobs"]["lint"].update({"if": "${{ false }}"})),
        ("a step that may fail", "codeoss-build.yml",
         lambda doc: step_named(doc, "Verify the server tarball").update({"continue-on-error": True})),
        ("a job under `if: ${{ false }}`", "build.yml",
         lambda doc: doc["jobs"]["test"].update({"if": "${{ false }}"})),
        ("a call of a workflow holding one under `if: ${{ false }}`", "build.yml",
         lambda doc: doc["jobs"]["codeoss"].update({"if": "${{ false }}"})),
        ("a job that may fail", "release.yml",
         lambda doc: doc["jobs"]["build-release"].update({"continue-on-error": True})),
        ("a listed condition loosened", "release.yml",
         lambda doc: step_named(doc, tag_check).update({"if": "github.event_name == 'push' || true"})),
        ("a listed condition on another step", "release.yml",
         lambda doc: step_named(doc, "Verify assets").update({"if": "github.event_name == 'push'"})),
        ("a job a required job needs, under `if: ${{ false }}`", "build.yml",
         with_gate("test", ["codeoss", "gate"], {"gate": {"if": "${{ false }}"}})),
        ("a job needed through another, under an event the workflow never sees", "release.yml",
         with_gate("build-release", "gate",
                   {"gate": {"needs": "gate2"}, "gate2": {"if": "github.event_name == 'schedule'"}})),
        ("a needed job that may fail", "build-vscode-oss.yml",
         with_gate("publish", ["build", "gate"], {"gate": {"continue-on-error": True}})),
    )
    for label, name, edit in skipped:
        edited = copy.deepcopy(docs[name])
        edit(edited)
        if not conditioned_steps(name, edited, REQUIRED_STEPS[name]):
            print(f"  FAIL   self-test: {label} was admitted for a required check")
            return 1
    print(f"  ok     self-test: {len(skipped)} ways to keep a required step from running or "
          f"failing are refused, the listed conditions admitted")

    def cache_condition(value):
        def edit(doc):
            for _, _, step in steps_of(doc):
                if step.get("id") == "cache":
                    step.pop("if", None)
                    if value is not None:
                        step["if"] = value
        return edit

    if publish_builds_fresh(docs):
        print("  FAIL   self-test: the publish workflows were refused as they stand")
        return 1
    fresh_cases = (
        ("a call without fresh", "build-vscode-oss.yml",
         lambda doc: doc["jobs"]["build"]["with"].pop("fresh")),
        ("fresh: false", "build-vscode-oss.yml",
         lambda doc: doc["jobs"]["build"]["with"].update(fresh=False)),
        ("a cache step that ignores it", "codeoss-build.yml", cache_condition(None)),
        ("a cache step read only when fresh", "codeoss-build.yml", cache_condition("${{ inputs.fresh }}")),
        ("a cache step always read", "codeoss-build.yml", cache_condition("${{ !inputs.fresh || true }}")),
        ("a cache condition with text after it", "codeoss-build.yml",
         cache_condition("${{ !inputs.fresh }} && true")),
    )
    for label, name, edit in fresh_cases:
        edited = copy.deepcopy(docs)
        edit(edited[name])
        if not publish_builds_fresh(edited):
            print(f"  FAIL   self-test: {label} was admitted as a publish that builds fresh")
            return 1
    for spelling in ("${{!inputs.fresh}}", "${{  ! inputs.fresh  }}"):
        edited = copy.deepcopy(docs)
        cache_condition(spelling)(edited["codeoss-build.yml"])
        if publish_builds_fresh(edited):
            print(f"  FAIL   self-test: the cache condition {spelling!r} was refused")
            return 1
    print(f"  ok     self-test: a publish that could read the cache is refused {len(fresh_cases)} ways")

    # The first gate of release.yml: where it stands now, then moved down one step and taken out.
    if first_gate_problems(docs["release.yml"]):
        print("  FAIL   self-test: release.yml's first gate was refused where it stands")
        return 1
    if len(first_gate_problems(without_step(docs["release.yml"], FIRST_GATE))) != len(FIRST_GATE_RUNS):
        print("  FAIL   self-test: a release job without the device run check was admitted")
        return 1
    for job, other in zip(FIRST_GATE_RUNS, reversed(FIRST_GATE_RUNS.values())):
        moved = copy.deepcopy(docs["release.yml"])
        steps = moved["jobs"][job]["steps"]
        steps[1], steps[2] = steps[2], steps[1]
        if not first_gate_problems(moved):
            print(f"  FAIL   self-test: a device run check that is not the step after checkout was admitted in {job}")
            return 1
        for changes in ({"run": "true"}, {"run": "python3 scripts/check-device-run-record.py --self-test"},
                        {"run": other}, {"if": "false"}, {"continue-on-error": True}):
            edited = copy.deepcopy(docs["release.yml"])
            edited["jobs"][job]["steps"][1].update(changes)
            if not first_gate_problems(edited):
                print(f"  FAIL   self-test: {job} could skip the device check with {changes!r}")
                return 1
    print("  ok     self-test: a moved, missing or disabled device check is refused")

    refreshing = sorted(name for name, doc in docs.items() if any(
        "apt-get update" in str(step.get("run", "")) for _, _, step in steps_of(doc)))
    if not refreshing or any(unbounded_refreshes(name, docs[name]) for name in refreshing):
        print("  FAIL   self-test: the bounded apt refreshes were refused as they stand, or none was found")
        return 1
    for name in refreshing:
        for label, edit in (("its step budget", lambda step: step.pop("timeout-minutes")),
                            ("its command timeout", lambda step: step.update(
                                run=re.sub(r"timeout\s+\d+\s+", "", step["run"])))):
            edited = copy.deepcopy(docs[name])
            edit(next(step for _, _, step in steps_of(edited) if "apt-get update" in str(step.get("run", ""))))
            if not unbounded_refreshes(name, edited):
                print(f"  FAIL   self-test: an apt refresh in {name} without {label} was admitted")
                return 1
    print(f"  ok     self-test: an apt refresh without either bound is refused in {', '.join(refreshing)}")

    # The concurrency rule: the workflows as they stand, the evaluator on its own, then each way of
    # leaving a commit on main with a cancelled run, which no real workflow does any more.
    every = {path.name: yaml.safe_load(path.read_text()) for path in sorted(WORKFLOWS.iterdir())
             if path.suffix in (".yml", ".yaml") and path.is_file()}
    standing = [problem for name, doc in every.items() for problem in concurrency_problems(name, doc)]
    if standing:
        print(f"  FAIL   self-test: the concurrency blocks were refused as they stand: {standing[0]}")
        return 1
    judged = [name for name, doc in every.items() if name not in SUPERSEDING_WORKFLOWS
              and doc.get("concurrency") is not None and pushes_to_branches(doc)]
    if not {"build.yml", "lint.yml", "r8.yml"} <= set(judged):
        print(f"  FAIL   self-test: only {judged} were judged as workflows that run for a push to a branch")
        return 1

    push = {"github.event_name": "push", "github.ref": "refs/heads/main", "github.sha": "c0ffee"}
    pull = {"github.event_name": "pull_request", "github.ref": "refs/pull/7/merge", "github.sha": "c0ffee"}
    for text, context, wanted in (
        ("build-${{ github.event_name == 'pull_request' && github.ref || github.sha }}", push, "build-c0ffee"),
        ("build-${{ github.event_name == 'pull_request' && github.ref || github.sha }}", pull, "build-refs/pull/7/merge"),
        ("${{ github.event_name == 'pull_request' }}", push, "false"),
        ("${{ github.event_name == 'pull_request' }}", pull, "true"),
        ("${{ github.event_name != 'push' }}", push, "false"),
        ("x-${{ (github.event_name == 'push') && 'it''s' || github.ref }}", push, "x-it's"),
        ("${{ github.event_name == 'push' || github.event_name == 'pull_request' }}", pull, "true"),
        ("no expression", push, "no expression"),
    ):
        if expanded(text, context) != wanted:
            print(f"  FAIL   self-test: {text!r} came out as {expanded(text, context)!r}, not {wanted!r}")
            return 1
    for text in ("${{ contains(github.ref, 'x') }}", "${{ github.event_name == 'a' == 'b' }}",
                 "${{ github.workflow }}", "${{ !true }}", "${{ (github.sha }}"):
        try:
            expanded(text, push)
        except ValueError:
            continue
        print(f"  FAIL   self-test: {text!r} was evaluated, and this reader knows nothing of it")
        return 1

    def concurrency(**changes):
        return lambda doc: doc["concurrency"].update(changes)

    def workflow_doc(triggers, **block):
        return {"on": triggers, "concurrency": block, "jobs": {}}

    superseding = (
        ("build.yml cancelling every push", "build.yml", concurrency(**{"cancel-in-progress": True})),
        ("build.yml grouped by the ref alone", "build.yml", concurrency(group="build-${{ github.ref }}")),
        ("build.yml grouped by the commit alone", "build.yml", concurrency(group="build-${{ github.sha }}")),
        ("build.yml never cancelling a pull request", "build.yml", concurrency(**{"cancel-in-progress": False})),
        ("lint.yml cancelling every push", "lint.yml", concurrency(**{"cancel-in-progress": True})),
        ("lint.yml with a group it cannot read", "lint.yml",
         concurrency(group="lint-${{ contains(github.ref, 'x') && github.ref || github.sha }}")),
        ("r8.yml cancelling a push as well", "r8.yml", concurrency(**{
            "cancel-in-progress": "${{ github.event_name == 'pull_request' || github.event_name == 'push' }}"})),
        ("r8.yml keyed on the ref for a push", "r8.yml",
         concurrency(group="r8-${{ github.event_name }}-${{ github.ref }}")),
        ("r8.yml cancelling the weekly run", "r8.yml", concurrency(**{"cancel-in-progress": True})),
        ("pages.yml, which is exempt only by its name", "x.yml", lambda doc: None),
    )
    for label, name, edit in superseding:
        edited = copy.deepcopy(every["pages.yml" if name == "x.yml" else name])
        edit(edited)
        if not concurrency_problems(name, edited):
            print(f"  FAIL   self-test: {label} was admitted")
            return 1
    if concurrency_problems("pages.yml", every["pages.yml"]):
        print("  FAIL   self-test: pages.yml, which is exempt by name, was refused")
        return 1
    cancelling_job = copy.deepcopy(every["release.yml"])
    cancelling_job["jobs"]["build-release"]["concurrency"] = {"group": "g", "cancel-in-progress": True}
    admitted_by_design = (
        ("a workflow that runs for tags only, serialised", workflow_doc(
            {"push": {"tags": ["v*"]}}, group="release-${{ github.ref }}", **{"cancel-in-progress": False})),
        ("a scheduled workflow that never cancels", workflow_doc(
            {"schedule": [{"cron": "0 4 * * 1"}], "workflow_dispatch": None}, group="drift",
            **{"cancel-in-progress": False})),
        ("a workflow with no concurrency block", {"on": {"push": {"branches": ["main"]}}, "jobs": {}}),
    )
    expression_job = copy.deepcopy(every["release.yml"])
    expression_job["jobs"]["build-release"]["concurrency"] = {
        "group": "g", "cancel-in-progress": "${{ github.event_name == 'push' }}"}
    refused_by_design = (
        ("a hand-started run that cancels", workflow_doc(
            {"workflow_dispatch": None}, group="x", **{"cancel-in-progress": True})),
        ("a job that cancels in progress", cancelling_job),
        ("a job whose cancel-in-progress is an expression this cannot evaluate", expression_job),
        ("`on: push` written as a string, one group for every commit", {
            "on": "push", "concurrency": {"group": "x-${{ github.ref }}", "cancel-in-progress": False}, "jobs": {}}),
        ("`on: [push]` written as a list, one group for every commit", {
            "on": ["push"], "concurrency": {"group": "x-${{ github.ref }}", "cancel-in-progress": False}, "jobs": {}}),
        ("`on: {push: {paths: ['src/**']}}` without tags filter, one group for every commit", {
            "on": {"push": {"paths": ["src/**"]}},
            "concurrency": {"group": "x-${{ github.ref }}", "cancel-in-progress": False}, "jobs": {}}),
    )
    for label, doc in admitted_by_design:
        if concurrency_problems("x.yml", doc):
            print(f"  FAIL   self-test: {label} was refused: {concurrency_problems('x.yml', doc)[0]}")
            return 1
    for label, doc in refused_by_design:
        if not concurrency_problems("x.yml", doc):
            print(f"  FAIL   self-test: {label} was admitted")
            return 1
    if keystore_cleanup_problems(every["release.yml"]):
        print(f"  FAIL   self-test: release.yml keystore cleanup was refused as it stands: {keystore_cleanup_problems(every['release.yml'])[0]}")
        return 1
    bad_no_always = copy.deepcopy(every["release.yml"])
    for step in bad_no_always["jobs"]["build-release"]["steps"]:
        if step.get("name") == "Remove the decoded keystore":
            step.pop("if", None)
    if not keystore_cleanup_problems(bad_no_always):
        print("  FAIL   self-test: keystore cleanup without if: always() was admitted")
        return 1
    bad_wrong_run = copy.deepcopy(every["release.yml"])
    for step in bad_wrong_run["jobs"]["build-release"]["steps"]:
        if step.get("name") == "Remove the decoded keystore":
            step["run"] = "echo noop"
    if not keystore_cleanup_problems(bad_wrong_run):
        print("  FAIL   self-test: keystore cleanup with no-op run command was admitted")
        return 1
    bad_early_cleanup = copy.deepcopy(every["release.yml"])
    rel_steps = bad_early_cleanup["jobs"]["build-release"]["steps"]
    idx_cleanup = next(i for i, s in enumerate(rel_steps) if s.get("name") == "Remove the decoded keystore")
    idx_apk = next(i for i, s in enumerate(rel_steps) if s.get("name") == "Build signed APK")
    rel_steps.insert(idx_apk, rel_steps.pop(idx_cleanup))
    if not keystore_cleanup_problems(bad_early_cleanup):
        print("  FAIL   self-test: keystore cleanup placed before signing was admitted")
        return 1
    if play_publish_gate_problems(every["release.yml"]):
        print(f"  FAIL   self-test: release.yml play-release gate was refused as it stands: {play_publish_gate_problems(every['release.yml'])[0]}")
        return 1
    for label, edit in (
        ("play-release without if", lambda d: d["jobs"]["play-release"].pop("if", None)),
        ("play-release with wrong environment", lambda d: d["jobs"]["play-release"].update(environment="other")),
        ("play-release with contents: write", lambda d: d["jobs"]["play-release"]["permissions"].update(contents="write")),
        ("play-release without github-release dependency", lambda d: d["jobs"]["play-release"].update(needs=["tested-release"])),
    ):
        edited = copy.deepcopy(every["release.yml"])
        edit(edited)
        if not play_publish_gate_problems(edited):
            print(f"  FAIL   self-test: {label} was admitted")
            return 1
    print(f"  ok     self-test: {len(superseding) + len(refused_by_design)} concurrency blocks that would "
          f"leave a commit with a cancelled run are refused, {len(admitted_by_design)} that cannot are admitted")
    print("  ok     self-test: release.yml keystore cleanup requires always(), post-signing order, and rm -f android/keystore.jks")
    print("  ok     self-test: release.yml play-release requires tag-push gate, environment: release, id-token: write, and github-release dependency")
    return 0


def main() -> int:
    failures = []
    checked_files = 0
    checked_steps = 0
    gated_writers = 0
    docs = {}

    paths = sorted(p for p in WORKFLOWS.iterdir()
                   if p.suffix in (".yml", ".yaml") and p.is_file())
    for path in paths:
        checked_files += 1
        doc = docs[path.name] = yaml.safe_load(path.read_text())
        bad, writers = ungated_writers(path, doc)
        failures.extend(bad)
        gated_writers += writers - len(bad)
        for name in missing_steps(doc, REQUIRED_STEPS.get(path.name, ())):
            failures.append(
                f"{path.name}: the step {name!r} is gone. It only checks something, so "
                f"nothing else fails without it. If it was renamed, rename it in "
                f"REQUIRED_STEPS in this script; if it was removed on purpose, remove it there"
            )
        failures.extend(conditioned_steps(path.name, doc, REQUIRED_STEPS.get(path.name, ())))
        if path.name == "release.yml":
            failures.extend(first_gate_problems(doc))
            failures.extend(keystore_cleanup_problems(doc))
            failures.extend(play_publish_gate_problems(doc))
        failures.extend(verification_problems(path.name, doc))
        failures.extend(unbounded_refreshes(path.name, doc))
        failures.extend(concurrency_problems(path.name, doc))
        for job_name, job in (doc.get("jobs") or {}).items():
            if "uses" not in job:
                continue
            ref = str(job["uses"])
            if not valid_job_reference(ref):
                failures.append(
                    f"{path.name}: job {job_name} uses {ref}, which is neither "
                    "a same-revision local workflow nor pinned to a full SHA"
                )
            elif ref.startswith("./") and not (ROOT / ref).is_file():
                failures.append(f"{path.name}: job {job_name} uses missing workflow {ref}")
        for job, i, step in steps_of(doc):
            checked_steps += 1
            where = f"{path.name}: job {job}, step {i}"
            label = step.get("name") or step.get("uses") or step.get("run", "")
            label = str(label).splitlines()[0][:60]

            has = [k for k in ("uses", "run") if k in step]
            if len(has) != 1:
                found = " and ".join(has) if has else "neither"
                failures.append(
                    f"{where} ({label!r}) has {found}; a step needs exactly one "
                    f"of uses or run"
                )
                continue

            if "uses" in step and not PINNED.search(str(step["uses"])):
                failures.append(
                    f"{where} ({label!r}) uses {step['uses']}, which is not "
                    f"pinned to a 40-character commit SHA"
                )

    # A table row for a workflow that is not there fires on nothing, so a renamed
    # file would take its rows with it in silence.
    failures.extend(f"{name} is not under {WORKFLOWS}, but REQUIRED_STEPS lists steps in it"
                    for name in REQUIRED_STEPS if name not in docs)
    failures.extend(publish_builds_fresh(docs))

    # Asserted, not merely printed. Printing the count was the first attempt at
    # this and it does not work: CI reads the exit code, so an empty
    # .github/workflows still went green with "all 0 steps in 0 workflows".
    if not checked_files or not checked_steps:
        print(f"::error::read {checked_files} workflow file(s) and "
              f"{checked_steps} step(s) under {WORKFLOWS}; this checker has "
              f"nothing to check, which is a broken checkout or a moved "
              f"directory rather than a clean tree")
        return 1

    for f in failures:
        print(f"::error::{f}")
    if failures:
        print(f"  FAILED  {len(failures)} problem(s) across {checked_steps} steps")
        return 1

    print(f"  ok     all {checked_steps} steps in {checked_files} workflows "
          f"have exactly one of uses/run")
    print("  ok     every uses reference is pinned to a full SHA or a same-revision local workflow")
    # Zero is a legitimate answer and reads as one: it says no workflow that can
    # be started by hand also holds a write-scoped job, which is the state this
    # rule wants. It is not the empty-glob case the assertion above covers.
    print(f"  ok     {gated_writers} write-scoped job(s) in a workflow that can "
          f"also be started by hand, each gated on github.event_name")
    print(f"  ok     all {sum(map(len, REQUIRED_STEPS.values()))} required steps are in "
          f"{', '.join(REQUIRED_STEPS)}, under no condition ALLOWED_CONDITIONS does not list")
    print("  ok     build-vscode-oss.yml asks for a fresh build and codeoss-build.yml skips its cache for it")
    print("  ok     the device run record is checked by the step right after checkout in release.yml")
    print("  ok     every apt-get update is bounded on the command and on its step")
    print("  ok     no concurrency block cancels the run of a commit on a branch, and a pull request "
          "supersedes its own earlier run")
    return 0


if __name__ == "__main__":
    # Anything but no argument or exactly --self-test is refused: a mistyped flag that
    # fell through to main() skipped the self-test and still exited 0.
    if sys.argv[1:] not in ([], ["--self-test"]):
        print("usage: check-workflow-steps.py [--self-test]", file=sys.stderr)
        sys.exit(2)
    sys.exit(self_test() if sys.argv[1:] else main())
