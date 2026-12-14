#!/usr/bin/env python3
"""Check that a vscode-reh server tree is the one this app can actually run.

Used from both ends of the pivot: build-vscode-oss.sh runs it on what gulp
produced, and fetch-vscode-oss.sh runs it on what was downloaded. Same checks
either side, because the failures it catches are the ones that survive every
other gate and only show up on a device.

    verify-server-tree.py <tree>
    verify-server-tree.py --without-copilot <tree>
    verify-server-tree.py --copilot-only <copilot-dir>
    verify-server-tree.py --self-test
"""

import base64
import hashlib
from html.parser import HTMLParser
import json
import os
import pathlib
import struct
import subprocess
import sys

# e_machine values from the ELF spec. The tree also carries Windows PE addons for
# extensions that never load here; those are skipped rather than flagged.
AARCH64 = 0xB7
MACHINES = {0x3E: "x86-64", AARCH64: "aarch64", 0x28: "arm", 0xF3: "riscv"}

# The paths VSCodroid loads by name. server.js:57 forks the first, rewrites the
# second on every start, and the Search service execs into the third.
BASE_REQUIRED = [
    "out/server-main.js",
    "product.json",
    # The only debug adapter this build ships, and the user guide names it. It
    # arrives from the gulp build rather than from anything in this repository,
    # so an upstream task-set change could drop it with nothing here having
    # changed and nothing noticing until a user pressed Run.
    "extensions/ms-vscode.js-debug/src/extension.js",
    # Moved in 1.133: @vscode/ripgrep became @vscode/ripgrep-universal, which
    # ships one binary per platform instead of one per install.
    "node_modules/@vscode/ripgrep-universal/bin/linux-arm64/rg",
    # Code - OSS is MIT and this tree is redistributed inside every APK, so the
    # copyright notice has to travel with it. product.json names it too.
    # Presence is not enough here, the contents are read further down.
    "LICENSE.txt",
    # The other half of the same obligation, and it was required by nothing.
    # build-vscode-oss.sh copies it under `if [ -f ]`, so an upstream rename
    # skips the copy without a word, while NOTICE.md and README.md both tell the
    # reader it ships inside the server tree. Without it the APK redistributes
    # every dependency Code - OSS vendors with none of their notices.
    "ThirdPartyNotices.txt",
]

# Paths inside extensions/copilot. Present in the full server tarball verified by
# build-vscode-oss.sh and fetch-vscode-oss.sh, and split into the on-demand
# toolchain_copilot asset pack by package-assets.sh + download-copilot.sh.
COPILOT_REQUIRED = [
    # What patch 0010 exists to keep: upstream's .moduleignore strips the
    # extension's @github/copilot package (all of it since 1.139, before that
    # the SDK entry the extension's own exports map points at), and on device
    # that surfaces as chat submit dying in ChatSessionsService. The
    # android-arm64 aliases built at runtime resolve into this file, so a tree
    # without it ships a Copilot that renders but cannot send.
    "extensions/copilot/node_modules/@github/copilot/sdk/index.js",
    # The one component of this tree that is not MIT. @github/copilot ships
    # under the GitHub Copilot CLI License, which grants redistribution only on
    # the condition that a copy of the licence travels with the copy, and
    # NOTICE.md tells the reader the full text ships inside the package.
    # The same .moduleignore that patch 0010 edits decides which of that
    # package's files survive the build, path by path, so a VS Code bump can
    # drop this one with nothing in this repository having changed. Presence
    # is not enough here either; the contents are read further down.
    "extensions/copilot/node_modules/@github/copilot/LICENSE.md",
]

REQUIRED = BASE_REQUIRED + COPILOT_REQUIRED

# Helper programs nothing on Android can start, which build-vscode-oss.sh's
# Prune stage removes; its comment says why each is unreachable.
PRUNED = (
    "node_modules/@microsoft/mxc-sdk/bin",
    "node_modules/@vscode/sandbox-runtime/vendor/seccomp/x64",
)

# Every file of the Copilot extension's @github/copilot package, as the build
# packages it at this pin (@github/copilot 1.0.73, Code - OSS 1.141.2).
#
# The build copies that package into the tree while the extension's own build
# runs its postinstall a second time, and that postinstall deletes and rewrites
# each of the package's directories (copyCopilotCLIFolders in
# extensions/copilot/script/postinstall.ts: rm, mkdir, cp). A copy that reads a
# directory in that moment takes part of it and reports nothing, so a tree came
# out short with every other check green: one published server lacked
# definitions/rubber-duck.agent.yaml and definitions/task.agent.yaml, and the
# sixteen files of sdk/queries/ were there in one build and gone in the next
# (the server published on 2026-11-17 was without them). build-vscode-oss.sh now
# completes the copy from the source once the compile has exited; this list is
# what holds the result to account, on the build side before a tree is
# published and on the fetch side before one is used.
#
# A new pin brings another version of the package and another list. Take it
# from a tree built at that pin, after two builds have agreed on it:
#   (cd <tree>/extensions/copilot/node_modules/@github/copilot &&
#    find . -type f | sed 's#^\./##' | LC_ALL=C sort)
COPILOT_PACKAGE = "extensions/copilot/node_modules/@github/copilot"
COPILOT_PACKAGE_FILES = frozenset("""
    LICENSE.md
    builtin-skills/customize-cloud-agent/SKILL.md
    builtin/customize-cloud-agent/SKILL.md
    copilot-sdk/extension.js
    copilot-sdk/index.js
    definitions/code-review.agent.yaml
    definitions/explore.agent.yaml
    definitions/rem-agent.agent.yaml
    definitions/research.agent.yaml
    definitions/rubber-duck.agent.yaml
    definitions/security-review.agent.yaml
    definitions/sidekick/cloud-session-search.yaml
    definitions/sidekick/github-context-memory.yaml
    definitions/sidekick/github-context.yaml
    definitions/sidekick/session-search.yaml
    definitions/sidekick/subconscious-agent.yaml
    definitions/sidekick/test-sidekick-persistent.yaml
    definitions/sidekick/test-sidekick-restart.yaml
    definitions/sidekick/test-sidekick-trigger-once.yaml
    definitions/task.agent.yaml
    npm-loader.js
    package.json
    preloads/extension_bootstrap.mjs
    preloads/extension_sdk_resolver.mjs
    queries/bash-highlights.scm
    queries/c-highlights.scm
    queries/cpp-highlights.scm
    queries/csharp-highlights.scm
    queries/css-highlights.scm
    queries/go-highlights.scm
    queries/html-highlights.scm
    queries/java-highlights.scm
    queries/javascript-highlights.scm
    queries/json-highlights.scm
    queries/php-highlights.scm
    queries/python-highlights.scm
    queries/ruby-highlights.scm
    queries/rust-highlights.scm
    queries/scala-highlights.scm
    queries/typescript-highlights.scm
    schemas/api.schema.json
    schemas/session-events.schema.json
    sdk/builtin-skills/customize-cloud-agent/SKILL.md
    sdk/definitions/code-review.agent.yaml
    sdk/definitions/explore.agent.yaml
    sdk/definitions/rem-agent.agent.yaml
    sdk/definitions/research.agent.yaml
    sdk/definitions/rubber-duck.agent.yaml
    sdk/definitions/security-review.agent.yaml
    sdk/definitions/sidekick/cloud-session-search.yaml
    sdk/definitions/sidekick/github-context-memory.yaml
    sdk/definitions/sidekick/github-context.yaml
    sdk/definitions/sidekick/session-search.yaml
    sdk/definitions/sidekick/subconscious-agent.yaml
    sdk/definitions/sidekick/test-sidekick-persistent.yaml
    sdk/definitions/sidekick/test-sidekick-restart.yaml
    sdk/definitions/sidekick/test-sidekick-trigger-once.yaml
    sdk/definitions/task.agent.yaml
    sdk/index.js
    sdk/prebuilds/linux-arm64/cli-native.node
    sdk/prebuilds/linux-arm64/runtime.node
    sdk/queries/bash-highlights.scm
    sdk/queries/c-highlights.scm
    sdk/queries/cpp-highlights.scm
    sdk/queries/csharp-highlights.scm
    sdk/queries/css-highlights.scm
    sdk/queries/go-highlights.scm
    sdk/queries/html-highlights.scm
    sdk/queries/java-highlights.scm
    sdk/queries/javascript-highlights.scm
    sdk/queries/json-highlights.scm
    sdk/queries/php-highlights.scm
    sdk/queries/python-highlights.scm
    sdk/queries/ruby-highlights.scm
    sdk/queries/rust-highlights.scm
    sdk/queries/scala-highlights.scm
    sdk/queries/typescript-highlights.scm
    sdk/ripgrep/bin/linux-arm64/rg
    sdk/tgrep/bin/linux-arm64/tgrep
    shims.txt
    tgrep/bin/linux-arm64/tgrep
    tree-sitter-bash.wasm
    tree-sitter-c.wasm
    tree-sitter-c_sharp.wasm
    tree-sitter-cpp.wasm
    tree-sitter-css.wasm
    tree-sitter-go.wasm
    tree-sitter-html.wasm
    tree-sitter-java.wasm
    tree-sitter-javascript.wasm
    tree-sitter-json.wasm
    tree-sitter-php.wasm
    tree-sitter-python.wasm
    tree-sitter-ruby.wasm
    tree-sitter-rust.wasm
    tree-sitter-scala.wasm
    tree-sitter-tsx.wasm
    tree-sitter-typescript.wasm
    tree-sitter.wasm
""".split())

failed = False


def check(ok, label, detail=""):
    global failed
    print(f"  {'ok     ' if ok else 'FAIL   '} {label}{'' if ok else '  ' + detail}")
    if not ok:
        failed = True


def present(path, label):
    """Path.exists(), reporting instead of raising. None means "could not tell".

    exists() re-raises anything that is not ENOENT/ENOTDIR/EBADF/ELOOP, so an
    unreadable tree root or an unsearchable parent makes the stat itself throw. Each
    of these calls used to do that, and the throw came before the walk's onerror
    could report anything -- so the script exited non-zero having printed no FAIL
    line at all, while two callers tell the reader "the FAIL line above names which
    check it did not meet". One helper rather than four try blocks, so the next
    existence check added here inherits the behaviour instead of reintroducing the
    bug.
    """
    try:
        return path.exists()
    except OSError as e:
        check(False, f"{label} could not be checked", str(e))
        return None


# Where each branded file has to arrive, and which file it is. gulpfile.reh.ts
# copies all of these across verbatim, so byte-identical is the right bar.
BRANDED_ARTWORK = {
    "resources/server/manifest.json": "server/manifest.json",
    "resources/server/code-192.png": "server/code-192.png",
    "resources/server/code-512.png": "server/code-512.png",
    "resources/server/favicon.ico": "server/favicon.ico",
    "out/vs/workbench/browser/media/code-icon.svg": "workbench/code-icon.svg",
    "out/vs/workbench/browser/parts/editor/media/letterpress-dark.svg": "workbench/letterpress.svg",
    "out/vs/workbench/browser/parts/editor/media/letterpress-hcDark.svg": "workbench/letterpress.svg",
    "out/vs/workbench/browser/parts/editor/media/letterpress-hcLight.svg": "workbench/letterpress.svg",
    "out/vs/workbench/browser/parts/editor/media/letterpress-light.svg": "workbench/letterpress.svg",
    "out/vs/sessions/contrib/chat/browser/media/letterpress-sessions-dark.svg": "workbench/letterpress.svg",
    "out/vs/sessions/contrib/chat/browser/media/letterpress-sessions-light.svg": "workbench/letterpress.svg",
}


def check_branded_artwork(tree):
    """That the icons in this tree are the ones branding/ holds today.

    build-vscode-oss.sh compares the same files against the same source, and that
    comparison proves what one build produced. It cannot say anything about the
    tree a later fetch unpacks: `branding/product.json` is checked there by
    fetch-vscode-oss.sh, and the artwork was not checked anywhere on that side, so
    editing an icon and shipping without re-running the server build left every
    gate green and Microsoft's mark, or a stale one of ours, in the APK. This runs
    in all three places the script does: the build, the fetch, and the Gradle
    packaging gate.

    The branding directory is resolved from this script's own location, which is
    how it is reachable inside the build container too (/scripts and /branding are
    mounted side by side). Absent, the check says so and stands down rather than
    failing: a checkout without it is not a tree with the wrong artwork, and
    ALLOW_UNADAPTED means the caller asked for an unbranded build on purpose.
    """
    branding = pathlib.Path(os.environ.get("BRANDING") or
                            pathlib.Path(__file__).resolve().parent.parent / "branding")
    if os.environ.get("ALLOW_UNADAPTED"):
        print("  note    ALLOW_UNADAPTED is set: the branded artwork is not compared")
        return
    if not branding.is_dir():
        print(f"  note    no branding directory at {branding}: the artwork is not compared")
        return
    missing = []
    # This check's own verdict, not the script's: `failed` is global and a
    # failure anywhere earlier would otherwise swallow this line.
    mismatched = False
    for packaged, ours in BRANDED_ARTWORK.items():
        source = branding / ours
        if not source.is_file():
            missing.append(str(source))
            continue
        target = tree / packaged
        try:
            same = target.is_file() and target.read_bytes() == source.read_bytes()
        except OSError as e:
            check(False, f"{packaged} could be read", str(e))
            continue
        if not same:
            mismatched = True
            check(False, f"{packaged} is the file branding/{ours} holds",
                  "this tree was built before that file changed, or built without it. "
                  "Run the \"Build Code - OSS server\" workflow and fetch the result.")
    if missing:
        check(False, "branding/ holds every file the package takes verbatim",
              "missing: " + ", ".join(missing))
    elif not mismatched:
        print(f"  ok      {len(BRANDED_ARTWORK)} branded files match branding/")


# Resolved from this script's own location, like the branding directory above.
# The build container mounts scripts/ and not android/, so there it is absent.
BUNDLED_EXTENSIONS = (pathlib.Path(__file__).resolve().parent.parent
                      / "android/app/src/main/assets/extensions")


def check_default_theme(tree, bundled=BUNDLED_EXTENSIONS):
    """That a colour theme a bundled extension makes the default is one this tree
    contributes, under the exact name the workbench stores it by.

    At startup the workbench repaints the theme it saved last time only when the
    configured name equals that theme's settingsId, which is its `id` in the
    manifest contributing it, and the comparison is raw: the lookup that maps an
    old name to its successor ("Default Dark Modern" to "Dark Modern") runs only
    once the extensions have registered. A default spelled the old way therefore
    threw the saved dark theme away on every page load, and the editor showed the
    web default, the light theme, for about one to three seconds of every
    reload, folder switch and cold start (measured on an API 36 emulator). A VS
    Code bump that renames a theme does the same with nothing in this repository
    changing, which is why the name is compared with the tree, not with a list.
    """
    if not bundled.is_dir():
        print(f"  note    no bundled extensions at {bundled}: the default theme is not checked")
        return
    themes = set()
    for manifest in tree.glob("extensions/*/package.json"):
        try:
            contributed = json.loads(manifest.read_text()).get("contributes", {}).get("themes", [])
        except (OSError, ValueError, AttributeError) as e:
            check(False, f"{manifest.relative_to(tree)} is readable", str(e))
            continue
        themes.update(t.get("id") or t.get("label") for t in contributed if isinstance(t, dict))
    for manifest in sorted(bundled.glob("*/package.json")):
        try:
            defaults = json.loads(manifest.read_text()).get("contributes", {}).get(
                "configurationDefaults", {})
            value = defaults.get("workbench.colorTheme")
        except (OSError, ValueError, AttributeError) as e:
            check(False, f"{manifest.parent.name}/package.json is readable", str(e))
            continue
        if value is not None:
            check(value in themes,
                  f"{manifest.parent.name} makes the default theme one this tree contributes",
                  f"workbench.colorTheme is {value!r}, which is not the id of any of the "
                  f"{len(themes)} themes here, so every page load throws the saved theme "
                  "away and paints the light one first. Use the theme's `id`, as "
                  "extensions/theme-defaults/package.json spells it.")


def check_language_detection(tree):
    label = "language model CPU backend is inlined"
    helper = pathlib.Path(__file__).with_name("patch-language-detection.py")
    package = tree / "node_modules/@vscode/vscode-languagedetection"
    try:
        result = subprocess.run([sys.executable, str(helper), "--check", str(package)],
                                capture_output=True, text=True, timeout=10)
    except (OSError, subprocess.SubprocessError) as error:
        check(False, label, str(error))
        return
    check(result.returncode == 0, label, (result.stdout + result.stderr).strip())


class _WebviewCspParser(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=False)
        self.csp_contents = []
        self.inline_scripts = []
        self._in_inline_script = False
        self._buf = []

    def handle_starttag(self, tag, attrs):
        name = tag.lower()
        attr_map = {k.lower(): (v or "") for k, v in attrs}
        if name == "meta" and attr_map.get("http-equiv", "").strip().lower() == "content-security-policy":
            if "content" in attr_map:
                self.csp_contents.append(attr_map["content"])
        elif name == "script" and "src" not in attr_map:
            self._in_inline_script = True
            self._buf = []

    def handle_endtag(self, tag):
        if tag.lower() == "script" and self._in_inline_script:
            self.inline_scripts.append("".join(self._buf))
            self._in_inline_script = False
            self._buf = []

    def handle_data(self, data):
        if self._in_inline_script:
            self._buf.append(data)


def check_webview_pre_csp(tree):
    """Verify webview pre/index.html pins its inline script by exact SHA-256 without 'unsafe-inline'."""
    rel = "out/vs/workbench/contrib/webview/browser/pre/index.html"
    path = tree / rel
    try:
        html = path.read_text(encoding="utf-8")
    except OSError as e:
        check(False, f"{rel} is readable", str(e))
        return

    parser = _WebviewCspParser()
    parser.feed(html)
    parser.close()

    script_src_tokens = None
    for policy in parser.csp_contents:
        for directive in policy.split(";"):
            parts = directive.strip().split()
            if parts and parts[0].lower() == "script-src":
                script_src_tokens = parts[1:]
                break
        if script_src_tokens is not None:
            break

    if script_src_tokens is None:
        check(False, "webview pre/index.html CSP script-src omits 'unsafe-inline'",
              "no <meta http-equiv=\"Content-Security-Policy\"> script-src directive found")
        check(False, "webview pre/index.html CSP script-src SHA-256 matches inline script",
              "no <meta http-equiv=\"Content-Security-Policy\"> script-src directive found")
        return

    lower_tokens = [tok.lower() for tok in script_src_tokens]
    check("'unsafe-inline'" not in lower_tokens,
          "webview pre/index.html CSP script-src omits 'unsafe-inline'",
          "script-src permits 'unsafe-inline'; pin the inline script by exact SHA-256 in patch 0005")

    expected_hashes = [
        f"'sha256-{base64.b64encode(hashlib.sha256(body.encode('utf-8')).digest()).decode('ascii')}'"
        for body in parser.inline_scripts
    ]
    declared_hashes = [tok for tok in script_src_tokens if tok.startswith("'sha256-") and tok.endswith("'")]
    ok_hashes = bool(expected_hashes) and set(expected_hashes) == set(declared_hashes)
    check(ok_hashes,
          "webview pre/index.html CSP script-src SHA-256 matches inline script",
          f"expected {expected_hashes or ['<no inline script>']}, found {declared_hashes or ['<none>']}")


def check_copilot_package(copilot_root, label_prefix="extensions/copilot"):
    """Verify the @github/copilot SDK entry, licence text, and exact file set."""
    for rel in (
        "node_modules/@github/copilot/sdk/index.js",
        "node_modules/@github/copilot/LICENSE.md",
    ):
        label = f"{label_prefix}/{rel}" if label_prefix else rel
        found = present(copilot_root / rel, label)
        if found is not None:
            check(found, label)

    cli_licence = copilot_root / "node_modules/@github/copilot/LICENSE.md"
    terms = None
    try:
        if cli_licence.exists():
            terms = cli_licence.read_text(errors="replace")
    except OSError as e:
        check(False, "@github/copilot LICENSE.md is readable", str(e))
    if terms is not None:
        check("GitHub Copilot CLI License" in terms
              and "You include a copy of this License" in terms,
              "@github/copilot LICENSE.md is the GitHub Copilot CLI License",
              f"{len(terms)} bytes and not the terms NOTICE.md says ship here")

    package = copilot_root / "node_modules/@github/copilot"
    pkg_label = f"{label_prefix}/node_modules/@github/copilot" if label_prefix else "node_modules/@github/copilot"
    if present(package, pkg_label):
        try:
            found = {path.relative_to(package).as_posix()
                     for path in package.rglob("*") if path.is_symlink() or path.is_file()}
        except OSError as e:
            found = None
            check(False, "@github/copilot can be listed", str(e))
        if found is not None:
            missing = sorted(COPILOT_PACKAGE_FILES - found)
            extra = sorted(found - COPILOT_PACKAGE_FILES)
            said = []
            if missing:
                said.append(f"{len(missing)} missing: {', '.join(missing[:8])}")
            if extra:
                said.append(f"{len(extra)} not in the list: {', '.join(extra[:8])}")
            check(not missing and not extra,
                  f"@github/copilot holds its {len(COPILOT_PACKAGE_FILES)} files and no other",
                  "; ".join(said) + "; the build completes this package from its source, "
                  "so a tree built before it did is short, and a new pin needs a new list")


def copilot_only(copilot_root):
    """Verify a standalone Copilot extension tree (for toolchain_copilot)."""
    found = present(copilot_root / "package.json", "package.json")
    if found is not None:
        check(found, "package.json")
    check_copilot_package(copilot_root, label_prefix="")

    wrong, checked = [], 0
    unlistable = []
    candidates = []
    for dirpath, _, filenames in os.walk(copilot_root, onerror=unlistable.append):
        for name in filenames:
            candidates.append(pathlib.Path(dirpath) / name)
    for err in unlistable:
        check(False, f"{err.filename} could not be listed", str(err))

    for path in sorted(candidates):
        try:
            if not path.is_file() or path.is_symlink():
                continue
        except OSError as e:
            check(False, f"{path.relative_to(copilot_root)} could not be examined", str(e))
            continue
        if path.suffix != ".node" and path.name != "rg":
            continue
        if any(part in str(path) for part in
               ("/linux-x64/", "/darwin-", "/win32-", "-x64-", "/x64/")):
            continue
        try:
            head = path.open("rb").read(64)
            if len(head) < 64:
                check(False, f"{path.relative_to(copilot_root)} is {len(head)} bytes",
                      "truncated: too short to be an executable of any format")
                continue
            if head[:4] != b"\x7fELF":
                continue
            machine = struct.unpack_from("<H", head, 18)[0]
        except (OSError, struct.error, IndexError) as e:
            check(False, f"{path.relative_to(copilot_root)} could not be read", str(e))
            continue
        checked += 1
        if machine != AARCH64:
            wrong.append((path.relative_to(copilot_root), MACHINES.get(machine, hex(machine))))

    for rel, arch in wrong:
        check(False, f"{rel} is {arch}, not aarch64", "build on an arm64 host")
    if not checked:
        check(False, "no native binaries found in Copilot tree",
              "expected cli-native.node, runtime.node, and ripgrep")
    elif not wrong:
        check(True, f"{checked} native binaries in Copilot tree are aarch64")
    return 1 if failed else 0


def main(tree, without_copilot=False):
    check_language_detection(tree)
    for rel in BASE_REQUIRED:
        found = present(tree / rel, rel)
        if found is not None:
            check(found, rel)
    if without_copilot:
        found = present(tree / "extensions/copilot", "extensions/copilot")
        if found is not None:
            check(not found, "no extensions/copilot in base APK server tree",
                  "package-assets.sh excludes extensions/copilot; Copilot ships in toolchain_copilot")

    # Present only in Microsoft's build. Its presence means this is not the tree
    # we think it is, whatever the filename said.
    found = present(tree / "node_modules/vsda", "node_modules/vsda")
    if found is not None:
        check(not found, "no vsda", "this is not an OSS tree")

    # gulp's node-linux-arm64 task ships a GNU/Linux Node whose interpreter does
    # not exist on Android. The shipped scripts under bin/ run $ROOT/node, and the
    # device supplies it as a link to nativeLibraryDir/libnode.so, so a real file
    # here is 92 MiB of dead weight in every APK.
    found = present(tree / "node", "node")
    if found is not None:
        check(not found, "no bundled GNU/Linux node", "prune it before packaging")

    # Above the manifest gate: the Prune stage is not a patch effect, and a
    # tarball built before it arrives with the right name and a valid digest.
    for rel in PRUNED:
        found = present(tree / rel, rel)
        if found is not None:
            check(not found, f"no {rel}",
                  "helpers nothing on Android can run; build-vscode-oss.sh's Prune "
                  "stage removes them, so this tree predates it")

    # Every native module is built for the build host, and four are dealt with
    # for Bionic afterwards by build-native-addons.sh: node-pty, @parcel/watcher
    # and @vscode/sqlite3 are recompiled, @vscode/spdlog is replaced by a
    # JavaScript implementation and its .node deleted. ripgrep is the one that
    # bites: its postinstall downloads a binary for whatever os.platform() and
    # arch() report, so an x86-64 build host yields a tree that installs cleanly,
    # passes every other check, and then fails at exec with Search silently
    # returning no results.
    # os.walk with onerror, not rglob. pathlib's selector swallows a directory it
    # cannot list, so an unreadable subtree reported nothing at all -- unreadable
    # FILES were stated by the catch below while unreadable DIRECTORIES were
    # silent, which is the worse half: a whole subtree of binaries can vanish from
    # the count with the run still green.
    wrong, checked = [], 0
    unlistable = []
    candidates = []
    for dirpath, _, filenames in os.walk(tree, onerror=unlistable.append):
        for name in filenames:
            candidates.append(pathlib.Path(dirpath) / name)
    for err in unlistable:
        check(False, f"{err.filename} could not be listed", str(err))

    for path in sorted(candidates):
        # is_file() stats, and a directory that is readable but not searchable
        # (mode 0644) lets os.walk list a name while refusing to stat it -- scandir
        # succeeds so onerror never fires, and the stat then threw EACCES out of the
        # loop. Regular files only: this also excludes a FIFO or a device node named
        # *.node, which would otherwise be opened and block.
        try:
            if not path.is_file() or path.is_symlink():
                continue
        except OSError as e:
            check(False, f"{path.relative_to(tree)} could not be examined", str(e))
            continue
        if path.suffix != ".node" and path.name != "rg":
            continue
        # Vendored packages ship one directory per platform and pick at runtime.
        # The copies for other platforms are inert here -- never loaded, never
        # executed -- so flagging them would only report upstream's packaging.
        # The check still catches what it is for: a binary on the path this
        # device actually loads, built for the wrong architecture.
        if any(part in str(path) for part in
               ("/linux-x64/", "/darwin-", "/win32-", "-x64-", "/x64/")):
            continue
        # A file the build cannot read, or cannot read far enough, is a failed
        # check rather than a crash. Without this the walk raises straight out of
        # main(), the remaining binaries go unexamined, and the script exits
        # non-zero having printed no FAIL line at all -- which makes every caller
        # that says "the line above names what failed" into a false statement.
        #
        # The exception set matches verify-android-elf.py's, deliberately. Both
        # scripts read the same header off the same files and can meet the same
        # states, and they disagreed on one: a file that opens fine but is shorter
        # than the 20 bytes the e_machine field needs. Measured, on a truncated
        # .node -- 19 bytes raised struct.error out of the unpack below while the
        # sibling reported "FAIL index out of range" and carried on. A truncated
        # download or an interrupted copy lands exactly there.
        try:
            head = path.open("rb").read(64)
            # Shorter than an ELF64 header is not "some other format this walk
            # should skip" -- nothing executable in this tree, PE addons included,
            # is under 64 bytes. Treating it as unrecognised is how a 3-byte rg
            # reached the end as "ok 0 native binaries are aarch64".
            if len(head) < 64:
                check(False, f"{path.relative_to(tree)} is {len(head)} bytes",
                      "truncated: too short to be an executable of any format")
                continue
            if head[:4] != b"\x7fELF":
                continue
            machine = struct.unpack_from("<H", head, 18)[0]
        except (OSError, struct.error, IndexError) as e:
            check(False, f"{path.relative_to(tree)} could not be read", str(e))
            continue
        checked += 1
        if machine != AARCH64:
            wrong.append((path.relative_to(tree), MACHINES.get(machine, hex(machine))))

    for rel, arch in wrong:
        check(False, f"{rel} is {arch}, not aarch64", "build on an arm64 host")
    if not checked:
        # Zero examined is not a pass. This printed "ok 0 native binaries are
        # aarch64", which reads exactly like a clean verdict and is the same
        # nothing-was-checked-versus-everything-passed conflation the sibling
        # refuses an empty --dir sweep for. Reachable: on an assets-cache hit the
        # fetch and the addon build are both skipped while the tree is restored
        # whole, and this is the only gate that reads it.
        check(False, "no native binaries found to check",
              "a server tree carries node-pty, the file watcher and ripgrep at least")
    elif not wrong:
        check(True, f"{checked} native binaries are aarch64")

    product_path = tree / "product.json"
    # exists() inside the try as well -- it stats, and product.json sits at the tree
    # root, so an unreadable root reaches it. Unparseable, unreadable and
    # unstattable are all verdicts this script should state rather than die of.
    product = None
    try:
        if product_path.exists():
            product = json.loads(product_path.read_text())
    except (OSError, ValueError) as e:
        check(False, "product.json is readable JSON", str(e))
    if product is not None:
        check(product.get("nameLong") == "VSCodroid", "product.json is branded",
              f"nameLong = {product.get('nameLong')!r}")
        # workbench.js hardcodes *.vscode-cdn.net and the WebView cannot reach it;
        # the template being absent is what makes the Kotlin-side interception the
        # only path.
        check("webviewContentExternalBaseUrlTemplate" not in product,
              "no vscode-cdn.net template")
        # Asserted as an absence, not a presence. The gallery is deliberately not
        # set at build time: builtInExtensions.ts:96 downloads the bundled
        # js-debug extensions from whatever gallery product.json names, and Open
        # VSX repackages them, so their sha256 no longer matches the one
        # product.json records and the build fails on a checksum mismatch.
        # Left unset, the download goes to each extension's own GitHub release
        # where the hashes do match, and assets/server.js writes the Open VSX
        # gallery into product.json on every start instead.
        gallery = product.get("extensionsGallery", {}).get("serviceUrl", "")
        check("marketplace.visualstudio.com" not in gallery,
              "no Microsoft marketplace URL", f"serviceUrl = {gallery!r}")
        # An absence again, and the only place it can be read. server-main.js
        # builds the translated string bundle's URL from nlsCoreBaseUrl, and the
        # app supplies that key itself: assets/server.js rewrites product.json on
        # every start with an nlsCoreBaseUrl pointing at a path on this app's own
        # origin, which the WebView answers from the bundles inside the APK
        # (VSCodroidWebViewClient.nlsBundleRequested, util/EditorLocale.kt). The
        # interface therefore follows the device's language, and the built tree
        # must carry no nls URL of its own: upstream's names Microsoft's CDN, and
        # a value the runtime override does not happen to replace by name points
        # the page at the network for strings that are already on disk.
        # Neither the branding overlay nor assets/server.js names such a key in
        # the built file, but the overlay is merged ONTO Code - OSS's own
        # product.json rather than replacing it, so a VSCODE_VERSION bump that
        # lands one upstream carries it into the built file with nothing in this
        # repository having changed. That path only exists in the built tree,
        # which is why it is checked here rather than beside the other two.
        #
        # nlsMetadataHash is the one exception, and it is not a URL. 1.139's
        # packaging stamps it into the built file (gulpfile.reh.ts), after the
        # overlay has run, so "remove" cannot reach it, and all it does is name
        # the per-build language-pack cache directory in place of the commit
        # (resolveNLSConfiguration in src/vs/base/node/nls.ts). Nothing is fetched.
        nls = sorted(k for k in product if "nls" in k.lower() and k != "nlsMetadataHash")
        check(not nls, "no upstream string bundle URL",
              f"product.json now carries {', '.join(nls)}, pointing the page at "
              "Microsoft's CDN over the network. Interface strings come from the "
              "bundles in the APK instead: assets/server.js sets nlsCoreBaseUrl at "
              "every start and VSCodroidWebViewClient.nlsBundleRequested answers "
              "it. Add the key to the \"remove\" list in branding/product.json so "
              "the build drops it rather than serving it.")

    # LICENSE.txt was required to exist and then never opened, which made it the
    # one gate that could not see the thing it was added for. The pivot away from
    # Microsoft's pre-built server happened because that artifact carries
    # MICROSOFT PRE-RELEASE SOFTWARE LICENSE TERMS, 13 KB where MIT is 1.1 KB,
    # under this exact filename, so a tree built from it satisfied the check by
    # having the name. An empty file satisfied it too.
    #
    # Two assertions, one per failure direction, the same shape as the
    # workbench.css pair below: the MIT grant has to be there, and Microsoft's
    # terms must not. Matched on the operative sentence rather than on the "MIT
    # License" title line, because a title is the cheapest thing for a wrong file
    # to carry and says nothing about what follows it.
    #
    # Not covered, deliberately: whose copyright the notice names. Code - OSS's
    # own LICENSE.txt is Microsoft's copyright under MIT, which is correct and
    # has to stay, MIT is what requires it to travel with the copy.
    licence = None
    lic_path = tree / "LICENSE.txt"
    try:
        if lic_path.exists():
            licence = lic_path.read_text(errors="replace")
    except OSError as e:
        check(False, "LICENSE.txt is readable", str(e))
    if licence is not None:
        check("Permission is hereby granted, free of charge" in licence,
              "LICENSE.txt carries the MIT grant",
              f"{len(licence)} bytes and none of them are the MIT permission notice")
        check("PRE-RELEASE SOFTWARE LICENSE TERMS" not in licence.upper(),
              "LICENSE.txt is not Microsoft's pre-release licence",
              "this is the update-CDN artifact; it cannot be redistributed here")

    # Presence is checked in REQUIRED; this is the same not-enough that LICENSE.txt
    # had. A zero-byte notices file is what a truncated copy leaves behind, and it
    # discharges nothing. The contents are not otherwise inspected, upstream
    # rewrites this file every release and there is no stable sentence in it.
    tpn = tree / "ThirdPartyNotices.txt"
    try:
        size = tpn.stat().st_size if tpn.exists() else None
    except OSError as e:
        check(False, "ThirdPartyNotices.txt is readable", str(e))
        size = None
    if size is not None:
        check(size > 0, "ThirdPartyNotices.txt is not empty", "0 bytes")

    # Copilot SDK, licence text, and exact 99-file package check. Run on full
    # server trees (build-vscode-oss.sh and fetch-vscode-oss.sh); skipped for the
    # base APK server tree (--without-copilot), where extensions/copilot is
    # excluded and verified inside toolchain_copilot via --copilot-only.
    if not without_copilot:
        check_copilot_package(tree / "extensions/copilot", label_prefix="extensions/copilot")

    # The line readiness waits for. ProcessManager.probeReadiness refuses to call
    # a spawned start ready until the output reader has seen this sentence,
    # which server-main.js prints from its listen callback; the text is
    # upstream's, so a VS Code bump can change it, and the Kotlin side would
    # then wait for a line nobody prints: every start alive and bound, the poll
    # giving up, the editor never loaded. ServerListeningLineWireTest asks the
    # same question and skips only in local checkouts without a fetched server.
    # Both PR and release unit jobs supply it; this runs on every packaged tree.
    listening = "Extension host agent listening on"
    server_main = tree / "out/server-main.js"
    try:
        prints = listening in server_main.read_text(errors="replace")
    except OSError as e:
        prints = False
        check(False, "out/server-main.js is readable", str(e))
    else:
        check(prints, f"server-main.js prints \"{listening}\"",
              "readiness in ProcessManager waits for that line and no spawned "
              "start would ever be reported ready; update SERVER_LISTENING_LINE")

    # The callback page hands the address back to the Android side inside `uri`,
    # and that is where the per-request secret rides: patch 0019 mints
    # vscodroid-nonce into the callback URL, callback.html strips only the
    # vscode- parameters, and what is left becomes uri.query. MainActivity
    # refuses a sign-in callback whose query does not carry the secret the
    # address it opened did. A page that handed over something other than `uri`
    # would leave nothing to match on, and the Android side falls back to the
    # older matching rather than refusing every sign-in -- right at runtime and
    # wrong at build time, which is why the question is asked here.
    callback_payload = "JSON.stringify({ id: id, uri: uri })"
    callback_html = tree / "out/vs/code/browser/workbench/callback.html"
    try:
        builds_payload = callback_payload in callback_html.read_text(errors="replace")
    except OSError as e:
        builds_payload = False
        check(False, "out/vs/code/browser/workbench/callback.html is readable", str(e))
    else:
        check(builds_payload,
              "callback.html hands the address back to the app",
              "the page no longer relays `uri`, so the per-request secret in its "
              "query never reaches MainActivity and any forged sign-in callback "
              "naming an armed request id would be accepted")

    # The terminal typing injector (MainActivity.injectTerminalTypedCharacters)
    # identifies these callbacks by their member names in xterm.js.
    xterm = tree / "node_modules/@xterm/xterm/lib/xterm.js"
    try:
        xterm_text = xterm.read_text(encoding="utf-8", errors="replace")
        check("_textareaChangeTimer" in xterm_text,
              "xterm retains the terminal typing timer member",
              "MainActivity.injectTerminalTypedCharacters matches _textareaChangeTimer; "
              "an upstream xterm upgrade renamed or minified it")
        check("_compositionPosition.end" in xterm_text,
              "xterm retains the terminal composition end member",
              "MainActivity.injectTerminalTypedCharacters matches _compositionPosition.end; "
              "an upstream xterm upgrade renamed or minified it")
        check("_isSendingComposition" in xterm_text,
              "xterm retains the terminal composition send member",
              "MainActivity.injectTerminalTypedCharacters matches _isSendingComposition; "
              "an upstream xterm upgrade renamed or minified it")
    except OSError as e:
        check(False, "xterm terminal typing timer is readable", str(e))

    # server.js appends its own <script> to workbench.html at every start, by
    # matching the configuration element the page carries, and three things reach
    # the editor only that way: the trusted-domain list that decides whether a
    # link opens without a confirmation, the extension recommendation that offers
    # the Python formatter, and the theme a page load starts on. None can travel
    # in product.json, because the product the workbench consults is inlined into
    # its bundle at build time and the one the server hands the page at runtime
    # carries three keys; the theme is read from the page's own storage.
    #
    # The match is a literal, so a page whose element is written differently is
    # left untouched, and the failure is silent by design: the bootstrap logs and
    # carries on rather than refusing to start over a page it did not recognise.
    # That is right at runtime and wrong at build time, which is why the question
    # is asked here, exactly as it is for callback.html above. Keep this string in
    # step with the anchor in extendWorkbenchPage in assets/server.js.
    workbench_anchor = (
        '<meta id="vscode-workbench-web-configuration" '
        'data-settings="{{WORKBENCH_WEB_CONFIGURATION}}">'
    )
    workbench_html = tree / "out/vs/code/browser/workbench/workbench.html"
    try:
        carries_anchor = workbench_anchor in workbench_html.read_text(errors="replace")
    except OSError as e:
        carries_anchor = False
        check(False, "out/vs/code/browser/workbench/workbench.html is readable", str(e))
    else:
        check(carries_anchor,
              "workbench.html carries the configuration element server.js extends",
              "server.js could not add its scripts, so github.com would open behind a "
              "confirmation dialog, no formatter would ever be recommended and a "
              "light theme would start every page load dark; update the anchor in "
              "extendWorkbenchPage in assets/server.js to match the page")

    check_default_theme(tree)
    check_webview_pre_csp(tree)

    # The Mobile CSS block is appended to the packaged workbench.css at server
    # build time, and on 2026-08-15 its content changed (the Accounts/Manage
    # hide was removed) while the idempotency marker stayed the same. The
    # server tarball is rebuilt in place without the version moving, so a
    # workflow dispatched from a ref that predates the change would publish a
    # tree that passes every other check here and silently hides the section
    # again. Two assertions, one per failure direction: the marker missing
    # means the append never ran; the hide selector present means the block is
    # the old one. This runs on both sides (the build before publishing, the
    # fetch before packaging), so either end refuses the stale tree.
    wb_css = tree / "out/vs/code/browser/workbench/workbench.css"
    # exists() is inside the try for the same reason as the REQUIRED loop above: it
    # stats, and an unsearchable parent makes the stat itself raise. This was the
    # last unguarded one -- with out/ at mode 000 the earlier fixes reported their
    # failures and then this line still threw, so the run ended with a traceback
    # after two correct FAIL lines.
    css = None
    try:
        if wb_css.exists():
            css = wb_css.read_text(errors="replace")
        else:
            check(False, "out/vs/code/browser/workbench/workbench.css exists",
                  "the packaged web client is missing")
    except OSError as e:
        check(False, "workbench.css is readable", str(e))
    if css is not None:
        check("VSCodroid: Mobile-friendly" in css,
              "workbench.css carries the mobile menu overrides",
              "the Mobile CSS append did not run")
        check('aria-label="Manage"' not in css,
              "workbench.css does not hide Accounts/Manage",
              "built from a ref that predates the 2026-08-15 un-hide")

    # js-debug spawns its watchdog and its wait-for-debugger probe with an
    # environment that replaces the parent's, and on this platform the two
    # variables added by patch-js-debug-env.py are what lets either one start at
    # all: without a PATH the bare name `node` resolves to nothing, and without
    # LD_LIBRARY_PATH the binary it would have found cannot link. Neither failure
    # says anything. The spawn is stdio-ignored and unref'd, so what a user sees
    # is a debug session that starts, shows its toolbar, and never runs their
    # program.
    #
    # Counted rather than merely found: there are two such spawns and a build
    # that patched one of them is a debugger that attaches and then hangs at the
    # first breakpoint, which reads as a different bug entirely.
    boot = tree / "extensions/ms-vscode.js-debug/src/bootloader.js"
    sites = None
    try:
        if boot.exists():
            sites = boot.read_text(errors="replace").count(
                "LD_LIBRARY_PATH:process.env.LD_LIBRARY_PATH")
        else:
            check(False, "extensions/ms-vscode.js-debug/src/bootloader.js exists",
                  "the only debug adapter this build ships is missing")
    except OSError as e:
        check(False, "the js-debug bootloader is readable", str(e))
    if sites is not None:
        check(sites == 2,
              "js-debug helpers keep PATH and LD_LIBRARY_PATH",
              f"{sites} of 2 spawn sites carry them; run "
              "scripts/patch-js-debug-env.py, which the build calls")

    # Everything below asserts an effect of a patch or of a build-vscode-oss.sh
    # stage, so all of it is answered by one prior question: was this tree built
    # from what this checkout holds? A tree that predates the work is not a tree
    # whose branding was lost, and the two have to read differently or the next
    # person spends an afternoon hunting a regression that never happened.
    #
    # The signal is the manifest build-vscode-oss.sh writes into every tree it
    # produces (check-patch-fingerprints.py --write-manifest). Presence only:
    # which patches, and whether they have been edited since, is the sharper
    # question check-patch-fingerprints.py answers, and it needs patches/, which
    # this script deliberately does not take -- it also runs inside the build
    # container against a tree that is not next to a checkout.
    #
    # Absent, the patch-dependent checks are skipped rather than run and reported
    # as failures. They cannot pass on such a tree, so running them adds nine FAIL
    # lines (one for callback.html's branding, eight nls phrases) that all
    # describe the same one fact, each of them phrased as a regression.
    #
    # Stated in both directions. A silent pass left the reader of a green run
    # with no line saying the provenance question had been asked at all, which is
    # the one question that reframes every check below it. The label is worded as
    # presence for the same reason the paragraph above gives: this script never
    # sees patches/, so it cannot say WHICH patches, only that the tree names a
    # set. check-patch-fingerprints.py is where that claim is computed.
    check_branded_artwork(tree)

    manifest = present(tree / "vscodroid-patches.json", "vscodroid-patches.json")
    if manifest:
        check(True, "the tree records which patches built it")
    elif manifest is False and os.environ.get("ALLOW_UNADAPTED"):
        # A deliberately unadapted build has no patches to record, so demanding
        # the manifest here failed the build for doing exactly what was asked --
        # the Patch manifest step and the fingerprint check next to it already
        # obey this variable, and this sibling, which is what actually decides
        # the exit code, was left behind. Downgraded rather than skipped so the
        # tree's state still appears in the output.
        #
        # Safe on the fetch side, where the variable means nothing: a tree with
        # no manifest is refused there by check-patch-fingerprints.py, which
        # fetch-vscode-oss.sh and the Gradle packaging gate both run and which
        # honours no such escape hatch.
        print("  note    no vscodroid-patches.json, and ALLOW_UNADAPTED is set: "
              "this tree was built without the patches on purpose")
    elif manifest is False:
        check(False, "the tree records which patches built it",
              "no vscodroid-patches.json at the tree root, so this tree predates "
              "them (or was built with ALLOW_UNADAPTED). The callback branding "
              "and nls checks are skipped: they describe what those patches do, "
              "and nothing here says the branding was lost. Rebuild the server "
              "with the \"Build Code - OSS server\" workflow and refetch.")

    # Two redistribution claims that hold for a tree of ANY age, so they run
    # before the gate below rather than inheriting it. Neither is a patch effect:
    # build-vscode-oss.sh's "Callback page" stage strips the embedded logo and its
    # Prune stage strips the sourceMappingURL comments, and both sit outside the
    # patches guard, so an ALLOW_UNADAPTED tree and a tarball predating the
    # manifest are exactly the trees these two have something to say about. Below
    # the gate they could only ever fire on a tree that already carried one.
    callback = tree / "out/vs/code/browser/workbench/callback.html"
    page = None
    try:
        if callback.exists():
            page = callback.read_text(errors="replace")
        else:
            check(False, "out/vs/code/browser/workbench/callback.html exists",
                  "the OAuth callback page is missing")
    except OSError as e:
        check(False, "callback.html is readable", str(e))
    if page is not None:
        # The VS Code logo travelled in this page as a 150 KB base64 PNG, and the
        # page is rendered in the user's own browser at the end of every extension
        # sign-in, so the image is displayed and redistributed rather than merely
        # present. This is the half of the strip that runs on the fetch side,
        # where nothing else would notice a tarball built before that stage.
        check("data:image" not in page, "callback.html embeds no image",
              "this is upstream's VS Code logo; it cannot be redistributed here")

    # The minify task ends every bundle with a sourceMappingURL comment naming
    # main.vscode-cdn.net. The .map files it points at are filtered out of the
    # package, so what a device gets is a Microsoft service URL sitting inside a
    # tree whose stated job is to carry none. build-vscode-oss.sh's Prune stage
    # strips them; this is the half that runs on the fetch side, where a tarball
    # built before that stage arrives with the right name and a digest that
    # verifies. The strip's own assertion cannot cover that, and this one cannot
    # cover a minifier that stops emitting the comment on its own line, so both
    # exist: the build refuses what it could not strip, and this refuses what
    # reached it unstripped either way.
    #
    # The whole tree, not the out/ subtree the strip walks. What is claimed here
    # is an absence in a redistributed artifact, and scoping the walk to the
    # subtree the strip touches made it a claim the walk could not check:
    # measured on this tree, out/ carries the URL nowhere and
    # extensions/copilot/dist/extension.js carries it once, as
    # `await t.fetch("https://main.vscode-cdn.net/extensions/copilotChat.json")`.
    # That is a live request to a Microsoft service rather than an inert
    # sourceMappingURL comment, and it was the single occurrence in the tree that
    # the narrow walk could not see.
    #
    # Copilot is exempted by name rather than by a filter that happens to miss
    # it. The extension is Microsoft's own, it ships as the chat provider, and
    # fetching its own configuration is what it does; there is no version of this
    # tree that carries Copilot and not that URL. Stating the exception keeps the
    # line true for everything this build produces, and a NEW file naming that
    # host anywhere else now fails instead of being out of scope.
    #
    # That host only, which is why the label names it. The webview machinery
    # names `vscode-cdn.net` hosts of its own and they are deliberate: measured
    # with `grep -rhoE '[a-z0-9.*{}-]*vscode-cdn\.net'` over the packaged tree
    # under android/app/src/main/assets/vscode-reh, 5 occurrences in 4 files
    # outside extensions/copilot and not one of them `main.`, being the webview
    # CSP `frame-src` entry in out/server-main.js, the `{{uuid}}.vscode-cdn.net`
    # webviewContentExternalBaseUrlTemplate default in workbench.js, and the bare
    # host that builds `vscode-resource.vscode-cdn.net` in workbench.js and in
    # both extension host bundles. Those are the addresses
    # VSCodroidWebViewClient's shouldInterceptRequest answers locally; the
    # workbench hardcodes them and product.json cannot reach them, so a tree
    # stripped of them would render no webview at all. Widening this walk to
    # every `vscode-cdn.net` would fail every build there is.
    #
    # 11,749 .js/.css files, 217 MiB, 0.6s on the packaged tree. The walk above
    # already listed them, so only the reads are new.
    copilot = tree / "extensions/copilot"
    carrying = []
    for path in candidates:
        # Regular files only, the same guard the ELF walk above applies and for
        # the same two reasons: tar restores symlinks and special files, so a
        # broken symlink named *.js would be read as a failure it is not, and a
        # FIFO named *.js would block the gate on the open. The packaged tree has
        # no symlinks today, which is why this is a guard rather than a fix.
        try:
            if not path.is_file() or path.is_symlink():
                continue
        except OSError as e:
            check(False, f"{path.relative_to(tree)} could not be examined", str(e))
            continue
        if path.suffix not in (".js", ".css") or copilot in path.parents:
            continue
        try:
            if b"main.vscode-cdn.net" in path.read_bytes():
                carrying.append(str(path.relative_to(tree)))
        except OSError as e:
            check(False, f"{path.relative_to(tree)} could not be read", str(e))
    check(not carrying,
          "no sourceMappingURL host (main.vscode-cdn.net) outside the Copilot extension",
          f"{len(carrying)} carrying main.vscode-cdn.net, "
          f"starting with {', '.join(carrying[:3])}")

    # Everything after this return depends on the patches, and a check appended
    # after it inherits that whether or not it should. A check that a tree of ANY
    # age must pass belongs ABOVE this line.
    if not manifest:
        return 1 if failed else 0

    # Product naming outside product.json, which is where the branding overlay
    # stops looking. Both of these are user-facing: the OAuth callback page is
    # rendered in the user's own browser at the end of every extension sign-in,
    # and the nls bundle carries the strings the workbench shows on its onboarding
    # screen and after installing an extension.
    #
    # Asserted as absences of the exact strings patches 0006 and 0011 rewrite, not
    # as a sweep for "VS Code": 140 other shipped strings mention Microsoft's
    # product nominatively, describing its extension API and its gallery, and
    # renaming those would make them false. See the header of patches/0011.
    if page is not None:
        check("Visual Studio Code" not in page, "callback.html is branded",
              "the sign-in page the system browser renders still names Microsoft's product")
        check("window.top === window.self" in page,
              "callback.html refuses to store or relay when framed",
              "a framed /callback load can write to the editor origin's localStorage")

    if server_main.exists():
        try:
            server_text = server_main.read_text(errors="replace")
        except OSError as e:
            check(False, "out/server-main.js is readable for callback policy", str(e))
        else:
            check("frame-ancestors 'none';" in server_text,
                  "server-main.js refuses to frame the callback page",
                  "_handleCallback is missing frame-ancestors 'none';")

    nls_bundle = tree / "out/nls.messages.js"
    messages = None
    try:
        if nls_bundle.exists():
            messages = nls_bundle.read_text(errors="replace")
        else:
            check(False, "out/nls.messages.js exists", "the string bundle is missing")
    except OSError as e:
        check(False, "nls.messages.js is readable", str(e))
    if messages is not None:
        for phrase in ("Welcome to VS Code",
                       "Welcome to Visual Studio Code",
                       "reload Visual Studio Code",
                       "reloading VS Code",
                       "Get Started with VS Code for the Web",
                       "Setup VS Code Web",
                       "VS Code accessible",
                       "Setup VS Code Accessibility"):
            check(phrase not in messages, f"no shipped string says {phrase!r}",
                  "patch 0011 no longer covers it, or upstream reintroduced it elsewhere")

    return 1 if failed else 0


def self_test() -> int:
    """Hand main() a tree missing the Copilot CLI licence, then one carrying it;
    then a tree without the helpers the Prune stage removes, and one with them;
    then a default theme spelled the old way, and the id the tree contributes.

    A required path that is never absent in a real tree is a rule whose
    refusal nobody has seen fire, and a rule that has stopped firing prints
    what a clean tree prints. The same holds for a pruned path that is never
    present. The trees here are otherwise empty, so every other check fails
    too; only the lines about these paths are read.
    """
    import contextlib
    import io
    import tempfile

    global failed
    rel = "extensions/copilot/node_modules/@github/copilot/LICENSE.md"
    with tempfile.TemporaryDirectory() as tmp:
        tree = pathlib.Path(tmp)
        for present, want in ((False, f"FAIL    {rel}"),
                              (True, "ok      @github/copilot LICENSE.md is the "
                                     "GitHub Copilot CLI License")):
            if present:
                (tree / rel).parent.mkdir(parents=True)
                (tree / rel).write_text("GitHub Copilot CLI License\n\n"
                                        "2. Redistribution Rights and Conditions\n"
                                        "   You include a copy of this License and "
                                        "retain all applicable notices.\n")
            out = io.StringIO()
            failed = False
            with contextlib.redirect_stdout(out):
                main(tree)
            if want not in out.getvalue():
                print(f"  FAIL   self-test: with the licence "
                      f"{'present' if present else 'absent'}, no line read {want!r}")
                return 1
    print("  ok     self-test: the Copilot CLI licence is required and read")

    with tempfile.TemporaryDirectory() as tmp:
        tree = pathlib.Path(tmp)
        package = tree / COPILOT_PACKAGE
        for name in COPILOT_PACKAGE_FILES:
            (package / name).parent.mkdir(parents=True, exist_ok=True)
            (package / name).write_text("x")
        label = f"@github/copilot holds its {len(COPILOT_PACKAGE_FILES)} files and no other"
        lost = "definitions/task.agent.yaml"
        for change, want in (
            (lambda: None, f"ok      {label}"),
            (lambda: (package / lost).unlink(), f"FAIL    {label}  1 missing: {lost}"),
            (lambda: (package / lost).write_text("x"), f"ok      {label}"),
            (lambda: (package / "definitions/one-more.agent.yaml").write_text("x"),
             f"FAIL    {label}  1 not in the list: definitions/one-more.agent.yaml"),
        ):
            change()
            out = io.StringIO()
            failed = False
            with contextlib.redirect_stdout(out):
                main(tree)
            if want not in out.getvalue():
                print(f"  FAIL   self-test: no line read {want!r}")
                return 1
    print("  ok     self-test: a Copilot package short of a file, or with one more, is refused")

    with tempfile.TemporaryDirectory() as tmp:
        tree = pathlib.Path(tmp)
        for carrying, verdict in ((False, "ok      no "), (True, "FAIL    no ")):
            if carrying:
                for rel in PRUNED:
                    (tree / rel).mkdir(parents=True)
                    (tree / rel / "helper").write_bytes(b"MZ")
            out = io.StringIO()
            failed = False
            with contextlib.redirect_stdout(out):
                main(tree)
            unread = [verdict + rel for rel in PRUNED if verdict + rel not in out.getvalue()]
            if unread:
                print(f"  FAIL   self-test: with the pruned helpers "
                      f"{'present' if carrying else 'absent'}, no line read {unread[0]!r}")
                return 1
    print("  ok     self-test: a tree still carrying the pruned helpers is refused")

    with tempfile.TemporaryDirectory() as tmp:
        tree, bundled = pathlib.Path(tmp, "tree"), pathlib.Path(tmp, "bundled")
        (tree / "extensions/theme-defaults").mkdir(parents=True)
        (tree / "extensions/theme-defaults/package.json").write_text(json.dumps(
            {"contributes": {"themes": [{"id": "Dark Modern", "label": "%darkModern%"}]}}))
        welcome = bundled / "vscodroid.vscodroid-welcome-1.0.0"
        welcome.mkdir(parents=True)
        for name, verdict in (("Default Dark Modern", "FAIL    "), ("Dark Modern", "ok      ")):
            (welcome / "package.json").write_text(json.dumps(
                {"contributes": {"configurationDefaults": {"workbench.colorTheme": name}}}))
            want = f"{verdict}{welcome.name} makes the default theme"
            out = io.StringIO()
            with contextlib.redirect_stdout(out):
                check_default_theme(tree, bundled)
            if want not in out.getvalue():
                print(f"  FAIL   self-test: with the default theme {name!r}, no line read {want!r}")
                return 1
    print("  ok     self-test: a default theme the tree does not contribute is refused")
    with tempfile.TemporaryDirectory() as tmp:
        tree = pathlib.Path(tmp)
        library = tree / "node_modules/@xterm/xterm/lib/xterm.js"
        library.parent.mkdir(parents=True)
        for member, label in (
            ("_textareaChangeTimer", "xterm retains the terminal typing timer member"),
            ("_compositionPosition.end", "xterm retains the terminal composition end member"),
            ("_isSendingComposition", "xterm retains the terminal composition send member"),
        ):
            for text, verdict in ((member, "ok      "), ("renamedMember", "FAIL    ")):
                library.write_text(text)
                out = io.StringIO()
                failed = False
                with contextlib.redirect_stdout(out):
                    main(tree)
                if verdict + label not in out.getvalue():
                    print(f"  FAIL   self-test: {label} rename was not detected")
                    return 1
    print("  ok     self-test: xterm timer, composition end and composition send member renames are refused")
    with tempfile.TemporaryDirectory() as tmp:
        tree = pathlib.Path(tmp)
        pre_index = tree / "out/vs/workbench/contrib/webview/browser/pre/index.html"
        pre_index.parent.mkdir(parents=True)
        script_body = "\n\t\tconst disableServiceWorker = true;\n\t"
        good_hash = base64.b64encode(hashlib.sha256(script_body.encode("utf-8")).digest()).decode("ascii")
        bad_hash = base64.b64encode(hashlib.sha256(b"different").digest()).decode("ascii")
        csp_cases = (
            (
                "unsafe-inline",
                f"<head><meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; script-src 'unsafe-inline' 'self';\"></head>"
                f"<body><script type=\"module\">{script_body}</script></body>",
                ("FAIL    webview pre/index.html CSP script-src omits 'unsafe-inline'",),
            ),
            (
                "wrong hash",
                f"<head><meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; script-src 'sha256-{bad_hash}' 'self';\"></head>"
                f"<body><script type=\"module\">{script_body}</script></body>",
                (
                    "ok      webview pre/index.html CSP script-src omits 'unsafe-inline'",
                    "FAIL    webview pre/index.html CSP script-src SHA-256 matches inline script",
                ),
            ),
            (
                "valid hash",
                f"<head><meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; script-src 'sha256-{good_hash}' 'self';\"></head>"
                f"<body><script type=\"module\">{script_body}</script></body>",
                (
                    "ok      webview pre/index.html CSP script-src omits 'unsafe-inline'",
                    "ok      webview pre/index.html CSP script-src SHA-256 matches inline script",
                ),
            ),
        )
        for case_name, html, wants in csp_cases:
            pre_index.write_text(html, encoding="utf-8")
            out = io.StringIO()
            failed = False
            with contextlib.redirect_stdout(out):
                check_webview_pre_csp(tree)
            text = out.getvalue()
            for want in wants:
                if want not in text:
                    print(f"  FAIL   self-test: webview pre/index.html CSP case {case_name!r} missing {want!r}:\n{text}")
                    return 1
            if case_name == "valid hash" and failed:
                print(f"  FAIL   self-test: webview pre/index.html valid hash case failed:\n{text}")
                return 1
            if case_name != "valid hash" and not failed:
                print(f"  FAIL   self-test: webview pre/index.html {case_name!r} case unexpectedly passed:\n{text}")
                return 1
    failed = False
    print("  ok     self-test: webview pre/index.html CSP rejects unsafe-inline and wrong hashes and accepts valid hashes")

    with tempfile.TemporaryDirectory() as tmp:
        tree = pathlib.Path(tmp)
        for carrying, want in (
            (False, "ok      no extensions/copilot in base APK server tree"),
            (True, "FAIL    no extensions/copilot in base APK server tree"),
        ):
            if carrying:
                (tree / "extensions/copilot").mkdir(parents=True)
                (tree / "extensions/copilot/package.json").write_text("{}")
            out = io.StringIO()
            failed = False
            with contextlib.redirect_stdout(out):
                main(tree, without_copilot=True)
            if want not in out.getvalue():
                print(f"  FAIL   self-test: --without-copilot with copilot "
                      f"{'present' if carrying else 'absent'}, no line read {want!r}")
                return 1
            if "FAIL    extensions/copilot/node_modules/@github/copilot/LICENSE.md" in out.getvalue():
                print("  FAIL   self-test: --without-copilot still demanded bundled Copilot LICENSE.md")
                return 1
    print("  ok     self-test: --without-copilot refuses bundled extensions/copilot and skips bundled Copilot checks")

    with tempfile.TemporaryDirectory() as tmp:
        copilot_dir = pathlib.Path(tmp)
        (copilot_dir / "package.json").write_text('{"name":"copilot-chat","version":"0.69.0"}')
        package = copilot_dir / "node_modules/@github/copilot"
        for name in COPILOT_PACKAGE_FILES:
            (package / name).parent.mkdir(parents=True, exist_ok=True)
            (package / name).write_text("x")
        (package / "LICENSE.md").write_text(
            "GitHub Copilot CLI License\n\n"
            "2. Redistribution Rights and Conditions\n"
            "   You include a copy of this License and retain all applicable notices.\n"
        )
        elf = bytearray(64)
        elf[0:4] = b"\x7fELF"
        struct.pack_into("<H", elf, 18, AARCH64)
        for bin_rel in (
            "sdk/prebuilds/linux-arm64/cli-native.node",
            "sdk/prebuilds/linux-arm64/runtime.node",
            "sdk/ripgrep/bin/linux-arm64/rg",
        ):
            (package / bin_rel).write_bytes(elf)
        out = io.StringIO()
        failed = False
        with contextlib.redirect_stdout(out):
            status = copilot_only(copilot_dir)
        if status != 0:
            print(f"  FAIL   self-test: --copilot-only rejected valid Copilot tree:\n{out.getvalue()}")
            return 1
        (package / "definitions/task.agent.yaml").unlink()
        out = io.StringIO()
        failed = False
        with contextlib.redirect_stdout(out):
            status = copilot_only(copilot_dir)
        if status == 0 or "1 missing: definitions/task.agent.yaml" not in out.getvalue():
            print(f"  FAIL   self-test: --copilot-only accepted incomplete Copilot tree:\n{out.getvalue()}")
            return 1
    failed = False
    print("  ok     self-test: --copilot-only verifies standalone Copilot package tree")
    return 0


if __name__ == "__main__":
    args = sys.argv[1:]
    if args == ["--self-test"]:
        sys.exit(self_test())
    without_copilot = False
    copilot_mode = False
    if len(args) == 2 and args[0] == "--without-copilot":
        without_copilot = True
        target = args[1]
    elif len(args) == 2 and args[0] == "--copilot-only":
        copilot_mode = True
        target = args[1]
    elif len(args) == 1 and not args[0].startswith("-"):
        target = args[0]
    else:
        print(
            "usage: verify-server-tree.py [--without-copilot | --copilot-only] <dir> | --self-test",
            file=sys.stderr,
        )
        sys.exit(2)
    root = pathlib.Path(target)
    if not root.is_dir():
        print(f"  FAIL    {root} is not a directory", file=sys.stderr)
        sys.exit(1)
    if copilot_mode:
        sys.exit(copilot_only(root))
    sys.exit(main(root, without_copilot=without_copilot))
