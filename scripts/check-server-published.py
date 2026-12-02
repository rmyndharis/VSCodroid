#!/usr/bin/env python3
"""A release may ship the published server only if this commit would have built it.

    check-server-published.py

release.yml does not build the Code - OSS server. It downloads the `server-<version>`
release that build-vscode-oss.yml published, and what it checks on the way in compares only
the pin, `patches/` and `branding/product.json` with that tree. A change to
build-vscode-oss.sh or to patch-js-debug-env.py alone passes every one of those checks, and
the tag ships the tree the old script built. A change to a patch is refused, but only at the
tag, after it was pushed.

This asks first: does any file that decides the server tree differ between this commit and the
commit the `server-<version>` tag points at? Each publish moves that tag to the commit it
built (build-vscode-oss.yml, "Point the tag at the commit that was built"), so the tag names
the source of the asset that will be downloaded. release.yml runs this before anything is
built, on a tag and on a dispatched run alike.

The files are the ones codeoss-build.yml hashes into the key of its tarball cache, read from
that file rather than listed here, so the cache and this check cannot disagree about what
decides the tree. An edit to codeoss-build.yml itself is an input change, comments included,
which is the cache's own rule.

It compares the contents of the two commits, not their ancestry: a publish can be dispatched
from a branch that was squash-merged since, so the tag may sit on a commit main never held.
Uncommitted edits are not seen. A clone that fetched the tag before a rebuild holds the old
commit, because `git fetch --tags` refuses to move it, and needs
`git fetch --force origin 'refs/tags/server-*:refs/tags/server-*'`.

The comparison of trees cannot see the asset itself, and the asset is mutable: a publish
replaces it in place, and the digest fetch-vscode-oss.sh gets from the release is the digest
of the bytes the same release serves. So the repository carries its own record of what it
ships, SERVER_SHA256 at the root, one line in sha256sum format that is committed after each
publish. This asks, once the trees agree, whether that line is well formed, names this
VSCODE_VERSION's tarball, and equals the digest of the asset the release carries now (through
`gh`, which has to answer: an unanswered question is a failure, not a pass). fetch-vscode-oss.sh
holds the tarball it fetches to the same line, so what is shipped is what was committed.
"""

import json
import os
import pathlib
import re
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
WORKFLOW = ".github/workflows/codeoss-build.yml"
# The record of the published tarball, and where its release is, as fetch-vscode-oss.sh names them.
PIN = "SERVER_SHA256"
REPO = os.environ.get("REPO", "rmyndharis/VSCodroid")

# What the cache key must still name for this check to mean anything. A parse that came back
# short would wave through every change to the files it missed.
MUST_NAME = ("VSCODE_VERSION", "VSCODE_COMMIT", "patches/**", "branding/**",
             "scripts/build-vscode-oss.sh", "scripts/patch-language-detection.py",
             "scripts/test-language-detection.py", WORKFLOW)

REPUBLISH = ('Dispatch the "Build Code - OSS server" workflow (build-vscode-oss.yml) from '
             "this ref, wait for it to finish, and run this again.")
PIN_REMEDY = (f'The "Build Code - OSS server" workflow prints the line to commit as {PIN} in its job '
              "summary, after comparing the size and digest of the asset with the one it replaced.")


def server_inputs(workflow_text):
    """The patterns codeoss-build.yml hashes into the key of its tarball cache."""
    calls = re.findall(r"hashFiles\(([^)]*)\)", workflow_text)
    if len(calls) != 1:
        raise ValueError(f"{WORKFLOW} has {len(calls)} hashFiles() calls and this reads exactly "
                         "one, the tarball cache key; read the file again before trusting this check")
    inputs = re.findall(r"'([^']+)'", calls[0])
    lost = [name for name in MUST_NAME if name not in inputs]
    if lost:
        raise ValueError(f"the cache key in {WORKFLOW} no longer names {', '.join(lost)}")
    return inputs


def tarball_name(version):
    return f"vscode-reh-web-linux-arm64-{version}.tar.gz"


def committed_digest(version, root=ROOT):
    """`(digest, problem)`: what SERVER_SHA256 pins for this checkout's tarball, or why it pins nothing.

    Also read by check-device-run-record.py, which holds a recorded device run to the same line.
    """
    name = tarball_name(version)
    try:
        lines = (root / PIN).read_text().splitlines()
    except (OSError, UnicodeDecodeError) as error:
        return None, f"{PIN} cannot be read ({error}), so nothing records which server this commit ships"
    if len(lines) != 1 or not re.fullmatch(rf"[0-9a-f]{{64}}  {re.escape(name)}", lines[0]):
        return None, (f"{PIN} must hold exactly one line, `<64 hex digits>  {name}`, the way sha256sum "
                      f"prints it. It holds {lines[:2]!r}")
    return lines[0][:64], None


def published_digest(version):
    """`(digest, problem)`: the sha256 of the asset the server-<version> release carries now, from gh."""
    name = tarball_name(version)
    try:
        asked = subprocess.run(["gh", "release", "view", f"server-{version}", "--repo", REPO, "--json", "assets"],
                               capture_output=True, text=True, timeout=120)
    except (OSError, subprocess.TimeoutExpired) as error:
        return None, f"gh did not answer ({error}), so the asset's digest cannot be read"
    if asked.returncode:
        return None, (f"gh could not say what server-{version} carries, so the asset's digest cannot be "
                      f"read: {asked.stderr.strip()}")
    try:
        assets = json.loads(asked.stdout)["assets"]
    except (ValueError, KeyError, TypeError):
        return None, f"gh answered something that is not a list of assets: {asked.stdout[:200]!r}"
    asset = next((a for a in assets if isinstance(a, dict) and a.get("name") == name), None)
    if asset is None:
        return None, f"the server-{version} release carries no asset named {name}"
    digest = str(asset.get("digest") or "")
    if not re.fullmatch(r"sha256:[0-9a-f]{64}", digest):
        return None, f"the {name} asset names no sha256 digest ({digest!r}), so there is nothing to compare"
    return digest[len("sha256:"):], None


def git(*args):
    return subprocess.run(["git", "-C", str(ROOT), *args], capture_output=True, text=True)


def fail(first, *rest):
    print(f"::error::{first}")
    for line in rest:
        print(f"  {line}")
    return 1


def main() -> int:
    version = (ROOT / "VSCODE_VERSION").read_text().strip()
    if not re.fullmatch(r"[0-9]+(\.[0-9]+)*", version):
        return fail(f"VSCODE_VERSION holds {version!r}, which is not a version number")
    try:
        inputs = server_inputs((ROOT / WORKFLOW).read_text())
    except ValueError as exc:
        return fail(str(exc))
    # `glob` magic so that ** reaches into subdirectories the way hashFiles does.
    specs = [f":(glob){pattern}" for pattern in inputs]
    tag = f"server-{version}"

    found = git("rev-parse", "--verify", "--quiet", f"refs/tags/{tag}^{{commit}}")
    if found.returncode:
        return fail(
            f"This clone has no {tag} tag, so nothing says which sources the server was built from.",
            f"Either it was never published. {REPUBLISH}",
            "Or the checkout did not fetch tags: actions/checkout needs fetch-depth: 0, and a",
            "local clone needs git fetch --force origin 'refs/tags/server-*:refs/tags/server-*'.")
    built = found.stdout.strip()

    tracked = git("ls-files", "--", *specs).stdout.split()
    if not tracked:
        return fail("None of the server build inputs exist in this checkout, so this compared nothing.")
    diff = git("diff", "--name-only", "--no-renames", built, "HEAD", "--", *specs)
    if diff.returncode:
        return fail(f"git could not compare {built[:8]} with HEAD: {diff.stderr.strip()}")
    changed = diff.stdout.split()
    if changed:
        return fail(
            f"{tag} was built from {built[:8]}; {len(changed)} file(s) that decide the "
            "server tree differ in this commit:",
            *(f"  {path}" for path in changed),
            "release.yml would ship the published tree, which was built without these changes.",
            REPUBLISH,
            "A local clone that fetched the tag before it moved holds the old commit and needs",
            "git fetch --force origin 'refs/tags/server-*:refs/tags/server-*' first.")

    print(f"  ok     {tag} was built from {built[:8]}; none of the {len(inputs)} patterns "
          f"that decide the server tree ({len(tracked)} files) differ at HEAD")

    pinned, problem = committed_digest(version)
    if problem:
        return fail(problem, PIN_REMEDY)
    published, problem = published_digest(version)
    if problem:
        return fail(problem, f"Nothing can be shipped that was not compared with {PIN}. {PIN_REMEDY}")
    if published != pinned:
        return fail(
            f"{PIN} pins {pinned[:12]} and the {tag} release carries {published[:12]}.",
            "The server was republished after the pin was committed, or the asset was replaced.",
            PIN_REMEDY,
            "If nobody published it, do not ship it: the asset is not the one this repository recorded.")
    print(f"  ok     {PIN} pins {pinned[:12]}, the digest of the {tarball_name(version)} asset published now")
    return 0


if __name__ == "__main__":
    sys.exit(main())
