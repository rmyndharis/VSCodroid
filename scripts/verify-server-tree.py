#!/usr/bin/env python3
"""Check that a vscode-reh server tree is the one this app can actually run.

Used from both ends of the pivot: build-vscode-oss.sh runs it on what gulp
produced, and fetch-vscode-oss.sh runs it on what was downloaded. Same checks
either side, because the failures it catches are the ones that survive every
other gate and only show up on a device.

    verify-server-tree.py <tree>
    verify-server-tree.py --without-copilot <tree>
    verify-server-tree.py --copilot-only <copilot-dir>
    verify-server-tree.py --update-webview-csp <file>
    verify-server-tree.py --self-test
"""

import base64
import hashlib
from html.parser import HTMLParser
import json
import os
import pathlib
import re
import stat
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
# From Code - OSS 1.150.0, extensions/copilot is MIT-licensed and no longer
# depends on @github/copilot (the Agent Host Copilot runtime moved to the
# server's @microsoft/copilot-sdk package, which Prune removes because patch
# 0020 disables Agent Host on Android).
COPILOT_REQUIRED = [
    "extensions/copilot/package.json",
    "extensions/copilot/dist/extension.js",
    "extensions/copilot/LICENSE.txt",
]

REQUIRED = BASE_REQUIRED + COPILOT_REQUIRED

# Helper programs nothing on Android can start, which build-vscode-oss.sh's
# Prune stage removes; its comment says why each is unreachable.
PRUNED = (
    "node_modules/@microsoft/mxc-sdk/bin",
    "node_modules/@vscode/sandbox-runtime/vendor/seccomp/x64",
)

failed = False


def check(ok, label, detail=""):
    global failed
    print(f"  {'ok     ' if ok else 'FAIL   '} {label}{'' if ok else '  ' + detail}")
    if not ok:
        failed = True


def present(path, label):
    """Like Path.exists(), reporting EACCES/other OSError instead of swallowing or raising.

    In Python 3.12+, Path.exists() swallows PermissionError and returns False, so
    an unreadable tree root or unsearchable parent would silently turn an absence
    check into a false ok. Calling os.stat() directly distinguishes genuine
    absence (ENOENT/ENOTDIR) from permission or I/O errors and reports a FAIL
    line instead of raising or silently passing. None means "could not tell".
    """
    try:
        os.stat(path)
        return True
    except (FileNotFoundError, NotADirectoryError):
        return False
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


def _parse_webview_pre_csp(html: str):
    """Return `(inline_scripts, directives, expected_hashes)` across all CSP meta policies."""
    parser = _WebviewCspParser()
    parser.feed(html)
    parser.close()

    directives: list[tuple[str, list[str], bool]] = []
    for content in parser.csp_contents:
        for policy in content.split(","):
            seen_in_policy: dict[str, list[str]] = {}
            for directive in policy.split(";"):
                parts = directive.strip().split()
                if not parts:
                    continue
                name = parts[0].lower()
                if name in ("script-src", "script-src-elem", "default-src") and name not in seen_in_policy:
                    seen_in_policy[name] = parts[1:]
            effective_name = (
                "script-src-elem" if "script-src-elem" in seen_in_policy
                else (
                    "script-src" if "script-src" in seen_in_policy
                    else ("default-src" if "default-src" in seen_in_policy else None)
                )
            )
            for name, tokens in seen_in_policy.items():
                if name == "default-src" and effective_name != "default-src":
                    continue
                directives.append((name, tokens, name == effective_name))

    expected_hashes = [
        f"'sha256-{base64.b64encode(hashlib.sha256(body.encode('utf-8')).digest()).decode('ascii')}'"
        for body in parser.inline_scripts
    ]
    return parser.inline_scripts, directives, expected_hashes


def check_webview_pre_csp(tree):
    """Verify webview pre/index.html pins its inline script by exact SHA-256 without 'unsafe-inline'."""
    rel = "out/vs/workbench/contrib/webview/browser/pre/index.html"
    path = tree / rel
    try:
        html = path.read_text(encoding="utf-8")
    except OSError as e:
        check(False, f"{rel} is readable", str(e))
        return

    _, directives, expected_hashes = _parse_webview_pre_csp(html)
    if not directives:
        check(False, "webview pre/index.html CSP script-src omits 'unsafe-inline'",
              "no <meta http-equiv=\"Content-Security-Policy\"> script-src, script-src-elem, or default-src directive found")
        check(False, "webview pre/index.html CSP script-src SHA-256 matches inline script",
              "no <meta http-equiv=\"Content-Security-Policy\"> script-src, script-src-elem, or default-src directive found")
        return

    unsafe_directives = [
        name for name, tokens, _ in directives
        if "'unsafe-inline'" in [tok.lower() for tok in tokens]
    ]
    check(not unsafe_directives,
          "webview pre/index.html CSP script-src omits 'unsafe-inline'",
          f"{', '.join(dict.fromkeys(unsafe_directives))} permits 'unsafe-inline'; "
          "pin the inline script by exact SHA-256 in patch 0005")

    ok_hashes = bool(expected_hashes)
    found_hashes: list[str] = []
    for name, tokens, is_effective in directives:
        declared = [
            "'sha256-" + tok[8:]
            for tok in tokens
            if tok[:8].lower() == "'sha256-" and tok.endswith("'")
        ]
        if is_effective or declared:
            found_hashes.extend(declared)
        if is_effective and set(declared) != set(expected_hashes):
            ok_hashes = False
        elif not is_effective and declared and set(declared) != set(expected_hashes):
            ok_hashes = False
    check(ok_hashes,
          "webview pre/index.html CSP script-src SHA-256 matches inline script",
          f"expected {expected_hashes or ['<no inline script>']}, found {found_hashes or ['<none>']}")


def update_webview_csp(index_path: pathlib.Path) -> int:
    """Update the single inline-script sha256 token in webview pre/index.html."""
    try:
        html = index_path.read_text(encoding="utf-8")
    except OSError as e:
        print(f"  ERROR: {index_path}: {e}", file=sys.stderr)
        return 1

    inline_scripts, directives, expected_hashes = _parse_webview_pre_csp(html)
    if len(inline_scripts) != 1:
        print(
            f"  ERROR: {index_path} must hold 1 inline <script>, found {len(inline_scripts)}",
            file=sys.stderr,
        )
        return 1
    if not directives:
        print(f"  ERROR: {index_path} has no CSP script-src directive", file=sys.stderr)
        return 1
    if any("'unsafe-inline'" in [tok.lower() for tok in tokens] for _, tokens, _ in directives):
        print(f"  ERROR: {index_path} script-src permits 'unsafe-inline'", file=sys.stderr)
        return 1
    declared_hashes = list(dict.fromkeys(
        tok
        for _, tokens, _ in directives
        for tok in tokens
        if tok[:8].lower() == "'sha256-" and tok.endswith("'")
    ))
    if len(declared_hashes) != 1:
        print(
            f"  ERROR: {index_path} script-src must hold 1 'sha256-...' token, found {declared_hashes}",
            file=sys.stderr,
        )
        return 1

    old_hash = declared_hashes[0]
    new_hash = expected_hashes[0]
    if html.count(old_hash) != 1:
        print(
            f"  ERROR: expected 1 occurrence of {old_hash} in {index_path}, found {html.count(old_hash)}",
            file=sys.stderr,
        )
        return 1

    index_path.write_text(html.replace(old_hash, new_hash, 1), encoding="utf-8")
    print(f"  updated webview CSP script-src hash to {new_hash}")
    return 0


RULE_NESTING_AT_RULES = frozenset({
    "@media",
    "@supports",
    "@container",
    "@layer",
    "@scope",
    "@document",
    "@starting-style",
    "@keyframes",
    "@-webkit-keyframes",
})


CLASS_TOKEN_RE = re.compile(r"\.(?:--|-?[A-Za-z_])[\w-]*")

_JS_REGEX_PREV_KEYWORDS = frozenset({
    "return", "typeof", "void", "delete", "throw", "case",
    "in", "instanceof", "new", "else", "yield", "await", "of", "do", "default",
})
_JS_CTRL_PAREN_KEYWORDS = frozenset({"if", "while", "for", "with"})
_JS_BLOCK_PAREN_KEYWORDS = frozenset({"switch", "catch"})
_JS_EXPR_BRACE_KEYWORDS = frozenset({
    "return", "throw", "yield", "await", "typeof", "void", "delete",
    "in", "instanceof", "new", "of", "default",
})
_JS_REGEX_PREV_CHARS = frozenset("([{,;:=!?&|^~+-*%<>")
_JS_REGEX_PREV_SIGS = frozenset({"", "{block", "}block", ")ctrl", "=>", "??", ":expr", "/"})
_JS_EXPR_BRACE_PREV_SIGS = frozenset({
    "(", "[", ",", "=", "?", "??", ":expr", "+", "-", "*", "%", "&", "|", "^", "!", "~", "<", ">", "/",
})


def _skip_css_url(css: str, i: int) -> int:
    """Advance past a `url(...)` value starting at `i` (right at `url(`)."""
    n = len(css)
    i += 4
    depth = 1
    while i < n and depth > 0:
        c = css[i]
        if c in ("'", '"'):
            q = c
            i += 1
            while i < n:
                if css[i] == "\\":
                    i += 2
                    continue
                if css[i] == q:
                    i += 1
                    break
                i += 1
        elif css.startswith("/*", i):
            end = css.find("*/", i + 2)
            i = n if end < 0 else end + 2
        elif c == "\\":
            i += 2
        elif c == "(":
            depth += 1
            i += 1
        elif c == ")":
            depth -= 1
            i += 1
        else:
            i += 1
    return i


def _strip_css_comments_strings_urls(css: str) -> str:
    """Return CSS with comments, string literals, and `url(...)` replaced by spaces."""
    out: list[str] = []
    i = 0
    n = len(css)
    while i < n:
        ch = css[i]
        if ch in ("'", '"'):
            quote = ch
            i += 1
            while i < n:
                if css[i] == "\\":
                    i += 2
                    continue
                if css[i] == quote:
                    i += 1
                    break
                i += 1
            out.append(" ")
            continue
        if css.startswith("/*", i):
            end = css.find("*/", i + 2)
            i = n if end < 0 else end + 2
            out.append(" ")
            continue
        if (
            css[i:i + 4].lower() == "url("
            and (i == 0 or not (css[i - 1].isalnum() or css[i - 1] in ("_", "-")))
        ):
            i = _skip_css_url(css, i)
            out.append(" ")
            continue
        out.append(ch)
        i += 1
    return "".join(out)


def _extract_js_string_segments(js: str) -> list[str]:
    """Extract string literals and template-literal static chunks from JS while skipping comments."""
    segments: list[str] = []
    n = len(js)

    def scan_code(start: int, stop_on_brace: bool) -> int:
        i = start
        brace_stack: list[str] = []
        paren_stack: list[str] = []
        ternary_depths: list[int] = [0]
        last_sig = ""
        last_ident = ""
        pending_for_await = False
        pending_fn = ""
        async_was_decl = False

        def can_start_regex() -> bool:
            if last_sig in _JS_REGEX_PREV_SIGS or last_sig in _JS_REGEX_PREV_CHARS:
                return True
            return last_ident in _JS_REGEX_PREV_KEYWORDS

        def update_sig(token: str, ident: str = "") -> None:
            nonlocal last_sig, last_ident, pending_for_await, pending_fn
            last_sig = token
            last_ident = ident
            if token != "a":
                pending_for_await = False
                if token != "*":
                    pending_fn = ""

        while i < n:
            ch = js[i]
            if ch.isspace():
                i += 1
                continue
            if ch == "/":
                nxt = js[i + 1] if i + 1 < n else ""
                if nxt == "/":
                    nl = js.find("\n", i + 2)
                    i = n if nl < 0 else nl + 1
                    continue
                if nxt == "*":
                    end = js.find("*/", i + 2)
                    i = n if end < 0 else end + 2
                    continue
                if can_start_regex():
                    j = i + 1
                    in_class = False
                    closed = False
                    while j < n:
                        rc = js[j]
                        if rc == "\\":
                            j += 2
                            continue
                        if rc in ("\n", "\r"):
                            break
                        if rc == "[":
                            in_class = True
                        elif rc == "]" and in_class:
                            in_class = False
                        elif rc == "/" and not in_class:
                            j += 1
                            closed = True
                            break
                        j += 1
                    if closed:
                        while j < n and js[j].isalpha():
                            j += 1
                        i = j
                        update_sig(")")
                        continue
                update_sig("/")
                i += 1
                continue
            if ch in ("'", '"'):
                quote = ch
                i += 1
                seg_start = i
                while i < n:
                    if js[i] == "\\":
                        i += 2
                        continue
                    if js[i] == quote:
                        segments.append(js[seg_start:i])
                        i += 1
                        break
                    i += 1
                else:
                    segments.append(js[seg_start:i])
                update_sig(quote)
                continue
            if ch == "`":
                i = scan_template(i + 1)
                update_sig("`")
                continue
            if ch == "(":
                if pending_fn == "decl":
                    paren_stack.append("fn_decl_params")
                elif pending_fn == "expr":
                    paren_stack.append("fn_expr_params")
                elif last_ident in _JS_CTRL_PAREN_KEYWORDS or pending_for_await:
                    paren_stack.append("ctrl")
                elif last_ident in _JS_BLOCK_PAREN_KEYWORDS:
                    paren_stack.append("block_head")
                else:
                    paren_stack.append("expr")
                ternary_depths.append(0)
                update_sig("(")
                i += 1
                continue
            if ch == ")":
                if len(ternary_depths) > 1:
                    ternary_depths.pop()
                kind = paren_stack.pop() if paren_stack else "expr"
                if kind == "ctrl":
                    update_sig(")ctrl")
                elif kind in ("block_head", "fn_decl_params"):
                    update_sig(")block")
                elif kind == "fn_expr_params":
                    update_sig(")fn_expr")
                else:
                    update_sig(")")
                i += 1
                continue
            if ch == "[":
                ternary_depths.append(0)
                update_sig("[")
                i += 1
                continue
            if ch == "]":
                if len(ternary_depths) > 1:
                    ternary_depths.pop()
                update_sig("]")
                i += 1
                continue
            if ch == "{":
                if last_sig == ")fn_expr":
                    brace_stack.append("fn_expr_body")
                    ternary_depths.append(0)
                    update_sig("{block")
                else:
                    is_expr = (
                        last_sig in _JS_EXPR_BRACE_PREV_SIGS
                        or last_ident in _JS_EXPR_BRACE_KEYWORDS
                        or (last_sig == ":" and bool(brace_stack) and brace_stack[-1] == "expr")
                    )
                    brace_stack.append("expr" if is_expr else "block")
                    ternary_depths.append(0)
                    update_sig("{" if is_expr else "{block")
                i += 1
                continue
            if ch == "}":
                if stop_on_brace and not brace_stack:
                    return i + 1
                if len(ternary_depths) > 1:
                    ternary_depths.pop()
                kind = brace_stack.pop() if brace_stack else "block"
                update_sig("}block" if kind == "block" else "}")
                i += 1
                continue
            if ch == "?":
                if i + 1 < n and js[i + 1] == "." and not (i + 2 < n and js[i + 2].isdigit()):
                    update_sig("?.")
                    i += 2
                    continue
                if i + 1 < n and js[i + 1] == "?":
                    update_sig("??")
                    i += 2
                    continue
                ternary_depths[-1] += 1
                update_sig("?")
                i += 1
                continue
            if ch == ":":
                if ternary_depths[-1] > 0:
                    ternary_depths[-1] -= 1
                    update_sig(":expr")
                else:
                    update_sig(":")
                i += 1
                continue
            if ch == ";":
                ternary_depths[-1] = 0
                update_sig(";")
                i += 1
                continue
            if ch.isalpha() or ch in ("_", "$"):
                j = i + 1
                while j < n and (js[j].isalnum() or js[j] in ("_", "$")):
                    j += 1
                ident = js[i:j]
                i = j
                if last_sig in (".", "?."):
                    update_sig("a", "")
                else:
                    in_stmt_pos = (
                        last_sig in ("", ";", "{block", "}block", ")ctrl")
                        or (last_sig == ":" and not (brace_stack and brace_stack[-1] == "expr"))
                        or last_ident in ("export", "default")
                    )
                    if ident == "await" and last_ident == "for":
                        update_sig("a", ident)
                        pending_for_await = True
                    elif ident == "async":
                        async_was_decl = in_stmt_pos
                        update_sig("a", ident)
                    elif ident == "function":
                        is_decl = in_stmt_pos or (last_ident == "async" and async_was_decl)
                        update_sig("a", ident)
                        pending_fn = "decl" if is_decl else "expr"
                    else:
                        saved_fn = pending_fn
                        update_sig("a", ident)
                        if saved_fn:
                            pending_fn = saved_fn
                continue
            if ch.isdigit():
                j = i + 1
                while j < n and (js[j].isalnum() or js[j] in (".", "_")):
                    j += 1
                i = j
                update_sig("0")
                continue
            two = js[i:i + 2]
            if two in ("++", "--", "=>"):
                update_sig(two)
                i += 2
                continue
            update_sig(ch)
            i += 1
        return i

    def scan_template(start: int) -> int:
        i = start
        seg_start = i
        while i < n:
            ch = js[i]
            if ch == "\\":
                i += 2
                continue
            if ch == "`":
                if i > seg_start:
                    segments.append(js[seg_start:i])
                return i + 1
            if ch == "$" and i + 1 < n and js[i + 1] == "{":
                if i > seg_start:
                    segments.append(js[seg_start:i])
                i = scan_code(i + 2, stop_on_brace=True)
                seg_start = i
                continue
            i += 1
        if i > seg_start:
            segments.append(js[seg_start:i])
        return i

    scan_code(0, stop_on_brace=False)
    return segments


def _extract_mobile_selectors(appended: str, *, strip_leading_comment: bool = True) -> list[str]:
    """Collect rule selector text from CSS while supporting CSS Nesting and ignoring declarations, comments, strings, and url()."""
    body = re.sub(r"^.*?\*/", "", appended, count=1, flags=re.S) if strip_leading_comment else appended
    selector_chunks: list[str] = []
    prelude: list[str] = []
    brace_stack: list[str] = []
    custom_prop_depth: int | None = None
    i = 0
    n = len(body)

    def in_selector_context() -> bool:
        return custom_prop_depth is None and (not brace_stack or brace_stack[-1] in ("at-rule", "rule"))

    while i < n:
        ch = body[i]
        if ch in ("'", '"'):
            quote = ch
            i += 1
            while i < n:
                if body[i] == "\\":
                    i += 2
                    continue
                if body[i] == quote:
                    i += 1
                    break
                i += 1
            if in_selector_context():
                prelude.append(" ")
            continue
        if body.startswith("/*", i):
            end = body.find("*/", i + 2)
            i = n if end < 0 else end + 2
            if in_selector_context():
                prelude.append(" ")
            continue
        if (
            body[i:i + 4].lower() == "url("
            and (i == 0 or not (body[i - 1].isalnum() or body[i - 1] in ("_", "-")))
        ):
            i = _skip_css_url(body, i)
            if in_selector_context():
                prelude.append(" ")
            continue
        if ch == "{":
            if custom_prop_depth is not None:
                brace_stack.append("decl")
            elif in_selector_context():
                header = "".join(prelude).strip()
                if header.startswith("@"):
                    at_match = re.match(r"^@[A-Za-z-]+", header)
                    at_name = at_match.group(0).lower() if at_match else ""
                    brace_stack.append("at-rule" if at_name in RULE_NESTING_AT_RULES else "decl")
                elif re.match(r"^--[\w-]*\s*:", header):
                    custom_prop_depth = len(brace_stack)
                    brace_stack.append("decl")
                elif not header:
                    brace_stack.append("decl")
                else:
                    selector_chunks.append(header)
                    brace_stack.append("rule")
            else:
                brace_stack.append("decl")
            prelude.clear()
            i += 1
            continue
        if ch == "}":
            if brace_stack:
                brace_stack.pop()
            if custom_prop_depth is not None and len(brace_stack) < custom_prop_depth:
                custom_prop_depth = None
            prelude.clear()
            i += 1
            continue
        if ch == ";":
            if custom_prop_depth is not None and len(brace_stack) == custom_prop_depth:
                custom_prop_depth = None
                prelude.clear()
            elif in_selector_context():
                prelude.clear()
            i += 1
            continue
        if in_selector_context():
            prelude.append(ch)
        i += 1
    return selector_chunks


def mobile_css_problems(css: str, workbench_js: str = "") -> list[str]:
    """Return one message per class token in appended mobile CSS absent from upstream styles."""
    marker = "VSCodroid: Mobile-friendly"
    if marker not in css:
        return []
    upstream, appended = css.split(marker, 1)
    selectors = " ".join(_extract_mobile_selectors(appended, strip_leading_comment=True))
    tokens = list(dict.fromkeys(CLASS_TOKEN_RE.findall(selectors)))
    if not tokens:
        return ["mobile CSS contains no selector classes to verify"]
    upstream_clean = _strip_css_comments_strings_urls(upstream)
    js_segments = _extract_js_string_segments(workbench_js) if workbench_js else []
    problems = []
    for token in tokens:
        escaped = re.escape(token)
        in_upstream = bool(re.search(r"(?<!\.)" + escaped + r"(?![\w-])", upstream_clean))
        in_js = any(
            re.search(r"(?<!\.)" + escaped + r"(?![\w-])", seg)
            for seg in js_segments
        )
        if not in_upstream and not in_js:
            problems.append(f"mobile CSS targets {token}, absent from upstream workbench styles")
    return problems


def check_copilot_package(copilot_root, label_prefix="extensions/copilot"):
    """Verify the built-in Copilot Chat extension bundle and MIT licence text."""
    for rel in ("package.json", "dist/extension.js", "LICENSE.txt"):
        label = f"{label_prefix}/{rel}" if label_prefix else rel
        found = present(copilot_root / rel, label)
        if found is not None:
            check(found, label)

    licence_path = copilot_root / "LICENSE.txt"
    terms = None
    try:
        if licence_path.exists():
            terms = licence_path.read_text(errors="replace")
    except OSError as e:
        check(False, "copilot LICENSE.txt is readable", str(e))
    if terms is not None:
        check("Permission is hereby granted, free of charge" in terms,
              "copilot LICENSE.txt carries the MIT grant",
              f"{len(terms)} bytes and missing the MIT permission notice")

    legacy_cli = copilot_root / "node_modules/@github/copilot"
    legacy_label = f"{label_prefix}/node_modules/@github/copilot" if label_prefix else "node_modules/@github/copilot"
    found_legacy = present(legacy_cli, legacy_label)
    if found_legacy is not None:
        check(not found_legacy, f"no legacy {legacy_label}",
              "@github/copilot was removed from extensions/copilot in Code - OSS 1.150.0")


def copilot_only(copilot_root):
    """Verify a standalone Copilot extension tree (for toolchain_copilot)."""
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
        is_known_native = path.suffix == ".node" or path.name == "rg"
        try:
            head = path.open("rb").read(64)
            if head[:4] != b"\x7fELF":
                if is_known_native and len(head) < 64:
                    check(False, f"{path.relative_to(copilot_root)} is {len(head)} bytes",
                          "truncated: too short to be an executable of any format")
                continue
            if len(head) < 64:
                check(False, f"{path.relative_to(copilot_root)} is {len(head)} bytes",
                      "truncated: too short to be an ELF64 executable")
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
    if not wrong:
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
    copilot_runtimes = []
    copilot_scope_unreadable = False
    for scope in ("@github", "@microsoft"):
        scope_rel = f"node_modules/{scope}"
        scope_dir = tree / scope_rel
        found = present(scope_dir, scope_rel)
        if found is None:
            copilot_scope_unreadable = True
            continue
        if not found:
            continue
        try:
            is_dir = stat.S_ISDIR(os.stat(scope_dir).st_mode)
        except OSError as e:
            check(False, f"{scope_rel} could not be checked", str(e))
            copilot_scope_unreadable = True
            continue
        if not is_dir:
            continue
        try:
            entries = sorted(os.listdir(scope_dir))
        except OSError as e:
            check(False, f"{scope_rel} could not be listed", str(e))
            copilot_scope_unreadable = True
            continue
        copilot_runtimes.extend(
            f"{scope_rel}/{name}" for name in entries if name.startswith("copilot-sdk-")
        )
    if not copilot_scope_unreadable or copilot_runtimes:
        check(not copilot_runtimes,
              "no agent host Copilot runtime packages",
              f"found {', '.join(copilot_runtimes)}; build-vscode-oss.sh's Prune stage removes them")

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
        if "VSCodroid: Mobile-friendly" in css:
            wb_js = tree / "out/vs/code/browser/workbench/workbench.js"
            js_text = ""
            try:
                if wb_js.exists():
                    js_text = wb_js.read_text(errors="replace")
            except OSError as e:
                check(False, "workbench.js is readable for mobile CSS check", str(e))
            css_problems = mobile_css_problems(css, js_text)
            if css_problems:
                for problem in css_problems:
                    check(False, problem)
            else:
                check(True, "workbench.css mobile overrides target upstream classes")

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
                       "to access all VS Code commands",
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
    rel = "extensions/copilot/LICENSE.txt"
    with tempfile.TemporaryDirectory() as tmp:
        tree = pathlib.Path(tmp)
        for is_present, want in ((False, f"FAIL    {rel}"),
                                 (True, "ok      copilot LICENSE.txt carries the MIT grant")):
            if is_present:
                (tree / rel).parent.mkdir(parents=True)
                (tree / rel).write_text("MIT License\n\nPermission is hereby granted, free of charge...\n")
            out = io.StringIO()
            failed = False
            with contextlib.redirect_stdout(out):
                main(tree)
            if want not in out.getvalue():
                print(f"  FAIL   self-test: with the licence "
                      f"{'present' if is_present else 'absent'}, no line read {want!r}")
                return 1
    print("  ok     self-test: the Copilot MIT licence is required and read")

    with tempfile.TemporaryDirectory() as tmp:
        tree = pathlib.Path(tmp)
        pkg = tree / "node_modules/@microsoft/copilot-sdk-linux-arm64"
        pkg.mkdir(parents=True)
        out = io.StringIO()
        failed = False
        with contextlib.redirect_stdout(out):
            main(tree)
        if "FAIL    no agent host Copilot runtime packages" not in out.getvalue():
            print("  FAIL   self-test: @microsoft/copilot-sdk-* runtime package was not refused")
            return 1
    print("  ok     self-test: unpruned @microsoft/copilot-sdk-* runtime packages are refused")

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
            (
                "script-src-elem unsafe-inline",
                f"<head><meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; script-src 'sha256-{good_hash}'; script-src-elem 'unsafe-inline';\"></head>"
                f"<body><script type=\"module\">{script_body}</script></body>",
                (
                    "FAIL    webview pre/index.html CSP script-src omits 'unsafe-inline'",
                    "FAIL    webview pre/index.html CSP script-src SHA-256 matches inline script",
                ),
            ),
            (
                "script-src-elem wrong hash",
                f"<head><meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; script-src 'sha256-{good_hash}';\"></head>"
                f"<head><meta http-equiv=\"Content-Security-Policy\" content=\"script-src-elem 'sha256-{bad_hash}';\"></head>"
                f"<body><script type=\"module\">{script_body}</script></body>",
                (
                    "ok      webview pre/index.html CSP script-src omits 'unsafe-inline'",
                    "FAIL    webview pre/index.html CSP script-src SHA-256 matches inline script",
                ),
            ),
            (
                "script-src-elem valid hash",
                f"<head><meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; script-src 'self'; script-src-elem 'sha256-{good_hash}' 'self';\"></head>"
                f"<body><script type=\"module\">{script_body}</script></body>",
                (
                    "ok      webview pre/index.html CSP script-src omits 'unsafe-inline'",
                    "ok      webview pre/index.html CSP script-src SHA-256 matches inline script",
                ),
            ),
            (
                "comma-separated second policy unsafe-inline via default-src",
                f"<head><meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; script-src 'sha256-{good_hash}', default-src 'unsafe-inline'\"></head>"
                f"<body><script type=\"module\">{script_body}</script></body>",
                (
                    "FAIL    webview pre/index.html CSP script-src omits 'unsafe-inline'",
                    "FAIL    webview pre/index.html CSP script-src SHA-256 matches inline script",
                ),
            ),
            (
                "comma-separated second policy wrong hash",
                f"<head><meta http-equiv=\"Content-Security-Policy\" content=\"script-src 'sha256-{good_hash}', script-src 'sha256-{bad_hash}'\"></head>"
                f"<body><script type=\"module\">{script_body}</script></body>",
                (
                    "ok      webview pre/index.html CSP script-src omits 'unsafe-inline'",
                    "FAIL    webview pre/index.html CSP script-src SHA-256 matches inline script",
                ),
            ),
            (
                "comma-separated both policies valid",
                f"<head><meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; script-src 'sha256-{good_hash}', default-src 'sha256-{good_hash}'\"></head>"
                f"<body><script type=\"module\">{script_body}</script></body>",
                (
                    "ok      webview pre/index.html CSP script-src omits 'unsafe-inline'",
                    "ok      webview pre/index.html CSP script-src SHA-256 matches inline script",
                ),
            ),
            (
                "default-src fallback unsafe-inline",
                f"<head><meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'unsafe-inline';\"></head>"
                f"<body><script type=\"module\">{script_body}</script></body>",
                (
                    "FAIL    webview pre/index.html CSP script-src omits 'unsafe-inline'",
                    "FAIL    webview pre/index.html CSP script-src SHA-256 matches inline script",
                ),
            ),
            (
                "default-src fallback none",
                f"<head><meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none';\"></head>"
                f"<body><script type=\"module\">{script_body}</script></body>",
                (
                    "ok      webview pre/index.html CSP script-src omits 'unsafe-inline'",
                    "FAIL    webview pre/index.html CSP script-src SHA-256 matches inline script",
                ),
            ),
            (
                "default-src fallback valid hash",
                f"<head><meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'sha256-{good_hash}';\"></head>"
                f"<body><script type=\"module\">{script_body}</script></body>",
                (
                    "ok      webview pre/index.html CSP script-src omits 'unsafe-inline'",
                    "ok      webview pre/index.html CSP script-src SHA-256 matches inline script",
                ),
            ),
            (
                "uppercase SHA256 valid hash",
                f"<head><meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; script-src 'SHA256-{good_hash}' 'self';\"></head>"
                f"<body><script type=\"module\">{script_body}</script></body>",
                (
                    "ok      webview pre/index.html CSP script-src omits 'unsafe-inline'",
                    "ok      webview pre/index.html CSP script-src SHA-256 matches inline script",
                ),
            ),
            (
                "uppercase SHA256 wrong hash",
                f"<head><meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; script-src 'SHA256-{bad_hash}' 'self';\"></head>"
                f"<body><script type=\"module\">{script_body}</script></body>",
                (
                    "ok      webview pre/index.html CSP script-src omits 'unsafe-inline'",
                    "FAIL    webview pre/index.html CSP script-src SHA-256 matches inline script",
                ),
            ),
        )
        passing_csp_cases = {
            "valid hash",
            "script-src-elem valid hash",
            "comma-separated both policies valid",
            "default-src fallback valid hash",
            "uppercase SHA256 valid hash",
        }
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
            if case_name in passing_csp_cases and failed:
                print(f"  FAIL   self-test: webview pre/index.html {case_name!r} case failed:\n{text}")
                return 1
            if case_name not in passing_csp_cases and not failed:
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
            if "FAIL    extensions/copilot/LICENSE.txt" in out.getvalue():
                print("  FAIL   self-test: --without-copilot still demanded bundled Copilot LICENSE.txt")
                return 1
    print("  ok     self-test: --without-copilot refuses bundled extensions/copilot and skips bundled Copilot checks")

    with tempfile.TemporaryDirectory() as tmp:
        copilot_dir = pathlib.Path(tmp)
        (copilot_dir / "package.json").write_text('{"name":"copilot-chat","version":"0.78.0"}')
        (copilot_dir / "dist").mkdir(parents=True)
        (copilot_dir / "dist/extension.js").write_text("module.exports = {};")
        (copilot_dir / "LICENSE.txt").write_text("MIT License\n\nPermission is hereby granted, free of charge...\n")
        out = io.StringIO()
        failed = False
        with contextlib.redirect_stdout(out):
            status = copilot_only(copilot_dir)
        if status != 0:
            print(f"  FAIL   self-test: --copilot-only rejected valid Copilot tree:\n{out.getvalue()}")
            return 1
        helper_bin = copilot_dir / "bin/helper"
        helper_bin.parent.mkdir(parents=True)
        helper_bin.write_bytes(b"\x7fELF" + b"\x00" * 14 + struct.pack("<H", 0x3E) + b"\x00" * 44)
        out = io.StringIO()
        failed = False
        with contextlib.redirect_stdout(out):
            status = copilot_only(copilot_dir)
        if status == 0 or "FAIL    bin/helper is x86-64, not aarch64" not in out.getvalue():
            print(f"  FAIL   self-test: --copilot-only accepted foreign x86-64 ELF without .node suffix:\n{out.getvalue()}")
            return 1
        helper_bin.write_bytes(b"\x7fELF" + b"\x00" * 14 + struct.pack("<H", AARCH64) + b"\x00" * 44)
        out = io.StringIO()
        failed = False
        with contextlib.redirect_stdout(out):
            status = copilot_only(copilot_dir)
        if status != 0 or "ok      1 native binaries in Copilot tree are aarch64" not in out.getvalue():
            print(f"  FAIL   self-test: --copilot-only rejected aarch64 ELF helper:\n{out.getvalue()}")
            return 1
        helper_bin.unlink()
        (copilot_dir / "dist/extension.js").unlink()
        out = io.StringIO()
        failed = False
        with contextlib.redirect_stdout(out):
            status = copilot_only(copilot_dir)
        if status == 0 or "FAIL    dist/extension.js" not in out.getvalue():
            print(f"  FAIL   self-test: --copilot-only accepted incomplete Copilot tree:\n{out.getvalue()}")
            return 1
    failed = False
    print("  ok     self-test: --copilot-only verifies standalone Copilot package tree")

    upstream_css = ".monaco-menu { color: inherit; }\n"
    mobile_rule = "\n/* VSCodroid: Mobile-friendly */\n.monaco-menu .missing-class { min-height: 44px; }\n"
    if not mobile_css_problems(upstream_css + mobile_rule):
        print("  FAIL   self-test: mobile_css_problems accepted an unknown selector class")
        return 1
    if mobile_css_problems(".monaco-menu .missing-class { color: inherit; }\n" + mobile_rule):
        print("  FAIL   self-test: mobile_css_problems rejected a class present upstream")
        return 1
    if not mobile_css_problems(upstream_css + "\n/* VSCodroid: Mobile-friendly */\n@media (max-width: 768px) { .monaco-menu .missing-media { min-height: 44px; } }\n"):
        print("  FAIL   self-test: mobile_css_problems missed an unknown selector nested in @media")
        return 1
    if mobile_css_problems(".monaco-menu .in-media { color: inherit; }\n/* VSCodroid: Mobile-friendly */\n@media (max-width: 768px) { .monaco-menu .in-media { min-height: 44px; } }\n"):
        print("  FAIL   self-test: mobile_css_problems rejected a valid selector nested in @media")
        return 1
    if not mobile_css_problems(upstream_css + '\n/* VSCodroid: Mobile-friendly */\n.monaco-menu { content: "}"; } .still-missing { color: red; }\n'):
        print("  FAIL   self-test: mobile_css_problems was fooled by '}' inside a CSS string")
        return 1
    if mobile_css_problems(upstream_css + '\n/* VSCodroid: Mobile-friendly */\n@font-face { src: url(font.woff2); }\n.monaco-menu { background: url(bg.png); }\n'):
        print("  FAIL   self-test: mobile_css_problems misread declaration url() or @font-face as a selector class")
        return 1
    if not mobile_css_problems(upstream_css + "\n/* VSCodroid: Mobile-friendly */\n/* nothing here */\n"):
        print("  FAIL   self-test: mobile_css_problems accepted empty selector tokens")
        return 1
    if not mobile_css_problems(".menu-item { color: inherit; }\n/* VSCodroid: Mobile-friendly */\n.menu { color: red; }\n"):
        print("  FAIL   self-test: mobile_css_problems accepted prefix-only upstream CSS match")
        return 1
    if not mobile_css_problems(upstream_css + "\n/* VSCodroid: Mobile-friendly */\n.menu { color: red; }\n", "const x = obj.menu; fn().menu; arr[0].menu; opt?.menu;"):
        print("  FAIL   self-test: mobile_css_problems accepted property-access JS match")
        return 1
    if mobile_css_problems(upstream_css + "\n/* VSCodroid: Mobile-friendly */\n.menu { color: red; }\n", 'el.className = ".menu";'):
        print("  FAIL   self-test: mobile_css_problems rejected valid class string in workbench_js")
        return 1
    if mobile_css_problems(upstream_css + "\n/* VSCodroid: Mobile-friendly */\n.submenu-indicator { color: red; }\n", 'E("span.submenu-indicator"+t)'):
        print("  FAIL   self-test: mobile_css_problems rejected tag-prefixed class string in workbench_js")
        return 1
    if not mobile_css_problems(upstream_css + "\n/* VSCodroid: Mobile-friendly */\n.comment-only { color: red; }\n", '// ".comment-only"\n/* ".comment-only" */\nconst t = `a ${obj.comment-only}`;'):
        print("  FAIL   self-test: mobile_css_problems accepted JS comment or template interpolation")
        return 1
    if mobile_css_problems(upstream_css + "\n/* VSCodroid: Mobile-friendly */\n.tpl-cls { color: red; }\n", 'const t = `div.tpl-cls ${extra}`;'):
        print("  FAIL   self-test: mobile_css_problems rejected template literal static class chunk")
        return 1
    if not mobile_css_problems("/* .fake-up */\n.a { content: \".fake-up\"; background: url(.fake-up); }\n/* VSCodroid: Mobile-friendly */\n.fake-up { color: red; }\n"):
        print("  FAIL   self-test: mobile_css_problems accepted comment/string/url in upstream CSS")
        return 1
    if not mobile_css_problems(upstream_css + "\n/* VSCodroid: Mobile-friendly */\n.monaco-menu { &.nested-missing { color: red; } @media (min-width: 1px) { .nested-media-missing { color: blue; } } }\n"):
        print("  FAIL   self-test: mobile_css_problems missed CSS Nesting selectors inside rule block")
        return 1
    if not mobile_css_problems(upstream_css + "\n/* VSCodroid: Mobile-friendly */\n.--custom-cls .-neg-cls { color: red; }\n"):
        print("  FAIL   self-test: mobile_css_problems missed leading-hyphen class tokens")
        return 1
    if mobile_css_problems(".--custom-cls .-neg-cls { color: inherit; }\n/* VSCodroid: Mobile-friendly */\n.--custom-cls .-neg-cls { color: red; }\n"):
        print("  FAIL   self-test: mobile_css_problems rejected valid leading-hyphen class tokens")
        return 1
    if mobile_css_problems(upstream_css + "\n/* VSCodroid: Mobile-friendly */\n.after-minus-regex { color: red; }\n", 'const x = a - /"/; const s = ".after-minus-regex";'):
        print("  FAIL   self-test: mobile_css_problems desynced on JS regex literal after '-'")
        return 1
    if mobile_css_problems(upstream_css + "\n/* VSCodroid: Mobile-friendly */\n.after-dec-div { color: red; }\n", 'const x = a-- / 2; const s = ".after-dec-div"; const y = 1 / 2;'):
        print("  FAIL   self-test: mobile_css_problems misread division after '--' as a JS regex literal")
        return 1
    if mobile_css_problems(upstream_css + "\n/* VSCodroid: Mobile-friendly */\n.after-spaced-minus { color: red; }\n", 'const x = a - - /"/; const s = ".after-spaced-minus";'):
        print("  FAIL   self-test: mobile_css_problems desynced on JS regex literal after spaced '- -'")
        return 1
    if mobile_css_problems(upstream_css + "\n/* VSCodroid: Mobile-friendly */\n.after-dec-minus { color: red; }\n", 'const x = a---/"/; const s = ".after-dec-minus";'):
        print("  FAIL   self-test: mobile_css_problems desynced on JS regex literal after '---'")
        return 1
    if mobile_css_problems(upstream_css + "\n/* VSCodroid: Mobile-friendly */\n.monaco-menu { --custom-block: { .fake-prop-cls { color: red; } }; }\n"):
        print("  FAIL   self-test: mobile_css_problems extracted fake selectors from a CSS custom-property block")
        return 1
    if mobile_css_problems(upstream_css + "\n/* VSCodroid: Mobile-friendly */\n.monaco-menu { --custom-block: { a } { .fake-after-block { color: red; } }; }\n"):
        print("  FAIL   self-test: mobile_css_problems extracted fake selectors from a second custom-property block")
        return 1
    if mobile_css_problems(upstream_css + "\n/* VSCodroid: Mobile-friendly */\n.monaco-menu { --custom-block: { a } .fake-between { .fake-nested { color: red; } } .also-fake; }\n"):
        print("  FAIL   self-test: mobile_css_problems extracted fake selectors after first '}' in custom-property value")
        return 1
    if not mobile_css_problems(upstream_css + "\n/* VSCodroid: Mobile-friendly */\n.monaco-menu { --custom-block: { a } .fake-between { color: red; }; .real-missing-after-semi { color: blue; } }\n"):
        print("  FAIL   self-test: mobile_css_problems missed real nested selector after custom-property semicolon")
        return 1
    if not mobile_css_problems(upstream_css + "\n/* VSCodroid: Mobile-friendly */\n.monaco-menu { --custom-block: { a } .fake-no-semi { color: red; } } .real-missing-after-rule { color: blue; }\n"):
        print("  FAIL   self-test: mobile_css_problems missed selector after rule closed without custom-property semicolon")
        return 1
    js_lexer_cases = (
        ("if header regex", ".after-if-re", 'if (a) /"/.test(b); const s = ".after-if-re";'),
        ("while header regex", ".after-while-re", 'while (a) /"/.test(b); const s = ".after-while-re";'),
        ("for header regex", ".after-for-re", 'for (let i = 0; i < 1; i++) /"/.test(b); const s = ".after-for-re";'),
        ("for-await header regex", ".after-for-await-re", 'for await (const x of y) /"/.test(b); const s = ".after-for-await-re";'),
        ("with header regex", ".after-with-re", 'with (o) /"/.test(b); const s = ".after-with-re";'),
        ("block rbrace regex", ".after-block-re", 'if (a) { f() } /"/.test(b); const s = ".after-block-re";'),
        ("function decl rbrace regex", ".after-fn-re", 'function f() { return 1 } /"/.test(b); const s = ".after-fn-re";'),
        ("try-catch rbrace regex", ".after-catch-re", 'try { f() } catch (e) { g() } /"/.test(b); const s = ".after-catch-re";'),
        ("export default regex", ".after-default-re", 'export default /"/.test(b); const s = ".after-default-re";'),
        ("member .in division", ".after-dot-in", 'const x = obj.in / 2; const s = ".after-dot-in"; const y = 1 / 2;'),
        ("optional ?.in division", ".after-opt-in", 'const x = a?.in / 2; const s = ".after-opt-in"; const y = 1 / 2;'),
        ("member .if call division", ".after-dot-if", 'const x = obj.if(a) / 2; const s = ".after-dot-if"; const y = 1 / 2;'),
        ("paren object division", ".after-paren-obj", 'const x = ({ a: 1 }) / 2; const s = ".after-paren-obj"; const y = 1 / 2;'),
        ("bare object division", ".after-bare-obj", 'const x = { a: 1 } / 2; const s = ".after-bare-obj"; const y = 1 / 2;'),
        ("ternary object division", ".after-tern-obj", 'const x = a ? b : { c: 1 } / 2; const s = ".after-tern-obj"; const y = 1 / 2;'),
        ("grouped expr division", ".after-group-div", 'const x = (a + b) / 2; const s = ".after-group-div"; const y = 1 / 2;'),
        ("template nested object", ".after-tpl-obj", 'const t = `a ${ { k: 1 }.k } .after-tpl-obj`;'),
        ("amd fn expr leading decl regex", ".after-amd-fn", 'define("x", function(e) { function bar() { return 1 } /"/.test(e); const s = ".after-amd-fn"; })'),
        ("fn expr labeled block regex", ".after-fn-label", 'const f = function(e) { const a = 1; lbl: { x(); } /"/.test(e); const s = ".after-fn-label"; };'),
        ("fn expr division", ".after-fn-expr-div", 'const x = function() {} / 2; const s = ".after-fn-expr-div"; const y = 1 / 2;'),
    )
    for label, cls, js_snippet in js_lexer_cases:
        if mobile_css_problems(upstream_css + f"\n/* VSCodroid: Mobile-friendly */\n{cls} {{ color: red; }}\n", js_snippet):
            print(f"  FAIL   self-test: JS lexer desynced on {label}: {js_snippet!r}")
            return 1
    print("  ok     self-test: mobile_css_problems enforces boundaries, nesting, strings, url(), and non-empty selectors")

    with tempfile.TemporaryDirectory() as tmp:
        tree = pathlib.Path(tmp)
        pre_index = tree / "out/vs/workbench/contrib/webview/browser/pre/index.html"
        pre_index.parent.mkdir(parents=True)
        script_body = "\n\t\tconst disableServiceWorker = true;\n\t"
        placeholder = "'SHA256-AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA='"
        pre_index.write_text(
            f'<head><meta http-equiv="Content-Security-Policy" content="default-src \'none\'; script-src {placeholder} \'self\';"></head>'
            f'<body><script type="module">{script_body}</script></body>',
            encoding="utf-8",
        )
        res = subprocess.run(
            [sys.executable, str(pathlib.Path(__file__).resolve()), "--update-webview-csp", str(pre_index)],
            capture_output=True, text=True,
        )
        if res.returncode != 0:
            print(f"  FAIL   self-test: --update-webview-csp failed: {res.stdout} {res.stderr}")
            return 1
        out = io.StringIO()
        failed = False
        with contextlib.redirect_stdout(out):
            check_webview_pre_csp(tree)
        if failed:
            print(f"  FAIL   self-test: check_webview_pre_csp failed after --update-webview-csp:\n{out.getvalue()}")
            return 1
        pre_index.write_text(
            '<head><meta http-equiv="Content-Security-Policy" content="default-src \'none\'; script-src \'unsafe-inline\';"></head>'
            f'<body><script type="module">{script_body}</script></body>',
            encoding="utf-8",
        )
        if update_webview_csp(pre_index) == 0:
            print("  FAIL   self-test: update_webview_csp accepted 'unsafe-inline'")
            return 1
    failed = False
    print("  ok     self-test: --update-webview-csp updates inline script SHA-256 and refuses unsafe-inline")

    if hasattr(os, "geteuid") and os.geteuid() != 0:
        with tempfile.TemporaryDirectory() as tmp:
            tree = pathlib.Path(tmp)
            hidden_scope = tree / "node_modules/@microsoft"
            (hidden_scope / "copilot-sdk-linux-arm64").mkdir(parents=True)
            (tree / "vscodroid-patches.json").write_text("{}\n")
            out_dir = tree / "out"
            out_dir.mkdir(parents=True)
            (out_dir / "server-main.js").write_text("frame-ancestors 'none';\n")
            try:
                hidden_scope.chmod(0o000)
                out_dir.chmod(0o000)
                out = io.StringIO()
                failed = False
                with contextlib.redirect_stdout(out):
                    main(tree)
                text = out.getvalue()
                if "FAIL    node_modules/@microsoft could not be listed" not in text:
                    print(f"  FAIL   self-test: unreadable @microsoft scope did not report FAIL:\n{text}")
                    return 1
                if "ok      no agent host Copilot runtime packages" in text:
                    print(f"  FAIL   self-test: unreadable @microsoft scope printed false ok:\n{text}")
                    return 1
                if "FAIL    out/server-main.js is readable for callback policy" not in text:
                    print(f"  FAIL   self-test: unsearchable out/ did not report callback policy FAIL:\n{text}")
                    return 1
            finally:
                hidden_scope.chmod(0o700)
                out_dir.chmod(0o700)
            # Also verify an unsearchable node_modules parent refuses instead of printing false ok.
            node_modules = tree / "node_modules"
            try:
                node_modules.chmod(0o000)
                out = io.StringIO()
                failed = False
                with contextlib.redirect_stdout(out):
                    main(tree)
                text = out.getvalue()
                if "FAIL    node_modules/@microsoft could not be checked" not in text:
                    print(f"  FAIL   self-test: unsearchable node_modules did not report FAIL:\n{text}")
                    return 1
                if "ok      no agent host Copilot runtime packages" in text:
                    print(f"  FAIL   self-test: unsearchable node_modules printed false ok:\n{text}")
                    return 1
            finally:
                node_modules.chmod(0o700)
        failed = False
        print("  ok     self-test: unreadable Copilot scope and unsearchable out/ fail closed without crashing")
    return 0


if __name__ == "__main__":
    args = sys.argv[1:]
    if args == ["--self-test"]:
        sys.exit(self_test())
    if len(args) == 2 and args[0] == "--update-webview-csp":
        sys.exit(update_webview_csp(pathlib.Path(args[1])))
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
            "usage: verify-server-tree.py [--without-copilot | --copilot-only] <dir> | --update-webview-csp <file> | --self-test",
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
