# VSCodroid: Development Milestones

## Overview

```
M0 (POC)       → Proof of Concept: WebView + Node.js on Android
M1 (Core)      → VS Code running in WebView with extension support
M2 (Mobile)    → Mobile UX: keyboard, touch, Android integration
M3 (DevEnv)    → All-in-One: Python, npm, bundled tools & extensions
M4 (Polish)    → Performance, SAF, GitHub OAuth, storage management
M5 (Toolchain) → On-demand languages, Language Picker, Play Asset Delivery
M6 (Release)   → Play Store release
```

> A ticked box records what was true when it was ticked, not what is true now. Some carry
> figures the code does not match: the V8 heap ceiling is derived from device RAM
> (`ProcessManager.heapCeilingForDevice`), and the sizes under M5 and M6 are measurements
> from the day they were taken. Boxes are still open under M6, so this is a live checklist
> rather than a historical document; treat the ticked ones as dated entries and verify any
> number against the code before quoting it.
> Most of what is open is operational (Play Console monitoring, store reviews, adoption
> numbers) and no state of this repository can ever close it, so do not read an open box
> here as work waiting in the tree. The count is deliberately not written down: a number
> in this note is wrong the moment a box moves, and nothing makes it fail loudly.

---

## M0: Proof of Concept

**Goal**: Validate the core architecture: can we run a Node.js process on Android and load VS Code Server in a WebView that connects to it via localhost?

**Deliverable**: Android app that launches VS Code REH (Remote Extension Host) server via bundled Node.js and renders the VS Code Workbench in a WebView.

### Entry Criteria:

- [x] PRD, SRS, Architecture, and Technical Spec approved as M0 baseline
- [x] ARM64 physical Android device (API 33+) available for testing
- [x] Android SDK/NDK toolchain installed on development machine

### Tasks:

1. **Setup Android project**
   - [x] New Kotlin Android project (Gradle, minSdk 33, targetSdk 36)
   - [x] MainActivity with WebView (`VSCodroidWebView` configuration)
   - [x] SplashActivity for first-run extraction

2. **Cross-compile Node.js for ARM64 Android**
   - [x] Setup NDK r27 toolchain
   - [x] Apply Termux patches to Node.js source
   - [x] Build with: --dest-cpu=arm64 --dest-os=android --partly-static --with-intl=small-icu
   - [x] Strip binary, verify size
   - [x] Bundle as libnode.so in jniLibs/arm64-v8a/

3. **Launch Node.js from Kotlin**
   - [x] Find binary path via `applicationInfo.nativeLibraryDir` (`Environment.getNodePath`)
   - [x] `ProcessBuilder` to launch Node.js with VS Code REH server script (`server/server.js`)
   - [x] Set environment variables (HOME, PATH, LD_LIBRARY_PATH, NODE_PATH, etc.)
   - [x] Poll localhost:PORT via HTTP health check until server responds (`ProcessManager.waitForReady`)

4. **Load WebView pointing to localhost**
   - [x] Configure WebView settings (JS enabled, DOM storage, zoom disabled, etc.)
   - [x] Load `http://localhost:PORT/` with VS Code Workbench UI
   - [x] VS Code's internal WebSocket IPC handles bidirectional communication

5. **Foreground Service**
   - [x] Foreground Service with `specialUse` type to keep Node.js alive (`NodeService`)
   - [x] Process death detection via watchdog thread + exponential backoff auto-restart (up to 5 attempts)

### Success Criteria:

- [x] Node.js ARM64 binary runs on physical ARM64 Android device
- [x] VS Code REH server responds on localhost (health check via HTTP GET)
- [x] WebView renders VS Code Workbench from localhost
- [x] VS Code internal WebSocket IPC functions correctly (editor ↔ server)
- [x] Process survives app backgrounding (via Foreground Service with START_STICKY)

### Estimated Effort: 1-2 weeks

---

## M1: VS Code Core

**Goal**: VS Code Workbench running in WebView with extension support via Open VSX.

**Deliverable**: Full VS Code UI with working editor, file explorer, extensions, and terminal.

### Entry Criteria:

- [x] All M0 success criteria passed
- [x] Node.js startup + localhost health check stable for 30 minutes on reference device
- [x] Cross-compilation environment validated (Node.js + native module toolchain)

### Tasks:

1. **Build VS Code REH server for ARM64**

   > The build compiles Code - OSS from the MIT `microsoft/vscode` source:
   > `scripts/build-vscode-oss.sh` applies the numbered unified diffs in
   > `patches/` with `git apply`, and release and local builds fetch the built server
   > with `scripts/fetch-vscode-oss.sh`. There is no `patches/code-server/` in the
   > tree and no pre-built server download. The reason is licensing rather than
   > preference: the pre-built server on Microsoft's update CDN ships under
   > pre-release terms that do not permit modifying and redistributing it inside
   > an APK.
   >
   > The boxes below record how the server was obtained at M1, so the paths they
   > name belong to that milestone rather than to the tree.

   - [x] Download pre-built VS Code Server (vscode-reh) for Linux ARM64
   - [x] Apply VSCodroid branding patch (`patches/code-server/product.diff`)
   - [x] Branding covers: nameShort, nameLong, applicationName, dataFolderName, Open VSX gallery, telemetry off

2. **Bundle VS Code server in APK**
   - [x] Package `vscode-reh/` output into app assets directory
   - [x] Extract to app-private storage on first run (`FirstRunSetup.extractAssetDir`)
   - [x] Launch via bundled Node.js binary (`ProcessManager.startServer`)
   - [x] Web client served by VS Code REH server (bundled in same assets)

3. **File system**
   - [x] Workspace directory: `filesDir/projects` on a new install; an install that already had `/storage/emulated/0/Android/data/<pkg>/files/projects` keeps it (`Environment.getProjectsDir`)
   - [x] Welcome project created on first run (`FirstRunSetup.createWelcomeProject`)
   - [x] File explorer works via VS Code

4. **Cross-compile node-pty for ARM64 Android**
   - [x] Setup node-gyp cross-compilation with NDK (`scripts/build-native-addons.sh`)
   - [x] Build `pty.node` for arm64 Android (ELF 64-bit LSB shared object, ARM aarch64)
   - [x] Bundled inside `vscode-reh/node_modules/node-pty/build/Release/pty.node`
   - [x] Verify PTY creation works on Android

5. **Terminal integration**
   - [x] Bundle bash shell as `libbash.so` in `jniLibs/arm64-v8a/`
   - [x] Configure terminal profile in VS Code settings (`terminal.integrated.profiles.linux`)
   - [x] TERMINFO configured via environment variables
   - [x] Symlinks created in `usr/bin/` via `FirstRunSetup.setupToolSymlinks`

6. **tmux bundling**
   - [x] Cross-compile tmux from Termux packages
   - [x] Bundle as `libtmux.so` in `jniLibs/arm64-v8a/`
   - [x] Configure `.tmux.conf` (mouse on, xterm-256color, status off)
   - [x] Available as standalone terminal multiplexer (manual usage)

7. **Git integration**
   - [x] Bundle Git as `libgit.so` in `jniLibs/arm64-v8a/`
   - [x] Configure `GIT_EXEC_PATH`, `GIT_TEMPLATE_DIR`, `GIT_SSL_CAPATH` environment variables
   - [x] Setup git-core symlinks and exec path (`FirstRunSetup.setupGitCore`)
   - [x] Configure `git.path` in VS Code settings for SCM panel integration

8. **Extension marketplace**
   - [x] Open VSX gallery configured in `product.json` (`extensionsGallery.serviceUrl`)
   - [x] Verify search/browse/install works
   - [x] ripgrep bundled as `libripgrep.so` for VS Code's search functionality (`FirstRunSetup.setupRipgrepVscodeSymlink`)

### Success Criteria:

- [x] VS Code Workbench UI renders correctly in WebView
- [x] Monaco Editor works (typing, syntax highlighting, multi-cursor)
- [x] File explorer shows files, can create/edit/save
- [x] Terminal opens with working bash shell
- [x] tmux available as standalone terminal multiplexer
- [x] Git works in terminal (`git --version`, `git init`, `git commit`)
- [x] Git status works in VS Code SCM panel (`git.path` configured)
- [x] Can install extensions from Open VSX
- [x] Extensions activate and function (bundled: ESLint, Prettier, Python, Tailwind CSS)

### Estimated Effort: 3-4 weeks

---

## M2: Mobile UX

**Goal**: Make VS Code actually usable on a touchscreen device.

**Deliverable**: Comfortable coding experience on phone/tablet.

### Entry Criteria:

- [x] All M1 success criteria passed
- [x] No open P0 defects in M1 scope
- [x] VS Code core session remains stable for 30 minutes (editing + terminal + extension)

### Tasks:

1. **Extra Key Row** (`ExtraKeyRow.kt`, `KeyPageConfig.kt`, `KeyPageAdapter.kt`)
   - [x] Multi-page native Android view using `ViewPager2` with dot indicators
   - [x] Page 1: Tab, Esc, Ctrl (toggle), Alt (toggle), Shift (toggle), `GestureTrackpad`, {}, ()
   - [x] Page 2: common symbols (;, :, ", /, |, `, &, \_)
   - [x] Page 3: brackets & operators ([, ], <, >, =, !, #, @)
   - [x] `GestureTrackpad`: 3-speed drag-to-navigate (Precise/Moderate/Fast gear based on cumulative distance)
   - [x] Long-press popup for alternate keys (`showLongPressPopup`)
   - [x] Key injection via `KeyInjector.injectKey()` dispatching JS `KeyboardEvent` to WebView
   - [x] Modifier interceptor (`setupModifierInterceptor`) intercepts soft keyboard input when Ctrl/Alt active
   - [x] Show/hide based on keyboard visibility (`WindowInsetsCompat`)

2. **Keyboard handling**
   - [x] `windowSoftInputMode = adjustResize` (in `AndroidManifest.xml`)
   - [x] WebView viewport resizes when keyboard appears
   - [x] Cursor scrolls into view via VS Code's built-in behavior

3. **Touch optimization** (`VSCodroidWebView.kt`)
   - [x] Disable WebView zoom (`setSupportZoom(false)`, `textZoom = 100`)
   - [x] Long-press handled via WebView settings (`isLongClickable = false`)
   - [x] Touch scroll behavior via WebView defaults

4. **Clipboard bridge** (`ClipboardBridge.kt`)
   - [x] `ClipboardBridge` class wrapping Android `ClipboardManager`
   - [x] Methods: `copyToClipboard()`, `readFromClipboard()`, `hasClipboardText()`
   - [x] Registered via `addJavascriptInterface` in `MainActivity.initBridge()`

5. **Android back button** (`MainActivity.setupBackNavigation`)
   - [x] `onBackPressedDispatcher` callback
   - [x] Calls `window.AndroidBridge?.onBackPressed?.()` in WebView first
   - [x] Falls back to `moveTaskToBack(true)` if JS doesn't handle it

6. **Screen orientation & split-screen**
   - [x] Supports portrait, landscape, and split-screen (`configChanges` in manifest)
   - [x] Configuration changes handled without recreating activity

7. **Accessibility baseline**
   - [x] `contentDescription` set on every `ExtraKeyButton` with descriptive labels (e.g., "Control modifier", "Escape key"). Carried as `KeyItem.Button.contentDescriptionRes` and resolved by `KeyPageAdapter`, not as a literal: the field has no default, so a key added without a description does not compile. The words are in `strings.xml`
   - [x] `GestureTrackpad` has a `contentDescription`, `R.string.trackpad_description` ("Arrow key trackpad. Drag to move cursor.")
   - [x] Button min height enforced by ExtraKeyRow layout

8. **Android Intent: "Open with VSCodroid"** (`AndroidManifest.xml`) **- withdrawn, see below**
   - [ ] ~~Intent filter registered for broad code file types (text/\*, application/json, etc.)~~ **withdrawn**
   - [ ] ~~File reception handled in `MainActivity.handleOpenFileIntent()`~~ **never existed; see the note below**

   > **This no longer ships, and must not be restored as written.** The filters advertised this app
   > for about twenty source-file extensions and nothing ever opened one: the receiving hook had no
   > consumer, so choosing VSCodroid from "Open with" brought up the editor on the default folder
   > with no file and no message. `handleOpenFileIntent()` is named above but exists in no commit;
   > it was only ever written down here.
   >
   > Restoring the filters is not a matter of wiring the hook up. A `content://` URI has no POSIX
   > path and the server only ever sees POSIX paths, so the file has to be materialised locally, at
   > which point saving writes to a copy and the user's edits never reach the file they opened.
   > Advertising nothing is honest; advertising this and silently dropping edits would not be.
   > Folders still open through the SAF picker, which has the sync engine that makes write-back
   > work. `AndroidManifest.xml` carries this reasoning where the filters used to sit.

9. **Crash recovery** (`VSCodroidWebViewClient.kt`, `MainActivity.kt`)
   - [x] `onRenderProcessGone`: calls `recreateWebView()` (removes crashed WebView, creates new, re-setups, reloads VS Code)
   - [x] Node.js death: auto-restart via `NodeService` + foreground service (`ProcessManager`)
   - [x] `onTrimMemory`: writes memory pressure file + notifies JS via `window.__vscodroid?.onLowMemory?.(level)`

### Success Criteria:

- [x] Can comfortably type code using soft keyboard + Extra Key Row (multi-page with GestureTrackpad)
- [x] Ctrl+S, Ctrl+P, Ctrl+Shift+P work via Extra Key Row modifier interceptor
- [x] Copy/paste works between VSCodroid and other apps (`ClipboardBridge`)
- [x] App works in portrait, landscape, split-screen
- [x] Accessibility: contentDescription on all Extra Key Row controls + GestureTrackpad
- [x] "Open with VSCodroid" works from file manager (intent filter registered) **- withdrawn, see item 8**
- [x] App recovers from WebView crash (`recreateWebView`) and Node.js death (auto-restart)

### Estimated Effort: 2-3 weeks

---

## M3: All-in-One Dev Environment

**Goal**: Bundle Python, npm, and essential tools for out-of-the-box development.

**Deliverable**: User can write and run Python/JS code out of the box with pre-bundled extensions.

### Entry Criteria:

- [x] All M2 success criteria passed
- [x] M2 features validated on at least 2 physical device models
- [x] No open P0/P1 regressions in keyboard, clipboard, and crash recovery flows

### Tasks:

1. **Bundle Python 3 for ARM64 Android** (`scripts/download-python.sh`)
   - [x] Pre-compiled Python from the Termux APT index, version resolved at build time by `scripts/download-python.sh`
   - [x] `libpython.so` in `jniLibs/arm64-v8a/` + stdlib in `assets/usr/lib/python<major>.<minor>/` (3.14 in the current tree)
   - [x] pip included via `python-pip` Termux package (site-packages)
   - [x] Symlinks: `python3` and `python` → `libpython.so` via `setupToolSymlinks()`

2. **Bundle make** (`scripts/download-termux-tools.sh`)
   - [x] `libmake.so` in `jniLibs/arm64-v8a/`
   - [x] Symlink: `make` → `libmake.so` via `setupToolSymlinks()`

3. **npm integration** (`FirstRunSetup.createNpmWrappers`)
   - [x] npm/npx defined as bash functions in `.bashrc` (not script wrappers; SELinux denies `execute_no_trans` under `filesDir` outside a preloaded shell, while `dlopen` of a `.node` addon there still works)
   - [x] Functions invoke Node.js with `npm-cli.js` entry point from `usr/lib/node_modules/npm/`
   - [x] `.npmrc` created with `script-shell` pointing to `libbash.so`

4. **Pre-bundled extensions** (`FirstRunSetup.extractBundledExtensions`)
   - [x] 4 marketplace extensions bundled offline in `assets/extensions/`:
     - ESLint, Prettier, Python, Tailwind CSS
   - [x] 5 custom VSCodroid extensions:
     - `vscodroid.vscodroid-welcome-1.10.0`, welcome tab with quick actions
     - `vscodroid.vscodroid-saf-bridge-1.14.0`, SAF storage integration and device browser bridge
     - `vscodroid.vscodroid-process-monitor-1.4.8`, phantom process monitoring
     - `vscodroid.vscodroid-serve-network-1.4.0`, local server browser picker and LAN address discovery
     - `vscodroid.vscodroid-editor-menus-1.0.0`, Select All in the editor context menu, declared without code so Ctrl+A never waits on an extension host
   - [x] `extensions.json` manifest auto-generated on first run

5. **First-run experience** (`SplashActivity.kt`, `FirstRunSetup.kt`)
   - [x] `SplashActivity` shows progress during first-run extraction
   - [x] `FirstRunSetup.runSetup()` with percentage-based progress reporting
   - [x] Steps: create dirs → extract vscode-reh (the reh-web tree carries the web client) → extract tools →
         setup git → setup symlinks → extract extensions → configure settings
   - [x] Welcome project created (`createWelcomeProject`)
   - [x] Welcome extension provides quick-start tab

### Success Criteria:

- [x] `python3` and `pip` work out of the box in terminal
- [x] `node` and `npm` work out of the box in terminal (npm via bash functions)
- [x] `git` works out of the box in terminal
- [x] `make` works out of the box in terminal
- [x] Pre-bundled extensions load without internet (9 extensions)
- [x] First-run extraction completes with progress UI (`SplashActivity`)
- [x] Welcome project and welcome extension provide onboarding experience

### Estimated Effort: 3-4 weeks

---

## M4: Polish & Performance

**Goal**: Production-quality stability and performance.

**Deliverable**: App that doesn't crash, performs well, handles edge cases.

### Entry Criteria:

- [x] All M3 success criteria passed
- [x] No open P0 defects in M0-M3 scope

### Tasks:

1. **Error handling & logging** (`Logger.kt`, `CrashReporter.kt`)
   - [x] `Logger`: structured logging with tag-based filtering
   - [x] `CrashReporter`: crash reporting initialized in `Application.onCreate`
   - [x] Low-storage Toast warnings in `MainActivity`
   - [x] Process crash exit code diagnostics in `ProcessManager`

2. **Memory optimization** (`ProcessManager.kt`, `MainActivity.kt`)
   - [x] V8 `--max-old-space-size=512` set in Node.js launch args
   - [x] `onTrimMemory` handler: writes memory pressure file + notifies VS Code JS layer
   - [x] WebView data directory isolated via `WebView.setDataDirectorySuffix("vscodroid")`

3. **Startup time optimization** (`VSCodroidApp.kt`, `SplashActivity.kt`)
   - [x] WebView pre-warm in `Application.onCreate`: creates and destroys throwaway WebView to trigger Chromium library preload (~200-400ms savings)
   - [x] `CrashReporter.init(this)` initialized in Application
   - [x] Node.js server starts during `SplashActivity` extraction
   - [x] Notification channel created early in Application

4. **Phantom process monitoring** (`process-monitor.js`, `vscodroid-process-monitor` extension)
   - [x] `process-monitor.js` extracted to `server/` on first run: monitors child process count
   - [x] `vscodroid.vscodroid-process-monitor` extension bundled: provides in-VS Code UI
   - [x] Exit code 137 (SIGKILL) handling in `ProcessManager`: detects OOM/phantom kill
   - [x] Extension Host and ptyHost run as `worker_threads.Worker()` (saves 2 phantom process slots)
   - [x] Idle language servers are marked in the process tree after five minutes without CPU; nothing kills them, because the owning extension restarts a killed server within a second (measured), so the details view names disabling that extension as what frees a slot
   - FR-EXT-09, "limit concurrent Language Servers to 2-3", is **not implemented**. Nothing caps how many run at once; shedding idle ones after the fact is a different guarantee, and the M4 success criteria below do not cover it.

5. **Storage management** (`StorageManager.kt`, `AndroidBridge.kt`)
   - [x] `StorageManager.getStorageBreakdown()`: per-component usage tracking
   - [x] `StorageManager.clearCaches()`: clear temporary files
   - [x] `StorageManager.getAvailableStorage()`: check available space
   - [x] `StorageManager.isStorageLow()`: low storage warning with Toast
   - [x] Exposed to JS via `AndroidBridge` (`getStorageBreakdown`, `clearCaches`, `getAvailableStorage`); this line named the first `getStorageInfo` until 2026-11-22, a method that never existed

6. **Browser sign-in callback relay** (`AndroidBridge.kt`, `MainActivity.kt`)
   - [x] `openExternalUrl()` opens the authorisation URL, in a Chrome Custom Tab for https
   - [x] Deep link callback: `vscodroid://callback?data=ENCODED_JSON`, generic rather than per provider
   - [x] `MainActivity.onNewIntent` reads the id with `callbackRequestId()` and injects the payload into the page
   - [x] `AuthTabWindow` arms the request ids a launch carries, so a callback nothing asked for is refused
   - [x] Push/pull to GitHub works from VS Code SCM panel after auth

7. **External storage access (SAF)** (`SafStorageManager.kt`, `SafSyncEngine.kt`, `vscodroid-saf-bridge` extension)
   - [x] Full Storage Access Framework implementation
   - [x] `SafStorageManager`: folder picker, persisted permissions, mirror directory management
   - [x] `SafSyncEngine`: initial sync + ongoing `FileObserver` for bidirectional sync
   - [x] `vscodroid.vscodroid-saf-bridge` extension: VS Code UI for SAF folder management
   - [x] `AndroidBridge`: JS bridge methods (`openSafFolder`, `getRecentFolders`, `openRecentFolder`)

### Success Criteria:

- [x] CrashReporter and Logger initialized
- [x] V8 memory limited to 512MB via `--max-old-space-size`
- [x] WebView pre-warmed in Application.onCreate
- [x] Phantom process monitoring active (extension + process-monitor.js)
- [x] Storage breakdown, cache clearing, and low-storage warnings work
- [x] GitHub OAuth push/pull works via Chrome Custom Tabs
- [x] SAF: can open projects from external storage (folder picker + bidirectional sync)

### Estimated Effort: 3-4 weeks

---

## M5: Toolchain Ecosystem

**Goal**: On-demand toolchain delivery so users can install additional languages beyond the bundled core.

**Deliverable**: Play Asset Delivery integration with Go, Ruby, and Java toolchains, plus a Language Picker UI.

### Entry Criteria:

- [x] All M4 success criteria passed

### Tasks:

1. **worker_thread Extension Host & ptyHost migration** _(completed during M4)_
   - [x] Extension Host patched to run as `worker_threads.Worker()` instead of `child_process.fork()`
   - [x] ptyHost patched to run as `worker_threads.Worker()` with graceful disconnect
   - [x] Extensions load correctly under worker_thread mode
   - [x] Reduces phantom process count by 2 (ExtHost + ptyHost invisible in `/proc`)

2. **On-demand toolchain download scripts** (`scripts/download-ruby.sh`, `download-java.sh`, `download-cpp.sh`)
   - [x] Ruby from Termux `ruby` + libgmp + libyaml. Unpacked size is recorded in `ToolchainRegistry`, which is what every gate reads: 41 MB today, 39.7 MB of it measured, with the C headers a native gem is built against
   - [x] Java from Termux `openjdk-25` + libandroid-shmem + libandroid-spawn (`openjdk-21` until 25, the current LTS, replaced it, and `openjdk-17` before that). 185.0 MB unpacked in 340 files and a 68.8 MB ZIP; the registry records 192 MB, which leaves 7 MB of room
   - [x] C/C++ from Termux `clang` (with its `clangd`), `libllvm`, `lld`, `llvm`, `libcompiler-rt`, `ndk-sysroot`, `libxml2` and the headers of `python`, minus what the base APK already ships. 272.7 MB unpacked in 3,793 files (the registry records 280 MB) and a 79.1 MB ZIP, of which `clangd` is 18.7 MB. Its compilers start only through the terminal's exec interceptor, so its manifest is `preloadOnly` and the card says that it does not work with `LD_PRELOAD` set to null; `clangd`, which a language client starts without a terminal, is named under `launchers` and gets an exec-table row
   - [x] Each script: download .deb → extract → place in asset pack module → strip → write manifest
   - [x] Each script fails the build on any symbolic link anywhere in the pack. Neither delivery path can carry one: an asset pack cannot hold a link, and `ToolchainManager.extractZip` writes it as a text file holding the target path
   - Go shipped here and was withdrawn: it ran but could not compile, because `go build` starts its compiler from the app's data directory with a raw `execve` system call, which Android refuses there. The terminal's exec interceptor replaces only the libc exec functions and never sees that call, so it does not change Go's case.

3. **Play Asset Delivery integration** (`ToolchainManager.kt`, `ToolchainRegistry.kt`)
   - [x] Gradle asset pack modules (`toolchain_ruby/`, `toolchain_java/`, `toolchain_cpp/`)
   - [x] `ToolchainManager`: fetch, progress tracking, copy to filesDir, chmod +x, symlinks, uninstall
   - [x] `ToolchainRegistry`: catalog of available toolchains with sizes
   - [x] `Environment.kt`: dynamic toolchain env vars merged into server process
   - [x] `AndroidBridge.kt`: JS bridge for install/uninstall/query from extensions
   - [x] `.bashrc` sources `toolchain-env.sh` for terminal PATH/env updates

4. **Language Picker UI** (`SplashActivity.kt`, `ToolchainActivity.kt`, `ToolchainPickerAdapter.kt`)
   - [x] First-run UI: "What do you code in?" with language checkboxes (`SplashActivity.showToolchainPicker()`, `layout_toolchain_picker.xml`)
   - [x] Toolchains screen for adding/removing languages post-install (`ToolchainActivity` with MANAGER mode, `activity_toolchain.xml`). Reached by long-pressing the launcher icon and choosing **Manage toolchains** (`SplashActivity.publishToolchainShortcut()`), or from the Command Palette entry **VSCodroid: Manage Toolchains**, which the bundled SAF bridge extension sends as the `openToolchainSettings` bridge command; there is no Settings entry and the activity is not exported
   - [x] Download progress UI, error handling, retry (`SplashActivity.startDownloads()`, `layout_toolchain_progress.xml`, `Action.RETRY/CANCEL`)
   - [x] Size display per toolchain before download (`ToolchainPickerAdapter` shows `~${formatSize(info.estimatedSize)}`)

### Success Criteria:

- [x] Extension Host runs as worker_thread (phantom process count reduced)
- [x] ptyHost runs as worker_thread (additional phantom process saved)
- [x] On-demand toolchains delivered via Play Asset Delivery (Go, Ruby, Java)
- [x] ToolchainManager handles full lifecycle (install, uninstall, env vars, symlinks)
- [x] Language Picker UI works during first-run, from the launcher icon's **Manage toolchains** shortcut and from the Command Palette (`SplashActivity` + `ToolchainActivity`)

### Estimated Effort: 3-4 weeks

---

## M6: Release

**Goal**: Launch on Google Play Store.

**Deliverable**: Published app with proper branding, legal compliance, and documentation.

### Entry Criteria:

- [x] All M5 success criteria passed
- [x] Release candidate build completed with signed AAB (253 MB total, 133 MB base)
- [x] Store listing, privacy policy, and compliance artifacts ready

### Tasks:

_Ordered by dependency: fix bugs → verify features → harden → brand → ship._

#### Phase 1: Bug Fixes & Feature Completion

1. **Stability & auth fixes** _(discovered during device testing)_
   - [x] Extension OAuth callback relay: Chrome Custom Tabs → Android Intent → WebView (`vscodroid://callback`)
   - [x] Persist extension secrets across app restarts: the workbench's `LocalStorageSecretStorageProvider`, switched on by the `vscode-secret-key-path` cookie, with its key answered by `VSCodroidWebViewClient`. The first attempt, patching `isEncryptionAvailable()` → `true` (0007), never took effect: `BrowserSecretStorageService` passes `useInMemoryStorage=true`, so `isEncryptionAvailable()` is never read, and without an embedder provider its secrets stay in memory
   - [x] White screen on app reopen: `isServerHealthy()` (synchronous HTTP) threw `NetworkOnMainThreadException` on the main thread when reconnecting to an already-running server. The activity now asks `NodeService.isServerReady()`, which reports what the health probe already found and costs no I/O. Do not read this as an endorsement of a process-liveness check: the wrapper that first replaced it forwarded `Process.isAlive`, which is true from the moment the process is spawned and for the whole of a post-crash restart, so navigating on it points the WebView at a port with nothing listening. That wrapper is gone, and `ServerReadinessCallSiteTest` fails the build if it comes back
   - [x] Mobile menu CSS: touch-friendly hamburger dropdown (44px touch targets, 14px font, 280px min-width) appended to workbench.css
   - [x] Keyboard/ExtraKeyRow positioning: fix double-compensation (adjustResize + bottomMargin). Switch to edge-to-edge (`setDecorFitsSystemWindows=false`) with manual insets padding for consistent behavior on Android 13-16

2. **SSH key management**
   - [x] Bundle OpenSSH client (`libssh.so`, `libssh-keygen.so`) with all deps (ldns, krb5, libdb, libresolv-wrapper)
   - [x] SSH config with absolute paths (Termux openssh resolves `~` to compiled-in prefix, not `$HOME`)
   - [x] `GIT_SSH_COMMAND` env var configured in `Environment.kt`
   - [x] Generate SSH key pair from within app (command palette + AndroidBridge)
   - [x] UI to copy public key (command palette → clipboard)
   - [x] SSH connectivity to GitHub verified (key auth handshake works; `Permission denied` = key not on account, expected)

3. **App upgrade handling**
   - [x] Detect app version change on launch (compare stored version vs current)
   - [x] Re-extract updated assets on upgrade (vscode-reh, usr/lib, extensions) without losing user data
   - [x] Migrate SSH config, .bashrc additions, settings.json across upgrades
   - [x] Handle stale symlinks after APK reinstall (nativeLibraryDir path changes)

#### Phase 2: Hardening & Release Build

_Order: audit code → configure release build → test on devices → validate bundle size._

4. **Security review**
   - [x] Audit WebView security: CSP headers, JS bridge exposure, localhost-only binding
   - [x] Verify no secrets in APK (no API keys, tokens, or private keys bundled)
   - [x] Review all workbench.js patches for unintended side effects
   - [x] Confirm Android app sandbox isolation (no world-readable files)
   - [x] Validate that every `@JavascriptInterface` method checks the session token (`BridgeTokenUniformityTest` fails the build if one is added without it)
   - [x] Decided against a URL allowlist, and removed the one that existed: this is a development tool, so any protocol and any address must open, including a wrong one. It had refused `http://192.168.1.x:PORT`, a LAN dev server, the most ordinary thing the product is for. `UrlAllowlistWiringTest` now pins the absence so a filter cannot return unnoticed
   - [x] Decided against restricting cleartext, for the same reason: a dev server answers over plain HTTP at whatever address the device's network gives it, and `network-security-config` matches hostnames only; it can spell neither CIDR nor an address unknown at build time
   - [x] Exact host matching keeps the WebView inside its own origin: `VSCodroidWebViewClient.isLocalhost` compares `uri.host` against `127.0.0.1`/`localhost` and requires the allocated port, so `localhost.evil.com` is handed to the browser instead of being served as if it were the local server, which would put a remote page inside the origin holding the session token. Still in force, and deliberately NOT a URL filter: it decides which navigations the WebView keeps, not which addresses may be opened
   - [x] Execute bits on extracted files, with the limit stated rather than ticked. Nothing written by Kotlin grants execute except two bounded owner-only setters (`FirstRunSetup` for `usr/lib/git-core`, `ToolchainManager` for the paths a toolchain manifest lists); every other write lands with no execute at all, and the toolchain ZIP unpacker discards the archive's modes rather than applying them. The server does not: `vscode-reh`'s VSIX unpacker derives a mode from the entry's external attributes and carries the owner, group AND other triads, so a marketplace extension shipped 0755 lands 0755 under `home/.vscodroid/extensions/`. "Owner-only" is therefore not a property of the whole tree. It costs nothing today (SELinux refuses `execve` under `filesDir` whatever the mode, which is why binaries ship in `nativeLibraryDir`), but nothing asserts on the bits either: `ExecutableRepairTest` checks `canExecute()`, which cannot tell 0700 from 0755, so 0700 and 0755 take the same branch everywhere. The blindness is in the predicate, not in the coverage: the suite exercises `markExecutablesIn`, the repair pass for toolchains left behind by an OLDER version, and that path is live. No guard is proposed for the bits themselves: nothing in production branches on a mode, so a test pinning owner-only would have to be maintained forever to prevent a non-event

5. **Release build & signing**
   - [x] Generate release signing keystore (store securely, NOT in repo)
   - [x] Configure `signingConfigs.release` in build.gradle.kts (env vars: VSCODROID*KEYSTORE*\*)
   - [x] Enable R8/ProGuard minification for Kotlin code (already enabled, 165→138 MB)
   - [x] Test release build on device: R8 minification verified, no reflection/bridge issues, all components functional
   - [x] Verify `useLegacyPackaging = true` preserved in release build

6. **Device testing** _(on release build)_
   - [x] Device matrix: OnePlus CPH2791 (flagship, 16 GB), POCO 22071219CG (budget, 4 GB), Redmi 2201117TY (mid-range, 6 GB)
   - [x] Android version matrix: Android 13 (API 33, Redmi) + Android 14 (API 34, POCO) + Android 16 (API 36, OnePlus)
   - [x] Stress tests: 12,720-line JS file opens with syntax highlighting; 1,100-file project loads in explorer (lazy virtualized); memory stable at 143-145 MB PSS; zero crashes
   - [x] Extension tests: 10 bundled extensions activate, Welcome walkthrough renders, theme picker works
   - [x] Lifecycle tests: background/foreground (server survives), rotation (adapts), force-stop + cold restart (recovers)
   - [x] **worker_thread verification** _(validates M5 task 1)_:
     - [x] Extension Host runs as worker_thread: only 1 phantom (server-main), no ExtHost in `ps`
     - [x] ptyHost runs as worker_thread: not visible in process list, baseline 1 phantom process
     - [x] Extensions activate correctly under worker_thread mode: 10 extensions loaded
   - [x] **Toolchain compatibility verification** _(OnePlus CPH2791, Android 16)_:
     - [x] `go version` → Go 1.25.6 android/arm64; hello world compile+run ✓
     - [x] `ruby --version` → Ruby 3.4.1; `irb` eval ✓; `gem --version` 3.6.2 ✓
     - [x] `java -version` → OpenJDK 17.0.18; `javac` ✓; hello world compile+run ✓
     - [x] Verify toolchains persist across app restarts: all 3 survive force-stop+restart
     - [x] Verify uninstall cleans up correctly: Go/Java/Ruby all uninstalled via bridge, symlinks removed, installRoots deleted, libs cleaned, core tools (bash/git/node/python) intact, toolchains.json empty, toolchain-env.sh deleted
     - Issues found and fixed: Go tool binaries need chmod +x (added to manifest binaries); Ruby needs `libandroid-execinfo.so` dep, `RUBYLIB` env var, versioned soname symlink (`libruby.so.3.4`), and bash wrapper functions for scripts (SELinux refuses to exec a script under /data)
   - [x] **Memory**: OnePlus 131 MB PSS, POCO 167 MB PSS, Redmi 142 MB PSS at idle (app + Node.js server)

7. **Android App Bundle & size audit**
   - [x] Build release AAB (signed): 253 MB total (includes on-demand packs)
   - [x] Measure base APK size (without toolchains): **133 MB** download, 138 MB APK (< 150 MB target)
   - [x] Verify per-device delivery sizes via bundletool: 133 MB for ARM64 SDK 33+
   - [x] Document per-toolchain on-demand sizes: Go 163 MB, Ruby 29 MB, Java 146 MB
   - [x] Test HTTP fallback download flow end-to-end: all 3 toolchains verified on OnePlus CPH2791:
     - Ruby: 9 MB ZIP, 3.9s total (download 2.9s + extract 0.5s + install 0.3s)
     - Go: 53 MB ZIP, ~10s total (download 6.3s + extract 2.3s + install 1.1s)
     - Java: 55 MB ZIP, ~11s total (download 9.2s + extract 1.6s + install 0.3s)
     - Updated manifests with RUBYLIB, scriptWrappers, libSymlinks all functioning
   - [ ] Test Play Asset Delivery flow on internal testing track

#### Phase 3: Branding & Store Presence

8. **Branding**
   - [x] Design VSCodroid icon/logo (original, not VS Code's): Android bot + VS Code X mark
   - [x] Adaptive icon for Android 13+ (foreground + background layers)
   - [x] App screenshots for Play Store (5 screenshots: welcome, terminal, code editor, extensions, explorer)
   - [x] Feature graphic (1024x500): blue gradient with logo and feature highlights

9. **Legal compliance**
   - [x] Privacy policy (required for Play Store): `docs/PRIVACY_POLICY.md`
   - [x] MIT license notice for VS Code source: `docs/LEGAL_NOTICES.md`
   - [x] Trademark disclaimers: included in LEGAL_NOTICES.md
   - [x] Disclaimer in app About screen: `showAboutDialog()` with MIT/trademark/Open VSX notices

10. **Documentation**
    - [x] README.md with project overview, features, screenshots, installation guide
    - [x] CONTRIBUTING.md for contributors
    - [x] User guide: first-run, keyboard shortcuts, extensions: `docs/USER_GUIDE.md`
    - [x] Known limitations and FAQ: in README.md

11. **CI/CD pipeline**
    - [x] GitHub Actions: build debug APK on PR (`build.yml`), lint on PR (`lint.yml`)
    - [x] Release workflow: tag → build → sign → GitHub Release (`release.yml`)
    - [ ] Automated on-device testing in CI. Not started, and the hosted-lab plan it was written as is not the shape it would take: nothing under `.github/workflows/` starts the app, and the harness that does, `scripts/device-test.sh`, needs an attached device or a booted arm64 emulator, which GitHub's arm64 runners cannot provide (no `/dev/kvm`). On-device runs are on a person today, before a tag and after a change to what gets bundled
    - [x] Build toolchain zips and upload as GitHub Release assets: `scripts/package-toolchains.sh` + `release.yml`
    - [x] Fallback download URL served from GitHub Releases: README links to releases page
    - [x] CI fix: node-pty subshell path resolved with ROOT_DIR. Build + Unit Tests green
    - [x] CI fix: release workflow; remove AAB build (needs toolchain asset packs), fix libnode.so download (try current tag first), remove deprecated api-level param. Release workflow green

#### Phase 4: Ship

12. **Play Store listing** _(requires Google Play Developer account)_
    - [x] Title: "VSCodroid"
    - [x] Short description + full description with feature list
    - [x] Screenshots: phone + tablet (from task 8)
    - [x] Category: Developer Tools
    - [x] Content rating questionnaire
    - [x] Foreground service permission declaration (video demo + written justification)
    - [x] Prepare for binary execution policy review (explain .so trick, local-only execution): passed; production access granted
    - [ ] Re-state the binary execution explanation for the release that lets the terminal run user programs: the .so delivery is unchanged, and user programs run through the system linker inside the sandbox (see docs/10-RELEASE_PLAN.md section 5.3)

13. **Launch**
    - [x] Internal testing track: AAB uploaded (versionCode 2)
    - [x] Closed testing track: AAB v0.2.2-m6 (versionCode 4) uploaded, 12 testers added, 14-day countdown started
    - [x] Open beta: skipped; production access granted directly
    - [x] Production release: v1.0.0 (versionCode 10) published to production track
    - [ ] Monitor crash reports (CrashReporter) and user feedback
    - [ ] Post-launch: respond to Play Store reviews

### Success Criteria:

- [x] Extension secrets persist across app restarts (OAuth tokens, API keys)
- [x] App recovers cleanly from close/reopen (no white screen)
- [x] SSH push/pull to GitHub works end-to-end (SSH stack verified, git uses bundled ssh via `GIT_SSH_COMMAND`)
- [x] App upgrade preserves user data (settings, extensions, SSH keys, projects): verified v1→v2 upgrade on emulator
- [x] Security review completed (network config, URL validation, file permissions)
- [x] Tested on 3 device models across Android 13-16 (OnePlus flagship 16GB, POCO budget 4GB, Redmi mid-range 6GB)
- [x] Go/Ruby/Java verified working on physical device after asset pack install: OnePlus CPH2791 (Android 16)
- [x] Release AAB signed and < 150 MB (base: 133 MB download, 138 MB APK)
- [x] Play Store listing complete (title, description, screenshots, content rating, foreground service declaration)
- [x] Closed testing track live: v0.2.2-m6 (versionCode 4), 12 testers, 14-day period started
- [x] CI pipeline green (Build + Unit Tests + Release workflows all passing)
- [x] App published on Play Store: v1.0.0 production release
- [x] Passes Play Store review (no policy violations): production access granted 2026-04-21
- [ ] No critical bugs in first 48 hours
- [ ] At least 500 active users (adjusted from beta target; production launched directly)

### Estimated Effort: 6-8 weeks

---

## Timeline Summary

| Milestone                       | Duration  | Cumulative  |
| ------------------------------- | --------- | ----------- |
| M0: Proof of Concept            | 1-2 weeks | 1-2 weeks   |
| M1: VS Code Core                | 3-4 weeks | 5-6 weeks   |
| M2: Mobile UX                   | 2-3 weeks | 7-9 weeks   |
| M3: All-in-One Dev Environment  | 3-4 weeks | 10-13 weeks |
| M4: Polish & Performance        | 3-4 weeks | 13-17 weeks |
| M5: Toolchain Ecosystem         | 3-4 weeks | 16-21 weeks |
| M6: Release                     | 6-8 weeks | 22-29 weeks |

**Total: ~5-7 months from start to Play Store release.**

## Critical Path

```mermaid
flowchart LR
  M0A["M0: Node.js ARM64 build"] --> M1A["M1: VS Code REH for ARM64"]
  M1A --> M2A["M2: Extra Key Row"]
  M0B["M0: WebView + localhost"] --> M1B["M1: VS Code in WebView"]
  M1B --> M4["M4: Performance"]
  M1C["M1: node-pty + terminal"] --> M3["M3: Python + tools"]
  M3 --> M5["M5: Toolchain Ecosystem"]
  M2A --> M6["M6: Release"]
  M4 --> M6
  M5 --> M6
```

The hardest part is **M0 + M1**: getting Node.js and VS Code actually running on Android. Once that works, everything else is incremental.

---

## Post-Release Roadmap

Features planned for after Play Store launch, prioritized by user demand.

### Package Manager (`vscodroid pkg`)

- Lightweight CLI for installing additional tools from Termux repository (2000+ packages)
- `vscodroid pkg install <package>`: download, extract, configure PATH
- `vscodroid pkg list` / `vscodroid pkg remove <package>` / `vscodroid pkg search <query>`
- Curated installer UI inside VSCodroid (not just terminal-based)
- Targets: PHP, Perl, Lua, and other tools beyond bundled/on-demand toolchains

### Additional On-demand Toolchains

- **Rust** (rustc + cargo, ~100 MB): high demand, self-contained
- **C/C++** (clang/LLVM from Termux, ~84 MB): shipped as `toolchain_cpp` in 1.5.0, 254 MB unpacked and a 74 MB ZIP once stripped, with `clangd` added after 1.6.0 (273 MB and 79 MB), and its compilers only through the terminal's exec interceptor
- Delivered via same Play Asset Delivery pipeline as Ruby and Java

### Future Enhancements

- Toolchain version management (multiple Ruby and Java versions)
- Automatic toolchain updates via Play Store asset pack updates
- Community-contributed toolchain recipes
