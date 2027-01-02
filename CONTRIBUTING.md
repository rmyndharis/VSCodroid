# Contributing to VSCodroid

Thank you for your interest in contributing to VSCodroid. This guide covers everything you need to set up a development environment, build the app, test on device, and submit changes.

## First Contribution (Quick Start)

You do not need to read all of this file before making a first change.

1. **Read what applies to your area.** Start with [Project Structure](#project-structure) to locate the code, and skim [Pull Request Process](#pull-request-process) and [Things that break quietly](#things-that-break-quietly) before writing tests.
2. **Get a buildable tree** (requires macOS or Linux, Android SDK API 37, NDK r27+, CMake, Node 20+, Python 3, `gpg`, and JDK 17+):
   ```bash
   ./scripts/build-all.sh
   ```
   This checks prerequisites, fetches the pinned Code - OSS server and bundled tools, compiles native addons, and builds `app-debug.apk`. For Kotlin-only or unit-test work that does not need an on-device APK, you can skip `build-all.sh` and run Gradle directly.
3. **Run the JVM unit suite** (no device required):
   ```bash
   cd android && ./gradlew testDebugUnitTest
   ```
   The suite requires a JDK whose default filesystem provides `java.nio.file.SecureDirectoryStream` (any Linux JDK, including Temurin 17 in CI, or the JetBrains Runtime 25 bundled with Android Studio on macOS; Homebrew OpenJDK 21 on macOS does not provide it).
4. **Know what CI checks on every pull request:**
   - `build.yml`: Code - OSS server tree, debug APK (`assembleDebug`), JVM unit tests (`testDebugUnitTest`), and compiling the instrumented suite (`assembleDebugAndroidTest`).
   - `lint.yml`: Android Lint, repository self-checks (`scripts/check-*.py`), and JavaScript/Python script tests (`scripts/test-*.js`, `scripts/test-*.py`).
   - `r8.yml`: R8, resource shrinking, and `lintVitalRelease` when build config, keep rules, or app sources change.
5. **Go deeper when needed:** see [Development Setup](#development-setup) for step-by-step asset scripts, [Building](#building) for release and dependency verification, [Testing on Device](#testing-on-device) and [The on-device test suite](#the-on-device-test-suite) for arm64 emulator/device runs, and [Continuous Integration](#continuous-integration) for all ten workflows.

## Table of Contents

- [First Contribution (Quick Start)](#first-contribution-quick-start)
- [Code of Conduct](#code-of-conduct)
- [Development Setup](#development-setup)
- [Project Structure](#project-structure)
- [Download Scripts](#download-scripts)
- [The on-device test suite](#the-on-device-test-suite)
- [Building](#building)
- [Continuous Integration](#continuous-integration)
- [Testing on Device](#testing-on-device)
- [How to Add a New Bundled Tool](#how-to-add-a-new-bundled-tool)
- [How to Add a New Patch](#how-to-add-a-new-patch)
- [Things that break quietly](#things-that-break-quietly)
- [Code Style](#code-style)
- [Pull Request Process](#pull-request-process)
- [Reporting Bugs](#reporting-bugs)
- [Suggesting Features](#suggesting-features)

## Code of Conduct

This project follows the [Contributor Covenant Code of Conduct](CODE_OF_CONDUCT.md). By participating, you agree to uphold this code.

## Development Setup

### Prerequisites

| Tool              | Version                        | Notes                                        |
| ----------------- | ------------------------------ | -------------------------------------------- |
| macOS or Linux    | -                              | Windows is not supported for building        |
| Android Studio    | Latest stable                  | With Android API 37 SDK                      |
| Android NDK       | r27+                           | For cross-compiling native modules           |
| CMake             | 3.x or 4.x                     | Builds libzmq for the zeromq addon. On PATH, or the Android SDK's `cmake` package |
| JDK               | 17+                            | Required by Gradle. The unit tests also need `SecureDirectoryStream`, see [Unit Tests](#unit-tests) |
| Node.js           | 20 or newer                    | `setup.sh` refuses anything older. The Code - OSS server build does not use this one: it takes its Node from upstream's `.nvmrc` at the pinned commit. TypeScript-based self-checks (`test-auth-callback-provider.js`, `test-bridge-relay.js`, `test-saf-mirror-usage.js`, `test-server-startup.js`, `test-server-run-proof.js` and `test-server-serve-file.js`) require `node:module.stripTypeScriptTypes` and exit with a diagnostic when it is unavailable; CI runs on Node 24 |
| Python            | 3.x                            | For node-gyp, and for every `scripts/*.py` the build and the Gradle verification tasks run. Local runs of `scripts/check-workflow-steps.py` need PyYAML: install the hash-pinned dependency with `pip install --require-hashes -r requirements-dev.txt` |
| Git               | Any recent version             | -                                            |
| GnuPG (`gpg`)     | Any recent version             | `brew install gnupg` / `apt-get install gnupg`. The bundled-tool download scripts verify the Termux package index against its signature and refuse to run without it |
| adb               | Via Android SDK platform-tools | For deploying to device                      |
| ARM64 device or emulator | Android 10+ (API 29+)   | The bundled binaries are arm64-only, so an x86_64 emulator will not work; an arm64 emulator (the default on Apple Silicon) works fine |

### Clone and Initial Setup

```bash
# Fork the repository on GitHub, then:
git clone https://github.com/<your-username>/VSCodroid.git
cd VSCodroid

# Add upstream remote
git remote add upstream https://github.com/rmyndharis/VSCodroid.git
```

### Preparing Assets

Before you can build the APK, the `android/app/src/main/assets/` and `android/app/src/main/jniLibs/` directories need to be populated with VS Code Server, Node.js, and bundled tools. These are not checked into git due to their size.

Run the download scripts in this order:

This is the order CI uses, and the order matters: each step below notes why.

```bash
# 0. Prerequisites. Checks node, git and python3, and exits on a missing
#    ANDROID_NDK_HOME or CMake rather than letting steps 10 to 15 discover it
#    after twenty minutes of downloading. REQUIRE_NDK=0 skips those two checks.
./scripts/setup.sh

# 1. Fetch the Code - OSS server tree built by the build-vscode-oss workflow.
#    This leaves it in server/, not in assets/.
./scripts/fetch-vscode-oss.sh

# 2. Copy that tree into assets/. No other step in this list does it, and an APK
#    built without it installs and opens with no editor in it. build.yml and
#    release.yml run this same script.
./scripts/package-assets.sh

# 3. The editor's translated interface strings, built from the vscode-loc commit
#    pinned in VSCODE_LOC_COMMIT against the message order of the tree copied
#    above. Skip it and the app builds and runs with an English interface in
#    every language, with nothing failing to say so.
python3 scripts/build-nls-bundles.py

# 4. Termux tools (bash, git, tmux, make, openssh) and the shared libraries the
#    bundled binaries link against. Removes every library at the top of
#    assets/usr/lib except the glibc shim and its stubs, then places its own.
./scripts/download-termux-tools.sh

# 5. npm
./scripts/download-npm.sh

# 6. Python 3
./scripts/download-python.sh

# 7. Pre-bundled extensions
./scripts/download-extensions.sh

# 8. musl's loader. Without it the Claude Code CLI cannot start: its binary is
#    musl-linked and Android has no loader for it.
./scripts/download-musl-loader.sh

# 9. The Node runtime. After step 4, which places the libraries it links against
./scripts/download-node.sh

# 10. Bionic native addons (requires NDK and CMake). After step 9, so the build can check
#    each addon against the runtime it will load in.
./scripts/build-native-addons.sh

# 11. The glibc compatibility shim. After every step that writes assets/,
#     because it scans the trees they write for addons built against glibc.
#     Step 4 leaves the shim and its stubs in assets/usr/lib where they are.
#     Without it the prebuilt native addons fail to load at runtime.
./scripts/build-glibc-shim.sh \
    --scan android/app/src/main/assets/vscode-reh \
    --scan android/app/src/main/assets/extensions \
    --scan server/vscode-reh/extensions/copilot

# 12. The exec interceptor the terminals preload (requires NDK). Built from
#     termux-exec's source with scripts/termux-exec.patch. Also lands in
#     assets/usr/lib, so it too comes after step 4. Without it a program under
#     the app's own storage cannot be started from the terminal. The library
#     beside it, from scripts/selfexe-shim.c, is what the Codex launcher
#     preloads after it, so the engine sees its own path and can walk a path
#     through /data/user/0 or through a device folder's name; it lands there too.
./scripts/build-termux-exec.sh
./scripts/build-selfexe-shim.sh

# 13. The execution trampoline (requires NDK). Without it a toolchain command
#     starts only from bash. It writes only into jniLibs, so it is not bound
#     by the ordering above.
./scripts/build-exec-trampoline.sh

# 14. The Claude Code launcher and seccomp shim (requires NDK). Without them the
#     Claude Code CLI cannot start. Also writes only into jniLibs.
./scripts/build-claude-shim.sh

# 15. The helper that moves a kept copy of a device folder's file to a name nobody
#     holds (requires NDK). Also writes only into jniLibs. Without it the move checks
#     the name first and then moves, which leaves a gap for a file made in between.
./scripts/build-move-noreplace.sh

# 16. (Optional) On-demand toolchains. download-cpp.sh checks the base APK's usr/lib
#     for the libraries its pack leaves out, so it runs after steps 4 and 6, which
#     place them; it requires a
#     case-sensitive volume (set ALLOW_CASE_INSENSITIVE=1 for a local test pack only);
#     download-java.sh requires NDK, for the libandroid-spawn.so it builds
./scripts/download-ruby.sh
./scripts/download-java.sh
./scripts/download-cpp.sh
./scripts/download-codex.sh
./scripts/download-copilot.sh
```

Alternatively, run steps 0 to 15 and the APK build in one go:

```bash
./scripts/build-all.sh
```

`scripts/check-build-steps.py` runs in CI and fails when this list, `build-all.sh`
and the workflows stop agreeing about which scripts a build needs.

**Tip:** the Termux steps download from `https://packages-cf.termux.dev/apt/termux-main` and fall back to `https://packages.termux.dev/apt/termux-main` for a file the first does not have yet (`scripts/lib/termux-packages.sh`). If the first is slow from where you are, set `TERMUX_MIRROR` to another mirror:

```bash
export TERMUX_MIRROR=https://packages.termux.dev/apt/termux-main
```

It has to be a mirror of `termux-main`. The signed index names the repository it
belongs to and one naming another is refused, since the same key signs all of
Termux's.

**Rebuilding with no network:** set `TERMUX_OFFLINE=1`. The Termux steps then
reuse the index and the `.deb` files already under `toolchains/termux-packages/`,
and check that index against the `InRelease` stored beside it instead of
downloading one. One earlier run with a network has to have put both there. The
stored `InRelease` goes through the same signature, pinned-key, repository and
30-day freshness checks, so an offline rebuild accepts nothing an online one
would have refused, and the run prints which copy it used.

### Build the APK

```bash
cd android && ./gradlew assembleDebug
```

The debug APK is output to `android/app/build/outputs/apk/debug/app-debug.apk`.

## Project Structure

```
VSCodroid/
├── android/                          # Android application (Gradle project)
│   ├── app/
│   │   ├── src/main/
│   │   │   ├── kotlin/com/vscodroid/  # Kotlin source code
│   │   │   │   ├── MainActivity.kt       # Main activity, WebView setup, JS bridge
│   │   │   │   ├── SplashActivity.kt     # First-run extraction, toolchain picker
│   │   │   │   ├── ToolchainActivity.kt  # Toolchains screen (launcher long-press shortcut)
│   │   │   │   ├── VSCodroidApp.kt       # Application class, WebView pre-warm
│   │   │   │   ├── bridge/               # AndroidBridge, ClipboardBridge, SecurityManager
│   │   │   │   ├── keyboard/             # ExtraKeyRow, GestureTrackpad, KeyInjector
│   │   │   │   ├── service/              # NodeService (foreground), ProcessManager, EditorGateway
│   │   │   │   ├── setup/                # FirstRunSetup, ToolchainManager/Registry
│   │   │   │   ├── storage/              # SAF storage bridge, sync engine
│   │   │   │   ├── util/                 # Environment, Logger, CrashReporter, StorageManager
│   │   │   │   └── webview/              # WebView, WebViewClient, WebChromeClient
│   │   │   ├── assets/                # Hand-written JS is in git; the trees below are not
│   │   │   │   ├── vscode-reh/           # VS Code Server (Remote Extension Host), downloaded
│   │   │   │   ├── server.js             # Node.js server bootstrap
│   │   │   │   ├── process-monitor.js    # Phantom process monitor
│   │   │   │   ├── platform-fix.js       # Selective platform override for npm and the Jupyter extension
│   │   │   │   ├── dns-proxy.js          # Loopback HTTP/CONNECT proxy giving musl DNS;
│   │   │   │   │                         #   `--require`d into the editor server, not the bootstrap
│   │   │   │   ├── xdg-open.js           # Browser opener the exec trampoline runs for `xdg-open`
│   │   │   │   ├── usr/                  # Shared libraries, Python stdlib, npm; downloaded
│   │   │   │   └── extensions/           # vscodroid.* in git, Open VSX ones downloaded
│   │   │   ├── jniLibs/arm64-v8a/     # Native binaries (.so trick for exec permission)
│   │   │   │   ├── libnode.so            # Node.js
│   │   │   │   ├── libpython.so          # Python launcher (its libpython3.x.so
│   │   │   │   │                         #   runtime lives in assets/usr/lib)
│   │   │   │   ├── libgit.so             # Git
│   │   │   │   ├── libgit-remote-curl.so # Git's HTTPS transport helper
│   │   │   │   ├── libbash.so            # Bash
│   │   │   │   ├── libtmux.so            # tmux
│   │   │   │   ├── libmake.so            # make
│   │   │   │   ├── libxargs.so           # GNU xargs
│   │   │   │   ├── libssh.so             # OpenSSH client
│   │   │   │   ├── libssh-keygen.so      # ssh-keygen
│   │   │   │   ├── libscp.so             # OpenSSH scp
│   │   │   │   ├── libsftp.so            # OpenSSH sftp
│   │   │   │   ├── libripgrep.so         # ripgrep (for VS Code Search)
│   │   │   │   ├── libldmusl.so          # musl loader (runs the Claude Code CLI)
│   │   │   │   ├── libclaude-launch.so   # Starts that CLI with the shim preloaded
│   │   │   │   ├── libseccomp-shim.so    # Answers the syscall Android 14 and earlier refuse
│   │   │   │   ├── libmove-noreplace.so  # Moves a file to a name only while it is free
│   │   │   │   └── libexec-trampoline.so # Starts a toolchain command (SELinux)
│   │   │   └── res/                   # Android resources, layouts
│   │   └── build.gradle.kts
│   ├── toolchain_ruby/            # Ruby on-demand asset pack
│   ├── toolchain_java/            # Java on-demand asset pack
│   ├── toolchain_cpp/             # C/C++ (clang, lld) on-demand asset pack
│   ├── toolchain_codex/           # Codex engine on-demand asset pack
│   ├── toolchain_copilot/         # GitHub Copilot Chat on-demand asset pack
│   └── settings.gradle.kts
├── scripts/                       # Download and build scripts
│   ├── fetch-vscode-oss.sh           # Fetch the built Code - OSS server tree
│   ├── build-vscode-oss.sh           # Build it from source (CI / Docker only)
│   ├── download-termux-tools.sh      # Download bash, git, tmux, make, openssh + libs
│   ├── download-node.sh              # Termux nodejs-lts -> libnode.so
│   ├── download-npm.sh               # Download npm from Node.js tarball
│   ├── download-python.sh            # Download Python 3 from Termux
│   ├── download-extensions.sh        # Download pre-bundled extensions
│   ├── build-native-addons.sh        # Cross-compile the native Node addons for Bionic
│   ├── download-ruby.sh              # Download Ruby toolchain
│   ├── download-java.sh              # Download Java (OpenJDK 25) toolchain
│   ├── download-cpp.sh               # Download the C/C++ (clang, lld) toolchain
│   ├── download-codex.sh             # Download the Codex engine
│   ├── download-copilot.sh           # Package GitHub Copilot Chat from server/vscode-reh
│   ├── build-all.sh                  # Run all download/build scripts
│   ├── deploy.sh                     # Build + install + launch on device
│   ├── device-test.sh                # Run device tests
│   ├── device-launch.sh              # Launch on device, dismissing first-run dialogs
│   ├── build-aab.sh                  # Build a signed AAB outside CI
│   └── generate-branding-icons.py    # Regenerate the web client's PWA icons
├── toolchains/                    # Work dir for the download scripts, gitignored,
│                                  #   cached by CI, safe to delete (costs a re-download)
├── patches/                       # Unified diffs applied to the VS Code source
│   ├── NNNN-<description>.patch      # Flat, applied in filename order, before gulp
│   └── fingerprints.txt              # How each patch is proven to have reached the package
├── docs/                          # Project documentation
├── MILESTONES.md                  # Development milestones M0-M6
├── NOTICE.md                      # Third-party attribution
└── README.md                      # Project overview
```

### Key Kotlin Source Files

| File | Purpose |
| ---- | ------- |
| `MainActivity.kt` | WebView setup, JS bridge registration, intent handling, OAuth callbacks |
| `SplashActivity.kt` | First-run asset extraction, progress UI, the toolchain picker, and the launch repairs, which run on every start |
| `VSCodroidApp.kt` | Application class, WebView pre-warm, CrashReporter init |
| `bridge/AndroidBridge.kt` | JS interface: clipboard, file picker, OAuth, SSH, storage, toolchains |
| `bridge/SecurityManager.kt` | The bridge session token: issues it, and validates it on every `@JavascriptInterface` call. It judges the caller, never the destination: there is no URL allow-list, and WebView navigation is decided in `VSCodroidWebViewClient.shouldOverrideUrlLoading`. That callback is not one rule: an external main-frame navigation is handed to the system, an http or https subframe is rendered in place instead, and a subframe naming any other scheme needs a user gesture behind it or nothing leaves |
| `keyboard/ExtraKeyRow.kt` | Multi-page key bar with ViewPager2 and dot indicators |
| `keyboard/GestureTrackpad.kt` | 3-speed drag-to-cursor-navigate widget: touch plumbing and drawing |
| `keyboard/TrackpadGesture.kt` | The gears and the arrows a drag earns, with no Android types, so it can be tested on the JVM |
| `keyboard/KeyInjector.kt` | Types characters as real key presses; sends non-text keys and chords as KeyboardEvents via JS |
| `service/NodeService.kt` | Foreground Service (specialUse) to keep Node.js alive |
| `service/ProcessManager.kt` | Node.js process lifecycle, health check, auto-restart |
| `service/EditorGateway.kt` | Owns the editor's origin, `127.0.0.1:PORT`, for the life of the app process and relays each connection to the editor server's private Unix socket; answers 503 while no server is selected |
| `setup/FirstRunSetup.kt` | Asset extraction, symlink creation, settings, .bashrc |
| `setup/ToolchainManager.kt` | Toolchain install, uninstall and env vars over **two** delivery paths chosen at runtime by install source: Play Asset Delivery, and `downloadViaHttp()` fetching ZIPs for every non-Play install, from this build's own release first and from `releases/latest` when that cannot be resolved. Both converge on `installFromDirectory()`. Work only the Play path and you break sideload users, who are the ones testing |
| `storage/AllFilesAccess.kt` | Whether the person has given Android's All files access (the storage permission and the legacy view on Android 10), and the way to ask; with it a folder on shared storage opens in place |
| `TermuxCommandActivity.kt`, `termux/` | The Run in Termux screen and what it sends: a command typed and confirmed there (`TermuxCommand`), handed to Termux's `RunCommandService` (`TermuxSender`), and the answer read back (`TermuxResultReceiver`, `TermuxResult`, `TermuxRunBoard`) |
| `util/Environment.kt` | PATH, HOME, LD_LIBRARY_PATH, all env vars for Node.js process |
| `webview/VSCodroidWebViewClient.kt` | CDN URL interception, vscode-resource serving, crash recovery |

## Download Scripts

The download scripts place pre-built binaries under `android/app/src/main/`. Listed with them are the checkers, patchers and self-checks that run beside those downloads, from a workflow, from another script, or from a Gradle verification task. The scripts a contributor invokes directly are in [Preparing Assets](#preparing-assets), [The on-device test suite](#the-on-device-test-suite) and [Quick Deploy Script](#quick-deploy-script).

**To find out which version of something ships, read the script, never the
assets tree.** The downloaded trees under `android/app/src/main/assets/`, which are
`vscode-reh/`, `usr/` and the marketplace extensions, are gitignored build output
filled by whichever run of these scripts happened last; a checkout can be weeks
stale and still hold a well-formed file that answers confidently. That has
produced a wrong number in a published issue: `node_modules/npm/package.json`
was read from a working tree, parsed cleanly, and reported a version the app had
already stopped shipping. The rule is not "read the assets tree carefully"; the
assets tree is never the answer, even on the days it happens to be right, and
two people reading it the same way got different results only because their
checkouts differed.

| Script | What it does | Output location |
| ------ | ------------ | --------------- |
| `fetch-vscode-oss.sh` | Downloads the Code - OSS server tree from the `server-<version>` release, verifies it against the digest the release carries and, when neither `VSCODE_OSS_SHA256` nor `VSCODE_OSS_URL` is set, against `SERVER_SHA256` at the root of the repository (a replaced asset carries a digest of its own, so the release alone cannot catch it), then against the pinned commit, `branding/product.json` and the patch fingerprints, and installs ripgrep as `libripgrep.so` | `server/vscode-reh/`, `jniLibs/arm64-v8a/libripgrep.so` |
| `build-vscode-oss.sh` | Builds that tree from the MIT source with `patches/` and `branding/` applied. Run by the build-vscode-oss workflow on an arm64 runner, or locally in Docker; not needed for a normal build | a `.tar.gz` published as a release asset |
| `patch-js-debug-env.py` | Adds `PATH` and `LD_LIBRARY_PATH` to the two environments js-debug's bootloader builds for its watchdog and its wait-for-debugger probe. Both replace the parent's environment instead of extending it, so neither helper could find this app's Node or the libraries it links against, and a debug session started, showed its toolbar and never ran the program. Called by `build-vscode-oss.sh` on the tree it assembles rather than kept under `patches/`, because js-debug arrives as a built extension and is not in the source `git apply` reads; it fails the build unless it finds exactly two such sites, and `verify-server-tree.py` counts them again in the packaged tree | the server tree, rewritten in place |
| `patch-language-detection.py` | Inlines the CPU backend chunk of `@vscode/vscode-languagedetection` 1.0.23 into the loader expression that `require`s it, so language detection runs in a browser worker with no CommonJS `require` there. Package bytes whose hashes it does not know stop it before anything is written. Called by `build-vscode-oss.sh`; `verify-server-tree.py` runs it with `--check` on the packaged copy, and `test-language-detection.py` covers it | the package, rewritten in place; or exit status under `--check` |
| `generate-branding-icons.py` | Renders the web client's PWA icon set from the Android launcher icon. Run **by hand** when the launcher icon changes, never by CI, and its outputs are committed: `build-vscode-oss.sh` copies them into the server tree, so the build consumes the committed files and not this script. Load-bearing rather than cosmetic, because upstream ships Microsoft's VS Code icon there and that cannot travel with this app. Needs Pillow | `branding/server/{code-192.png,code-512.png,favicon.ico}` |
| `device-launch.sh` | Launches the app on a connected device and clears what blocks a first run, matching the POST_NOTIFICATIONS prompt and the toolchain picker by their on-screen text through `uiautomator` rather than by fixed coordinates. Worth knowing why it exists: both dialogs take focus, so the app is backgrounded and its process is gone, which through `ps` and `logcat` reads exactly like a crash. Run by hand, not by CI | the app running on the device |
| `build-aab.sh` | Builds a signed release bundle outside CI, reading the keystore from the gitignored `android/signing.properties`, and exits without building when that file is absent; the `VSCODROID_*` environment variables `app/build.gradle.kts` also reads only fill a key the file leaves out. Run by hand; `release.yml` builds the published bundle itself and does not call this. It builds and signs only: it prepares no assets and downloads nothing, so it packages whatever the last preparation left in `assets/` and `jniLibs/`. Run `scripts/build-all.sh` first, then `download-ruby.sh`, `download-java.sh`, `download-cpp.sh`, `download-codex.sh` and `download-copilot.sh`, as `release.yml` does, for a bundle whose contents match a release; `build-all.sh` downloads no toolchain, so on its own it leaves the packs without their payload. It is not the only build that reaches R8: `release.yml` runs `bundleRelease` on the tag, and the `Shrinker` workflow (`r8.yml`) runs `:app:optimizeReleaseResources :app:lintVitalRelease`, which pulls `minifyReleaseWithR8` in without needing the keystore or the asset tree | `app/build/outputs/bundle/release/app-release.aab` |
| `verify-server-tree.py` | Checks a server tree: required paths, every file of the Copilot extension's `@github/copilot` package and no other (the build copies it while its postinstall rewrites it, and `build-vscode-oss.sh` completes the copy from the source afterwards), no vsda, no bundled GNU/Linux node, every native binary aarch64, branding applied, the OAuth callback page stripped of Microsoft's product name and embedded logo, eight onboarding phrases renamed in `out/nls.messages.js`, a default colour theme set by a bundled extension that the tree contributes under that exact id (where the bundled extensions are present, which the server build container does not mount), and no `main.vscode-cdn.net` anywhere in the tree outside the Copilot extension, which is exempted by name because fetching its own configuration from there is what it does. The embedded logo and that CDN sweep are redistribution claims that hold for a tree of any age, so they run unconditionally, ahead of the gate. The callback page's product name and the eight nls phrases describe what patches 0006 and 0011 do, so a tree carrying no `vscodroid-patches.json` skips those two and is reported as stale instead. Run by both scripts above on the tree they produce, and again by the `verifyServerTree` Gradle task on the copy in `assets/` that is actually packaged, which on a warm-cache build is the only run that happens | exit status |
| `download-termux-tools.sh` | Downloads bash, git, tmux, make, openssh and every shared library the bundled binaries link against, including Node's | `jniLibs/arm64-v8a/`, `assets/usr/` |
| `download-node.sh` | Installs Termux's `nodejs-lts` as `libnode.so`. Run after `download-termux-tools.sh`, which places the libraries it links against | `jniLibs/arm64-v8a/libnode.so` |
| `patch-default-shell.py` | Repoints a bundled file's compiled-in default shell from Termux's own prefix, a directory inside another application that this one cannot read, to `/system/bin/sh`. Called by `download-node.sh` on `libnode.so`, by `download-termux-tools.sh` on git, git-remote-curl, tmux, make, ssh and sftp, by `download-python.sh` on the stdlib's `subprocess.py`, by `download-ruby.sh` on `libruby.so`, the pty extension and `mkmf.rb`, and by `download-cpp.sh` on the sysroot's `paths.h`, each on the file it has just installed and before the ELF gate. Five spellings are handled. The two that sit inside an ELF keep the file's length, a C string constant padded with NULs and Node's JavaScript source padded with spaces; the three standalone text files have no fixed length and are rewritten plainly, which matters for `mkmf.rb` because its line is copied verbatim into every generated `Makefile` and a make variable keeps its trailing whitespace. Each call fails unless the path is there exactly once, so an upstream change stops the build rather than shipping a file whose shell nobody has established. A file that already names that shell is reported as such and left alone, so an already-placed one can be handed to it to find out where it stands. `--check <dir>` rewrites nothing and fails if any regular file under the directory, at any depth, still names Termux's prefix. That is how the `verifyBundledShellPaths` Gradle task answers for the whole of `jniLibs/` at packaging time, including binaries restored from a cache that no download step re-ran, and how `download-ruby.sh` and the `verifyRubyPackShellPaths` Gradle task answer for the whole Ruby asset pack rather than only the three files that script names, and `download-cpp.sh` with the `verifyCppPackShellPaths` Gradle task for the C/C++ pack | the file, rewritten in place; or exit status under `--check` |
| `patch-ssh-program.py` | Repoints `_PATH_SSH_PROGRAM` in bundled OpenSSH helpers (`libscp.so` and `libsftp.so`) from Termux's hardcoded `/data/data/com.termux/files/usr/bin/ssh` to NUL-padded `ssh`, preserving ELF byte offsets while making `execvp()` resolve `usr/bin/ssh` via `PATH`. Called by `download-termux-tools.sh`; `--check <dir>` is run by `verifyBundledSshProgramPaths` at packaging time | the file, rewritten in place; or exit status under `--check` |
| `patch-bash-system-rc.py` | Turns the two startup files the bundled bash names under Termux's prefix, `bash.bashrc` and `profile`, into empty strings, in place and without moving a byte. With Termux installed, Android 10 answers EACCES for them and bash reported it above every first prompt. Exactly one NUL-ended occurrence of each is required; `--check` passes for a file that names neither | `jniLibs/arm64-v8a/libbash.so`, in place |
| `patch-sysroot-paths.py` | Rewrites the two inline functions in the C/C++ pack's sysroot headers that name Termux's directories: `tmpfile()` in `stdio.h`, which returned NULL for every program because it created its file under another application's data directory, and the `pw_dir` and `pw_shell` that `pwd.h` writes into every `struct passwd`. They now read `TMPDIR`, `HOME` and `SHELL`. Called by `download-cpp.sh`; fails the build unless each block appears exactly once. `P_tmpdir` and `_PATH_TMP` are left alone, because a macro cannot read the environment where a program pastes it into a string | exit status |
| `verify-android-elf.py` | Checks a binary can load on Android: aarch64, no unbundled dependency, 16 KB-aligned segments. Called by every script that installs a binary (the Termux, Node, Python, musl and toolchain downloads, the native-addon and shim builds, and `fetch-vscode-oss.sh` for ripgrep), each on the one file it just placed. `--dir` checks a whole directory instead, which is how the `verifyBundledBinaries` Gradle task re-examines all of `jniLibs/` at packaging time, including binaries restored from a cache that no download step re-ran. `--tree` checks alignment and PT_INTERP for every aarch64 ELF under a tree, which is how the `verifyPackagedAlignment` Gradle task covers all of `assets/` at packaging time | exit status |
| `verify-r8-keeps.py` | Parses `AndroidManifest.xml`, `@JavascriptInterface` bridge methods under `bridge/`, `VSCodroidApp`, and every `com.vscodroid` `Throwable` subclass, and verifies against R8's `seeds.txt` and `mapping.txt` that none of them was stripped or renamed during release minification. Run by `r8.yml` after `:app:optimizeReleaseResources`. Its `--self-test` runs synthetic regression cases offline | exit status |
| `verify-termux-index.sh` | Checks the Termux package index against the repository's signed `InRelease` before any digest is read out of it, so the filenames and checksums the download scripts trust rest on a signature rather than on one host. Called by every script above and below that reads the index; needs `gpg`. A cached index that has fallen behind is refetched once rather than refused, since callers keep one for an hour and upstream publishes daily. The signed file also has to name the repository the caller is reading packages from, since one key signs all of Termux's. A run that accepts a downloaded `InRelease` keeps it beside the index it covers, and `TERMUX_OFFLINE=1` verifies against that stored copy instead of downloading one. The stored copy is re-checked in full, signature, pinned fingerprint, repository and age alike, and the refetch above is switched off, since it would replace the index while its signature stayed the stored one | exit status |
| `lib/termux-packages.sh` | Sourced, never run. The index fetch, the signature check, package resolution and the per-`.deb` digest check, shared by the six download scripts that source it: `download-termux-tools.sh`, `download-python.sh`, `download-ruby.sh`, `download-java.sh`, `download-cpp.sh` and `download-codex.sh`. Each of those carried its own copy, so a correction to any of it had to be made once per script and was worth nothing until it had been. What a caller still owns is its package list, where the files go, and which of them are checked as ELF objects. `build-wheelhouse.py` also sources it, through `bash -c`, for `termux_fetch_index` alone, so the digest it compares a `.deb` against is anchored to Termux's signature. ⚠️ `download-node.sh` deliberately keeps its own: it resolves one package and writes its record after the ELF gate rather than at resolve time | functions, no output of its own |
| `lib/bundled-extension.js` | Required, never run. Finds the newest directory of a bundled extension under `assets/extensions` by parsed version, so a self-check that loads an extension keeps working after the version bump every change to that extension requires, and throws when none matches rather than letting a check examine nothing. Loaded by six of the `scripts/test-*.js` | none |
| `lib/apply-fixture-patch.js` | Required, never run. Applies a patch from `patches/` to fixture files in a scratch directory with `git apply`, with `GIT_CEILING_DIRECTORIES` set so a checkout above the scratch directory cannot turn the apply into a silent no-op, and fails when a file the patch was meant to change is unchanged. Loaded by the five `scripts/test-*.js` that run a patched upstream file; a change to it also starts `self-check-node-compat.yml`, which runs four self-checks, three of them its callers, on Node 20 and Node 24 | none |
| `download-npm.sh` | Extracts npm from Node.js linux-arm64 tarball | `assets/usr/lib/node_modules/npm/` |
| `download-python.sh` | Downloads Python + deps from Termux. The version is whatever the Termux index currently carries, detected at download time rather than pinned here | `jniLibs/arm64-v8a/`, `assets/usr/lib/python<major.minor>/` |
| `patch-venv-home.py` | Rewrites the standard library's `venv/__init__.py` so the `home` line a new environment records names a directory that holds the standard library, found by `os.py` as CPython looks for it. A venv created from inside an active one otherwise recorded the outer environment's `bin`, its interpreter stopped at `No module named 'encodings'`, and the environment was created without pip. Called by `download-python.sh` on the file it installs; `--check` is how the `verifyVenvHome` Gradle task answers for the packaged copy, and `--self-test` runs in `lint.yml` and `release.yml` | the file, rewritten in place; or exit status under `--check` and `--self-test` |
| `download-extensions.sh` | Downloads marketplace extensions from Open VSX. Every entry must be pinned as `publisher.name@version#sha256`, and the resolved version must equal the pin: the cleanup sweep names each directory from the pin while the extraction names it from what Open VSX returned, so a difference makes the sweep delete the tree on every run. The digest is the one the VSIX must hash to, recorded here rather than fetched from the registry that also serves the bytes; the published `files.sha256` is still read, and a disagreement under a fixed version fails the build | `assets/extensions/` |
| `download-musl-loader.sh` | Extracts musl's dynamic loader from the Alpine package. The Claude Code CLI ships as a musl binary and Android has no loader for it. The version comes from the branch index at download time rather than being pinned here, so the run records which one it installed. `ALPINE_BRANCH` must name a branch Alpine still supports: an unsupported one keeps serving a correctly signed index for years, so the signature check alone cannot notice. The index is also refused when it is more than 30 days old (`ALPINE_INDEX_MAX_AGE_DAYS`), read from the tar member time inside the signed bytes | `jniLibs/arm64-v8a/libldmusl.so`, `toolchains/musl/resolved-musl.tsv` |
| `build-native-addons.sh` | Cross-compiles node-pty, `@parcel/watcher` and `@vscode/sqlite3` for Bionic using the NDK, with 16 KB page alignment, and checks each `.node` against the JavaScript version shipped beside it. Compiles for API 30 while the app's floor is 29, on purpose: at 29 libc++ makes every timed wait follow the wall clock, on every release. `cond-clockwait.c` stands in for the one call Android 10 lacks, and the build fails on any other strong reference to a name Bionic gained after API 29. Also builds zeromq with a static libzmq (CMake) for the Jupyter extension users install from Open VSX, whose own builds are glibc and musl only; `ZEROMQ_PREBUILD` in `Environment.kt` points that extension at it | `assets/vscode-reh/node_modules/*/build/Release/*.node`, `assets/usr/lib/node-addons/zeromq/` |
| `build-glibc-shim.sh` | Scans the packaged tree for addons built against glibc and generates versioned stub libraries so Bionic's loader accepts them. Run after every step that writes the trees it scans; `download-termux-tools.sh` leaves the shim and its stubs in place when it clears the other libraries from that directory | `assets/usr/lib/libglibc-shim.so` and per-soname stubs |
| `build-termux-exec.sh` | Cross-compiles termux-exec's `LD_PRELOAD` library with the NDK from the pinned upstream tarballs (termux-exec-package 2.5.0 and the termux-core-package commit it links statically), after applying `scripts/termux-exec.patch` to a fresh tree. Preloaded into the editor's terminals, it turns an `execve()` of a file under the app's own storage, which SELinux refuses, into `/system/bin/linker64 <file>`, which it allows, and resolves `#!` lines the same way; that is how the Termux build on Google Play runs user programs. The patch keeps `LD_*` for `/system` executables, execs a target directly when its realpath leaves the data directory, falls back to `/system/bin` for `/bin/X` and `/usr/bin/X` (also when `TERMUX__PREFIX` is unset), names the payload in `TERMUX_EXEC__PROC_SELF_EXE` when a program starts the linker by hand, passes an exec with no `argv[0]` to the kernel unchanged, and gives a file it starts through the linker the options its row of `toolchain-exec.tsv` carries, which `exec-table-row.c`, compiled into the library, reads. Only the eight `exec*()` entry points may be exported, and the script fails otherwise. Same ordering constraint as the shim above, since it writes into the same directory | `assets/usr/lib/libtermux-exec.so`, `assets/usr/share/doc/termux-exec/` |
| `build-selfexe-shim.sh` | Cross-compiles `selfexe-shim.c` with the NDK, 16 KB-aligned, and fails a build that exports anything but `readlink`, `readlinkat`, `openat` and `openat64`. It corrects three answers a program started on Android gets wrong. A program the loader started reads `/proc/self/exe` as the loader itself, so it cannot find the files beside it: when the kernel's answer ends in `/linker64` the library answers with the path the exec interceptor recorded in `TERMUX_EXEC__PROC_SELF_EXE` instead. And `/data/user/0` is a symlink in the app's mount namespace, which a program that opens each directory of a path with `O_NOFOLLOW` cannot walk: the library follows that one link. A device folder is opened as `saf-mirrors/by-name/<hash>/<name>`, a link to `../../<hash>` that the app makes, which stops the same program in the same way: the library opens the copy by that relative name when the link has exactly that form in a directory named for the copy, and follows no other link. Otherwise it changes nothing. Only the Codex launcher preloads it | `assets/usr/lib/libselfexe.so` |
| `build-claude-shim.sh` | Cross-compiles two files with the NDK. `libseccomp-shim.so` is freestanding and is preloaded into the Claude Code CLI: it catches the SIGSYS Android raises for `epoll_pwait2`, which bionic exposes only from android15, and answers it with `epoll_pwait`, so the CLI runs on Android 13 and 14 instead of being killed. `libclaude-launch.so` is what `claudeCode.claudeProcessWrapper` names; it execs musl's loader with `--preload=` naming the shim, because a setting holds a path rather than a loader option, and never through `LD_PRELOAD`, which every Bionic child of the CLI would inherit and crash on. The script refuses a shim that names any library, since one libc in a process that already has another is the failure it exists to avoid | `jniLibs/arm64-v8a/libseccomp-shim.so`, `jniLibs/arm64-v8a/libclaude-launch.so` |
| `build-exec-trampoline.sh` | Cross-compiles `exec-trampoline.c` with the NDK, 16 KB-aligned, as `libexec-trampoline.so`. One symlink per toolchain command points at it from `usr/libexec/tcbin`, which sits ahead of `usr/bin` on PATH, so a bare-name lookup reaches a file the app may execute instead of a payload SELinux refuses. It reads `toolchain-exec.tsv` and hands the named binary to `/system/bin/linker64`. Without it a toolchain command works only from bash, since the loader indirection exists nowhere else | `jniLibs/arm64-v8a/libexec-trampoline.so` |
| `build-move-noreplace.sh` | Cross-compiles `move-noreplace.c` with the NDK, 16 KB-aligned, as `libmove-noreplace.so`. The app loads it for two calls nothing a Kotlin program can call offers: the device-folder engine moves a copy to a name only while that name is free (`renameat2` with `RENAME_NOREPLACE`), so a file another program makes or saves there meanwhile is never replaced, and asks whether anything has a file open for writing (a read lease) before it deletes it. It works only in a directory with the device and inode it is given | `jniLibs/arm64-v8a/libmove-noreplace.so` |
| `package-toolchains.sh` | Zips the toolchain asset-pack directories for the GitHub Release that non-Play installs download from. It takes the list from `ToolchainRegistry.kt` rather than carrying one, refuses a pack whose tree is larger than the `estimatedSize` recorded for it (in 4 KiB blocks, the unit that KDoc's `du -sk` reports, since both install pre-flights reserve against that figure), and a full run first deletes any ZIP the registry names no toolchain for, so a withdrawn one is not published beside the current ones | `toolchain-zips/toolchain_*.zip` |
| `sign-toolchain-manifest.sh` | Writes, signs and checks the digest manifest the release publishes beside the toolchain ZIPs, and makes the signing key (`--generate-key`). `--manifest` writes `toolchains.sha256` with a first line `# release v<versionName>` and one `sha256sum` line per ZIP; `--release-sign` signs it with `$TOOLCHAIN_SIGNING_KEY_PEM` and holds the signature to the key `ToolchainManifestVerifier.kt` embeds; `--release-check` fails unless the manifest names the release and the signature verifies under that key. The app refuses a signed manifest whose first line is not the release it was fetched from. `release.yml` runs these, and `--self-test` runs in `lint.yml` and before the manifest is written | `toolchain-zips/toolchains.sha256`, `toolchain-zips/toolchains.sha256.sig` |
| `download-ruby.sh` | Downloads Ruby + deps from Termux | `toolchain_ruby/src/main/assets/` |
| `download-java.sh` | Downloads OpenJDK 25 + deps from Termux, and cross-compiles `libandroid-spawn.so` from its pinned source with the NDK | `toolchain_java/src/main/assets/` |
| `download-cpp.sh` | Downloads clang, lld, the llvm tools, the NDK sysroot and Python's headers from Termux, and keeps out everything the base APK already ships. The layout is Termux's own and has to stay: clang finds its sysroot, resource directory and `ld.lld` from where it runs. Writes the manifest with a Python program from what is on disk and fails if a file would be left by an uninstall, rewrites `paths.h` through `patch-default-shell.py`, and checks every ELF, that nothing is also in the base module, and that the pack holds no link. Run it after the base downloads: the ELF gate offers `assets/usr/lib` as the place a dependency may live | `toolchain_cpp/src/main/assets/` |
| `download-codex.sh` | Downloads the Codex engine and its code mode helper from Termux, built for Bionic and licensed Apache-2.0, with the package's licence files, and writes the manifest. Nothing the base APK already ships is repeated. Both programs sit in `usr/libexec/codex/lib/`: the engine looks for the helper beside its own executable, and nothing under `<root>/lib/` becomes a command | `toolchain_codex/src/main/assets/` |
| `download-copilot.sh` | Stages `server/vscode-reh/extensions/copilot` from the fetched Code - OSS server tree into the optional `toolchain_copilot` asset pack (`usr/libexec/copilot`), writes `toolchain_copilot.json`, and verifies the package tree (`verify-server-tree.py --copilot-only`), ELF alignment, glibc forwarder coverage, base overlap, default shell paths, and zero symlinks | `toolchain_copilot/src/main/assets/` |
| `check-build-steps.py` | The script checks build steps, self-checks, tool versions and checker invocation; among the tool versions, the npm major the user guide names is held to `NPM_VERSION` in `download-npm.sh`. Three checks about shell scripts: the documented build sequence, `build-all.sh`, and the two build workflows all still name the same ones, the third pairs `build.yml` against `release.yml`, so a step dropped from the tag path alone is caught. Then every `scripts/test-*.js` and `scripts/test-*.py` runs in both `lint.yml` and `release.yml`, so a self-check cannot be added and then run by nothing; and every `scripts/check-*.py` is invoked by something, which is the answerable question for that family since several take arguments and run from a script or from Gradle. The self-check rule matches an invocation, not a mention, a script named only in a comment does not count. ⚠️ The shell rules match `bash scripts/*.sh` only, so a script a workflow runs with `python3`, or one called from inside another script, is still not covered, those are listed here by hand. The build-vs-release pairing is also one-directional: a script that runs only on the tag path can be dropped from it and nothing notices | exit status |
| `check-guide-versions.py` | Refuses a user guide whose Bundled Tools list names a tool version the build did not ship. Takes `build-manifest.txt` and holds each versioned line to its Termux package at the precision the guide states it (`24.x` a major, `3.14.x` a major and minor, `4.4.1` the whole upstream version); a versioned line it has no package for, or a package the manifest does not record, fails too. npm is held to `download-npm.sh` by `check-build-steps.py` instead. Run from `release.yml` right after the manifest is written; `test-maintenance-scripts.py` also checks that the committed guide still has every line it reads | exit status |
| `write-build-manifest.py` | Records what a build resolved: the app's own version, versionCode and commit, the editor version and commit, the server tarball digest, the musl loader's version and checksum, and the version and checksum of every Termux package. The release workflow attaches it to the release, so a published artifact can be traced to the build that produced it without asking the Actions API for a run that will outlive neither. A record, not a lock: superseded packages are dropped upstream, so a pin would break the build on every routine update. `--compare` reports the differences against an earlier manifest and always exits 0 | `build-manifest.txt` |
| `check-langserver-patterns.py` | Checks the process monitor can recognise the language servers being packaged. A pattern matching nothing is invisible twice: the server keeps running, keeps counting against the phantom-process budget, and the process tree shows it as 'other' rather than marking it idle | exit status |
| `check-patch-fingerprints.py` | Checks a packaged tree carries every patch in `patches/`, using the expectations in `patches/fingerprints.txt`. It also reads back `vscodroid-patches.json`, which `build-vscode-oss.sh` writes into the tree with `--write-manifest`, and compares the sha256 of each patch's diff against this checkout's, so a tree built from different patch text is refused rather than passing on a pattern that still matches. That verdict is reported first, before the rows. Takes the tree as an argument, so the same check can run against a downloaded tarball | exit status |
| `check-patches-apply.sh` | Applies every patch cumulatively to the latest stable Code OSS tag or a supplied tag. The first failure is conclusive. Later patches that do not apply may depend on it, so they remain unjudged. `scripts/patch-drift-expected.txt` lists both groups, one filename per line. Exit 0 means no new names, 1 means new drift or a broken EditContext premise, and 2 means the check could not run. Lint runs `--check-expected` offline. Clear the file in the same change that updates the pin. `UPSTREAM` and `PATCHES` select a different repository and patch directory for offline tests | exit status |
| `check-editcontext-sync.py` | Fails when `nativeEditContext.ts` stops calling `_updateEditContext` directly from its content listener or `onCursorStateChanged`, as upstream 1.140.0 does. Patch 0022 copies pre-edit text from the line that call last wrote. It still applies where that call is deferred, and every fingerprint row would pass there too, going by the patched source (no 1.140.0 bundle was built to confirm it), so this is the only thing that notices. Run by `build-vscode-oss.sh` on the patched tree and by `check-patches-apply.sh`; `lint.yml` runs its `--self-test` | exit status |
| `check-editcontext-ime.js` | Runs the patched `nativeEditContext.ts` (patches 0046 to 0054, with the suggest changes of 0052 to 0054) against fakes of the EditContext, the editing host and the text model, and fails when a named case of keyboard input ends with other text, other cursors or another count of input restarts than the patch describes, when a case does not settle within ten seconds, or when the run ends before every case has run. Takes a Code - OSS source tree with every patch applied: the build's own, or a clone of the pinned tag with the series applied by `git apply`. Needs the transform mode of Node's `module.stripTypeScriptTypes`, which Node 22.23 and 24.18 have and Node 26.11 has dropped, and exits 2 on a Node or a tree it cannot use. Run by `build-vscode-oss.sh` on the patched tree; `check-build-steps.py` fails when nothing runs it | exit status |
| `check-server-published.py` | Fails when a file that decides the Code - OSS server tree differs between the commit being released and the commit the `server-<version>` tag points at. `release.yml` ships that published tree and builds none of its own, and its fetch checks compare only the pin, `patches/` and `branding/product.json` with it, so a change to `build-vscode-oss.sh` alone passes them. The files are the ones `codeoss-build.yml` hashes into the key of its tarball cache, read from that file rather than listed a second time, so the cache and this check cannot disagree about what decides the tree; an edit to that workflow counts too, comments included. It then compares `SERVER_SHA256`, which must be one well-formed line naming this version's tarball, with the digest of the asset the release carries now (through `gh`, which has to answer: a failed question is a failed check), because the trees say nothing of the asset itself and a publish replaces it in place. It compares the contents of the two commits and not their ancestry, since a publish can be dispatched from a branch that was squash-merged since, and it does not see uncommitted edits. A clone that fetched the tag before a rebuild holds the old commit and needs `git fetch --force origin 'refs/tags/server-*:refs/tags/server-*'` first. Runs before anything is built in `release.yml`; `scripts/test-check-server-published.py` runs it against throwaway repositories from `lint.yml` | exit status |
| `check-welcome-claims.py` | Refuses a welcome screen that names a bundled tool's version, promises a toolchain as "coming soon", or puts an undeclared number in walkthrough prose or an illustration. Those runtimes come from the Termux index at build time, so a number written into the manifest is right until the next rebuild -- it was wrong for two releases, in the illustrations as well as the text | exit status |
| `check-bridge-api-spec.py` | Checks every `@JavascriptInterface` method in `AndroidBridge.kt` against `docs/05-API_SPEC.md` on name, parameter list and return type, both directions. The spec is what an extension author writes against and nothing had held it to the bridge: when the two were first compared they disagreed fourteen times across the twenty-eight methods the bridge then had, four of them invisible to a comparison of names because only the shape was wrong. ⚠️ Half the gate, and it reports ok on what it cannot see: a method whose annotation is spelled in a way its patterns miss (`@android.webkit.JavascriptInterface`, an aliased import), and any method the bridge **inherits**: its window is one file. `BridgeApiSpecParityTest` is the other half and settles which methods exist, by reflecting over the compiled class, so spelling and inheritance stop being categories. Return types, parameter names, order and nullability go the other way: they do not survive into bytecode, so this script checks them and the test cannot. Neither checks prose | exit status |
| `check-bundle-size.py` | Checks the release bundle against Play's per-module size caps before anything is published, rather than at upload | exit status |
| `check-asset-table.py` | Refuses an APK or bundle in which one asset path is both a file and a folder. First-run setup opens an entry to learn that it is a file and lists an entry only when it does not open or opens empty, so such a path would be unpacked without the folder's children. The asset merge writes one directory tree, which cannot hold both; this asks the finished archive | exit status |
| `check-pack-overlap.py` | Refuses an asset entry the base module and a toolchain pack both carry. Bundletool answers such a bundle by refusing the AAB outright, and the two trees are filled by different download scripts, so nothing compares them until the bundle exists. `release.yml` runs it after the toolchain downloads and before `bundleRelease`, the one place both trees are populated, and the `checkPackOverlap` Gradle task runs it again so a local `./gradlew bundleRelease` is covered too; that task is armed by any toolchain pack holding a payload (`anyPackHoldsPayload()`), since comparing an empty pack against the base module reports no overlap for the wrong reason. A pack needing a library the base runtime already ships relies on the base copy, which is extracted before any toolchain installs | exit status |
| `check-local-network-permission.py` | Checks local network access survives the `targetSdk` in use | exit status |
| `check-permission-claims.py` | Holds `docs/PRIVACY_POLICY.md`, and the Permissions item of `SECURITY.md`, to the permissions the installed app really declares. Two halves, and it prints which ran: the committed source manifest, always, and the merged manifest a build leaves under `android/app/build/intermediates/`, which is the only half that can see a permission a library adds. The policy makes a closed statement, and it said four while the merged manifest declared six, for at least one release, because the two extras appear in no committed file. Names are compared on their last dot-separated segment, since the app-defined receiver permission is named after the applicationId and so differs between debug and release. The merged half judges the release variant and prints which one it read: AGP merges a manifest for the instrumentation APK too, and that one declares `REORDER_TASKS` and none of ours, so taking the newest file on disk failed on a developer machine that had just built it and asked for the privacy policy to be rewritten. Run from `lint.yml` and `release.yml` for the committed half, and from the `checkPermissionClaims` Gradle task on `processReleaseMainManifest` for the merged one | exit status |
| `check-lint-baseline.py` | Refuses a lint baseline that has grown past the count `android/app/build.gradle.kts` states, or that carries a location naming one machine, or a lint block that stops setting `abortOnError` or `warningsAsErrors`, or stops keeping the Play SDK Index warnings informational, which Google's index raises on a day no commit does. `./gradlew updateLintBaseline` is the documented way to edit the file and rewrites all of it: measured, 17 entries became 91, 45 of them rooted at `$HOME`, and 10 issue types nobody chose to hide went quiet. Nothing else notices, since `LintBaselineFixed` is Information severity and cannot fail a build. Reads the committed XML, never the count lint prints in its report: that number is 91 in the checkout that generated the file and 46 in any other, so it reads green exactly where the accident happens. Editing the baseline means deleting entries by hand and correcting the count in the comment | exit status |
| `update-gradle-verification.sh` | Run by hand on every dependency bump, never by CI. Rewrites `android/gradle/verification-metadata.xml` from nothing: in a copy of the working tree with stub assets it resolves every configuration the CI jobs build, the release APK and bundle included (signed with a key made for the run), then adds the Linux and macOS `aapt2`, which Gradle records only for the machine it runs on. See [Dependency verification](#dependency-verification) | `android/gradle/verification-metadata.xml` |
| `check-unit-test-skips.py` | Reads Gradle JUnit XML after unit tests and refuses missing reports, inconsistent counts or an unexpected skipped testcase. `build.yml` allows only the four named pack-dependent cases; `release.yml` allows none. Its fixtures run in `test-maintenance-scripts.py` | exit status |
| `check-plain-punctuation.py` | Refuses any tracked file that writes U+2014, U+2013 or U+2015 in place of ordinary punctuation. 857 had accumulated across 118 files before anyone counted, because each arrives one edit at a time from an editor that substitutes them. It also refuses the spellings that turn into one before a person reads them: an escape or character reference in a resource, a character reference in HTML, Markdown or SVG, and a backslash-u escape in shipped Kotlin, Java, JavaScript or JSON under `src/main` or `branding/` and in the lines a patch adds. Verbatim licence text under `licenses/` and a patch's context and removed lines are exempt, since both are reproduced rather than written; a patch's added lines are checked. Its fixtures run in `test-maintenance-scripts.py`. The ASCII hyphen is not its subject. Run from `lint.yml` and `release.yml`: a tag may name a commit that reached main through neither trigger lint fires on | exit status |
| `check-bundled-extensions.py` | Pairs `download-extensions.sh`'s `EXTENSIONS` list with the `Bundled VS Code Extensions` table in `NOTICE.md`, matching on the extension id, and refuses a recorded licence this project cannot redistribute. Where the extracted trees exist it also checks each `package.json` declares that same licence and the tree carries the licence text. Run four times: from `lint.yml` for the committed half, because the extracted trees are gitignored and no lint job builds them; from `release.yml` for the same half, before its downloads, so a mismatched row fails in seconds; from `download-extensions.sh` once it has extracted them; and unconditionally from `build.yml`, whose download step is skipped on an asset cache hit while the restored trees stay on disk to be read. Scoped to the list, never a walk of the extensions directory: the `vscodroid.*` trees have neither field and are covered by the root `LICENSE` | exit status |
| `check-translatable-strings.py` | Refuses a user-facing string written into Kotlin rather than `strings.xml`, where no translation can reach it. A predicate over call shapes, not a list of files: it tokenises each source, then reads the argument list of every `Toast`, dialog, view, notification, shortcut and accessibility-action sink and flags a string literal sitting in one. Tokenising is what makes it see the cases a grep does not: five of `MainActivity`'s toasts carry their message on the line after `Toast.makeText(`, and blanking raw strings keeps the injected JavaScript from being read as Kotlin. ⚠️ Half the gate. Lint's `HardcodedText` is the other half and covers layouts, which this never opens. Neither sees a string put in a variable or returned by a helper first, nor one held as data, so a pass means "no literal was written at a recognised sink", never "the app is translatable" | exit status |
| `check-workflow-steps.py` | Reads every `.yml` and `.yaml` under `.github/workflows/` and refuses a step GitHub Actions would reject at dispatch: one carrying neither `uses` nor `run`, one carrying both, and a `uses` that is not pinned to a full 40-character commit SHA. Valid YAML is a different question, and it is the wrong one: a duplicated bare `- name:` loads without complaint and dies at dispatch, on a workflow that runs once per VS Code bump. It also refuses a release or server workflow that has lost a step named in its `REQUIRED_STEPS` table, or runs one, the job holding one, or any job that job needs, under an `if:` or `continue-on-error` its `ALLOWED_CONDITIONS` table does not list, since a deleted or skipped check fails nothing else, and a `build-vscode-oss.yml` that could publish a tarball restored from the cache. It also refuses a workflow-level concurrency block that would leave a commit on a branch with a cancelled run: the group and `cancel-in-progress` are evaluated for synthetic runs, so two pushes with different commits must get different groups and cancel nothing, and a pull request must share one group between its runs and cancel (`pages.yml`, a deploy, is exempt by name). Its `--self-test`, which `lint.yml` runs, deletes each listed step in turn and hands it the skips and the concurrency blocks it exists to refuse. Needs PyYAML: Ubuntu CI images carry `python3-yaml`, and local machines can install the hash-pinned version via `pip install --require-hashes -r requirements-dev.txt` (or `apt-get install python3-yaml`). Run from `lint.yml` and `release.yml` | exit status |
| `check-toolchain-claims.py` | Refuses a document that offers a toolchain `ToolchainRegistry.available` does not install. The picker is generated from that list and follows a withdrawal at once; the README, the user guide, the privacy policy, both attribution documents, the design documents and the Get Started walkthrough name the toolchains in prose and do not. Files whose job is to record what happened, the CHANGELOG and the version history among them, are outside its list on purpose. Run from `lint.yml` and `release.yml` | exit status |
| `check-size-claims.py` | Refuses a README, user guide, requirements document or site front page that quotes a toolchain size, a total or a core size the code does not support. The toolchain figures and the totals they add up to are held to `ToolchainRegistry.kt`, the figures the card quotes and `package-toolchains.sh` holds the packs to; with `--apk`, which `release.yml` passes after the release APK is built, the documented core extraction is held to the bytes under `assets/` (without the translation bundles), and the documented core download and the user guide's size of the APK on GitHub Releases to the size of the APK, the file the release then uploads. The eight places that quote the free space setup asks for, the site's front page among them, are held to the README's figure, and with `--apk` that figure and the guide's figure for an update are held to what `FirstRunSetup.requiredExtractionBytes` asks of that APK, worked out from the APK's listing with the app's own constants. Each claim is found by a pattern that must match exactly once, so rewording a sentence fails the check instead of switching it off. Run from `lint.yml` and `release.yml` | exit status |
| `check-version-copies.py` | Refuses a copy of the app's current version that differs from `versionCode` and `versionName` in `android/app/build.gradle.kts`: the block in `docs/10-RELEASE_PLAN.md`, the block in `docs/04-TECHNICAL_SPEC.md` and the `VSCodroid Version` placeholder in `.github/ISSUE_TEMPLATE/bug_report.yml`, each written by hand at a release bump. Each line is found by a pattern that must match exactly once, so a reworded copy fails rather than going unread; other mentions of a version, and the CHANGELOG, are history and are not read. Run from `lint.yml` and `release.yml` | exit status |
| `check-checklist-totals.py` | Refuses a `docs/DEVICE_TEST_CHECKLIST.md` whose per-section counts or grand total disagree with the rows present in it. The total is checked against the sum and against the file, separately, because a total maintained by hand can be right about section counts that are themselves wrong. It also refuses a row ID `docs/10-RELEASE_PLAN.md` cites that the checklist no longer has, and a plan citing none, since the pre-tag run of the minified build goes through those rows. Only IDs of the checklist's own families, which the script lists, count as citations, so a licence such as PSF-2.0 or an API level such as API-36 in the plan's prose is not one; a checklist row of a family missing from that list is refused until it is added. Run from `lint.yml` and `release.yml` | exit status |
| `check-markdown-tables.py` | Refuses a tracked Markdown file with a table GitHub would not draw as written: a row whose cell count differs from its header's, split on every pipe a backslash does not escape (a code span does not protect one), a line of plain text right after a table, which GitHub draws as one more row, and a line opening with a pipe that no header and separator stand above, which is what a blank line inside a table leaves. Code is skipped, fenced or indented, inside a list item too, and a table in a quote is read inside its markers. Its `--self-test` hands it those shapes and the tables it must admit. Run from `lint.yml` and `release.yml` | exit status |
| `check-binary-lists.py` | Holds the two documents that name the bundled binaries, `docs/03-ARCHITECTURE.md` and the source tree in this file, to `jniLibs/arm64-v8a` in both directions: a binary that arrived without documentation, and one withdrawn and left behind in prose. Run from `build.yml` and `release.yml` on the real tree; `lint.yml` holds only a stub `libnode.so`, so it is deliberately not run there | exit status |
| `check-instrumented-inventory.py` | Holds `androidTest/README.md` to the instrumented suite it describes, which nothing runs and CI only compiles: the stated total matches the sources, every class carrying a `@Test` has a row in the table, and every row names a class that exists. Its count of `@Test` (`count_tests`) is the one `check-device-run-record.py` holds a recorded run to. Run from `lint.yml` and `release.yml` | exit status |
| `check-device-run-record.py` | Requires a clean instrumented run at both `minSdk` and `targetSdk` for the same app tree, test tree, packaging scripts and pinned server. `device-test.sh --instrumented` updates `DEVICE_RUN_RECORD` one level at a time. Lint runs `--self-test`, and the release workflow checks the record immediately after checkout | exit status |
| `check-document-dates.py` | Refuses `docs/LEGAL_NOTICES.md` or `docs/PRIVACY_POLICY.md` claiming a date earlier than the last commit that changed it; later is fine, since a policy can be dated for the release it ships in. The privacy policy promises in its own body that the date moves whenever the policy does. Run from `lint.yml` and `release.yml`, the two workflows that check out with `fetch-depth: 0`; a shallow clone is refused rather than skipped, so a third placement would fail loudly rather than pass without looking. It ran on the tag alone until a documentation sweep restaled both dates and nothing said so until the release job aborted on a tag that was already public | exit status |
| `check-library-attribution.py` | Walks `assets/usr/lib`, `jniLibs/arm64-v8a` and `assets/vscode-reh` to their leaves and refuses a shipped binary nobody has attributed, or a copyleft one with no offer of source. Recognises payloads by magic number rather than by ELF alone: tree-sitter's grammars are WebAssembly, PSReadLine is .NET, and pip vendors Windows launchers, none of which can run here and all of which are still redistributed. Also refuses an npm package in the server tree that ships no notice file (`LICENSE`, `COPYING`, `NOTICE` and the like) and is not named in the "Server packages without a notice file" table of both `docs/LEGAL_NOTICES.md` and `NOTICE.md`. Run from `build.yml` and `release.yml`, where the libraries exist; `lint.yml` writes stubs and has nothing to attribute | exit status |
| `check-wheelhouse-abi.py` | Refuses a `wheelhouse.json` pinned to a Python minor or OpenSSL major version other than the `libpython` and `libcrypto` in the asset tree, and a `docs/site/wheels/<slot>/wheels.html` (`<minor>` for OpenSSL 3, `<minor>-openssl<major>` for OpenSSL 4+) that does not list exactly the wheels, notices files, digests and release the manifest pins. It also refuses a user guide or `docs/LEGAL_NOTICES.md` that does not name each pinned wheel followed by exactly its pinned version, and a `NOTICE.md` whose licence table has no row for one. `download-python.sh` and `download-termux-tools.sh` follow the Termux index, so the runtime ABI can move on its own, and every wheel the mirror offers would then match nothing pip will load. Run from `build.yml` and `release.yml`, where the tree exists | exit status |
| `check-termux-licenses.py` | Reads `TERMUX_PKG_LICENSE` from each package's `build.sh` in termux-packages and compares it with the licence recorded by hand, which `check-library-attribution.py`'s copyleft rule and two published documents all rest on. The three places that look like they should carry the field were measured and none does: the signed index has no `License:` line, the `.deb` control member has none, and the payload's `copyright` file is a document rather than a field. Run from `release.yml` before downloads and keystore decoding, with `--require-answer` | exit status |
| `check-extension.py` | Checks one extracted extension against the `VSCODE_VERSION` this build ships and against Bionic. Both failures are quiet: an `engines.vscode` floor above the server leaves the extension registered and never activated, and a glibc native payload loads on a desktop and throws on first use here. Called by `download-extensions.sh` on each tree it extracts | exit status |
| `patch-python-platform.py` | Rewrites the bundled Python extension's own platform detection so Android answers `OSType.Linux` instead of `OSType.Unknown`. The extension never consults VS Code's detection and Termux's Node reports `android`, which left `getEnvironmentActivationShellCommands` returning early, so selecting a virtual environment never activated it. Called by `download-extensions.sh`; `--check` is what the `verifyPythonPlatform` Gradle task runs, so a tree assembled from an older extraction cannot ship without the rewrite | the extension, rewritten in place; or exit status under `--check` |
| `gen-glibc-forwarders.py` | For each glibc library a prebuilt addon names, emits a stub carrying that soname and exporting exactly the versioned symbols the addon asks for, each one a tail branch through a pointer resolved against Bionic's libc by name. The symbols are read out of the addons rather than listed here, since what a binary imports is a property of how it was built. Called by `build-glibc-shim.sh` to generate them, and with `--verify-against` by both that script and the `verifyNativeAddons` Gradle task. The script also passes `--bionic-dir`, which checks that every forwarder's target exists in the NDK's libraries for the build's API level, which is minSdk (29), or in the shim; `lint.yml` runs its `--self-test` | `.c` and version-script files under the shim's work dir; or exit status |
| `build-docs-site.py` | Renders `docs/USER_GUIDE.md`, `docs/PRIVACY_POLICY.md` and `CHANGELOG.md` (from its newest release down, without the unreleased section) into the published site, so none of them exists twice with nothing holding the copies together. Names its three inputs one at a time rather than walking `docs/`: the requirements, architecture, risk and plan documents are working documents and are deliberately not published. Run by `pages.yml` | `docs/site/` |
| `fetch-site-live.py` | Asks GitHub for the latest release and the star count when the site is deployed and writes them to `docs/site/assets/live.json`, which the pages read through `assets/site.js`. Neither number is typed into the HTML, where it would be wrong by the next release, and neither is asked for from a reader's browser. A request that fails leaves the file unwritten and the deploy going. Run by `pages.yml` | `docs/site/assets/live.json` |
| `build-wheelhouse.py` | Run by hand when the wheelhouse changes, never by CI. Fetches every wheel `wheelhouse.json` pins and checks its sha256, that it carries a licence file, every shared object through `verify-android-elf.py`, and PyPI's yank status. The Termux `.deb` entries (psutil, cryptography, bcrypt) are checked against Termux's signed index and repacked into wheels. The wheels compiled here (cffi, argon2-cffi-bindings, regex) are fetched from the wheelhouse release they were uploaded to, like mirrored ones. An entry with `notices` also gets the licence files from its PyPI source distribution, digest-pinned, as one text file published beside the wheel, for a wheel that compiles in third-party code without carrying those notices. Writes the find-links page for the manifest's Python and OpenSSL ABI slot. `docs/10-RELEASE_PLAN.md` section 8.3 is the publishing order | `.build/wheelhouse/*.whl`, `.build/wheelhouse/*-THIRD-PARTY-NOTICES.txt`, `docs/site/wheels/<slot>/wheels.html` |
| `build-cffi-wheel.py` | Run by hand for a new cffi version or a new Python minor, never by CI. Compiles cffi's one extension module with the NDK revision its `wheelhouse.json` entry pins, from PyPI's source distribution and the headers and libraries of Termux's `python` and `libffi` packages, each checked against a pinned digest and the Termux ones against the signed index as well. Packs the module with cffi's own Python files into a wheel and puts it through `verify-android-elf.py`. `docs/10-RELEASE_PLAN.md` section 8.3 says when it runs | `.build/wheelhouse-built/cffi-<version>-<tag>.whl` |
| `build-native-wheel.py` | Run by hand for a new version of `argon2-cffi-bindings` or `regex`, or a new Python minor, never by CI. Compiles each pure-C extension module with the NDK revision its `wheelhouse.json` entry pins, from PyPI's source distribution and Termux's `python` package headers, each checked against a pinned digest and the signed Termux index. Packs deterministic wheels with upstream Python files and notices and puts them through `verify-android-elf.py`. `docs/10-RELEASE_PLAN.md` section 8.3 says when it runs | `.build/wheelhouse-built/<dist>-<version>-<tag>.whl` |
| `test-dns-proxy.js` | Exercises the loopback DNS proxy's Basic-auth contract. Loopback on Android is not isolated per app, so that token is what stands between the proxy and every other app on the device | exit status |
| `test-process-monitor.js` | Points a scan at a fixture `/proc` and checks the snapshot: that the language servers that ship are recognised, that an unrelated user process carrying a server's name in its path is not, and that the count includes the process the monitor runs inside | exit status |
| `test-platform-fix.js` | Runs the platform override under a faked `process.platform` and checks it engages for node-gyp and for nothing that merely mentions it in a path or an argument, and that only the Jupyter extension's bundle, including inside a worker, is told `os.platform()` is linux. Also drives the starts it rewrites: an Android program in the app's storage goes through the linker with the exec interceptor and without `argv0`, the Antigravity engine is held back until its machine setting is on, and a FIFO at the machine settings file or at the engine's note stalls neither a start nor the editor server. A worker of an editor server that ends, three ways, takes with it what it forked and nothing else | exit status |
| `test-server-bootstrap.js` | Boots the server bootstrap against a fixture tree and checks what a start does: the `product.json` rewrite (overrides applied, a truncated file named rather than thrown, an unwritable directory leaving the existing file intact), a missing server entry point failing the start, the DNS proxy preload (a proxy that does not parse costs only DNS, the preload rides as one token, the proxy outlives a killed bootstrap), a stop taking the editor server with it, the sign-in callback pin, and the scripts added to the workbench page, once each and under its nonce. The script that starts a page load on its theme is run against fake storage, a fake server answering settings files and a model of the workbench's theme service | exit status |
| `test-xdg-open.js` | Runs the browser opener against a stand-in for the editor's CLI socket and checks it sends the `openExternal` message that handler actually reads, and that it refuses an address the handler would have skipped in silence while still answering 200 | exit status |
| `test-process-monitor-extension.js` | Drives the process monitor extension against two snapshots that differ in every count and checks its notifications read the same either way. A notification cannot be edited once open, so any number baked into one freezes while the status bar beside it keeps moving. It also drives the Antigravity engine offer and the notice for a machine settings file the loader cannot read, in the window's language and in English | exit status |
| `test-bridge-relay.js` | Extracts the bridge relay from the Kotlin raw string it lives in and runs it against a stub bridge, driving the real bundled extension, so what is asserted is the message a user is shown. Nothing else reads that script: it is neither compiled nor linted, so a bridge change can be reverted with every suite green. Also refuses a command an extension sends that the relay has no branch for, whose only symptom is a five-second timeout naming neither the command nor the cause | exit status |
| `test-ui-scale.js` | Extracts the UI scale script that `addUiScaleScript` in `MainActivity.kt` registers to run as each page is parsed, and the bridge relay, and runs both against a fake page whose layout follows the measured WebView behaviour, driving the real **VSCodroid: UI Scale** command through the relay. What it pins is order and state the Kotlin test, matching text, cannot see: the page's viewport element rewritten as it is parsed with every other key kept, only the sizes that leave the page 320 CSS px wide offered or applied, a size that does not take effect put back to 100% once the page has drawn, and the workbench page the only one touched | exit status |
| `test-plain-text-page.js` | Extracts the script that `addPlainTextPageScript` in `VSCodroidWebView.kt` registers to run at the start of every document and runs it against fake documents: a top-level `text/plain` page, which is how the server answers a request it refuses, and the WebView's own error page at `chrome-error://chromewebdata/`, which is what a load that failed shows, are given the `Canvas` background of their own colour scheme, an HTML page and a frame of either kind are given nothing, and no page is left a global. Without it, under a dark theme, the first shows black text on the WebView's dark background in light mode, and the second in both modes | exit status |
| `test-download-capture.js` | Exercises the download-capture script, which is JavaScript inside a Kotlin raw string handed to `evaluateJavascript`, so nothing compiles or lints it and no Kotlin test reaches past the bridge methods it calls. What it pins is the deferred `revokeObjectURL`: the workbench revokes a `blob:` URL on the next task, and choosing a destination takes seconds, so without the deferral every save finds nothing to write while the Kotlin suite, lint and the build all stay green | exit status |
| `test-arrow-edge-guard.js` | Extracts the modifier interceptor from `KeyInjector.kt` and drives the keydown guard it installs in a fake DOM that dispatches through the capture, target and bubble phases, once per WebView user agent: a Left or Right at the start or end of a text box, any Left or Right in a number or email box, and below WebView 149 any Alt+Left or Alt+Right in a text box or on the editor's EditContext host, is cancelled, so spatial navigation cannot move focus out of it, also where the box or its container stops the key's propagation; one that can still move the caret, one held with Ctrl, Shift or Meta, one a handler already used, an Alt press from WebView 149, and every other key are left alone. It also checks that the listener the guard adds to a box is gone once the key is over, including on a box that stops the key in its own capture listener, as the terminal's textarea does. It also drives the same interceptor's latch on the editor's EditContext host: while Ctrl or Alt is latched the host is lent an empty EditContext, the next character composed or committed into it and a Backspace sent as a key press become the chord, a word still composing is ended first, and the editor gets its EditContext back when the latch is spent or cleared, with input restarted after the chord while the host keeps focus, or once focus has left, so that what is typed where focus went reaches it. The Kotlin test can only match the script's text, and swapping the two edges keeps every string it looks for | exit status |
| `test-modifier-release.js` | Extracts the two scripts that send a key row chord as DOM events, the announce script in `KeyInjector.announceKeystroke` and the modifier interceptor's `beforeinput` listener, with the `releaseModifiers` function both interpolate, runs them in a fake document, and feeds what they dispatch to a copy of the workbench's `ModifierKeyEmitter`. It checks that every modifier a chord carried comes up after it, Alt first and each with the rest still held, so no toolbar is left on its Alt action, as the split button was on Split Editor Down after Alt+Esc; that a key with nothing held sends nothing more; that a shortcut key lands at the body, with its modifiers released there, and any other key at the focused element, the two targets read from the line in `announceKeystroke` that picks them; and that nothing reads as an Alt pressed and released alone, which focuses the menu bar, including after a chord that took its own target out of the document. It also runs the recently used editors picker Ctrl+Tab opens, with the quick input's quick navigate check copied from the workbench: opened in the Command Palette, where it keeps the palette's input box and the row's chords and their releases land in its container, one or two Ctrl+Tabs from the row and a real Ctrl+Left as Chromium delivers it leave the picker open, and a hardware keyboard's Ctrl release still accepts it; a keyboard holding both Shifts has each release go on. Last, a composing keyboard types into a text box with Blink's order of composition events: a letter it adds with Ctrl latched comes out as the chord only once the composition is over, with the box as it was before the letter and its own `beforeinput` and `input` listeners never hearing it, and without the box losing the focus, so that one that commits what it holds on blur commits nothing; in the terminal, with xterm's composition handling copied from the shipped `@xterm/xterm`, after the word composed before it, also when the chord runs Quick Open, which takes the focus at once. A keyboard that commits types `ab` in the terminal, with xterm's read of its textarea on the keyboard's keydown of 229 copied too: a Ctrl+P after it that takes the focus leaves `ab` at the prompt rather than having the shell sent a delete, and a Ctrl+C after it is sent as ^C. The Kotlin tests can only match these scripts' text | exit status |
| `test-composing-enter.js` | Extracts the soft keyboard Enter script from `MainActivity.injectComposingEnter` and drives its keydown listener: an Enter with an empty `code`, which Gboard sends from a one-line box and the keybinding service cannot resolve, is given the `code` Enter, except while Ctrl or Alt is latched on the key row, and a Shift latched alone is spent on it, not applied; a composing Enter is still stopped and replaced outside the editor; and a real PageUp, PageDown, Ctrl+Home, Ctrl+End or Right pressed in the quick input while a word composes has `isComposing` cleared, so the quick input's keybindings run, while the same key elsewhere, any other key and a synthetic event keep it. `code` and `isComposing` are read-only on the fake event as on a real one, so assigning one instead of redefining it fails here | exit status |
| `test-chord-focus.js` | Extracts the modifier interceptor and the editor's chord handling from `KeyInjector.kt` and drives what the page does when the workbench answers the first key of a chord such as Esc Esc or Ctrl+K Z: focus stays where it is for the row's synthetic keys, so the keyboard and the row stay up, and moves for a physical keyboard's trusted keys, told apart by `window.event` at the moment of the focus call | exit status |
| `test-key-row-clipboard.js` | Runs the shipped modifier interceptor against controlled editor clipboard listeners, text boxes, bindings and Android clipboard answers, and checks that Ctrl latched on the extra key row copies and cuts in the right order and that Ctrl+V takes only the synthetic route, without a real WebView or Android clipboard | exit status |
| `test-terminal-typed-characters.js` | Extracts the terminal typing script from `MainActivity.injectTerminalTypedCharacters` and runs it with a model of xterm's textarea-change callback: input before or after the zero-delay timer sends each character once, no input releases the callback at the fallback, successive keys stay in order, and a deletion sends one Backspace. A negative control reproduces the dropped character; cancellation, callback receiver and arguments, reinjection, and unrelated events and timers retain their behavior | exit status |
| `test-chord-blur-terminal.js` | Extracts the modifier interceptor from `KeyInjector.setupModifierInterceptor` and the terminal typing script from `MainActivity.injectTerminalTypedCharacters` and runs both in one stub page with a model of xterm's composition send: with Ctrl latched, a letter a composing keyboard adds to a word in the terminal's field becomes the chord, the interceptor marks the blur that ends the word in `window.__vscodroidChordBlur`, the terminal script leaves that blur's send to xterm's own timer so the word goes out without the chord's letter, and the mark is cleared after the blur. Negative controls remove the mark on either side | exit status |
| `test-leave-curtain.js` | Extracts the reload script from `MainActivity.injectLeaveCurtain` and drives its `beforeunload` and `pageshow` listeners against a stub page and a fake clock: the curtain is on the root before any timer runs, in the root's colour or else the body's, and there is none for a page with no colour; a leave the workbench cancels, with `preventDefault` or with only `returnValue`, from a listener that runs before or after the script's, ends with none, already at the next frame and before any timer; a leave nobody cancels keeps it, a navigation that never commits gets the page back after five seconds, a restored page is not left covered, a second leave replaces the curtain rather than stacking one, a lowered curtain leaves no timer to take the next one down early, and a key pressed in an editor is noted on the page's clock while one elsewhere is not | exit status |
| `test-full-screen.js` | Extracts the script from `MainActivity.injectFullScreenShim` and runs the workbench's own calls against a stub page: a request reaches the bridge with the token and raises one `fullscreenchange`, a repeat raises none, a page without a token or a bridge fails, and every page is told its state once the workbench is listening and not before, and a request made earlier (the workbench restoring Zen Mode) enters without an event | exit status |
| `test-status-bar-scroll.js` | Extracts the script of `MainActivity.injectTouchTargetCSS` and runs it under `vm` against a stub window and one status bar row, driving the touch listeners it installs with fake touches: a finger moving right scrolls the row by that distance towards the hidden entries and the row stops at both ends, the next swipe continues from where the last was left, a row that fits does not move, a touch that starts elsewhere or with two fingers is left alone, a second finger, a touchend or a touchcancel ends the pan, the listeners are captured and passive, the row is found by its own selector, and the stylesheet rule that keeps the entries on one row is present and inside the coarse-pointer block | exit status |
| `test-text-box-touch.js` | Extracts the script of `MainActivity.injectTouchContextMenu` and runs it under `vm` against a stub page: a menu is refused focus while a text box or an editing host holds it with the keyboard up, and not with the keyboard down, on a mouse or from anything else; a touch that starts in a menu gives focus to nothing outside one until it is over; and the `mousedown` of a tap drops the selection of the focused text box, and nothing for a mouse, a read-only box, a box without focus or the editor | exit status |
| `test-file-drop.js` | Extracts the script of `MainActivity.injectFileDrop` and runs it under `vm` against a stub page: a drop of files whose drag said `text/plain` is stopped and sent again as `dragenter`, `dragover` and `drop` with the same data, each to the element then under the finger; the drag is accepted on its way except over a text control; files that said so, a piece of text and a drag of the page are left alone | exit status |
| `test-keyboard-guard.js` | Extracts the keyboard guard from `MainActivity.injectKeyboardGuard` and drives it in a fake DOM that dispatches through the capture, target and bubble phases: while the focused EditContext host composes a word, a caret key (the arrows, Home, End, PageUp, PageDown, Tab, Enter, Backspace, Delete), a key that types a character (one code point, alone or with Shift), the editor's own tap or long press, or `window.__vscodroidFinishComposition()` on a turn of the screen blurs and refocuses the host before the editor's handler runs, once and without writing `inputmode`; with a suggestion list open, Tab or Enter accepting a suggestion and a tap on a row do it after the list's handler instead, and Up, Down, PageUp and PageDown that move the list's highlight, and a character, not at all; and the same key with no word composing, any other key (the keyboard's own events with key code 229, a chord with Ctrl, Alt or Meta, any other named key), a tap outside the editor, a window resize event and the textarea edit path are left alone. It also checks that the keyboard going away puts the hold back on every host that is not composing, that a read-only editor's host never loses the hold, and that a tap outside text with the keyboard up and an editing host still focused, by the guard's own test or the workbench's gesture tap, asks the keyboard down under a manual `virtualKeyboardPolicy` that goes back to auto afterwards, while a drag, a long press, a tap that moves focus into a text box, a tap on a button that opens a menu and a touch in a context menu, or on one a tap has just closed, ask nothing, that no touch outside text holds the focused host while the keyboard is up, that a keyboard reported down while nothing that takes text has focus clears nothing a tap or typing counted, that a dismissal whose hide report preceded the last tap on text is void both inside and outside the focus wait, and that for a fixed 4 s window after a text field took focus, a dismissal report waits for the window's end and writes the hold only if the keyboard is still reported down then (keeping the 4 s window open even after an early visible report and bounce while clearing any pending hide mark and cancelling any pending late check on visible=true, leaving it unheld when visibility was not yet reported, waiting out a second focus inside the wait, keeping at most one pending check, and clearing it on a tap on text or pagehide), so a file that Quick Open or New File opens through such a gap or early bounce is not held while Back acts once the 4 s window ends, that a second request first puts the previous host's policy back, that the terminal's helper textarea is held down and let up as the editor's host is, and that typing in a text box with the keyboard up counts as aiming at text, so a terminal that Enter in the Command Palette opens keeps the keyboard up, while an untrusted `beforeinput`, typing with the keyboard down and typing into an element its text selector does not name do not count, and that a host blurred and focused again in one task keeps a keyboard that is up, holding nothing after a drag, a long press or a menu button and taking off the hold a turn of the phone left on it, while a hold put on at a focus with the keyboard up, a read-only host and a focus in a later task keep theirs. What it checks is order and state, which the Kotlin test, matching text, cannot see | exit status |
| `test-caret-drag.js` | Extracts the script of `MainActivity.injectCaretDrag` and runs it under `vm` against a stub window and editor, driving it with fake touches and pointers: which touches it takes (a finger on the text within reach of the one caret, nothing selected, a first move sideways) and which it leaves to the editor, the distance a finger keeps from the caret, the edge scrolling, a second finger and the lift | exit status |
| `test-auth-callback-provider.js` | Applies `patches/0019-callback-nonce.patch` to a copy of the upstream callback provider and runs it, with the bootstrap and delivery scripts read from `MainActivity.kt`: each minted request identity is registered with the bridge, early issuance is bounded, a failed flush is reported, and a return reaches only the document that minted it | exit status |
| `test-welcome.js` | Runs the welcome extension against stubs and checks that the walkthrough and side bar markers are written only after the command they record actually ran | exit status |
| `test-workbench-layout.js` | Executes the patched activity bar, modal, short-window visibility, panel sizing, gesture target and swatch tap decisions with mutation controls | exit status |
| `test-run-file.js` | Executes the Run File command with controlled documents and toolchain records, checks shell quoting and save ordering, and rejects four broken variants | exit status |
| `test-auth-bootstrap.js` | Executes the editor bootstrap completion callback with ready, refused, missing and stale-page results, and checks injection ordering against four broken variants | exit status |
| `check-extension-updates.py` | Compares bundled manifests, translations and browser entries with the commit that introduced their version directory; content changes require a new directory | exit status |
| `test-extension-updates.py` | Checks extension version enforcement against temporary Git histories, including formatting changes, committed edits, browser code and removed translations | exit status |
| `test-copilot-compile-guard.py` | Cuts the Copilot compile stage out of `build-vscode-oss.sh` and runs it under bash with npm replaced by a stub that leaves the SDK entry, an empty or partial `sdk` directory, or nothing: the stage must compile once more when the entry is missing, copy the SDK's definitions and builtin-skills, and fail when it is still incomplete. It also checks that the stage completes the whole `@github/copilot` package from the source by the packaging's own ignore rules, writes a file that was cut short again, and stops on a file in the copy that those rules leave out | exit status |
| `test-download-extensions.py` | Runs the extension extraction in `download-extensions.sh` against a temporary tree without registry access: an interrupted copy cannot reuse an old verification stamp | exit status |
| `test-patch-bash-system-rc.py` | Runs `patch-bash-system-rc.py` on bytes shaped like the bundled bash: both paths become empty strings and nothing else moves, `--check` tells a patched file from an unpatched one, and a binary that is not the one expected is refused and left alone | exit status |
| `test-patch-sysroot-paths.py` | Runs `patch-sysroot-paths.py` against header text built from its own search blocks: the rewrite, a second run over its own output, and the refusals for a header that changed, a block that appears twice and a missing file | exit status |
| `test-exec-trampoline.py` | Compiles the trampoline parser with a host loader and checks target-only, script, JDK option, empty argument and argument-limit rows | exit status |
| `test-exec-table-row.py` | Compiles `exec-table-row.c` with the host compiler and asks it about real files: a launcher gets its row's options by its path, through a link and under another spelling of the path, while another file of the same name, an interpreter whose rows are for scripts, a ninth option and a damaged or oversized table give none | exit status |
| `test-move-noreplace.py` | Compiles the move helper with the host compiler and calls it on real files: a taken name is refused with both files whole, a free name takes the entry, in the same directory or another, a path that leads to another directory is left alone, and only single names are taken; a file open for writing is told from one that is not, whichever process has it open or mapped, and one opened meanwhile does not end the caller. Linux only, because the calls are Linux system calls; skipped elsewhere | exit status |
| `test-selfexe-shim.py` | Compiles the real shim with the host compiler and runs probe programs under it: a program the loader started gets the recorded path from `readlink` and `readlinkat`, a program run directly keeps the kernel's answer, a missing or relative variable is not trusted, the answer is cut to the buffer like `readlink` cuts it, and other `/proc/self` links are untouched. For the alias, a symlink is followed by `openat` and `openat64` only under the directory and with the name the platform uses, a file created through the hook keeps its mode, and any other symlink is still refused | exit status |
| `test-release-versions.py` | Runs the release workflow's version extraction against literal declarations, comments and unsupported expressions, and the step that finds the build a tag publishes against a repository and a `gh` of its own | exit status |
| `test-musl-loader.py` | Runs `download-musl-loader.sh` offline against an index signed with a key made for the run and checks which loader it installs, refusing one placed outside the signed chain; then the rest of the download and native build scripts: what the Ruby pack strips, that the native builds take their output and work directories only from names of their own and never from a generic `OUT_DIR` or `WORK_DIR` in the environment, what `package-toolchains.sh` leaves for a skipped toolchain, which tools `setup.sh` asks for, and how a Termux `.deb` is read | exit status |
| `test-serve-network.js` | Exercises the Serve on Network port scan and its reachable versus local-only split, both halves of which cost the user something when wrong: a loopback-only server called reachable hands out an address that refuses, and a reachable one called local-only sends them to restart a working server. The classification is inferred from two probes because an app process cannot read `/proc/net/tcp` at all, and inference is what needs a test. `scanPorts` takes its connector, so nothing here opens a socket | exit status |
| `test-page-scripts.js` | Walks the Kotlin source tree, collects every JavaScript raw string handed to `evaluateJavascript` or `addDocumentStartJavaScript` (along with the script-producer helpers and `KeyInjector.kt`), substitutes a valid JavaScript identifier for each Kotlin string template, and compiles every script as a classic script with `vm.Script` so a syntax error in an unharnessed page injector fails in CI instead of being dropped silently by WebView at runtime | exit status |
| `test-server-serve-file.js` | Applies `patches/0043-serve-only-regular-files.patch` to a copy of the upstream `webClientServer.ts` and runs `serveFile` over loopback HTTP: regular files retain their ETag and 304 cache behavior, special files return 404 without stalling the server, and path replacement cannot bypass the file-type check | exit status |
| `test-saf-mirror-usage.js` | Applies `patches/0035-claim-device-folder-copies-before-use.patch`, `patches/0038-publish-workspace-resource-roots.patch`, and `patches/0042-tolerate-non-list-workspace-folders.patch` to copies of the upstream workbench configuration files and runs them under `vm`: verifies SAF mirror workspace claiming and root publication, that a saved workspace whose device-folder copy is missing still opens and publishes the remaining roots while warning the user, and that a workspace file whose `folders` value is not an array opens and reloads without throwing | exit status |
| `test-server-run-proof.js` | Applies `patches/0039-authenticate-the-editor-listener.patch` to a copy of the listener and checks that it answers `/vscodroid-server-proof/<challenge>` before normal request handling, uncached and as plain text, and refuses a method other than GET and a challenge of the wrong length | exit status |
| `test-server-startup.js` | Applies patches 0018 (a debug terminal command without `/usr/bin/env`), 0036 (the editor exits on a listener error before it is listening) and 0037 (current startup state retained) to fixtures of the files they change and runs the result | exit status |
| `test-native-shims.py` | Compiles functions taken from `glibc-shim.c`, `seccomp-shim.c` and `cond-clockwait.c` with the host compiler under the undefined-behaviour sanitizer and runs them against fixtures: the `sigaction` guard, both `strerror_r` forms, the copy ranges, the epoll timeouts, the ctype tables and the clock waits; the `statx` fallback and the unwinder shims run on Linux only and are skipped elsewhere | exit status |
| `test-maintenance-scripts.py` | Offline fixtures for the packaging, release and device maintenance scripts and for the document gates: each is run against a throwaway tree that holds the input it must refuse, with network access refused for the whole run. The case that runs `check-workflow-steps.py` is skipped where PyYAML is missing for the interpreter started with `-I`, as the case starts the check (one in the user site does not count), which CI images never are | exit status |
| `test-check-server-published.py` | Runs `check-server-published.py` inside throwaway repositories holding a copy of the real `codeoss-build.yml`, so each refusal can be shown in turn: a changed, added or removed input of the server cache key, a tag built at another pin, a missing or unfetched tag | exit status |
| `test-language-detection.py` | Runs `patch-language-detection.py` against small fixtures of the language detection package: the browser backend loads without a browser `require` shim, a second patch and check change nothing, and an unpatched, unknown or changed package is refused without anything written | exit status |

**Important notes:**
- Scripts are designed for macOS and Linux (macOS uses `bsdtar` for `.deb` extraction).
- `fetch-vscode-oss.sh` needs the `gh` CLI authenticated, or `VSCODE_OSS_URL` pointing at a tarball. This is now enforced rather than assumed: a cached tarball is checked against the digest its release carries, and when `gh` cannot report that digest the script stops instead of building bytes nothing verified. `VSCODE_OSS_SHA256` gives the `VSCODE_OSS_URL` path a digest to check against, which is the way to work offline against a tarball you already trust. Without either variable the tarball must also be the one `SERVER_SHA256` pins (see [Cutting a release](#cutting-a-release)); naming a digest or a local URL replaces that check, as `build.yml` does for the tree it built itself.
- The Node.js binary (`libnode.so`) is Termux's `nodejs-lts` package, installed by `download-node.sh`. It is not cross-compiled here and not checked in. An earlier hand-cross-compiled build was abandoned for segfaulting inside several CLI tools; its scripts and Termux-derived node patches were removed on 2026-08-14 and are recoverable with `git log --diff-filter=D -- toolchains/` if that fallback is ever needed.

## The on-device test suite

**Before testing an APK built in a worktree, copy the artifact trees into it.**

```bash
MAIN=/path/to/the/main/checkout
for d in jniLibs assets/vscode-reh assets/usr; do
    cp -R "$MAIN/android/app/src/main/$d" android/app/src/main/$d
done
```

`jniLibs/`, `assets/vscode-reh` and `assets/usr` are gitignored build output that
the download scripts fill in. A fresh worktree has none of them, and nothing
fails: the build is green, the APK is written, `adb install` succeeds, the splash
screen appears. Then the screen goes white and stays white, because the APK
contains **zero** native libraries and the server cannot start:

```
Cannot run program ".../lib/arm64/libnode.so": error=2, No such file or directory
```

`error=2` is the string to search for, because nothing else points here. A white
screen after a successful setup reads as a WebView or server problem, and every
visible clue leads away from an APK that is structurally complete and empty of
content. The same hole has also produced an APK carrying no server files at all,
noticed only because its size looked wrong rather than because anything
reported it.

A worktree has one other missing-file trap, and the contrast is the point: without
`local.properties` the build dies in well under a second, loudly and at the right
place. This one costs more precisely because it passes every gate first.


`scripts/device-test.sh` installs the APK and checks that what shipped actually
runs: the server answers, every bundled tool starts, and Python imports the ten
modules that need a bundled library behind them. It also reads what a toolchain
install left behind and how the terminal is configured to start.

Two limits are worth knowing before reading a green run. Almost everything goes
through `run-as`, which is a different SELinux domain than the app and may
execute files the app itself is refused, so no result there says a command works
in the app's own terminal. And a default run clears app data, which removes any
installed toolchain: the toolchain checks then report skipped, and only
`--skip-install` on a device that has one makes them measure anything.

**Nothing runs it automatically, and that is a measured conclusion rather than an
oversight.** GitHub's arm64 runners expose no `/dev/kvm`, so an emulator there
runs under full software emulation; and fourteen of the seventeen bundled binaries
request `/system/bin/linker64`, so running them under `qemu-user` needs Android's
Bionic from a system image: 2.1 GB, inside a partitioned disk image. Both routes
were attempted and measured; the issue tracker carries the evidence.

So it falls to a person. Two suites, one cadence (`device-test.sh` inspects what
shipped, `--instrumented` runs the app):

- before tagging a release: **both**, and the instrumented one first, because it
  is the only thing here that starts the app rather than reading what was packed
  into it; then the minified release build as `docs/10-RELEASE_PLAN.md` 6.5
  describes, since both suites run the debug build;
- after changing anything under `scripts/download-*.sh` or `scripts/build-*.sh`,
  which decide what gets bundled: `device-test.sh`;
- after a Node, Python or VS Code version bump: `device-test.sh`;
- after touching `MainActivity`, `SplashActivity`, `NodeService`, `ProcessManager`
  or `FirstRunSetup`: `--instrumented`, the only thing that runs them on a
  device. The JVM suite reaches parts of all five; what it never does is start
  the app.

`--instrumented` writes what it did to
`android/app/build/reports/device-run.txt`, which is not tracked: the time, the
commit, the device fingerprint, Gradle's exit status, the counts read out of the
XML that run wrote, and what became of the record below. A suite that never
started says so there instead of reporting zero failures, and the script then
exits 1 even when Gradle's own status was 0.

**A release requires both API levels.** Run `--instrumented` on separate arm64
devices for the app's `minSdk` and `targetSdk` in `android/app/build.gradle.kts`.
A complete, clean run updates its section in `DEVICE_RUN_RECORD`. It keeps the
other section only if the app and test trees, the scripts that package the app
and the pinned server still match. Uncommitted changes in any of them prevent
recording. A legacy record needs fresh runs at both levels.
Run `python3 scripts/check-device-run-record.py` before committing the record.
[Cutting a release](#cutting-a-release) gives the order of the steps.

```bash
bash scripts/device-test.sh                 # build, install, and test
bash scripts/device-test.sh --skip-build    # test an APK you already built
bash scripts/device-test.sh --self-check    # no device: just check the suite reads its own expectations
bash scripts/device-test.sh --instrumented  # run the androidTest suite on a booted arm64 emulator
```

`--instrumented` checks its preconditions before handing off to
`./gradlew connectedDebugAndroidTest`, because both things that go wrong here go
wrong as a timeout rather than as a message: an x86_64 emulator accepts the
install and then has no arm64 library to load, and the gitignored asset tree
being absent produces an APK that builds, installs, opens, and dies. It names
every missing precondition rather than stopping at the first. With more than one
emulator attached it refuses and asks for `--device SERIAL`, which it passes on
as `ANDROID_SERIAL`; Gradle would otherwise pick one for itself and not say
which, so a green run would not name the API level it was green on.

This suite once demanded Node `v20.x` for two releases after the runtime moved to
24.18.0, and the drift was found by reading it rather than by running it. The
versions it checks are now read from the build rather than written down, and
`--self-check` runs in CI to confirm those readings still resolve, but neither
replaces running it on a device.

### Test the wire, not only the predicate

Pulling a decision into a pure function makes it easy to test and easy to leave
disconnected. Two of these shipped: `heapCeilingMb` and the port-reuse branch in
`PortFinder` were both well covered, and both could be cut out of the code that
runs with every one of their tests still green. The tests named the right
behaviour and never checked that anything used it.

Three habits catch it, and they are cheap:

**Assert at the far end of the wire.** Something downstream can usually already
observe the value. `ProcessManagerTest` spawns `/bin/echo` and merges stderr
into stdout, so the process prints its own arguments and the output drain
mirrors them into `server.log`, where the test reads them back. The command
line was observable before anyone tried to assert on it. Look for the seam that
exists before adding one.

**Pick a fixture value the broken path cannot also produce.** This is what let
both of them through. A 4 GB device derives a 512 MB ceiling, which is exactly
the literal that the regression restores, so the obvious fixture agrees with the
bug; 3 GB derives 384 and the test bites. `findAvailablePort()` scans upward
from a fixed default, so the first remembered port and a fresh scan return the
same number, and a test comparing two calls to each other moves with the bug
instead of catching it -- holding the first port forces the paths apart.

**Before asserting that something did not change, prove the code that would have
changed it actually ran.** "Unchanged" is the same result for "correctly guarded"
and "never reached", and nothing in the run distinguishes them. `settings.json` is
written through `writeAtomically` so a failed write leaves the user's file intact
-- but the method returns early when there is nothing to refresh, several lines
above the write. A test asserting the file survived a failed write passes just as
happily when the refresh decided there was nothing to do and no write was ever
attempted. The fix is to make the success case assert the file *did* change, which
establishes that the write path is reachable with that fixture; only then does the
failure case mean anything. The same reasoning applies to any `verify(exactly = 0)`
and to every "still exists", "was not deleted", "was left alone".

When the thing being judged is a guard rather than a test, measure the tree it
will guard, not the tree that caused it to be written. A rule for the welcome
screen was scored against the content the fix replaced, and every number in that
reading was correct (right command, right tree, right moment), but it described
what the rule was written to remove rather than what would have to pass it
afterwards. Nothing marks that mistake, because the data comes out of the very
file the change edits.

Confirm it rather than assuming: delete the line under test, run the suite, and
check that something red points at the deletion. A test that stays green has not
been proven wrong, only proven silent.

One case does not yield to a better fixture. When two situations are
indistinguishable in the data the code can see, no assertion separates them: a
copy interrupted partway through and an unsaved local edit both present as
"the mirror is newer and a different length", and nothing else is recorded. The
answer there was to remove one of the states rather than to test harder --
a copy now lands beside its target and is moved into place once it completes, so
an interrupted one leaves nothing behind at all. With that state impossible, the
rule could go back to preferring the newer file and lose nothing. If a fixture
cannot be written that tells two cases apart, that is worth reading as a
statement about the code rather than about the test.

And some methods cannot be called at all. A lifecycle callback needs an Activity,
an Activity cannot be built in a plain JVM test, and mockk cannot intercept the
`super` call inside it -- `onTrimMemory` gives "Method onTrimMemory in
android.app.Activity not mocked" however it is approached. Extraction cannot make
a line in there reachable. What it can do is **empty the method until nothing
worth testing is left inside it**: move the decision out with the data it needs,
and leave behind only `super`, one call, and the effects that genuinely need the
platform. `memoryPressureOf` came out of `onTrimMemory` that way, and the
comparison bug it guards against went from surviving the whole suite to dying
against one test.

The boundary matters, because this reads like permission to split anything.
It applies where a test cannot invoke the method: lifecycle callbacks, platform
`super` calls. Everywhere else the six call sites before it needed no production
change at all -- the seam already existed and was idle. Reach for this only after
looking for that, and say which one you found.

The same boundary governs source-text tests (`SourceScan`). Use `SourceScan` only
when the behaviour under test genuinely cannot execute on the JVM (for example,
wiring inside an `Activity` lifecycle callback or an injected WebView script that
has no runnable host harness). State that reason in a short comment at the top of
the test class or method so a later reader can tell why a behavioural test was not
written, and replace it with a real execution test if a seam opens up.

## Building

### Debug Build

```bash
cd android && ./gradlew assembleDebug
```

Output: `android/app/build/outputs/apk/debug/app-debug.apk` (debug package name: `com.vscodroid.debug`)

### Unit Tests

```bash
cd android && ./gradlew testDebugUnitTest
```

The suite needs a JVM whose default filesystem provides `java.nio.file.SecureDirectoryStream`.
`StorageManager` refuses to delete anything without one, so on such a JVM every test that expects a
deletion fails. The test task checks this before the first test and stops with a message naming the
JVM it found. Linux JDKs provide it, and CI runs Temurin 17 on Linux. On macOS it depends on the
JDK: Homebrew's OpenJDK 21 does not provide it, and the JetBrains Runtime 25 that Android Studio
bundles does and runs the whole suite. To check another JDK, point `JAVA_HOME` at it and run one
class; the task stops at once if the JDK falls short:

```bash
cd android && JAVA_HOME=/path/to/jdk ./gradlew :app:testDebugUnitTest --tests 'com.vscodroid.StartColorTest'
```

This is the JVM suite, and it needs no device: `build.yml`'s test job runs it against the real
Code - OSS server tree of that revision and stub native libraries, and a test that reads the server
tree skips on a checkout that has none. Results land as XML in `android/app/build/test-results/testDebugUnitTest/`
and as HTML in `android/app/build/reports/tests/testDebugUnitTest/`. The instrumented suite is a
separate thing, covered under [The on-device test suite](#the-on-device-test-suite); CI compiles
it and never runs it.

### Dependency verification

Every dependency, plugin and build tool Gradle resolves is checked against a sha256 in `android/gradle/verification-metadata.xml` (verification on, signatures off). Without it the Android Gradle Plugin and every library are pinned by version only, and a repository that served other bytes under a pinned version would be built, in the job that holds the signing key included. **Regenerate the file on every dependency bump**: a change to `android/gradle/libs.versions.toml`, to a dependency or plugin in a `*.gradle.kts`, to the Android Gradle Plugin or to the Gradle wrapper.

```bash
bash scripts/update-gradle-verification.sh
```

It rewrites the file from nothing, so no entry outlives its version, in a copy of the working tree with stub assets and from an empty Gradle home (Gradle skips the parent POMs and BOMs a warm home already parsed, and a cold runner then fails on them, so it downloads everything again and takes minutes). It builds every configuration the CI jobs build: the debug app and its instrumented tests, the unit tests, lint, the shrinkers of `r8.yml`, and the release APK and bundle (`release.yml`, signed with a key made for the run), which is where the release-only tooling (bundletool, apksig, the signing and packaging libraries) is resolved. It then resolves every other configuration that can be resolved on its own, which adds JaCoCo for the coverage report (`-PvscodroidCoverage`) and the instrumented test runner's artifacts if no task had asked for them, and stops on a download that fails. Gradle records the artifacts the machine it runs on resolves, and the Android Gradle Plugin takes its `aapt2` by operating system, so the script adds the Linux and macOS `aapt2` jars, hashed from Google's Maven repository. Read the diff: a bump should move its own lines. A Gradle job that meets an artifact the file does not name fails with "Dependency verification failed" and names it, and the answer to that is the script, never switching verification off (`lint.yml` and `release.yml` refuse a file that is absent, switched off or carries a blanket trust entry).

What is not covered: the Android SDK packages (platform, build tools, NDK), which are not Gradle artifacts; the Gradle distribution, which `distributionSha256Sum` in the wrapper properties pins; and Windows, whose `aapt2` is not recorded (the scripts here are for macOS and Linux). The script runs the release tasks on a stub tree and cannot run `release.yml` itself, so the dry run of that workflow is the first run that would show an artifact only that job resolves. `connectedDebugAndroidTest`, which `device-test.sh --instrumented` runs, needs a device and is not run by the script; the artifacts its test runner needs are the ones the sweep above resolves.

### Version Bump

`versionCode` and `versionName` both live in `android/app/build.gradle.kts`, and both have
to move. They are not interchangeable. `FirstRunSetup.setupIsStale()` compares both, and the
package's `lastUpdateTime` as well, so either one moving, or a reinstall of the same version,
re-extracts the assets, and the versionCode is what makes that reliable: Play
refuses a repeated versionCode, while nothing stops two builds declaring one versionName.
`getPreviousVersionCode()` and the migrations it feeds threshold on `versionCode` alone.
`markSetupComplete()` stores all three together.

### Release Build

Release builds require a signing keystore configured via environment variables:

```bash
export VSCODROID_KEYSTORE_FILE=/path/to/keystore.jks
export VSCODROID_KEYSTORE_PASSWORD=...
export VSCODROID_KEY_ALIAS=...
export VSCODROID_KEY_PASSWORD=...

cd android && ./gradlew assembleRelease
```

### Android App Bundle (for Play Store)

```bash
cd android && ./gradlew bundleRelease
```

This produces an AAB at `android/app/build/outputs/bundle/release/app-release.aab` carrying the
Ruby, Java, C/C++, Codex and GitHub Copilot Chat toolchains as asset packs. Each declares `deliveryType = "on-demand"`, so none
is downloaded with the app and none counts against the base module's size cap.

### Cutting a release

`docs/10-RELEASE_PLAN.md` section 6.5 is the checklist (changelog, version, the minified build on an emulator, the tag). Three things have to be settled before its dry run, in this order, because each is checked against the one before it.

1. **The server.** `release.yml` ships the `server-<version>` asset and builds none of its own, so a change to anything that decides the server tree needs a republish before the tag. Those files are the ones `codeoss-build.yml` hashes into its cache key, `patches/` and `fetch-vscode-oss.sh` among them, and `check-server-published.py` reads the same list. Dispatch "Build Code - OSS server" on `main`. Its job summary prints the size and digest of the asset it replaced beside the new ones: identical means nothing changed, different means comparing the two trees before going on. Then commit the line it prints as `SERVER_SHA256` at the root, in a commit of its own. That file is not an input of the server tree, on purpose, so committing it makes nothing stale. `check-server-published.py` compares the line with the asset the release carries now, and `fetch-vscode-oss.sh` holds every tarball it fetches without a digest or a URL of your own to it, which is what turns a replaced asset into a visible commit instead of a silent swap.
2. **The device runs.** Commit the app, Gradle build, and test changes first. On the same day as the dry run, fetch and package the pinned server and toolchains with `scripts/build-all.sh`, then run `bash scripts/device-test.sh --instrumented --device <serial>` once at `minSdk` and once at `targetSdk`, in either order, on disposable arm64 AVDs. The suite uninstalls the app after each run and writes `DEVICE_RUN_RECORD` alongside `DEVICE_RUN_PACKAGES`. A single level leaves the gate red. Check `python3 scripts/check-device-run-record.py`, then commit `DEVICE_RUN_RECORD` and `DEVICE_RUN_PACKAGES` together and alone. Repeat both runs if the app sources, the test sources, the pinned server or anything the app is packaged with changes (`TREES` in `check-device-run-record.py` lists the files); the dry run also compares `DEVICE_RUN_PACKAGES` against the packages it resolves and goes red when one moved since the device runs, printing the list of what moved.
3. **The dry run, the minified run, then the tag.** Dispatch `release.yml` on `main`. Its build job runs in the `release` environment, which only `main` and `v*` tags may use, so a dispatch from another ref is refused before its first step. Its first gates are the record and the server line above. Once the dry run is green, download the signed APK from its `release-artifacts` upload, run `bash scripts/device-test.sh --minified --apk <file> --device <serial>` on a disposable arm64 AVD to write `[minified]` into `DEVICE_RUN_RECORD`, commit `DEVICE_RUN_RECORD` alone, and then tag that commit. A tag builds nothing: it publishes the files of the dry run whose APK `[minified]` names, so what a device ran is what a user installs. The tag is refused without `[minified]`, when any other file differs from the commit that run built, and when the run's files are gone, which GitHub keeps for 90 days.

Skipping the first step fails the second: the record names the digest of the tarball in `server/`, which has to be the pinned one.

**What a rebuild can and cannot reproduce.** A release resolves its Termux components (Node, Python, git, Ruby, the JDK, clang, Codex and their libraries) and musl's loader from the live indexes the day it is built, and no lock is kept, because none can work: the package pools keep one version of a package. Measured on 2026-12-02, with listing and HEAD requests only. The directories under `packages.termux.dev/apt/termux-main/pool/main/` of seven packages the build uses (`nodejs-lts`, `python`, `git`, `openssl`, `openjdk-25`, `ruby`, `clang`) each list a single version (`nodejs-lts` only 24.22.3, `git` only 2.56.1-1, published the day before). `nodejs-lts` 24.22.1 and 24.22.2-1, which the manifests of v1.6.0 and v1.8.0 recorded, answer 404 there, on `packages-cf.termux.dev` and on `mirror.mwt.me`, the scripts' default at the time. Of the 58 `.deb` files recorded in the build manifest of v1.11.0, eight days old, 12 were already gone (python, ruby, zstd, libyaml and termux-licenses among them); v1.10.1 had 13 gone and v1.9.0 14. Alpine's `v3.23/main/aarch64` holds only `musl-1.2.5-r24`. So a second dry run, or a rebuild of an old tag, holds whatever the signed indexes hold that day, which is why a tag publishes the dry run's files instead of building its own. The build manifest attached to each release (`build-manifest.txt`, the version and sha256 of every `.deb` and of the loader) records what a given build used; it is not a way to build it again. A lock of names and digests could only make such a rebuild fail with a clear message, and since upstream publishes almost daily it would do so most weeks, so none is offered.

## Continuous Integration

Ten workflows, and what triggers each is worth knowing before assuming a change was checked.
Read the triggers from `.github/workflows/` rather than from here if the answer matters.

| Workflow | Runs on | What it does |
| -------- | ------- | ------------ |
| `build.yml` | pull requests to `main`, and pushes to `main` | Builds the Code - OSS server for the revision through `codeoss-build.yml`, prepares the assets around that tree and builds the debug APK. A separate job fetches and copies the same server artifact, runs `testDebugUnitTest`, permits only the four named pack-dependent skips, uploads the unit test XML results and HTML report as an artifact, and compiles the instrumented suite with `assembleDebugAndroidTest`. Packs are checked in `release.yml`; compiling the instrumented suite does not run it on a device |
| `lint.yml` | pull requests to `main`, and pushes to `main` | Android Lint, the `check-*.py` gates that read committed sources, `device-test.sh --self-check`, and every `scripts/test-*.js` and `scripts/test-*.py` |
| `r8.yml` (`Shrinker`) | a Monday 03:00 UTC cron, `workflow_dispatch`, and pull requests or pushes to `main` touching the build configuration, `scripts/verify-r8-keeps.py`, or the app Kotlin, resources and manifest | Runs the three release-only gates (R8, the resource shrinker and lintVital) through `:app:optimizeReleaseResources :app:lintVitalRelease`, then runs `scripts/verify-r8-keeps.py` against the generated `seeds.txt` and `mapping.txt` to verify manifest components, `@JavascriptInterface` methods, `VSCodroidApp` and `Throwable` subclasses survived unrenamed and unstripped |
| `release.yml` | `workflow_dispatch`, and a `v*` tag | Dispatched, it builds and publishes nothing: it first checks that both device runs certify the commit (`check-device-run-record.py`), then that the published server was built from the same inputs as the commit being released and is the asset `SERVER_SHA256` records (`check-server-published.py`), then builds and signs the APK and AAB, packages the toolchain ZIPs and writes the build manifest. A tag publishes and builds nothing: it checks the record (`--tag`) and the version, takes the files of the dispatched run whose APK a device ran, publishes them as the GitHub Release, and stages the AAB, R8 `mapping.txt`, native symbols, and `whatsnew/` release notes as a draft on the Google Play production track via Workload Identity Federation (`play-release`) |
| `play-upload.yml` | `workflow_dispatch` only | Downloads `VSCodroid-<tag>.aab`, `VSCodroid-<tag>-symbols.zip` (or legacy `app-release.*` on releases prior to v1.14.2), and `mapping.txt` (when recorded in `checksums.sha256`) from an existing `v*` GitHub Release (verifying each against `checksums.sha256` and the tag's `versionCode`) and uploads them with `whatsnew/` notes to a chosen Google Play track and status using keyless Workload Identity Federation inside the `release` environment |
| `build-vscode-oss.yml` | `workflow_dispatch` only | Builds Code - OSS from source through `codeoss-build.yml` on an arm64 runner, never from the build cache, 12 to 13 minutes per run since late August 2026, once per VS Code version, under a read-only token; a second, write-scoped job publishes the tarball that release builds and local builds fetch and moves the `server-<version>` tag to the commit it built, then prints in its job summary the line to commit as `SERVER_SHA256` beside the size and digest of the asset it replaced. The release notes name that commit, ref and run, and they are the record to read: a clone that fetched the tag before a rebuild keeps the old commit, and `git fetch --tags` refuses to update it. `git fetch --force origin 'refs/tags/server-*:refs/tags/server-*'` brings a clone's server tags up to date |
| `codeoss-build.yml` | `workflow_call` only | The reusable build behind the two rows above: resolves the pinned version and commit, builds the server tree with `build-vscode-oss.sh`, checks it with `fetch-vscode-oss.sh` and uploads it as an artifact for the caller. When none of the files that decide the tree changed since a build, it restores that tarball from the cache and builds nothing, unless the caller passes `fresh: true`, which `build-vscode-oss.yml` does so that a publish always builds. The files that decide the tree are the ones hashed into that cache key, and `check-server-published.py` reads the same list |
| `patch-drift.yml` | Mondays at 04:00 UTC and `workflow_dispatch` | Reports the full patch series against upstream and fails for new drift, a lost patch or EditContext premise, or an incomplete check. Rebase the first failure before interpreting later ones. Stays outside branch protection |
| `pages.yml` | pushes to `main` touching `docs/site/**`, `docs/USER_GUIDE.md`, `docs/PRIVACY_POLICY.md`, `CHANGELOG.md`, `scripts/build-docs-site.py`, `scripts/fetch-site-live.py` or the workflow itself, a finished `release.yml` run, a Monday 04:17 UTC cron, and `workflow_dispatch` | Builds and deploys the documentation site |
| `self-check-node-compat.yml` | pull requests to `main` touching the four named TypeScript fixture checks, `scripts/lib/apply-fixture-patch.js` or the workflow, and `workflow_dispatch` | Confirms the four checks explain the missing API on Node 20 and pass on Node 24 |

Two consequences of the push triggers. Most of this history landed straight on `main` rather than through a pull request, which is why `build.yml`, `lint.yml` and `r8.yml` all carry one: a gate that only ran on pull requests would have seen a minority of what shipped. Since 2026-08-24 almost every change has come through a pull request, though a few commits still landed on `main` directly, and the push runs earn their place either way: they build the commit that actually lands, and `r8.yml` watches the same 12 build-configuration, keep-rule, and app-source paths on both pull requests and pushes to `main`. And `r8.yml` is deliberately absent from branch protection, because a `pull_request` trigger with a paths filter creates no check run at all on a pull request matching none of them, so a required check would wait forever.

A run that a newer run cancelled shows as unsuccessful on its commit for good, so only a pull request cancels. `build.yml`, `lint.yml`, `r8.yml` and `self-check-node-compat.yml` cancel in progress for a pull request alone, which supersedes its own earlier run, and the first three give every push to `main` a group of its own, the commit, so a burst of merges leaves every commit with a verdict. `cancel-in-progress: false` on one shared group would not do that: GitHub keeps one pending run per group, and a third push replaces it. `pages.yml` still cancels, because an older deploy must not finish after a newer one, and `release.yml` serialises a moved tag on purpose. `check-workflow-steps.py` holds all of this.

## Testing on Device

### Install and Launch

```bash
# Build and install (clears app data to ensure clean state)
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
adb shell pm clear com.vscodroid.debug

# Launch via SplashActivity (required after clearing data for first-run extraction)
adb shell am start -n com.vscodroid.debug/com.vscodroid.SplashActivity
```

**Important:** After clearing app data or a fresh install, you must launch via `SplashActivity` (not `MainActivity`) so that first-run asset extraction runs.

### Chrome DevTools (WebView debugging)

```bash
# Get the app PID
adb shell ps -A | grep vscodroid

# Forward DevTools port
adb forward tcp:9222 localabstract:webview_devtools_remote_<PID>
```

Then open `chrome://inspect` in Chrome. Note: the CDP WebSocket connection must be made without an Origin header (origin restriction blocks connections).

### Quick Deploy Script

```bash
./scripts/deploy.sh
```

This builds the debug APK (Gradle is incremental, so an unchanged tree costs seconds; `SKIP_BUILD=1` installs whatever is on disk, for an APK fetched from CI), installs it and launches SplashActivity. With more than one device attached it refuses unless `ANDROID_SERIAL` names one. It does not clear app data, but `adb install -r` moves the package's `lastUpdateTime`, which `FirstRunSetup.setupIsStale()` compares, so the next SplashActivity launch runs setup again over the existing data; use the `pm clear` above for a clean state. It starts `com.vscodroid.debug`, which is what `assembleDebug` produces; set `PKG` to launch another package. SplashActivity rather than MainActivity, because MainActivity skips the repairs SplashActivity runs on every launch; when setup is stale, `MainActivity.handOffToSetup()` sends the launch back to SplashActivity anyway.

### What to Test

After deploying, verify these core flows:

1. **First-run extraction** completes with progress bar (SplashActivity)
2. **Editor** opens, can create/edit/save files
3. **Terminal** opens with bash, `node --version` and `python3 --version` work
4. **Extensions** can be searched and installed from Open VSX
5. **Git** works in terminal and SCM panel
6. **Extra Key Row** appears when keyboard is open, Ctrl+S / Ctrl+P work
7. **Crash recovery** -- kill Node.js process (`adb shell kill <PID>`), app auto-restarts

### Debugging on Device

```bash
# The app's own log lines, by component
adb logcat -s VSCodroid.MainActivity VSCodroid.NodeService VSCodroid.ProcessManager VSCodroid.ToolchainManager

# Everything the app process writes
adb logcat --pid=$(adb shell pidof com.vscodroid.debug)

# Memory
adb shell dumpsys meminfo com.vscodroid.debug

# The Node process the server runs in
adb shell ps -A | grep libnode
```

The Node process's stdout and stderr are merged and forwarded line by line to logcat by
`ProcessManager`, under `VSCodroid.ProcessManager` with a `[node]` prefix. That goes through
`Logger.d`, which emits only when the package is debuggable, so the lines are in a debug
build and not in a release one. The same reader also appends every line to `server.log`
through `ServerLog`, in every build, which is what `CrashReporter.generateBugReport` reads
its last 200 lines from. That file sits beside `remoteagent.log`, which the editor server
writes itself, in the directory `ProcessManager` hands it as `--logsPath`
(`Environment.getLogsDir`):

```bash
adb shell run-as com.vscodroid.debug ls files/home/.vscodroid/data/logs
```

Those `[node]` lines come from a reader `ProcessManager` attaches to the process it spawned. A server it adopted instead has no such process behind it and produces none. Adoption is what happens when the app process is killed and the editor server it forked survives: the editor listens on a private Unix socket of its own (`files/e-<hash>.sock`), not on the port, which belonged to the dead process's `EditorGateway`, so the next start binds the port again and points it at that socket once the survivor has answered `/version` and the run proof. A successful adoption writes no line of its own, so in a post-crash session read `Server ready after ...ms` and `Server is ready on port NNNN` with no `[node]` lines around them as an adopted server rather than a dead one.

To probe the server yourself, take the port from logcat (`Server is ready on port NNNN`,
logged by `NodeService` at info level, so it is there in both build types) and reach it
through a forward. On a session that has been up for hours the line has usually rolled out
of the ring buffer; `assets/server.js` writes the same port down beside the pid of the
server it forked, and removes it when that server exits, so the file answers whenever there
is a server to probe:

```bash
# The port again, when the log line is gone
adb shell run-as com.vscodroid.debug cat files/server/editor-server.pid

adb forward tcp:$PORT tcp:$PORT
curl -s -o /dev/null -w '%{http_code}\n' "http://127.0.0.1:$PORT/version"
adb forward --remove tcp:$PORT
```

`/version` specifically, and only a `200` counts. There is no `/healthz`. `/` is not a
substitute: it requires a connection token, so an unauthenticated request answers 403,
and a check that accepts anything below 500 calls a server healthy without establishing
that authenticated editor requests will succeed. Adoption additionally verifies a fresh challenge at
`/vscodroid-server-proof/<nonce>` before trusting the listener.
`scripts/device-test.sh` probes it exactly this way.

## How to Add a New Bundled Tool

To bundle a new tool (e.g., a new CLI binary from Termux):

### 1. Create or modify a download script

Add the package to `REQUIRED_PACKAGES` in `scripts/download-termux-tools.sh`, or create a new script in `scripts/` that sources `scripts/lib/termux-packages.sh`. Do not hand-roll the download: the library owns the index fetch, the signature check on that index, package resolution and the per-`.deb` digest check, so a `curl` straight at a `.deb` is the one payload in the tree whose bytes are never measured against anything signed. Nothing in CI will tell you, because `check-build-steps.py` checks that scripts are documented and invoked, not how they fetch.

```bash
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(dirname "$SCRIPT_DIR")"
WORK_DIR="$ROOT_DIR/toolchains/termux-packages"   # required; the library refuses to act without it

# The index fetch, its signature check, resolution and the digest check on each
# .deb. It also picks the mirror; TERMUX_MIRROR still overrides it.
. "$SCRIPT_DIR/lib/termux-packages.sh"

REQUIRED_PACKAGES=(tool libdep)

termux_fetch_index
termux_resolve_packages resolved-tool.tsv "${REQUIRED_PACKAGES[@]}"
termux_download_packages "${REQUIRED_PACKAGES[@]}"
termux_extract_packages "${REQUIRED_PACKAGES[@]}"

# What the caller still owns: where the files go, and which are ELF objects.
# Each package unpacks to $WORK_DIR/extracted/<package>/data/data/com.termux/files/usr
JNI_DIR="$ROOT_DIR/android/app/src/main/jniLibs/arm64-v8a"
LIB_DIR="$ROOT_DIR/android/app/src/main/assets/usr/lib"
TERMUX_USR="$WORK_DIR/extracted/tool/data/data/com.termux/files/usr"

# Binary into jniLibs, renamed to lib<name>.so for the .so trick
cp "$TERMUX_USR/bin/tool" "$JNI_DIR/libtool.so"

# Shared library dependencies into assets/usr/lib/ (if any)
cp "$WORK_DIR/extracted/libdep/data/data/com.termux/files/usr/lib/libdep.so" "$LIB_DIR/"

# If the tool runs commands through a shell, repoint the one Termux compiled
# in: that path is under Termux's own prefix and this app cannot reach it.
# The packaging gate fails on a binary that still names it. Call this only for
# the tools that have one, since it also fails on a binary naming no shell at
# all, which is the check that catches a package moving its default.
python3 "$SCRIPT_DIR/patch-default-shell.py" "$JNI_DIR/libtool.so"

# Every binary this places has to pass the load gate before it ships
python3 "$SCRIPT_DIR/verify-android-elf.py" "$JNI_DIR/libtool.so"
```

`termux_pkg_version <pkg>` gives the version the index resolved, for a path or a manifest. If a workflow is going to run the new script with `bash scripts/...`, `check-build-steps.py` requires this document to name it; the script table above is where it goes. If the PR build's asset-preparation job runs it, `build-all.sh` and `release.yml`'s build-release job have to run it as well.

### 2. Register the binary in FirstRunSetup.kt and in the build

A tool started by name needs a link in `usr/bin`. `setupToolSymlinks()` in `android/app/src/main/kotlin/com/vscodroid/setup/FirstRunSetup.kt` makes one for each entry of its `tools` map, on every launch, because the native library directory moves with every reinstall. Add the command and its file name to that map:

```kotlin
val tools = mapOf(
    // ...the existing entries...
    "tool" to "libtool.so",  // usr/bin/tool -> nativeLibraryDir/libtool.so
)
```

Then make the build answer for it. Two gates in `build.yml` and `release.yml` fail on a new binary in `jniLibs/arm64-v8a` until this is done:

- `scripts/check-binary-lists.py` refuses a binary that the `jniLibs/arm64-v8a/` listing under [Project Structure](#project-structure) and the native library lists in `docs/03-ARCHITECTURE.md` do not both name. Add it to both.
- `scripts/check-library-attribution.py` refuses a shipped binary it cannot map to a component and a licence. Add it to `LIBRARIES` there and name the component in `NOTICE.md` and `docs/LEGAL_NOTICES.md`; a copyleft licence also needs an entry in the source offer of the latter.

And add it to `requiredJniLibs` in `android/app/build.gradle.kts`, with the script that places it in `jniLibProducers` beside it. The `verifyRequiredBinaries` task then fails a build whose `jniLibs` lacks the binary, naming that script, instead of packaging an app whose link resolves to nothing and whose command fails with ENOENT on the device.

### 3. Add to PATH (if needed)

Tools in `usr/bin/` are already on PATH (configured in `util/Environment.kt`). If the tool needs additional env vars, add them in `Environment.kt`.

### 4. Handle shared library dependencies

If the tool depends on shared libraries, place them in `assets/usr/lib/`. The `LD_LIBRARY_PATH` in `Environment.kt` already includes this directory. Verify the SONAME matches what the binary expects (some Termux libs have versioned sonames like `libreadline.so.8`).

### 5. Handle AAPT asset filtering

Gradle's AAPT ignores files starting with `_` by default. If your tool ships directories like `__generated__/`, the build will silently drop them. The project overrides `aaptOptions.ignoreAssetsPattern` in `build.gradle.kts` for this reason, but verify your files are included in the APK.

### 6. Update FirstRunSetup.kt for new assets

If you add new standalone files to `assets/` (not inside existing extracted directories), you must explicitly add them to the extraction list in `FirstRunSetup.kt`.

## How to Add a New Patch

Patches are unified diffs in `patches/`, applied to the VS Code source with `git apply` before gulp
builds it. `scripts/build-vscode-oss.sh` resets the tree, then applies every
`patches/*.patch` in glob order under `set -euo pipefail`, so a patch whose context has shifted
fails the build instead of being skipped.

### Steps

1. **Get a source tree.** `scripts/build-vscode-oss.sh` clones one into its work volume; the same
   clone is what you edit against.

2. **Make the change in readable source** and produce the diff:
   ```bash
   git -C /path/to/vscode diff > patches/NNNN-short-description.patch
   ```
   Number it after the last existing patch: run `ls patches/` rather than assuming, since the count
   moves. Order matters: they are applied in filename order.

3. **Leave a fingerprint.** The build's Verify stage greps the packaged bundles for a string from
   each patch, because a patch applying cleanly proves nothing about whether the file was in this
   target's graph. Add a row to `patches/fingerprints.txt` naming the bundle it must reach and a
   string minification cannot rewrite: a string literal, an HTML attribute, a comparison against
   a literal. Never a variable name, which is mangled, and never a comment, which is stripped.
   The pattern must also occur in what the patch itself ADDS, which `introduced_by` reads out of
   the diff, so a string lifted from surrounding context is refused rather than accepted as
   evidence. Matching is tolerant of quote style and whitespace, so a row written `case"android"`
   still matches a bundle emitting `case 'android'`. Every patch needs a row: a patch with none
   fails the check rather than passing silently. Where no fingerprint is possible, the row says
   so and states how the patch is proven instead. Where the patch writes the same text twice and
   only one copy carries the fix, as 0022 does, ending the bundle field in ` x2` makes the row
   require both, so reverting the copy that matters fails it.
   `scripts/check-patch-fingerprints.py` runs these expectations, and it runs on three sides:
   against the tree the build produced, against the tarball the fetcher downloaded, and against
   `assets/` before Gradle packages it.

   A row proves the patch ARRIVED, not which revision of it did. Which revision is answered by
   `vscodroid-patches.json`, the sha256 of every patch's diff that `build-vscode-oss.sh` writes
   into the tree, so a row no longer has to move on every edit. Move one where the revision adds
   something durable to point at. Patch 0001's row names the `isLinux` widening for that reason:
   the patch adds two things that compare against `'android'`, and a pattern matching either would
   still pass on a patch narrowed back to the plain `'linux'` test, which leaves patch 0009's
   branch unreachable with every row printing ok.

   Only the diff body is hashed, from the first `diff --git` down (or from the first `---`/`+++`
   pair in a bare unified diff), so the prose above a patch is
   free to rewrite. Editing a line inside the diff means the server has to be built and refetched
   before any APK can be packaged, because until then the manifest in the tree names the old text
   and the check says so.

4. **Build and test:**
   ```bash
   # in CI: run the "Build Code - OSS server" workflow
   # locally: see the header of scripts/build-vscode-oss.sh for the docker invocation
   ./scripts/fetch-vscode-oss.sh
   cd android && ./gradlew assembleDebug
   ```

5. **Explain why in the patch's own commit message.** A diff shows what changed; the reason it is
   needed on Android is what the next person will not be able to reconstruct.


## Things that break quietly

Rules that are not obvious from reading any single file. Tests pin part of
three of them (`SetupStalenessTest` for the staleness comparison,
`LaunchRepairWiringTest` for where the launch repairs sit, and the gallery
assertions in `scripts/test-server-bootstrap.js`), while the others can pass
the build and show up only on a device or on a newer JDK.

**`initBridge()` runs once per WebView, not once per folder.** It returns early
on `bridgeInitialized` (`MainActivity.kt`). Re-registering the JavaScript
interface issues a new session token, and the page is still holding the old one,
so every bridge call from that page starts failing. The one intended
re-registration is after a renderer crash, where `recreateWebView()` clears the
flag for a view that no longer has the interface.

**Setup staleness compares `versionName`, `versionCode` and the package's
`lastUpdateTime` together; migrations threshold on `versionCode` alone.**
`setupIsStale()` is true when any of them differs from what `markSetupComplete()`
stored (an unreadable current update time falls back to the two versions), so any
one moving re-extracts the assets. `runPreExtractionMigrations()` is
fed by `getPreviousVersionCode()`, which reads the stored code and nothing
else (`FirstRunSetup.kt`). Move the name and leave the code alone and the
extraction happens while the migration that was supposed to accompany it never
runs.

**Tool symlinks are rebuilt on every launch, not only on first run**
(`SplashActivity.kt` runs `setupToolSymlinks()` with the other launch repairs,
off the main thread, under the splash). Android assigns a new `nativeLibraryDir`
on every reinstall, which dangles every absolute symlink pointing into it.
`File.exists()` follows links and answers false for a dangling one, so staleness
is detected with `Os.lstat()`. No launch skips the repairs, because some of what
they mend changes while the process lives: a certificate authority installed in
Android Settings reaches git, pip, Ruby and Node only through the CA bundle
check, and the foreground service can keep the process alive for days.

**`server.js` rewrites `product.json` on every start with a shallow
`Object.assign`.** Nested objects are replaced whole, not merged, so
`extensionsGallery` has to carry every field it needs. Dropping one from the
override silently removes it from the running product.

**A MockK stub that touches `java.lang.Thread` hangs the test worker on JDK
25.** Stubbing a function whose return type is `Thread`, or calling
`mockk<Thread>()`, ends in a `StackOverflowError` inside MockK, and the worker
spins instead of failing the test, so Gradle never finishes. JDK 17, which CI
pins, does not show it. Observe what the code under test does instead of
stubbing a function that returns a `Thread`.

## Code Style

### Kotlin

- Follow [Kotlin Coding Conventions](https://kotlinlang.org/docs/coding-conventions.html).
- No auto-formatter is enforced yet. Keep formatting consistent with surrounding code.
- Prefer `val` over `var`.
- Use meaningful names. Add KDoc for public APIs.

### JavaScript / Node.js

- `assets/server.js`, `assets/process-monitor.js`, `assets/platform-fix.js`, `assets/dns-proxy.js`, `assets/xdg-open.js` and the `assets/extensions/vscodroid.*` trees are hand-written (JavaScript that is not minified, or a manifest alone) and are the only parts of `assets/` in git. Keep them readable.
- Use `const`/`let`, not `var`.
- No TypeScript -- these run directly on the bundled Node.js.

### Shell Scripts (scripts/)

- Must work on macOS bash 3.2 (the default shell on macOS) -- no bash 4+ features.
- Use `set -euo pipefail` at the top of scripts.
- Use `bsdtar` for `.deb` extraction (macOS compatibility).
- Use `python3` for in-place edits, not `sed` (`sed -i` takes different arguments on macOS and Linux).
- Quote all variable expansions.
- A pipeline's exit status is its **last** command's, so `cmd | sed || echo` binds the `||` to the
  pipeline rather than to `cmd`, and a `grep` that matches nothing inside one reports success. Test
  the result, not the pipeline. This has produced silently-passing checks here more than once.

### General

- Keep functions small and focused.
- Comment non-obvious logic, especially patches and workarounds.
- Avoid unnecessary dependencies.

## Pull Request Process

### Before You Start

1. Check [existing issues](https://github.com/rmyndharis/VSCodroid/issues) and [PRs](https://github.com/rmyndharis/VSCodroid/pulls) to avoid duplicating work.
2. For large changes, open an issue first to discuss the approach.
3. Issues labeled [`good first issue`](https://github.com/rmyndharis/VSCodroid/labels/good%20first%20issue) or [`help wanted`](https://github.com/rmyndharis/VSCodroid/labels/help%20wanted) are good starting points.

### Making Changes

1. Create a branch from `main`:
   ```bash
   git fetch upstream
   git checkout -b feature/my-change upstream/main
   ```

2. Make your changes. Test on a physical device if possible.

3. Commit with a clear message following [Conventional Commits](https://www.conventionalcommits.org/):
   ```
   feat(terminal): add tmux session management
   fix(webview): resolve keyboard overlap on Android 14
   docs(readme): update build instructions
   ```

### Submitting

1. Push your branch and open a Pull Request against `main`.
2. Fill out the PR description:
   - What does this change do?
   - How was it tested? (device model, Android version)
   - Screenshots or recordings for UI changes.
   - Reference related issues (e.g., `Fixes #123`).
3. Address review feedback and push updates.

### Review Findings

A review often turns up more than the change can carry: something adjacent, something
pre-existing, something real but out of scope. Give every one of those a home before the
PR merges.

- **Fixed in the same PR**: nothing more to do.
- **Not fixed**: open an issue, and link it from the review thread. One issue per finding,
  titled so it can be found by name.
- **Rejected**: say so in the thread, with the reason. "Checked, does not apply because X"
  is a resolution; silence is not.

The rule is that no finding leaves review referenced only by something ephemeral: a position
in a list, "the second one", a number that exists nowhere in this repository. Those references
stop meaning anything the moment the discussion scrolls away, and the finding is then either
rediscovered at full cost or quietly assumed to be handled.

An issue is cheap. Re-deriving a defect someone already found is not.

### PR Checklist

- [ ] Tested on physical ARM64 device (if applicable)
- [ ] No unrelated changes included
- [ ] Commit messages follow Conventional Commits format
- [ ] Documentation updated (if behavior changes)
- [ ] Review findings left unfixed have issues, and rejected ones have a reason in the thread
- [ ] Download scripts still work (if assets changed)
- [ ] App builds without errors (`./gradlew assembleDebug`)

## Reporting Bugs

Before reporting, check [existing issues](https://github.com/rmyndharis/VSCodroid/issues).

Include in your bug report:
- **Device model** and **Android version**
- **WebView version** (Settings > Apps > Android System WebView)
- **Steps to reproduce**
- **Expected vs actual behavior**
- **Screenshots or screen recordings** if applicable
- **adb logcat** output if the app crashes

## Suggesting Features

Use the [Feature Request template](https://github.com/rmyndharis/VSCodroid/issues/new?template=feature_request.yml). Describe:
- The problem your feature would solve
- Your proposed solution
- Alternatives you have considered

## Questions?

- [Issues](https://github.com/rmyndharis/VSCodroid/issues) -- for questions, bugs and feature requests

---

Thank you for helping make VSCodroid better.
