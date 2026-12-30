# Release Plan

**Project**: VSCodroid
**Version**: 1.0-draft
**Date**: 2026-02-10

---

## 1. Release Strategy

### 1.1 Release Phases

```mermaid
flowchart TD
  I["Internal Testing<br/>Team only<br/>~2 weeks"] --> C["Closed Beta<br/>~50 testers<br/>~2 weeks"]
  C --> O["Open Beta<br/>500+ users<br/>~2 weeks"]
  O --> P["Production Release<br/>Public<br/>Ongoing"]
```

### 1.2 Release Tracks (Google Play)

| Track | Purpose | Audience | Duration |
|-------|---------|----------|----------|
| Internal testing | Dev team validation | 5-10 testers | Continuous |
| Closed testing (Alpha) | Early adopter feedback | 50 invited testers | 2 weeks minimum |
| Open testing (Beta) | Broader validation | 500+ public opt-in | 2 weeks minimum |
| Production | Public release | Everyone | Ongoing |

### 1.3 Track Promotion Criteria

| Promotion | Required Gate |
|-----------|---------------|
| Internal → Closed | 100% M4 exit criteria pass, zero open S1/S2 bugs, crash-free rate ≥ 95% on internal track for 7 consecutive days |
| Closed → Open | At least 50 active testers, no new S1 bugs in last 7 days, ANR rate < 0.5%, extension install success ≥ 90% |
| Open → Production | At least 500 beta testers, crash-free rate ≥ 95% for 14 days, ANR rate < 0.5%, Play policy checklist complete |
| Production rollout increase (5%→10%→25%→50%→100%) | No halt condition triggered for previous stage over 24 hours |

---

## 2. CI/CD Pipeline

> `CONTRIBUTING.md` carries the table of the steps each workflow runs, and
> `scripts/check-build-steps.py` fails the build when a script CI runs is missing from it.

### 2.1 Pipeline Architecture

```mermaid
flowchart TD
  REPO["GitHub Repository"] --> B1["Pull request to main, and every push to main<br/>build.yml: debug APK, unit tests, instrumented suite compiled<br/>lint.yml: Android lint and the repository self-checks"]
  REPO --> B2["A pull request or push to main touching any of 12 build-configuration, keep-rule, or app-source paths<br/>r8.yml: R8, the resource shrinker, lintVitalRelease, and scripts/verify-r8-keeps.py"]
  REPO --> B3["Dispatched by hand on main<br/>release.yml: published server checked against this commit, then signed AAB and APK and toolchain ZIPs, kept for the tag"]
  REPO --> B8["Tag v*<br/>release.yml: the files of the dispatched run whose APK a device ran, to a GitHub Release and a Google Play production draft"]
  REPO --> B7["Dispatched by hand on main or a v* tag<br/>play-upload.yml: uploads an existing GitHub Release AAB, R8 mapping, native symbols, and whatsnew/ notes to Google Play"]
  REPO --> B4["Push to main touching docs/site, the user guide, the privacy policy or the changelog, a finished release.yml run, Monday 04:17 UTC, or by hand<br/>pages.yml: publishes the usage site"]
  REPO --> B5["r8.yml: Monday 03:00 UTC, pushes to main, pull requests, or by hand<br/>patch-drift.yml: Monday 04:00 UTC, or by hand"]
  REPO --> B6["Dispatched by hand on a VS Code bump, arm64 runner<br/>build-vscode-oss.yml: builds the server once per version"]
```

### 2.2 Build Pipeline

Two workflows answer every pull request and every push to `main`.

```yaml
# .github/workflows/build.yml
jobs:
  codeoss:          # calls codeoss-build.yml
    # Builds the Code - OSS server tree for this revision on an arm64 runner, or
    # restores it from the cache when no file that decides the tree changed, and
    # hands it to the next job as an artifact.

  build:            # "Build Debug APK"
    # Assembles the asset tree, then ./gradlew assembleDebug.
    # Takes that artifact through fetch-vscode-oss.sh (VSCODE_OSS_URL pointing at it),
    # takes Node, Python and the Termux tools with the download-*.sh scripts,
    # and compiles the native addons with build-native-addons.sh.
    needs: codeoss
    runs-on: ubuntu-latest

  test:             # "Unit Tests"
    # ./gradlew testDebugUnitTest, and assembleDebugAndroidTest so the
    # instrumented suite is compiled. No CI here runs it on a device;
    # android/app/src/androidTest/README.md records why.
    runs-on: ubuntu-latest

# .github/workflows/lint.yml
jobs:
  lint:
    # ./gradlew lint against the recorded baseline, the node:assert scripts
    # under scripts/test-*.js, and the repository self-checks in scripts/check-*.py.
    runs-on: ubuntu-latest
```

The release build type is exercised separately, because it is the only one that runs R8 and the
resource shrinker.

```yaml
# .github/workflows/r8.yml  ("Shrinker")
# Monday 03:00 UTC, workflow_dispatch, and pull requests or pushes to main
# touching any of 12 build-configuration, keep-rule, or app-source paths
# (Kotlin, resources, and manifest).
jobs:
  minify:
    # ./gradlew :app:optimizeReleaseResources :app:lintVitalRelease -Pvscodroid.stubAssets=true
    # python3 scripts/verify-r8-keeps.py (--self-test and mapping verification)
    # Needs neither the keystore nor the asset tree.
    runs-on: ubuntu-latest
```

### 2.3 Caching Strategy

`build.yml` keeps two caches, both keyed by `hashFiles` over everything that shapes their contents.

| Cache | Holds | Key | Rebuilt when |
|-------|-------|-----|--------------|
| `downloads-` | The server tarball, the Termux `.deb` files and their index, the npm and musl payloads, the fetched extensions | Hash of `VSCODE_VERSION`, `VSCODE_COMMIT`, `patches/**`, `branding/**` and every `scripts/` file that fetches or verifies one of them | Any of those change |
| `assets-` | The unpacked tree that goes into the APK: `assets/vscode-reh/`, `assets/usr/`, `assets/extensions/`, `assets/nls/`, `jniLibs/arm64-v8a/` and `server/vscode-reh/` | The NDK version and a superset of those inputs: the build scripts and sources of the addons, the glibc shim, the exec interceptor, the trampoline and the Claude shim, and the extensions tree | Any of those change |

Both declare `restore-keys`, so a miss on the exact key still restores the newest older entry.
That matters for correctness, not just speed: on an `assets-` hit the fetch step and its digest
check never run, which is why `patches/`, `branding/` and `build-vscode-oss.sh` are in the key even
though no step in this workflow reads them. They change the server tree, which the `codeoss` job
builds for each revision, and the key is what makes the `build` job take that tree again. On a miss
`fetch-vscode-oss.sh` still refuses a tree older than `patches/` (`check-patch-fingerprints.py`) or
`branding/product.json` (its Branding stage). What this workflow tests is its own tree, not the
`server-<version>` release that `release.yml` and local builds fetch, so a change to any input of
the server build passes here whether or not the release was rebuilt. `release.yml` asks that
question before it builds anything (`check-server-published.py`): it compares the files hashed into
the key of the `codeoss` job's tarball cache with the commit the `server-<version>` tag points at,
which each publish moves to the commit it built, and fails on a difference. The step that builds the
native addons also runs only on an `assets-` miss, and `build-native-addons.sh` is in the key, so a
change to it is what makes the cache miss.

The `codeoss` job (`codeoss-build.yml`) keeps one more cache, of the finished server tarball, keyed
on the same server inputs. A publish through `build-vscode-oss.yml` passes `fresh: true` and never
reads it, so the release notes' claim that a run built the tarball holds. Pull requests and pushes
keep using it.

Gradle's own dependency and build caches are restored and saved by an `actions/cache` step in
each Gradle job of `build.yml`, `lint.yml` and `r8.yml`, keyed on the Gradle scripts, the version
catalogue and the wrapper. It saves only after a successful job, which `gradle/actions/setup-gradle`
does not: that action saves a failed job's cache too and never replaces an entry, which is how an
empty entry once stood in for the real one. `release.yml` starts from an empty Gradle home without
restoring a cache, so everything Gradle runs in the signing job is downloaded in that job and held
to `distributionSha256Sum` and `gradle/verification-metadata.xml`.

### 2.4 Scheduled Compatibility Jobs

| Workflow | Schedule | Purpose | Failure Action |
|----------|----------|---------|----------------|
| `patch-drift.yml` | Monday 04:00 UTC, or dispatched with a tag | Tries the series in order. The summary names the first failure, counts later misses separately and lists new drift against `scripts/patch-drift-expected.txt`. A lost synchronous update in EditContext or a failed premise in `patches/premises.tsv` (`scripts/check-patch-premises.py`) always fails the job | Rebase the first failure, run again and clear the expected list when updating the pin |
| `r8.yml` | Monday 03:00 UTC, workflow dispatch, and pull requests or pushes to `main` touching any of 12 build-configuration, keep-rule, or app-source paths (Kotlin, resources, and manifest) | Runs job `minify` (`:app:optimizeReleaseResources`, `:app:lintVitalRelease`, and `scripts/verify-r8-keeps.py`), catching shrinker failures and stripped keep targets (manifest components, `@JavascriptInterface` methods, `VSCodroidApp`, and app `Throwable` subclasses) before tagging; full runtime behavior of the minified build is still verified in 6.5 step 4 | Fix the keep rules, or the shrinker configuration, before tagging |

---

## 3. Versioning

### 3.1 Version Scheme

```
Format: MAJOR.MINOR.PATCH

MAJOR: Breaking changes, major architecture shifts
MINOR: New features, VS Code upstream updates
PATCH: Bug fixes, security patches

Examples:
  1.0.0  - First public release
  1.1.0  - Updated to VS Code 1.133, withdrew the Go toolchain
  1.1.1  - Fixed WebView crash on Samsung devices
  2.0.0  - Major architecture change (hypothetical)
```

### 3.2 Version Code (Android)

A plain counter, incremented by one for every build uploaded to Play, and
unrelated to the versionName. 1.0.0 shipped as 10; 1.1.0 ships as 12, because 11
was uploaded and burned.

```kotlin
versionCode = 28
versionName = "1.14.2"
```

This document described an encoded scheme, `major * 1_000_000 + minor * 10_000 +
patch * 100 + build`, which no release has used. Following it would take the next
build from 12 to 1,010,000, and Play never accepts a lower versionCode than one
already uploaded, so the million in between would be gone permanently. The two
numbers are deliberately independent: `versionName` is a label for people and may
repeat, `versionCode` is an identity Play enforces and may not.

---

## 4. Signing

### 4.1 Key Management

| Key | Purpose | Storage |
|-----|---------|---------|
| Upload key | Sign AAB for Play Store upload | Local keystore (developer machine) + encrypted backup |
| App signing key | Google Play re-signs with this | Managed by Google Play App Signing |

### 4.2 Play Store App Signing

- **Enrolled in Google Play App Signing** (mandatory for AAB)
- Upload key kept locally, backed up securely
- If upload key is lost, can request key reset from Google

### 4.3 CI Signing

All five release secrets (`TOOLCHAIN_SIGNING_KEY_PEM`, `KEYSTORE_BASE64`,
`KEYSTORE_PASSWORD`, `KEY_ALIAS`, and `KEY_PASSWORD`) live in the GitHub
`release` environment (`Settings > Environments > release`), which restricts
access to `main` and `v*` tags and requires reviewer approval before jobs run.

```bash
# All five secrets are read from the `release` environment in release.yml:
# - TOOLCHAIN_SIGNING_KEY_PEM: Ed25519 key for signing toolchains.sha256
# - KEYSTORE_BASE64: Base64-encoded .jks upload/release keystore
# - KEYSTORE_PASSWORD
# - KEY_ALIAS
# - KEY_PASSWORD

# In CI (release.yml), Decode keystore validates all four keystore secrets in
# the `release` environment and fails if any is unset or decodes to nothing:
printf '%s' "$KEYSTORE_BASE64" | base64 -d > android/keystore.jks

# The secrets reach Gradle as the VSCODROID_* variables signingProp() in
# app/build.gradle.kts reads; the runner has no android/signing.properties.
export VSCODROID_KEYSTORE_FILE="$GITHUB_WORKSPACE/android/keystore.jks"
export VSCODROID_KEYSTORE_PASSWORD="$KEYSTORE_PASSWORD"
export VSCODROID_KEY_ALIAS="$KEY_ALIAS"
export VSCODROID_KEY_PASSWORD="$KEY_PASSWORD"
cd android
./gradlew assembleRelease   # "Build signed APK"
./gradlew bundleRelease     # "Build signed AAB", several steps later
```

**Migrating keystore secrets to the `release` environment (GitHub UI)**:
1. Open the repository on GitHub and navigate to **Settings > Environments > release > Environment secrets**.
2. Add (or verify) all five secrets inside the `release` environment: `TOOLCHAIN_SIGNING_KEY_PEM`, `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, and `KEY_PASSWORD`.
3. Confirm the `release` environment deployment protection rules restrict deployments to `main` and `v*` tags with required reviewers enabled.
4. Open **Settings > Secrets and variables > Actions > Repository secrets** and delete any repository-level copies of `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, and `KEY_PASSWORD` so non-`release` workflows and branches cannot read them.

**Keyless Google Play upload credentials (`release` environment)**:
`release.yml` (`play-release`) and `play-upload.yml` authenticate to the Google Play Android Developer API with zero static private keys via Google Cloud Workload Identity Federation (GitHub Actions OIDC -> Google STS -> IAM Credentials `generateAccessToken`). The `release` environment stores `GCP_WIF_PROVIDER` and `GCP_PLAY_SERVICE_ACCOUNT`, and the GCP OIDC provider condition restricts token exchange to `assertion.repository == 'rmyndharis/VSCodroid' && assertion.environment == 'release'`.

---

## 5. Play Store Configuration

### 5.1 Store Listing

| Field | Value |
|-------|-------|
| App name | VSCodroid |
| Short description | A full desktop-class code editor on Android. Code anywhere. |
| Category | Tools > Developer Tools |
| Content rating | Everyone |
| Target audience | Developers, CS students |

### 5.2 Store Description (Draft)

The listing must not lead with a Microsoft trademark, and must carry the project's
four-line disclaimer in full. The wording below is the one in `README.md` §Legal and
in the app's own `legal_disclaimer` string; keep all four lines together and change
them in all three places at once.

```
VSCodroid is a full desktop-class code editor that runs entirely on your Android device.

Features:
• A real editor: syntax highlighting, IntelliSense, multi-cursor
• Extension support: install themes, linters and language support from Open VSX
• Integrated terminal with Node.js, Python and Git pre-installed
• Extra Key Row: Ctrl, Alt, Tab, Esc, F1-F12, symbols and a cursor trackpad
• Offline-first: code without internet
• Open project folders from your device storage, including SD cards and cloud providers
• Work on a device folder in place with All files access, so git, the terminal and your other apps share one copy
• Portrait, landscape and split-screen support

The interface follows your phone's language, in 13 of them, the app's own screens
included. Extensions you install from Open VSX carry their own translations, or none.

Built for developers who code on-the-go. Whether you're on a train, in a coffee shop, or just prefer your tablet, VSCodroid gives you a real development environment.

VSCodroid is built from the MIT-licensed Code - OSS source code.
Not affiliated with or endorsed by Microsoft Corporation.
"Visual Studio Code" and "VS Code" are trademarks of Microsoft.
Uses Open VSX extension registry, not Microsoft Marketplace.
```

Three feature lines are worded the way they are on purpose. "Open folders from your
device storage" is SAF, and the app deliberately offers no "Open with" entry for
individual files; advertising file opening would describe a capability that was
removed. And the editor is never named as the trademarked product; it is built from
Code - OSS, which is what the disclaimer says. The extension line offers "language
support" and not "language packs": the interface translations ship in the app, so a
display-language pack from Open VSX buys nothing, and naming packs would send
readers to the marketplace for what they already have. The line under the list says
what is translated and what is not, because a listing is read before the guide is.

### 5.3 Policy Compliance

| Policy | Compliance |
|--------|-----------|
| Binary execution | On a Play install, every binary the app itself installs is delivered by Play: the core tools in the base APK (the exec interceptor that lets the terminal run programs among them, shipped as an asset and unpacked under the app's own files), and the optional toolchains as on-demand asset packs. Core tools (Node.js, Python, Git plus its `git-remote-curl` helper, bash, tmux, make, ripgrep, ssh, ssh-keygen and the musl loader) ship as `.so` in the base APK's `jniLibs`. The optional toolchains (**Ruby, Java 25, C/C++, Codex and GitHub Copilot Chat, those five and no others**) are never in the APK and arrive as on-demand asset packs, selected by the user and fetched by Play. Note that the app has a second delivery path outside Play's scope: an install whose installing package is neither `com.android.vending` nor Play's legacy `com.google.android.feedback` (sideload, debug build, `adb install`, and any installer that records no name at all) downloads the same toolchains as ZIPs over HTTPS from this project's GitHub Releases. The app never downloads executable code to change its own behaviour. What a user builds or installs inside the app's private storage (a compiled program, a package from pip or npm, a Git hook) runs inside the app's sandbox with the app's own permissions, through the system dynamic linker, the same route the Termux build on Google Play uses; a program an extension brings with it is started by the musl loader the app ships or, when it is built for Android, by the system loader, in the same sandbox. The editor gateway binds loopback and forwards to an app-private socket; its protected routes require a token. The Google Antigravity extension's engine listens on loopback behind a relay the extension host opens, and that engine, not the app, protects its own page and calls with its own token; the app holds back the extension's starts of what it keeps in `~/.gemini`, beyond the engine's version check, until the user turns on a setting that is off by default. Only what a start spells out is seen: a program told what to run (`sh -c`, an interpreter, `env` in front of the system loader) or a name a shell command builds from a variable or a pattern gets past it, so the setting holds back what an extension starts in the usual way and is no barrier against code in the extension host that sets out to run the engine. Commands and development servers started by the user may also listen on the network. |
| Foreground Service (specialUse) | Local development server powering the code editor. Must run persistently to serve the IDE UI and handle file operations. |
| Permissions | Nine on the listing, seven of them ours. `android/app/src/main/AndroidManifest.xml` declares INTERNET (the editor page's loopback link to the local server, extension marketplace, toolchain downloads), FOREGROUND_SERVICE + FOREGROUND_SERVICE_SPECIAL_USE (dev server), POST_NOTIFICATIONS (service notification), and three that do nothing until the person gives them: MANAGE_EXTERNAL_STORAGE (All files access, to open a device folder in place), WRITE_EXTERNAL_STORAGE with `maxSdkVersion` 29 (the same on Android 10) and `com.termux.permission.RUN_COMMAND` (the Run in Termux screen). **MANAGE_EXTERNAL_STORAGE needs the All files access declaration in Play Console before an AAB that carries it can be published**: the owner files it, saying that the app is a code editor whose core use is opening and editing project folders anywhere on shared storage in place, that the access is off until the user switches it on, and that the app works without it through the system picker. Google Play approved the All files access declaration for v1.13.0 (recorded 2026-12-14), and v1.13.0 is published on Play. The manifest merger then adds two the source file never names, and the Play listing shows that merged set: FOREGROUND_SERVICE_DATA_SYNC, from Play's asset delivery library, and `com.vscodroid.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`, which AndroidX defines for the app itself at signature protection level. **No WAKE_LOCK**: this row once claimed it as "optional" and it was never declared. Without All files access, external folders are reached through SAF, which is a user grant per folder and not a permission. No camera/mic/location/contacts. Check the merged manifest a release build writes under `app/build/intermediates/merged_manifest/release/`, not this row and not the source file; `scripts/check-permission-claims.py` reads both halves and holds `docs/PRIVACY_POLICY.md` to what it finds. |
| Privacy | No telemetry collected and nothing sent to any server of ours. Two optional on-demand toolchains send user content to a third party if the user installs them from the Toolchains screen and signs in: GitHub Copilot Chat (to GitHub) and Codex (to OpenAI). Neither ships in the base APK; both are absent until installed and can be removed on the Toolchains screen at any time. Everything else stays on device. See §5.4 and https://rmyndharis.github.io/VSCodroid/privacy-policy.html |
| Content rating | No user-generated content, no social features, no violence, no mature content. |

### 5.4 Data Safety Declaration

What to enter in the Play Console's Data Safety form. It lives here because the
form has to agree with `docs/PRIVACY_POLICY.md` and nothing else in this
repository held the answers, so the two could drift with nobody able to notice.
When the policy changes, change this in the same commit.

The declaration is short because the app collects nothing itself. The whole of
it turns on optional on-demand AI toolchains that Play delivers as part of the
app bundle (GitHub Copilot Chat and Codex).

| Question | Answer |
|----------|--------|
| Does your app collect or share any of the required user data types? | **Yes.** Not by the base app itself, but the app delivers optional on-demand packs (GitHub Copilot Chat, Codex) that send user content to third parties (GitHub, OpenAI) once the user installs them and signs in. Answering no would omit functionality delivered through the app's own Play asset packs. |
| Data type | **App activity → Other user-generated content**, and **Files and docs**, only when the user installs an optional AI toolchain (GitHub Copilot Chat or Codex) and uses it: the message the user types and the code attached or read as context. |
| Collected or shared? | **Shared.** It goes to GitHub (Copilot Chat) or OpenAI (Codex), both third parties. Nothing reaches any server operated by this project, which has none. |
| Is it processed ephemerally? | Do not claim ephemeral processing. Retention is GitHub's or OpenAI's to state, not ours. |
| Is sharing optional? | **The form does not ask.** Optionality belongs to the collection branch, and the console refuses an answer to it for data that is only shared. Still worth knowing: neither pack ships in the base APK, neither is offered in the first-run picker, neither has an account until the user signs in, and both can be removed completely from the Toolchains screen (Copilot Chat can also be turned off from the Extensions view via **Disable AI Features**). |
| Purpose | **App functionality.** No analytics, no advertising, no personalisation, no fraud prevention. |
| Encrypted in transit? | **Yes**, over HTTPS. |
| Which methods of account creation does your app support? | **My app does not allow users to create an account.** There is no account system here at all, and the OAuth path only relays a callback for an extension signing in to a service the user already belongs to. |
| Can users login to your app with accounts created outside of the app? | **No.** Nothing here authenticates anyone. There is no login gate, no session, and only three activities: splash, editor, toolchain picker. The editor opens with everything available. |
| Can users request deletion? | **No.** The console wants a yes or a no, and this project runs no server and stores nothing, so it can delete nothing. Deletion of what Copilot sent is GitHub's, under GitHub's terms. |

Ticking no account creation opens a follow-up asking whether users can log
in with accounts made elsewhere, and the answer is no for the same reason.
Signing in to GitHub is an extension authenticating to a third party; the
token that comes back is written by `callback.html` into the WebView's
localStorage, where it belongs to the editor. The app holds no account and
no session, and the test that settles it is that someone can use every part
of this app without ever signing in to anything.

The deletion question is marked optional and offers a third choice about
automatic deletion within ninety days. That choice describes data you hold
and age out. This project holds none, so the answer stays a plain no.

The account-creation question is the one worth pausing on, because the wrong
answer is the tempting one. The form says it covers accounts made "by
redirecting users to a webpage where they can create an account", and GitHub's
sign-in page does carry a sign-up link, so ticking OAuth looks conservative.
It is not. Ticking it asserts that this app supports account creation, which
engages Play's account deletion policy and obliges the listing to publish a
route for deleting accounts that this project never creates, never holds and
cannot delete. The question asks about the app's own accounts; it has none.

Marking a data type as shared rather than collected closes the whole
collection branch of the form, and the console enforces that on import.
Three questions live in that branch and must stay unanswered: whether the
data is processed ephemerally, whether users can choose, and the collection
purposes. Answering any of them fails with `You cannot answer` naming the
question. The sharing purposes are a separate set and are the ones to fill.

The form can be filled by CSV instead of by clicking. Export from the Data
safety page, set the response value column, and import the result. For this
app that is six cells: the two data types, and for each of them shared
rather than collected plus a sharing purpose of app functionality. Check the
other thirty-six data types are still blank before importing, because a
stray value there declares sharing the app does not do.

Everything else the app touches stays on the device or goes to a third party the
user works with: Git remotes they configured, package registries they invoked,
SSH hosts they named, the extension registry, and the schema and package registries
queried by the built-in JSON, npm, and TypeScript extensions (`json.schemastore.org`,
the other schema hosts in `json.schemaDownload.trustedDomains`, and `registry.npmjs.org`). The extension registry is reached when
the user browses it, and also without asking, when the editor checks it for
updates to installed extensions and when opening a Python file looks up the
Black Formatter extension the app recommends. None of that is
collection or sharing under Play's definition, because the app is not the party
receiving it.

Android's backup service copies `~/.vscodroid/data/Machine`, the editor
settings, to the user's own Google account when device backup is on. That is a
platform feature rather than app collection, and it is described in the privacy
policy under **Android Backup**.

---

## 6. Update Strategy

### 6.1 Update Types

| Type | Frequency | Contents | Delivery |
|------|-----------|----------|----------|
| Major release | Every 2-3 months | New features, VS Code updates | Play Store update |
| Patch release | As needed | Bug fixes, security patches | Play Store update |
| Toolchain update | With app update | Updated language toolchains | Play Store update (new asset pack versions via on-demand delivery) |
| Extension update | User-controlled | Extension updates from Open VSX | In-app (VS Code UI) |

### 6.2 Rollout Strategy

```
Production release rollout:
  Day 1:  5% of users
  Day 2:  10% (if no spike in crashes)
  Day 3:  25%
  Day 5:  50%
  Day 7:  100% (if crash-free rate > 95%)

Halt rollout if:
  - Crash-free rate drops below 90%
  - S1 bug reported by multiple users
  - ANR rate exceeds 1%
```

### 6.3 Rollback Plan

```
If rollout is halted:
1. Freeze rollout percentage immediately in Play Console
2. Promote last known-good production artifact as active release
3. Deactivate faulty release from further rollout
4. Publish in-app and release-note notice for affected users
5. Triage logs/crashes and prepare hotfix release

Notes:
- Play Store does not support forced app downgrade for users who already updated.
- Play Store enforces a 500 MB decimal cap on the base module and 1.5 GB per
  asset pack (`checkBundleSize` / `scripts/check-bundle-size.py`), plus
  `targetSdk = 36` / `minSdk = 29` (`scripts/check-local-network-permission.py`).
- Users already on faulty build receive fix via expedited hotfix rollout.
```

### 6.4 Hotfix Process

```
1. Identify critical bug (S1)
2. Branch from main, fix, and test on device
3. Land it on main, so there is one line of history and nothing to cherry-pick afterwards
4. Bump versionName and versionCode together, and add the CHANGELOG entry
5. Run the minified build as 6.5 describes (including `check-device-run-record.py --tag`,
   `check-unit-test-skips.py`, the 14 `packagingGates`, `verify-r8-keeps.py`, and the
   server pin), then tag the patch version at that commit (e.g., v1.0.1);
   release.yml triggers on `v*` and publishes the files of that build
6. Upload to Play Store with expedited review request
7. 100% rollout immediately (critical fix)
```

### 6.5 Release Checklist

The hotfix process above is this list compressed. The first step is the one
nothing else performs: `release.yml` checks whether the tag's GitHub Release
already carries release notes and sets `generate_release_notes` only when it
does not, so nothing on the release path reads `CHANGELOG.md` and a tag taken
with the heading still reading Unreleased leaves the repository with no section
naming the version a user installed.

```
1. Rename the CHANGELOG's `## [Unreleased]` heading to `## [X.Y.Z] - YYYY-MM-DD`,
   open a fresh empty `## [Unreleased]` above it, and move the link definitions
   at the foot of the file with it: `[Unreleased]` now compares vX.Y.Z...HEAD,
   and a new `[X.Y.Z]` line compares the previous tag with vX.Y.Z. Also update
   the Play Store release notes in `whatsnew/whatsnew-en-US` and
   `whatsnew/whatsnew-id` (max 500 characters each, the
   version named in the first line; validated by
   `scripts/check-play-whatsnew.py`)
2. Bump versionName and versionCode together in android/app/build.gradle.kts. The same version is written by hand in docs/04-TECHNICAL_SPEC.md (the `versionCode` and `versionName` block), in the `versionCode` and `versionName` block under this plan's release steps, and as the placeholder of `VSCodroid Version` in .github/ISSUE_TEMPLATE/bug_report.yml; change all four, since scripts/check-version-copies.py (lint.yml and release.yml) refuses a copy that differs from build.gradle.kts.
   release.yml refuses a tag that disagrees with versionName, and refuses a
   versionCode that is not greater than the previous v* tag's
3. Land both on main, on the day of the tag. The tag is taken from main, so there
   is one line of history and nothing to cherry-pick afterwards. `pages.yml` builds
   the site from `CHANGELOG.md` on every push to main and drops only `[Unreleased]`,
   so the release notes are public as soon as this lands: landed days before the
   tag, the site names a release that does not exist yet
4. Run the minified build on an emulator before tagging. R8 and the resource
   shrinker run on the release build type alone, and r8.yml proves only that
   they finish: a member reached by name that no keep rule covers is removed
   without an error, and no debug build and no CI job shows it.
   - Timing: dispatch only after step 3 has landed, so the run builds the
     versionName and versionCode being released: the upgrade below then runs
     setup for that version, and the tag publishes the files of this run
   - Server: the run below starts by comparing every input of the server build
     with the commit the `server-<version>` tag points at, and fails with the
     files that differ when main has moved one since the last publish
     (`check-server-published.py`). Dispatch "Build Code - OSS server" on main
     (every build is also archived under an immutable `server-<version>-<short_sha>`
     release, and overwriting an existing `server-<version>` requires
     `allow_republish: true`), wait for it, and commit the line its job summary
     prints as `SERVER_SHA256` (the summary sets the asset it replaced beside
     the new one, and the run also compares that line with the published asset's
     digest), then dispatch the run again. A change to the Kotlin alone does not
     need that
   - Fetch and package the pinned server after committing the code. Run
     `bash scripts/device-test.sh --instrumented --device <serial>` on disposable
     arm64 AVDs at both `minSdk` and `targetSdk`, one at a time. Verify
     `python3 scripts/check-device-run-record.py` passes. Commit the complete
     `DEVICE_RUN_RECORD` and `DEVICE_RUN_PACKAGES` together and alone. Repeat
     both runs if the app, its instrumented tests, anything it is packaged with
     (`TREES` in `check-device-run-record.py` lists the files), resolved packages
     (`DEVICE_RUN_PACKAGES` / resolved package TSVs), or the pinned server
     changes.
   - Build: `gh workflow run release.yml --ref main` (the dry run). Once that
     dry run is green, download its signed `release-artifacts` upload:
     `gh run download <run-id> -n release-artifacts -D /tmp/vscodroid-rc`
   - APK: /tmp/vscodroid-rc/android/app/build/outputs/apk/release/app-release.apk,
     the signed APK from `release-artifacts` uploaded by that green dry run
   - Order: dry run green, then download its APK, then run
     `bash scripts/device-test.sh --minified --apk <file> --device <serial>`,
     then commit `DEVICE_RUN_RECORD` alone, then tag that commit
   - Device: a fresh arm64 AVD, never a phone holding work. The uninstall below
     erases the app's files, and a Play-installed copy carries Play's key and
     refuses the update
   - Rows: SF-2, TC-2 and the other IDs below are rows of
     docs/DEVICE_TEST_CHECKLIST.md, which says what each one runs and expects
   - Before each half: `adb logcat -c`
   a. Upgrade: `gh release download v<previous> -p '*.apk'
      -D /tmp/vscodroid-prev`, `adb install` it, finish setup, install Ruby and
      open a device folder. Then `adb install -r` the new APK and launch it from
      the launcher. Setup runs again, VSCodroid: About names X.Y.Z, the folder
      reopens, `ruby --version` prints in a new terminal, and SF-2 passes
   b. Fresh: `adb uninstall com.vscodroid`, install the new APK and finish
      setup; the toolchain picker comes first, then the notification dialog.
      Run TC-2, SF-1, SF-2 and SF-16, and ED-6 pasting into a terminal with
      "Terminal: Paste into Active Terminal". VSCodroid: About > Licenses shows
      no "[... is missing from this build]" line, VSCodroid: Open in Browser on
      an https address opens a Custom Tab, and the extra key row swipes through
      its pages. Before the tag exists TC-2 pins the previous release ("falling
      back to the latest release"): this step tests the app, not the new ZIPs,
      and e runs the packs built from the same files.
      The app takes that release's ZIPs only when its signed toolchains.sha256
      names it on the first line (`# release <tag>`, written from v1.12.0 on),
      so against v1.11.0 or older TC-2 ends with "The download is from a
      different release than this app expects" and passes only once the new
      release is published
   c. After each half, this prints nothing, and `adb logcat -d -b crash` holds
      no com.vscodroid entry:
      uid=$(adb shell pm list packages -U com.vscodroid |
        sed -n 's/^package:com\.vscodroid uid://p')
      adb logcat -d --uid="$uid" | grep -v FeatureFlagsImplExport | grep -E \
        -e 'FATAL EXCEPTION|(Launch|Resume)-time refresh of' \
        -e 'NoClassDefFoundError|ClassNotFoundException|AbstractMethodError' \
        -e 'NoSuchMethodError|NoSuchFieldError|AndroidBridge.*not a function'
      --uid keeps other apps out: an API 33 image logs these errors from its
      system apps every hour. FeatureFlagsImplExport appears in the app's own
      process too, from platform code whose boot class loader lookup fails on
      an older image; R8 cannot cause it
   d. Record the minified run:
      `bash scripts/device-test.sh --minified --apk /tmp/vscodroid-rc/android/app/build/outputs/apk/release/app-release.apk --device <serial>`
      This installs the signed APK from `release-artifacts`, launches
      SplashActivity, waits for you to bring the app to the editor and run
      `node --version` in a terminal, verifies MainActivity is resumed, saves a
      screenshot for you to inspect, and writes `[minified]` to
      `DEVICE_RUN_RECORD` only after you type `yes`. Commit `DEVICE_RUN_RECORD`
      alone before tagging: the tag publishes the files of the dry run, and is
      refused if any other file differs from the commit that run built
   e. Toolchains as Google Play delivers them, before tagging too: the APK above
      downloads them over HTTP. bundletool, from its GitHub releases, installs
      the AAB of the same run with the Play library's local delivery. It signs
      with the debug key, so this comes after d. The emulator image needs Google
      APIs, for its com.android.vending is what the app takes for Google Play:
      rc=/tmp/vscodroid-rc
      bundletool build-apks --local-testing --connected-device --output=$rc/play.apks \
        --bundle=$rc/android/app/build/outputs/bundle/release/app-release.aab
      unzip -q -d $rc/play $rc/play.apks
      adb uninstall com.vscodroid
      adb install-multiple -i com.android.vending $rc/play/splits/*.apk
      packs=/sdcard/Android/data/com.vscodroid/files/local_testing
      adb shell "mkdir -p $packs && chmod 775 $packs"
      adb push $rc/play/asset-slices/*.apk $packs
      Then run TC-17
   A failure the debug build does not show is a keep rule missing from
   android/app/proguard-rules.pro; read its trace against the artifact's
   mapping.txt. Record the device, API level, run id, headSha and pass or fail
   per item in a comment on the pull request step 3 landed
5. Tag vX.Y.Z at the commit carrying the committed `DEVICE_RUN_RECORD` from
   step 4, and push it. release.yml builds nothing on a tag. It requires the
   `[minified]` entry in `DEVICE_RUN_RECORD` (`check-device-run-record.py --tag`),
   finds the dry run that built the APK named there, publishes that run's signed
   AAB and APK, toolchain ZIPs and build manifest as the GitHub Release, and
   stages the AAB, R8 `mapping.txt`, native symbols, and `whatsnew/` notes as a
   draft on the Google Play production track (`play-release`). The files of a dry
   run are kept for 90 days; without them the tag is refused, and step 4 starts
   again from the dry run
6. Review the staged draft in Google Play Console and start the staged rollout
   in 6.2. To upload or backfill an already-published tag without rebuilding,
   dispatch `play-upload.yml` on `main` (for example,
   `gh workflow run play-upload.yml --ref main -f tag=vX.Y.Z -f track=production -f status=draft`).
   Google Play approved the All files access (`MANAGE_EXTERNAL_STORAGE`)
   declaration for v1.13.0 (recorded 2026-12-14); if a future release changes
   how All files access is used, update the Permissions Declaration Form in Play
   Console before rollout (5.3)
```

Step 1 is gated on the tag path. The "Check the tag matches the app version"
step in `release.yml` refuses a tag whose `versionName` has no `## [X.Y.Z]`
heading in `CHANGELOG.md`, so a tag taken with the section still open fails
rather than publishing a version the file does not name.

The tag is the only honest home for it. A check on a pull request would fail
every branch that correctly leaves the section open, and the heading is wrong
at no other moment; that step already holds the version to look for, which is
why the two checks step 2 names live there as well.

---

## 7. Monitoring (Post-Release)

### 7.1 Metrics to Track

| Metric | Source | Alert Threshold |
|--------|--------|----------------|
| Crash-free rate | Play Console (Android Vitals) | < 95% |
| ANR rate | Play Console | > 0.5% |
| Daily active users | Play Console | Trend monitoring |
| User rating | Play Console | < 4.0 stars |
| Install/uninstall ratio | Play Console | Uninstall > 30% |
| Extension install success | On-device metrics only (no data transmitted) | < 90% |

### 7.2 Crash Reporting

- **In-app crash reporting**: Capture crash logs locally (not uploaded without consent)
- **Play Console**: Android Vitals for crash clusters and ANR analysis
- **User-initiated reports**: **VSCodroid: Copy Bug Report** in the editor command palette (`vscodroid.copyBugReport` in `saf-bridge`, backed by `MainActivity.copyBugReport`) shows a redacted report preview and copies it to the clipboard (`ClipData` marked sensitive on Android 13+)

**A v1.0.0 trace can be read back through Play, and not otherwise.** AGP puts the
map inside the App Bundle as
`BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map` (measured: 14 MB
in the release AAB), so Play received v1.0.0's own map with the upload and
deobfuscates the crashes it collects without anyone doing anything. That covers
the channel that gathers traces at scale.

What is not covered is a trace someone pastes into an issue from a sideloaded
APK. The GitHub release for v1.0.0 attached no `mapping.txt`, and the only other
copy would have been a local build directory, which holds one build at a time and
has long since been overwritten. Measured: the published v1.0.0 APK carries
`pg-map-id 7e59ec8`, while the map on disk is from a later build. Such a trace can
be triaged by its message and its unobfuscated frames and no further.

One R8 run serves both artefacts, so this is a publishing gap and not a
correspondence problem. Measured on one tree: `assembleRelease` then
`bundleRelease` leave a single `pg_map_id`, and that same id is stamped in the
APK's dex, embedded in the AAB, and carried by the `mapping.txt` the release
attaches. The map on a release describes the APK on that release.

Later releases do not have this problem. `release.yml` attaches `mapping.txt` to
the release it builds, and `r8.yml` keeps it as a workflow artifact, so the map
travels with the build that produced it. When triaging, take the map from the
release the reporter installed rather than from a local build directory, which
holds whatever was compiled last.

### 7.3 Feedback Channels

| Channel | Purpose |
|---------|---------|
| GitHub Issues | Bug reports, feature requests, questions |
| Play Store reviews | User feedback, rating management |

---

## 8. Distribution Channels

### 8.1 Primary: Google Play Store

- AAB format for per-device optimization
- Play App Signing for key management
- Staged rollouts for risk mitigation

### 8.2 Secondary: GitHub Releases

- APK download for sideloading
- Useful for users who can't access Play Store
- Each GitHub Release includes: `VSCodroid-v<version>-arm64.apk`,
  `VSCodroid-v<version>.aab`, `VSCodroid-v<version>-symbols.zip`, the toolchain ZIPs,
  `toolchains.sha256`, `checksums.sha256`, a build manifest, `mapping.txt`, and
  generated release notes (`release.yml`)
- **The toolchain ZIPs are a delivery channel, not a convenience artifact.**
  `ToolchainRegistry` points every non-Play install at `releases/latest/download/`, and
  `ToolchainHttpDownloader.pinLatest` then prefers `releases/download/v<versionName>/` when that
  release publishes the asset, falling back to `latest` when it answers 404 for it (any other
  failure of the probe is a network failure, never a reason to change release). A release that
  omits the ZIPs, or that publishes them without the matching `toolchains.sha256`, therefore breaks
  toolchain installation for every install that resolves through it. Both halves have to hold:
  an app version's own release is asked first, and `latest` still has to carry the ZIPs for
  every install that falls back to it. The packs in the AAB and the ZIPs on the release are
  built from the same download in the same job, so the two channels cannot ship different
  toolchain versions for one app version. The manifest is written and signed by
  `scripts/sign-toolchain-manifest.sh`, and its first line, `# release v<versionName>`, has to
  name the release it is published in: the app refuses a signed manifest that names another.

### 8.3 The Python Wheelhouse

`pip` on the device is pointed at `https://rmyndharis.github.io/VSCodroid/wheels/<slot>/wheels.html`,
where `<slot>` is `<minor>` for OpenSSL 3 APKs and `<minor>-openssl<major>` from OpenSSL 4 onward (`wheelhouseUrl` in `SetupSettingsMigrator.kt`, written into
`~/.pip/pip.conf` on every launch). That page links to wheels attached to a release of their own,
`release-tag` in `wheelhouse.json`. It is published as a **prerelease** and must stay one: toolchain
ZIPs resolve through `releases/latest`, and `--latest=false` alone does not protect that pointer.
GitHub re-picks `latest` among non-draft, non-prerelease releases whenever the release holding it is
withdrawn, which is what `build-vscode-oss.yml` records happening to the server release.

Changing the wheelhouse is done by hand, in this order, so that the page never links to an asset
that does not exist yet:

```bash
# 1. Edit wheelhouse.json: the entries, openssl-major if OpenSSL moved, and release-tag to the next unused wheels-<minor>-<n>.
python3 scripts/build-wheelhouse.py            # verifies, keeps wheels in .build/wheelhouse, writes the page
gh release create <release-tag> --prerelease --title "Python wheelhouse <release-tag>" \
  --notes "..." .build/wheelhouse/*.whl .build/wheelhouse/*-THIRD-PARTY-NOTICES.txt
# 2. Merge wheelhouse.json and docs/site/wheels/<slot>/wheels.html; pages.yml publishes the page.
```

A new release tag rather than new assets on an old one: the page carries each wheel's digest, and a
device that fetched the previous page must keep finding the files it names. The one exception is a
notices file added for a wheel already on the release (`notices` in `wheelhouse.json`): it changes
no file the previous page names, so it is uploaded to the existing release with `gh release upload`
before the page that links it is merged. The page is served by
GitHub Pages because pip reads a find-links page only as `text/html`, and release assets are served
as `application/octet-stream`. `check-wheelhouse-abi.py` fails a build whose page and manifest
disagree.

When the bundled Python moves to a new minor or OpenSSL moves to a new major, the manifest is
re-pinned for it and a page is written beside the old one, never over it: every device still on an
older APK keeps reading the page for its own runtime (for example, `wheels/3.14/wheels.html` stays
pinned to `wheels-3.14-2` with OpenSSL 3 `cryptography` 50.0.2 while `wheels/3.14-openssl4/wheels.html`
serves OpenSSL 4 APKs). psutil, cryptography and bcrypt come from Termux's `python-psutil`,
`python-cryptography` and `python-bcrypt` packages, whose pool keeps only the current revision, so a rebuild after
Termux has moved on fails until that entry is re-pinned to the new file; the wheel already on the
release is unaffected.

Three pure-C wheels are compiled here from the inputs `built-from` pins in their entries: cffi
(`scripts/build-cffi-wheel.py`), and argon2-cffi-bindings and regex (`scripts/build-native-wheel.py`).
Nobody publishes Android wheels for them, and cryptography, argon2-cffi and tiktoken depend on them.
Those scripts run only for a new package version or a new Python minor, and need the NDK revision
the entry names. Their wheels go onto the new release first, because each entry's `url` is that asset
and `build-wheelhouse.py` fetches it from there like any mirrored wheel:

```bash
python3 scripts/build-cffi-wheel.py            # or scripts/build-native-wheel.py <package>
gh release create <release-tag> --prerelease --title "Python wheelhouse <release-tag>" \
  --notes "..." .build/wheelhouse-built/*.whl
# Point each newly compiled entry's url at its asset and clear its sha256, then:
python3 scripts/build-wheelhouse.py --record
gh release upload --clobber <release-tag> .build/wheelhouse/*.whl .build/wheelhouse/*-THIRD-PARTY-NOTICES.txt
```

A release where a compiled wheel is unchanged skips building it: the entry keeps naming the asset on
the release it was first uploaded to, and that wheel is uploaded again with the others.

### 8.4 Future: F-Droid

- Open-source app repository
- Requires reproducible builds
- Good for privacy-conscious users
- Consider after Play Store launch is stable
