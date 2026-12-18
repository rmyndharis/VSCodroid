#!/usr/bin/env python3
"""Compare each recorded Termux licence against the one Termux declares.

    check-termux-licenses.py [--require-answer]

check-library-attribution.py decides whether a shipped binary needs an offer of
source by reading a licence out of a table written by hand. That table says its
source is Termux's `TERMUX_PKG_LICENSE`, and nothing had ever read the field
back, so a mistyped row, a line copied from its neighbour, or a package that
relicensed would agree with itself forever. Two published documents,
docs/LEGAL_NOTICES.md and NOTICE.md, are written from the same table, and the
copyleft rule the gate runs is only as good as the string it is handed.

Where the field actually lives, measured rather than assumed. Three places that
look like they should carry it do not:

  * the signed `Packages` index has no `License` field at all: zero lines across
    the whole index against 2918 `Homepage:` lines, so the absence belongs to
    the field and not to the reader;
  * neither has a .deb's `control` member. bash 5.3.15 declares Package,
    Version, Homepage, Depends and eight more, and no licence;
  * `usr/share/doc/<pkg>/copyright` inside the .deb payload is a symlink naming
    the licence for some packages (bash's points at `../../LICENSES/GPL-3.0.txt`)
    but free text for most and missing for a good many. It is a document, not a
    field, and it cannot be compared against a string.

`packages/<pkg>/build.sh` in termux-packages carries it on one line, and it is
demonstrably the line the table was transcribed from: liblzma's reads
`"LGPL-2.1, GPL-2.0, GPL-3.0"`, byte for byte what LIBRARIES records. So that is
what this reads, over HTTPS, one small file per package, cached for a week
beside the package index, and only from a run that read enough of the map to
compare it. That cache spares a second run on the same machine, nothing more,
and release.yml deliberately leaves it out of the download cache it restores. A
workflow cache is scoped to the ref that saved it, so what one tag writes the
next tag cannot read; and the key that tag restores under is the one build.yml
writes on the default branch, where this never runs, so the file would not be
there to restore. A release therefore reads every package cold. Forty-odd small
requests in one burst is the ordinary shape of a release, and a rate limit
inside it ends the run in a printed skip by default, or in a failure when
`--require-answer` is passed.

A report, not a gate, with one exception.

Termux moves under this project by design, and a repackaging that rewords a
licence field is ordinary upstream activity. A check that failed the build on it
would be switched off within a week; write-build-manifest.py reasons the same
way about its own comparison. So a difference is printed and the run succeeds.

The exception is the one direction with a legal consequence: a component
recorded permissive where Termux declares copyleft ships with no offer of
source, and the attribution gate cannot notice, because it asks the same wrong
table. That fails. It cannot fire on a reword, a version bump, or a second
licence being added to an already copyleft field, because all of those leave the
copyleft verdict alone and land in the reported half. It cannot fire when
upstream could not be read either: a package whose build.sh is not where it
should be is a printed note, and a host that will not serve the file at all, no
network or a rate limit, skips by default (exit 0) and fails when
`--require-answer` is passed (as on release tag pushes).
Failing closed by default on an unsigned HTTPS fetch would turn an outage at
raw.githubusercontent.com into a licence problem outside releases, and that fetch
is advisory when `--require-answer` is omitted precisely because it is unsigned;
on release tag pushes `--require-answer` fails closed so a release is not cut
without comparing upstream licences, while every payload this project ships is
still anchored to Termux's own signature by verify-termux-index.sh.

Which is why the run has to say loudly when it read almost nothing. A skip names
itself, but a report that compared four packages of forty-four reads exactly
like one that compared all forty-four, and the failing branch above cannot fire
for a package nobody read. So a floor under that count fails. It answers a
different question from the paragraph above: upstream answering for hardly any
of the map means these package names have moved, not that the network is down.
A run that trips the floor caches nothing, so the reading that tripped it cannot
outlive it and answer for a week of runs that never asked upstream anything.

Two things this must not do, both of which would damage the gate it checks.

  * It must not rewrite either side into SPDX. LIBRARIES deliberately holds
    spelled-out names beside identifiers, because COPYLEFT matches
    case-insensitive substrings and "Mozilla Public License 2.0" contains no
    "MPL". Canonicalising would delete the reason those terms exist. The
    comparison folds case and punctuation only, so `BSD-3-Clause` and
    `BSD 3-Clause` are one answer while `BSD-4-Clause` and `BSD` stay two.
  * It must not read `custom` as permissive. Three packages declare it, and it
    means Termux has not said, not that it said no. Those are reported as
    unstated and never reach the failing branch.

Which packages are compared comes from committed source, not from a built tree:
each download script's `get_sonames()`, plus the table below for the binaries
that are renamed rather than copied. So this answers for the repository, and
runs on a fresh checkout that has downloaded nothing.
"""

import argparse
from datetime import datetime, timezone
import email.utils
import fnmatch
import importlib.util
import math
import os
import pathlib
import re
import sys
import time
import urllib.error
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parent.parent
SCRIPTS = ROOT / "scripts"
GATE = SCRIPTS / "check-library-attribution.py"
CACHE = ROOT / "toolchains/termux-packages/licenses.tsv"
CACHE_MAX_AGE_DAYS = 7
BUILD_SH = ("https://raw.githubusercontent.com/termux/termux-packages/"
            "master/packages/{pkg}/build.sh")
FETCH_ATTEMPTS = 4
FETCH_BACKOFF_SECONDS = (1, 2, 4)
MAX_RETRY_AFTER_SECONDS = 60

# The value Termux writes when the terms are in the package's own file rather
# than in a name it can spell. Not the same statement as a permissive licence,
# which is why it is routed away from the comparison instead of into it.
UNSTATED = "custom"

# The share of the mapped packages upstream has to answer for before the report
# is worth reading. subjects() counts its own population twice because a
# narrowed report is the failure mode that reads like a clean one; this is the
# same floor under the other half. Nearly all of them are read today, so the
# value leaves room for a handful of subpackages that have no build.sh of their
# own without leaving room for the package names here to have quietly stopped
# resolving.
MIN_COMPARED_SHARE = 2 / 3

# Binaries a download script renames on the way into jniLibs, and the package
# each arrives from.
#
# `get_sonames()` cannot answer for these: it maps the shared libraries a package
# ships under their own soname, while these are executables copied to a `lib*.so`
# name so that the package manager extracts them with the execute bit. They are
# also the copyleft half of the tree, bash and git and make, so leaving them out
# would drop exactly the rows worth checking.
#
# Patterns rather than literals: the Python runtime carries its version in the
# file name and download-python.sh resolves that version from the index at build
# time, so a literal here would go stale on a rebuild nobody connects to this
# file.
RENAMED = {
    "bash": ("libbash.so",),
    "git": ("libgit.so", "libgit-remote-curl.so"),
    "findutils": ("libxargs.so",),
    "make": ("libmake.so",),
    "openssh": ("libssh.so", "libssh-keygen.so", "libscp.so", "libsftp.so"),
    "tmux": ("libtmux.so",),
    # download-node.sh names its package in a bare variable rather than in a
    # REQUIRED_PACKAGES array, so this row is also what puts it in the subject
    # set at all.
    "nodejs-lts": ("libnode.so",),
    "python": ("libpython.so", "libpython3.*.so"),
}

# The download scripts that have to carry a `get_sonames()`. Named here rather
# than discovered by grepping for the function, because a search cannot report
# what it no longer finds: the rename or the move that empties the answer also
# takes the script out of the set the loss would be measured against, so every
# package it named leaves the comparison while the report still reads as a
# complete one. A script listed here that stops carrying the function fails the
# run instead, which is the point. Moving that map is a decision, and this line
# is where it gets made.
SONAME_SCRIPTS = ("download-cpp.sh", "download-java.sh", "download-python.sh",
                  "download-ruby.sh", "download-termux-tools.sh")

# The body of a `get_sonames()` shell function, and one arm of the case inside
# it. Read out of the download scripts rather than copied here, so the two
# cannot drift: a soname added there is compared here on the next run.
SONAME_FN = re.compile(r"^get_sonames\(\)\s*\{(.*?)^\}", re.M | re.S)
CASE_ARM = re.compile(r'^\s*([A-Za-z0-9_.+-]+)\)\s*echo\s+"([^"]*)"', re.M)

# `TERMUX_PKG_LICENSE="GPL-3.0"`, quoted or not.
LICENSE_FIELD = re.compile(r"^TERMUX_PKG_LICENSE=(.*)$", re.M)


class Unreachable(Exception):
    """Upstream could not be contacted at all, as opposed to answering."""


def attribution():
    """The attribution gate, imported for its tables rather than run.

    Imported instead of re-stated so there is one licence record. The file name
    has hyphens in it, which is why this goes through importlib rather than a
    plain import; nothing at its module level runs anything.
    """
    spec = importlib.util.spec_from_file_location("check_library_attribution", GATE)
    if spec is None or spec.loader is None:
        raise ImportError(f"cannot load the licence record from {GATE}")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


def widen(soname):
    """The pattern that claims a soname and the unversioned name beside it.

    `liblzma.so.5` and `liblzma.so` are one library under two names and the map
    carries both, so a row naming the versioned one has to claim the other or
    half the entry goes unchecked, copyleft included.

    Only a versioned soname is widened. Doing the same to a bare `.so` would let
    `libcrypt.so`, Termux's BSD-2-Clause crypt(3), claim `libcrypt.so.1` beside
    it, which is this repository's own glibc stub under a confusingly similar
    name and a different component entirely.
    """
    base = re.match(r"^(.*\.so)\.[0-9]", soname)
    return base.group(1) + "*" if base else soname


def subjects():
    """package -> the patterns matching the files the build places for it, and
    the download scripts whose `get_sonames()` this could not read.

    The second half is what keeps a narrowed report from reading like a clean
    one. A parse that stops matching does not empty this answer, because RENAMED
    below fills it either way, so the population is counted twice by two
    independent means: SONAME_SCRIPTS, which says which scripts must carry the
    function, and this glob, which says which of them a case arm was read out
    of. A script in the first set and not the second is reported rather than
    dropped, whether it kept the function and changed shape or lost the name
    altogether. A script this glob finds and that list does not is a new carrier,
    which widens the comparison and is taken as it comes.
    """
    rows, unparsed, carriers = {}, [], set()
    for script in sorted(SCRIPTS.glob("download-*.sh")):
        text = script.read_text(encoding="utf-8")
        if "get_sonames()" not in text:
            continue
        carriers.add(script.name)
        body = SONAME_FN.search(text)
        arms = CASE_ARM.findall(body.group(1)) if body else []
        if not arms:
            unparsed.append(script.name)
            continue
        for pkg, sonames in arms:
            for soname in sonames.split():
                rows.setdefault(pkg, set()).add(widen(soname))
    unparsed.extend(set(SONAME_SCRIPTS) - carriers)
    for pkg, patterns in RENAMED.items():
        rows.setdefault(pkg, set()).update(patterns)
    return rows, sorted(unparsed)


def fold(licence):
    """Case and punctuation flattened, and nothing else.

    `BSD-3-Clause` and `BSD 3-Clause` are the same answer written twice. This is
    deliberately not an SPDX mapping: `GPLv3` is not folded onto `GPL-3.0` and
    `Mozilla Public License` is not folded onto `MPL`, because the gate's
    copyleft test matches those spellings as substrings and a canonicaliser here
    would quietly argue for removing them there.
    """
    return " ".join(re.sub(r"[^0-9a-z]+", " ", licence.lower()).split())


def read_cache():
    """What upstream answered last time, as `(package -> (licence, why not), age)`.

    An aged-out cache is dropped whole rather than per entry: the question it
    answers, what does Termux declare today, has one age. That age is returned
    beside the answers so a partial rewrite can put it back.

    A refusal is cached beside an answer, and the empty licence beside its reason
    is what records one. Caching only the successes would leave one package
    fetched on every run, which is a wasted request when the network is there and
    is enough to send the whole report down the offline path when it is not.
    """
    if not CACHE.is_file():
        return {}, None
    mtime = CACHE.stat().st_mtime
    if time.time() - mtime > CACHE_MAX_AGE_DAYS * 86400:
        return {}, None
    out = {}
    for line in CACHE.read_text(encoding="utf-8").splitlines():
        fields = line.split("\t")
        if len(fields) == 3:
            out[fields[0]] = (fields[1], fields[2])
    return out, mtime


def write_cache(found, keep_mtime=None):
    """Keep only what this run asked about, so a dropped package leaves no line.

    One new package rewrites the whole file, so the mtime the surviving answers
    were already carrying is put back. Without that, adding one library on day
    six stamps the other forty-three fresh, and repeating the pattern keeps an
    answer alive past every expiry it was supposed to meet.
    """
    try:
        CACHE.parent.mkdir(parents=True, exist_ok=True)
        CACHE.write_text("".join(f"{pkg}\t{lic}\t{why}\n"
                                 for pkg, (lic, why) in sorted(found.items())),
                         encoding="utf-8")
        if keep_mtime is not None:
            os.utime(CACHE, (keep_mtime, keep_mtime))
    except OSError:
        pass  # a report that cannot cache is still a report


def _retry_after_seconds(headers):
    """Parse a Retry-After header as bounded non-negative seconds, or None."""
    if not headers:
        return None
    raw = headers.get("Retry-After")
    if raw is None:
        return None
    raw = raw.strip()
    if not raw:
        return None
    try:
        delay = float(raw)
    except ValueError:
        try:
            when = email.utils.parsedate_to_datetime(raw)
        except (TypeError, ValueError):
            return None
        if when is None:
            return None
        if when.tzinfo is None:
            when = when.replace(tzinfo=timezone.utc)
        delay = (when - datetime.now(timezone.utc)).total_seconds()
    if not math.isfinite(delay):
        return None
    return min(max(delay, 0.0), MAX_RETRY_AFTER_SECONDS)


def fetch(pkg):
    """`TERMUX_PKG_LICENSE` for one package, as `(licence, why not)`.

    Exactly two answers are upstream speaking about the package: the file, and
    404 for a package that has none. Both are recorded against it. Every other
    status is upstream speaking about this machine or this minute, 429 for a
    rate limit and 5xx for a bad day, and it is a fact about the run rather than
    about the package, so it stops the fetching instead. Recording one would
    answer a question nobody asked, and because answers are cached, that wrong
    answer would then stand in for a week of runs with the network healthy.

    Transient failures (HTTP 429, 5xx, URLError, and timeouts) are retried up
    to FETCH_ATTEMPTS times with exponential backoff (or Retry-After when
    present). Client errors other than 429 (such as 400, 403, and 404) are not
    retried.

    A 404 is the ordinary answer for a subpackage: ncurses-ui-libs is built from
    ncurses and has no `build.sh` of its own. Its parent is not guessed from its
    name. The index carries no field naming it, and a wrong guess would report
    agreement with a licence belonging to another project, which is the one
    outcome this script must never produce.
    """
    url = BUILD_SH.format(pkg=pkg)
    text = ""
    for attempt in range(FETCH_ATTEMPTS):
        try:
            with urllib.request.urlopen(url, timeout=30) as response:
                text = response.read().decode("utf-8", "replace")
            break
        except urllib.error.HTTPError as exc:
            code = exc.code
            headers = exc.headers
            exc.close()
            if code == 404:
                return "", f"HTTP 404 for packages/{pkg}/build.sh"
            retryable = code == 429 or 500 <= code < 600
            if not retryable or attempt + 1 >= FETCH_ATTEMPTS:
                raise Unreachable(exc) from exc
            delay = _retry_after_seconds(headers)
            if delay is None:
                delay = FETCH_BACKOFF_SECONDS[min(attempt, len(FETCH_BACKOFF_SECONDS) - 1)]
            time.sleep(delay)
        except (urllib.error.URLError, TimeoutError, OSError) as exc:
            if attempt + 1 >= FETCH_ATTEMPTS:
                raise Unreachable(exc) from exc
            time.sleep(FETCH_BACKOFF_SECONDS[min(attempt, len(FETCH_BACKOFF_SECONDS) - 1)])
    field = LICENSE_FIELD.search(text)
    licence = field.group(1).strip().strip("\"'") if field else ""
    if not licence:
        return "", f"packages/{pkg}/build.sh states no TERMUX_PKG_LICENSE"
    return licence, ""


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument(
        "--require-answer",
        action="store_true",
        help="fail instead of skipping when upstream cannot be reached",
    )
    argv = [] if argv is None else argv
    args = parser.parse_args(argv)

    gate = attribution()
    records = list(gate.LIBRARIES.items()) + list(gate.TOOLCHAIN_LIBRARIES.items())
    rows, unparsed = subjects()
    if unparsed:
        print(f"FAIL get_sonames() could not be read in {len(unparsed)} script(s): "
              f"{', '.join(unparsed)}", file=sys.stderr)
        print("  -> the function was renamed, moved or reshaped; every package "
              "it names would otherwise drop out of this comparison in silence. "
              "Put it back, or take the script out of SONAME_SCRIPTS here and "
              "say where its packages are read instead", file=sys.stderr)
        return 1

    def copyleft(licence):
        return any(term in licence.upper() for term in gate.COPYLEFT)

    claimed, mapped, unmapped = set(), [], []
    for pkg, patterns in sorted(rows.items()):
        hits = [(name, entry) for name, entry in records
                if any(fnmatch.fnmatchcase(name, p) for p in patterns)]
        if hits:
            claimed.update(name for name, _ in hits)
            mapped.append((pkg, hits))
        else:
            unmapped.append(pkg)

    # Everything the network is needed for happens here, before any comparison,
    # so a run whose cache already holds every answer reports in full with the
    # network down and a run that is short of one reports nothing at all rather
    # than a partial tally that reads like a complete one.
    cache, cached_age = read_cache()
    fetched = False
    try:
        for pkg, _ in mapped:
            if pkg not in cache:
                cache[pkg] = fetch(pkg)
                fetched = True
    except Unreachable as exc:
        if args.require_answer:
            print(
                f"FAIL -- could not read TERMUX_PKG_LICENSE from "
                f"raw.githubusercontent.com ({exc}); a tag is not released on "
                "licences nobody compared. Re-run the job.",
                file=sys.stderr,
            )
            return 1
        print("skip -- could not read TERMUX_PKG_LICENSE from "
              f"raw.githubusercontent.com ({exc}); no licence was compared")
        return 0
    agree, differ, understated, unstated, unread = [], [], [], [], []
    for pkg, hits in mapped:
        theirs, why = cache[pkg]
        ours = sorted({licence for _, (_, licence) in hits})
        if not theirs:
            unread.append((pkg, why))
        elif theirs.lower() == UNSTATED:
            unstated.append((pkg, ours, theirs))
        elif all(fold(o) == fold(theirs) for o in ours):
            agree.append(pkg)
        elif copyleft(theirs) and not all(copyleft(o) for o in ours):
            understated.append((pkg, ours, theirs,
                                [n for n, (_, lic) in hits if not copyleft(lic)]))
        else:
            differ.append((pkg, ours, theirs))

    compared = len(mapped) - len(unread)
    print(f"termux licences: {compared} of {len(mapped)} packages "
          f"compared against TERMUX_PKG_LICENSE, {len(agree)} agree")
    for pkg, ours, theirs in differ:
        print(f"   differs   {pkg}: recorded {', '.join(ours)}; termux says {theirs}")
    for pkg, ours, theirs in unstated:
        print(f"   unstated  {pkg}: recorded {', '.join(ours)}; "
              f"termux says \"{theirs}\", so nothing to compare")
    for pkg, why in unread:
        print(f"   unread    {pkg}: {why}")
    if unmapped:
        print(f"   no entry  {', '.join(unmapped)}: the build places files for these "
              "and no licence is recorded for any of them")
    # The other direction of the same question. A map entry no package accounts
    # for is either not a Termux library at all, which is the answer for the
    # three here today, or a row whose package was renamed out from under it.
    # Printed rather than failed, because this script cannot tell those apart.
    orphans = sorted(name for name, (component, _) in records
                     if name not in claimed and component != "VSCodroid")
    if orphans:
        print(f"   not termux {len(orphans)}: {', '.join(orphans)}")

    failed = False
    if understated:
        print(f"FAIL {len(understated)} recorded permissive where Termux declares "
              "copyleft:", file=sys.stderr)
        for pkg, ours, theirs, names in understated:
            print(f"  {pkg}: recorded {', '.join(ours)} for {', '.join(names)}; "
                  f"termux declares {theirs}", file=sys.stderr)
        print("  -> correct the entry in check-library-attribution.py and add the "
              "component under '## GPL Source Code Availability' in "
              "docs/LEGAL_NOTICES.md; until then the binary ships with no offer "
              "of source", file=sys.stderr)
        failed = True

    # The floor. Upstream answering "no such file" for most of the map is not an
    # outage; an outage left earlier, as a skip. It is these package names or the
    # termux-packages layout having moved. The comparison is then meaningless
    # while the report above still reads as an orderly one, and the copyleft
    # branch cannot fire for a package nobody read.
    under_floor = bool(mapped) and compared < len(mapped) * MIN_COMPARED_SHARE
    if under_floor:
        print(f"FAIL only {compared} of {len(mapped)} packages could be read "
              f"upstream, under the {MIN_COMPARED_SHARE:.0%} this comparison "
              "needs to mean anything", file=sys.stderr)
        print("  -> upstream answered, so this is not an outage: the package "
              "names in RENAMED and in each download script's get_sonames(), or "
              "the termux-packages layout, have moved. Every unread package is "
              "a licence nobody checked", file=sys.stderr)
        failed = True

    # After the verdict, and never on a run the floor rejected. A cached answer
    # carries a week of life, so a reading too thin to compare would answer for
    # every run in that week: the same failure, with no request made, on a healthy
    # network, and nothing the message names left to fix. Only when something was
    # actually fetched, too: rewriting the file on a run that answered entirely
    # from it would touch its mtime, and the mtime is what expires it, so a cache
    # refreshed by its own reader would never be refetched and the report would
    # freeze at whatever it first saw.
    if fetched and not under_floor:
        write_cache(cache, cached_age)
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
