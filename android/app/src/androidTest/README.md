# Instrumented tests

**These do not run automatically. Nothing triggers them, and no runner this
project has measured can.**

That is a measured conclusion, not an omission, and it is written here because a
populated `androidTest/` directory otherwise reads as coverage.

The wording was once narrower than "nothing can", because only two Linux runner
families had been measured and that is not every runner GitHub offers. The third
has since been measured too, and it fails for the same underlying reason. See
*The route that has now been measured* below.

Because nothing schedules them, the cadence is a person's. `CONTRIBUTING.md`
names the moments; the one that belongs to this directory is **after touching
MainActivity, SplashActivity, NodeService, ProcessManager, FirstRunSetup,
SafSyncEngine or SafStorageManager**, and before tagging a release.

## Why CI cannot run them

The app is `arm64-v8a` only (`abiFilters += "arm64-v8a"`), so the emulator has
to be arm64 as well: an x86_64 image cannot load the bundled `.so` files.
Measured on both runner families:

| Runner | Architecture | `/dev/kvm` |
|---|---|---|
| `ubuntu-latest` | x86_64 | present, but only accelerates x86_64 images |
| `ubuntu-24.04-arm` | aarch64 | absent, and no `vmx`/`svm` flag either |

So an arm64 image would run under pure software emulation, for an APK of more than 200 MB that boots a Node server. This is the same wall `scripts/device-test.sh` documents for the same reason.

## The route that has now been measured

GitHub's `macos-14` / `macos-15` runners are Apple silicon, so an arm64 system
image there would in principle run under HVF rather than software emulation.
This section used to say nobody had tried it. Somebody has, on 2026-08-16, and
the answer is no.

| Runner | Architecture | Hardware acceleration |
|---|---|---|
| `macos-15` | arm64, reported as `Apple M1 (Virtual)` | `kern.hv_support` absent; `HVF error: HV_UNSUPPORTED` |

The runner is itself a virtual machine, and nested virtualisation is not exposed
to it, so QEMU cannot initialise HVF at all:

```
qemu-system-aarch64-headless: failed to initialize HVF: Invalid argument
```

The emulator never reaches adb, and the job ends in `Timeout waiting for
emulator to boot`. Measured on API 34 and API 36, identically, from a job that
built and installed nothing so that a dead route cost nothing to find.

So it is the same wall as `ubuntu-24.04-arm`, under a different name: no
accessible hardware virtualisation for an arm64 guest. Three runner images have now been
measured, one per family GitHub offers, and the sentence at the top of this file
no longer rests on a gap. It is images rather than every image: nothing here has
tried macos-14, and there is no reason to expect it to differ.

What that leaves, none of it tried here:

- self-hosted hardware, where the virtualisation is real;
- a physical device attached to a runner;
- nothing else. Software emulation of an APK of more than 200 MB that boots a Node server was never a serious option, and it is the only thing these runners can offer.

One item from the old estimate is worth keeping, because it stays true and is
cheap: `build.yml`'s asset cache key is `assets-${{ env.NDK_VERSION }}-${{ hashFiles(...) }}` with no
`runner.os` in it, so any future non-Linux job would restore a tree built on
Linux and save its own forward under the same key. Verified by reading the
workflow. Another item from that estimate was wrong and is worth recording as
wrong: it assumed such a job would have to build the 874 MB asset tree on macOS,
when the APKs can be built on Linux and only installed on the other runner.

## What CI does instead

`build.yml` compiles them (`assembleDebugAndroidTest`), and `release.yml` runs
the same task before it signs anything. That is not a substitute for running
them and is not offered as one; it catches only the second way they were
rotting. Until it was added, nothing compiled them either, so they could drift
out of the app's API and stay broken indefinitely.

`lint.yml` and `release.yml` also run
`scripts/check-instrumented-inventory.py`, which is what keeps this file
truthful about the suite: the count below and the table of what each class
covers are the only account of coverage anywhere, and both had gone stale
against a directory nobody executes.

## How to run them

Needs a connected arm64 device or emulator:

```bash
cd android
ANDROID_SERIAL=emulator-5554 ./gradlew connectedDebugAndroidTest
```

`scripts/device-test.sh --instrumented` is the same run with the preconditions
checked first, and it writes what happened to
`app/build/reports/device-run.txt`. Prefer it: the preconditions it checks both
present as a timeout rather than as an error. After a clean and whole run it
also writes the record a release is held to, described next.

## The record a release is held to

Immediately after checkout, `release.yml` runs `scripts/check-device-run-record.py`
on dispatched dry runs and `scripts/check-device-run-record.py --tag` on tag
pushes. It requires a separate `[run]` section in `DEVICE_RUN_RECORD` for each
level set by `minSdk` and `targetSdk` in `android/app/build.gradle.kts`, and on
tag pushes `--tag` also requires a `[minified]` section certifying a signed
release APK run bound to `android/app/src/main`, `android/app/build.gradle.kts`,
`android/gradle/libs.versions.toml`, `android/app/proguard-rules.pro`,
`SERVER_SHA256`, and `DEVICE_RUN_PACKAGES`. The tag then publishes the files of
the dry run that built that APK. After downloads, a dry run also
runs `scripts/check-device-run-record.py --packages` to confirm the resolved
base Termux and musl package TSVs match `DEVICE_RUN_PACKAGES`. Only
`scripts/device-test.sh --instrumented` writes `[run]` sections (and
`DEVICE_RUN_PACKAGES`), and only `scripts/device-test.sh --minified --apk <file>`
writes `[minified]`. Each instrumented run must meet all of these conditions.

- Gradle exited 0, no test failed or errored, the number of tests equals the
  number of `@Test` in these sources, and no more than the two tests that skip by
  design skipped (named in the table below), any skipped test the results name
  being one of them;
- the device was arm64, nothing the APK is built from (`TREES` in
  `scripts/check-device-run-record.py`: the app and its tests, the Gradle files,
  the scripts that download, build and patch what it packages) was uncommitted
  (staged, unstaged or untracked), because the APK that ran is built from the
  working tree and the record has to name the commit it certifies, and the
  resolved base package TSVs were present so `DEVICE_RUN_PACKAGES` records them;
- the server in `server/` is the one `SERVER_SHA256` pins, which is the one the
  release ships, and the packaged `assets/vscode-reh` was copied from it.

Each section names the certified object IDs of those `TREES`,
server and resolved-package (`DEVICE_RUN_PACKAGES`) digests, counts, API level,
ABI, device and date. One digest covers all sections. Object IDs survive a
squash merge if the contents stay the same. Editing this README changes the test
tree. A new run replaces its own level and keeps the other level only if it still
matches (including every certified input, the pinned server, and resolved
packages). Older single-run records require two fresh runs.

After committing the code, fetch and package the pinned server. Use a disposable
arm64 AVD at each required level. On each, run
`bash scripts/device-test.sh --instrumented --device <serial>`, one at a time in
either order. Check `python3 scripts/check-device-run-record.py` and commit
`DEVICE_RUN_RECORD` and `DEVICE_RUN_PACKAGES` together and alone. Dispatch
`release.yml` as a dry run on `main`; once green, download the signed release
APK from its `release-artifacts` upload, run
`bash scripts/device-test.sh --minified --apk <file> --device <serial>` on a
disposable arm64 AVD to write `[minified]` into `DEVICE_RUN_RECORD`, verify
`python3 scripts/check-device-run-record.py --tag`, commit `DEVICE_RUN_RECORD`
alone, and tag that commit. The tag is refused if anything else changed since
the commit the dry run built.
See "Cutting a release" in `CONTRIBUTING.md`.

The storage-pressure extraction case is skipped by default. The runner explicitly disables it. To run that case separately, provide `-Pandroid.testInstrumentationRunnerArguments.isolatedStoragePressureRoot=/absolute/path` to Gradle, selecting only `com.vscodroid.setup.ExtractionOnDeviceTest#aFetchedExtensionWhoseUnpackRanOutOfSpaceIsRetriedNotSkipped` with the standard `android.testInstrumentationRunnerArguments.class` property. The path must be app-writable and belong to a disposable filesystem separate from app data, with total capacity at most 128 MiB. A directory on the shared data partition is refused. Prepare and remove that filesystem outside this test; use a disposable emulator, never a personal device. The test neither mounts filesystems nor authorizes filling shared storage.

Allocation stops at 64 MiB or a 10-second deadline checked between 64 KiB writes. A filesystem with more than 68 MiB free is refused before allocating filler. Missing prerequisites or failure to reach pressure within those bounds is a skip, visible in the result XML. The real failure-and-retry assertions run only after pressure is created. Cleanup removes the filler in `finally` and the fixture tree in `@After`; disposal of the isolated filesystem remains necessary after an interrupted run.

Results land in `app/build/outputs/androidTest-results/connected/`. **Read that
XML rather than the exit code**: a run that fails before reaching the tests
writes no results at all, and its exit code is indistinguishable from a genuine
failure. It is also the only place the skip count appears, and a skipped test
prints nothing in Gradle's console output.

**At HEAD there are 166 tests across 29 classes.** That figure is not kept by
hand: `scripts/check-instrumented-inventory.py` counts the sources with
`grep -cE '^\s*@Test'` over this directory, Kotlin and Java alike, and fails
the build when this file disagrees with them,
because it had said 22 and then 37 while the suite was neither, and a stale
count in a document whose subject is coverage is worse than no count.

This paragraph is history: the record a release is held to is
`DEVICE_RUN_RECORD`, described above. The most recent run written down here is
an API 29 AVD, 2026-11-21: 140 tests, no
failures, two skips (the two that skip by design, named in the table below),
**89.7 s** of suite time. Where it goes is lopsided and worth knowing before you
wait on it: `SplashActivityTest` 22.9 s, `ExtraKeyButtonTouchInstrumentedTest`
13.0 s, `EditorShutdownOnDeviceTest` 12.6 s and `ServerHealthTest` 11.3 s are
two thirds of it, three of them waiting on real extraction or a real server;
`TextEntryInstrumentedTest` and `GestureTrackpadTouchInstrumentedTest` together
cost 0.08 s. Read your own run's XML rather than trusting this paragraph, which
is what it is here to encourage.

## What is here, and what it is worth

| File | Covers |
|---|---|
| `BoundedStoragePressureTest` | Pure allocation-policy controls: shared or large volumes perform no writes, unchanged capacity cannot exceed the byte cap, the deadline stops allocation, and bounded simulated pressure can succeed. No real disk pressure is created. |
| `KeyRowDensityInstrumentedTest` | Rebuilds a real key row after a simulated density change, checks the new pager height and inset cost, and retains the selected page and latched Ctrl. Captures screenshots before and after the change. |
| `EditorShutdownOnDeviceTest` | Extracts an isolated copy of the packaged server and tools, uses its own loopback gateway, starts the real native bootstrap without service retries, and checks from the app's SELinux domain that Stop ends an editor surviving its bootstrap. Checks the real PID environment and private socket, repeated Stop, a fresh run identity and cooperative shutdown. The public listener remains reserved after Stop, and a fresh editor uses the same public port with a different private socket. Saves phase metadata and screenshots in a separate cache directory; it changes no existing workspace or setup preferences and has no skip path. |
| `EditorGatewayOnDeviceTest` | Runs the actual Android filesystem-socket relay against disposable local backends. Checks binary bytes and the HTTP Host header, response delivery after a client half-close, Unicode socket paths, recovery after a native read polling timeout, bounded connection setup when the Unix listen backlog is full, retention of the public listener after backend failure or withdrawal, and the room made for a new client, on a gateway of four slots so that four child processes fill it: with every slot held by connections another process opened (`toybox nc` children), a client of the test process is served and the oldest of the others is closed; with every slot held by the test process a client of another process is refused and none of its own is closed; and a connection another process makes from an address and a port it chose (`ChosenSourceClient`, run by `app_process`: from another loopback address with the listener's port number, or with the port number of one of the test process's own connections) is still closed for a client of the test process. It does not start the packaged editor or qualify workbench activation. |
| `PipGuidanceOnDeviceTest` | Runs the generated interactive pip helpers and noninteractive `BASH_ENV` through the APK's `libbash.so` under the app uid. A substituted Python command produces pip error records without network access or package installation. Build failures retain stderr and exit status, receive accurate toolchain advice once per shell, and remove temporary records; missing packages receive no build advice and successful calls stay quiet. An older interactive helper is upgraded while preserving user content and avoiding repeated appends. This does not establish compatibility of third-party packages or wheels. |
| `ProfileExtensionPreservationOnDeviceTest` | Runs bundled-extension extraction and manifest reconciliation with real APK assets in isolated app-private storage. Named profiles retain an older copy of an extension the user installed, bytes and manifest, while the default profile advances, including absolute-path references and malformed or unreadable manifests. A profile's entry for one of the app's own extensions follows the update instead (also when it names the directory by path alone, and without listing the extension twice), and the older copy is removed. Unreferenced copies are removed, and removing a profile reference allows reclamation after reopening the setup context. A fetched extension's new version reaches the default profile even when only another profile lists a gallery copy of it. No first-run setup or running editor is required; these cases do not establish workbench activation. |
| `ServerHealthTest` | The server becomes reachable on the port the app's gateway bound, answers its readiness probe with the commit of the tree this install extracted, and survives activity recreation. None of this is reachable from a JVM test. |
| `NodeServiceStopOnDeviceTest` | Presses Stop Server on the real running card with the editor open: the editor server the note names exits, the card and the screen go, the note is removed, and the home origin stays reserved, answering 503. Grants the notification permission from API 33 so the card is posted; needs the server assets extracted, as `ServerHealthTest` does, and has no skip path. |
| `MainActivityTest` | WebView and ExtraKeyRow initial state, and that the WebView first shows the placeholder or the workbench and never an error page; that the consent to leave a page the app gives its own navigation ends when the next page starts, and not when an older page finishes; the About dialog's title and its trademark disclaimer, which is a stated legal requirement rather than cosmetic. |
| `SplashActivityTest` | First-run extraction, and that a later launch skips it. The slow ones. |
| `FileObserverTreeSemanticsTest` | The platform behaviour the SAF write-back rests on: that a watch covers a directory and not a tree, that the path an event reports is the bare entry name, and that inotify's directory flag survives the trip through FileObserver. Also what the hand-over from an open's recording to the watcher rests on: of two observers of one directory only the one started last is told, and stopping the first leaves the second deaf, because they share one inotify watch. Every JVM test models that sharing instead of measuring it. Needs no app state at all, so it has no precondition that a skip could hide. |
| `SafWatchWiringTest` | That those semantics are wired up: a save two directories down and a `.vscode/` settings file are both queued for write-back, a persistent `.tmp` file is queued while an internal staging file ending in `.vscodroid-partial` is not, deleting a watched directory releases its watch, and a skipped directory is never watched at all. The layer above `FileObserverTreeSemanticsTest`: that one proves the platform behaves as assumed, this one proves the assumption was used. |
| `SafDirectoryWatchTeardownTest` | Holds a real directory enumeration across shutdown or watch-session replacement and checks that the old callback cannot register observers into the current session. A stale directory removal must also leave replacement observers installed. Uses disposable app-private directories and captures worker failures. |
| `StorageAnchoredCleanupTest` | Exercises Android's descriptor-relative directory operations and the production cleanup boundary with canonical paths, trusted app-root aliases, redirected descendants, directory replacement and unreadable subtrees. Checks preservation of unrelated bytes and the count of bytes actually removed. Uses only disposable cache fixtures. Hard-link cleanup is covered by the host filesystem tests because Android apps cannot create hard links. |
| `ResourceFileOnDeviceTest` | Exercises resource-file opening through Android descriptors: ordinary and empty files, links within admitted roots, Unicode paths, replacement by an external link or redirected parent, and refusal of directories or FIFOs. Checks descriptor closure and bounds the FIFO case without a writer. Uses only disposable cache fixtures; it does not qualify rendered extension webviews. |
| `CrossPortLoopbackWebViewTest` | Runs the production WebView configuration and `VSCodroidWebViewClient.interceptCrossPortLoopback` against disposable local loopback servers in a three-level frame hierarchy (`127.0.0.1:<editorPort>` -> `https://test-webview.vscode-cdn.net` -> `127.0.0.1:<otherPort>`). Proves on real Chromium WebView that the SHA-256-CSP redirect script preserves `#fragment` values (including special characters) onto `http://localhost:<otherPort>`, `127.0.0.1:<otherPort>` is never contacted, `vscode-tkn` is neither sent nor readable, same-origin `POST /auth` and `localStorage` succeed with default third-party cookie isolation, and script-disabled frames fall back via `<noscript>` meta-refresh. |
| `ExclusiveMoveOnDeviceTest` | Calls the packaged `libmove-noreplace.so` as the app calls it, on disposable cache directories. Checks that a taken name is refused with both files whole, that a free name in another directory takes the entry, that a directory is moved and refused the same way, that a path leading to another directory moves nothing, that a missing entry is not reported as a taken name, that a file open for writing is told from one that is not, whether this process or another has it open or mapped, and that a thousand calls take under two seconds. It is the only place that shows the app can load the library and find its functions, that the kernel lets an app make the calls, and that the directory identity `java.nio` prints is the one the library reads back. |
| `SafDataPreservationInstrumentedTest` | A file-backed DocumentsProvider in a separate process receives watched saves and file creations, returning the same bytes on reopening; a file made once the watcher has taken over the watch of an open that recorded changes, as the folder open does, is created the same way. A stable delivered save follows an external deletion through two reopens without recreating the document; an undelivered edit with the same length and timestamp survives that deletion, and is sent by the next open where the document is still there. A failed upload-journal write must refuse the operation before creating or opening a provider document for writing, retain the local bytes and any existing device copy, and report the refusal. A blocked provider read overlaps a local edit with unchanged size and timestamp; both versions must survive the download and reopening. A program has a file open as the device's newer copy takes its place, and what it writes after is kept beside it, while a file nobody has open leaves nothing behind. Directory deletes retain provider-only or changed children and refuse an unavailable child listing, with a known-content recursive delete as the control and a real watcher case for a provider-only child. A file on shared storage vouches for the bytes written to it, a pipe and a proxy file without `onFsync` do not; a save that a provider takes through a pipe and then loses is sent again by the next open instead of being replaced by the older text, and one that it stores is settled as the folder closes. The cleanup cases retain unrecorded workspace bytes and reclaim a fully vouched mirror. The fixture grants and revokes temporary tree access; these cases do not establish revocation of a persisted URI permission. Fixtures use only disposable private directories; a test-only receiver guarded by the shell's DUMP permission grants and revokes access to their fixed tree for the debug application. |
| `FolderTagsOnDeviceTest` | The folder tags that the device-folder record rests on, written by the real class through `android.system.Os` extended attributes on the device's own filesystem, which the JVM suite replaces with a fake: a folder keeps its tag through a rename, two folders have tags of their own, a folder made after another was removed has none, a tag copied onto another folder reads as none, a link to a folder is not tagged as a folder of its own, and a path that is not there has none. |
| `TermuxIntentOnDeviceTest` | The two ends of a command for the Termux app as Android holds them, with no Termux needed on the device: the intent names Termux's `RunCommandService` outright and carries the program, each argument whole (spaces, quotes, commas and shell characters included), the directory and nothing else; and Termux's answer is read from its result bundle only for the run being waited on, an answer with no bundle being an empty answer and not a crash. |
| `ToolchainInsetsTest` | With edge-to-edge enforced, the Toolchains screen stays out of both system bars: toolbar below the status bar, grid above the navigation bar. The screen shipped drawing its title under the clock, so this is the regression the padding exists to prevent. |
| `ExecTrampolineOnDeviceTest` | The one claim no JVM test can settle: that the trampoline starts a program the app is otherwise forbidden to run. SELinux denies `execute_no_trans` on `app_data_file`, so nothing under `filesDir` can be execve'd whatever its mode, and only a test running as the app itself can ask that -- `adb shell run-as` runs in a domain that is allowed to execute files this one may not, so it reports success for a binary that fails on the device. The control is asserted first and is not optional: if a direct execve of the copied payload SUCCEEDS here, nothing was being denied on this device, and the case that runs it through the trampoline would pass for a reason that has nothing to do with the trampoline. The whole toolchain design rests on this. |
| `ExecPreloadOnDeviceTest` | The same question asked of the exec interceptor: that a shell with `libtermux-exec.so` preloaded starts a program under `filesDir` that the app itself may not execve, by its absolute path and as `./make` from a directory the kernel reports as `/data/data/<package>`, and that the patches carried on that library hold on this device: a system binary keeps the preload for what it starts, a `#!/bin/sh` script finds the system shell, a symlink onto a system binary is started as itself rather than through the linker, a linker started by hand names its payload in `TERMUX_EXEC__PROC_SELF_EXE`, a process that lost the prefix still reaches `/system/bin/sh`, an exec with no argv[0] goes to the kernel unchanged and is refused as it is without the preload, and a file started by its path gets the options its row of the exec table carries, ahead of the caller's own, while another file of the same name and a linker started by hand get none. No shell can pass an empty argv, so that case makes the call from Java under `app_process`, after a control run of the same route with an ordinary argv. The library is copied out of the APK's assets at mode 0600, which is the mode the extraction leaves the real one in, so the suite needs no first-run state. The same direct-execve control is asserted first, for the same reason. One more case documents the failure shape a repair of the value has to respect: a preload naming a missing file kills the shell itself with `CANNOT LINK EXECUTABLE`, which is why the setting is only ever written once the file is there. Its control shares the trampoline suite's precondition: the instrumentation process must have no LD_PRELOAD of its own, or both controls fail and every subject case beside them passes for a reason that has nothing to do with the preload. |
| `ExtractionOnDeviceTest` | Checks the real asset leaf-listing contract, deletion of a partial extraction, extraction of the bundled tree in app-private storage, and on-device POSIX `O_NOFOLLOW` verification against the packaged asset digest manifest. The failure-and-retry case requires an explicitly selected disposable small filesystem and skips when its bounded pressure prerequisites are absent. |
| `TextEntryInstrumentedTest` | That the row actually types what it says: every character it can produce, taken from the row itself rather than from a list here, resolves to key presses that enter it, a shifted character is pressed with Shift held, and each press carries the layout it was resolved from and a current timestamp. Each navigation key is one press, down then up, with its key code, its scan code and a latched Shift, and the Shift then comes up. `KeyCharacterMap` and `KeyEvent` are android.jar stubs that throw off a device, so every JVM case injects a fake and the real lookup is only exercised here. The failure that leaves has shipped once: `{` and `(` inserting nothing at all, with every JVM case green. |
| `WebViewVisualArrowInstrumentedTest` | Compares native and guarded caret movement through the production WebView configuration and key injector on RTL input and textarea fields. Requires a fresh `visualCheckpointToken`, a selected `visualArrowCase`, and a viewed screenshot before each checkpoint acknowledgement; it is skipped in unattended runs. |
| `ExtraKeyButtonTouchInstrumentedTest` | What a finger does on one key: a finger that rests on a key without alternates past the long-press timeout and then swipes away presses nothing, a long hold presses once when the finger lifts, two quick taps are two presses, a key with alternates still opens them on a hold without pressing, a modifier held past the timeout latches before the finger lifts, and a swipe that starts slowly on a modifier leaves it latched or not as it was. With the row in a window, a second finger swiping the pager leaves a modifier held under the first latched while the same swipe by the finger on it puts it back, a slide of a held finger after the row stood down for the keyboard leaves the modifier as the stand-down cleared it, and a resize that repacks it under a held modifier leaves that modifier as it was before the touch on the row and on the page alike, and one under a trackpad drag spends the latch as any drag end does. The key decides through a `GestureDetector`, whose long press is a timer on the main Looper, so the JVM suite can only read how the key configures it. Before this was fixed a slow swipe across the row sent the key it started on and then turned the page, and the second of two taps about 200 ms apart was lost. The four cases with the row in a window need a WebView to stand in for the page, which records what the row pushes and answers its poll. |
| `GestureTrackpadTouchInstrumentedTest` | What a second finger does to a drag. The pad follows the finger that started the drag by its pointer id and ends the drag when that finger lifts. It used to read deltas off pointer index 0, which became the finger left behind once the first one lifted, so one frame reported the gap between two fingers as a single delta and the accumulator paid it out as a burst of arrows. Real multi-pointer `MotionEvent`s against a `View` whose initialiser reaches colours, strings and display metrics, so none of it is reachable from a JVM test. |
| `KeyRowAccessibilityInstrumentedTest` | The extra key row and the trackpad as an accessibility service would find them: activating a key delivers its press and activating a modifier flips its state, a latched modifier says so on the node that speaks it, a plain key publishes none, a key with no alternates advertises no long click, a key and an alternate each call themselves a button, every key clears 48dp at each width the row is paged for, a resize repacks the row without spending a latched modifier or changing its height, the gap between keys is still drawn, and the trackpad offers one action per arrow and ends the drag when one is performed. It reads the `AccessibilityNodeInfo` and performs the actions it advertises by id rather than tapping. A `View` initialiser touches resources on its first line, so none of this is reachable from the JVM suite; the unit tests next door assert the wiring by reading the source instead. The view has to be inside a real window, because a detached one reports almost nothing. |

## A green run is not necessarily a run

`ServerHealthTest` used to **silently not run on a clean install.** Classes
execute alphabetically, so it goes before `SplashActivityTest`, and
`SplashActivityTest` is what triggers the extraction that puts `server-main.js`
in `filesDir`. Its `assumeTrue` then skipped all three cases.

`connectedAndroidTest` installs over an existing app, which keeps `filesDir`, and
uninstalls afterwards. So the first run on a device someone else set up inherits
their assets and passes; the next run starts bare. Measured both ways: 1.6s /
0.9s / 5.3s in one run, and 0.008s / 0.003s / 0.002s in the next.

The instruction here used to be *read the skip count, not just the failure
count*. That is an instruction to a human, and it is the kind that holds until
the afternoon someone is in a hurry. The precondition is now an assertion: an
install without extracted assets produces three red tests naming what to do
about it, instead of three green ones that measured nothing.

Two consequences worth knowing before the first red run:

- On a freshly wiped device the fix is to **launch the app once** and re-run.
  Arranging that inside `setUp` was attempted, did not work, and was not shipped.
- These tests probe the port the app's editor gateway bound, read back through
  `ServerReadyHelper.waitForServer` from the gateway itself (the service runs in
  the test's process), so a device where the home port is held sends them to the
  port the app actually moved to. They probed 13337 by literal once, and then
  `PortFinder`'s record, which names only the home port: a start that finds home
  busy binds another port for that process and never records it, and on such a
  device all three went red for a reason that had nothing to do with the server.

## Two things this directory has already taught us

Both were found the first time anyone ran it, which is the point.

`server_survivesActivityRecreation` **had never been able to pass.** It launched
`SplashActivity`, which carries `android:noHistory` and finishes itself, so
`recreate()` was called on an activity that was already gone and
`ActivityScenario` threw. The test guarding the one invariant nothing else
guards could not perform the action in its own name.

`IntentHandlingTest` was deleted rather than fixed. Its three cases launched
MainActivity with **explicit** intents, which bypass intent filters entirely, so
they never touched the surface they were named for; two of them asserted things
that were true regardless of what the code did. The surface itself was removed
separately, as a capability that had never been implemented.
