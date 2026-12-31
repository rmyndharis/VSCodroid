# Security Design Document

**Project**: VSCodroid
**Version**: 1.0-draft
**Date**: 2026-02-10

---

## 1. Security Principles

| Principle             | Description                                                       |
| --------------------- | ----------------------------------------------------------------- |
| **Least privilege**   | Request only necessary Android permissions                        |
| **Defense in depth**  | Multiple layers of protection                                     |
| **Secure by default** | No telemetry, localhost-only server, no external network exposure |
| **Transparency**      | Open source, no hidden data collection                            |

---

## 2. Threat Model

### 2.1 System Boundaries

```mermaid
flowchart TD
  subgraph SANDBOX["Trust Boundary: Android App Sandbox"]
    W["WebView (workbench UI)"] <--> |"HTTP + WebSocket on 127.0.0.1"| E["EditorGateway<br/>app-owned loopback endpoint"]
    E <--> |"Private filesystem socket"| N["VS Code Server (vscode-reh)<br/>extension host, terminals, the user's code"]
    N --> |"HTTPS_PROXY"| P["dns-proxy.js<br/>loopback proxy inside the server process"]
    N --> |"only with vscodroid.antigravity.runEngine on"| R["Antigravity relay inside the server process<br/>127.0.0.1, the port the extension chose; Host check, no token"]
    W <--> |"extension webview"| R
    R <--> AG["Antigravity engine, downloaded by its extension<br/>127.0.0.1, a port of its own; its page hands out its key"]
  end
  X["Other apps on the phone"] -.-> |"loopback TCP"| R
  X -.-> |"loopback TCP"| AG
  AG --> |"external HTTPS"| GA["Antigravity's own services"]
  W --> |"external HTTPS: gallery queries, READMEs, icons, web extension resources"| O["Open VSX"]
  P --> |"external HTTPS: VSIX downloads, retried requests"| O
  N --> |"external HTTPS/SSH"| G["GitHub/GitLab remotes"]
  N --> |"external HTTPS, after a GitHub sign-in"| C["GitHub Copilot service"]
```

The last edge is drawn because this document did not name it until 2026-08-23, and a threat model
that omits an optional first-party pack which sends the user's source somewhere is not a threat model.
GitHub Copilot Chat (`GitHub.copilot-chat` 0.78.0 in the 1.150.0 tree, ~41 MB) is delivered as the
optional `toolchain_copilot` on-demand pack (extracted to `usr/libexec/copilot` and symlinked at
`server/vscode-reh/extensions/copilot` only while installed). When absent, `server.js` defaults
`chat.disableAIFeatures` to `true` and the extension is not on disk; when installed, the packaged
`product.json` names it in `defaultChatAgent`, and its `package.json` declares only `main`, so it
runs in the Node extension host and its requests leave from the server side. Section 5.1 carries the
consequence for the data classification.

The WebView queries Open VSX directly and fetches READMEs, icons and web extension resources
over HTTPS. The workbench uses the Open VSX resource URL set by `server.js` for web extensions.
For extensions it installs itself, the server checks the version against the gallery again and
downloads the VSIX (`checkAndGetCompatibleVersion`, `downloadExtension` in `out/server-main.js`).
The workbench request service retries through the connected server's `request` channel when a
fetch throws or returns HTTP 405. The web extension resource loader fetches files directly
without that retry. Server requests go through `dns-proxy.js`, which `server.js` preloads into the editor
server: it binds a loopback proxy in that same process and exports it as `HTTPS_PROXY`, so the
server's request service, and anything else in that process tree that honours the variable, goes
out through it. Any app on the device can reach a loopback port, so the proxy refuses a client
without the credential minted for that boot, which rides in the proxy URL.

### 2.2 Threat Actors

| Actor               | Capability                           | Motivation                |
| ------------------- | ------------------------------------ | ------------------------- |
| Malicious extension | Code execution in Extension Host     | Data theft, crypto mining |
| Network attacker    | Traffic interception on same network | Credential theft          |
| Other Android apps  | Inter-process communication          | Data access               |
| Physical access     | Device access                        | Data theft                |

### 2.3 Threat Matrix (STRIDE)

| Threat                                                | Category                   | Impact | Likelihood | Mitigation                                                                          |
| ----------------------------------------------------- | -------------------------- | ------ | ---------- | ----------------------------------------------------------------------------------- |
| Other app connects to localhost server                | **Spoofing**               | Medium | Low        | localhost-only binding, plus a connection token except on the public routes listed in 3.1 |
| Malicious extension impersonates trusted extension    | **Spoofing**               | Medium | Low        | Open VSX namespace ownership and the user's own reading of the listing. **Signatures are not checked**: see the extension provenance row in 3.3 |
| Malicious extension steals files                      | **Tampering**              | High   | Medium     | **Not mitigated.** The extension host is a fault boundary, not a security one: an extension reaches app-private storage and the network exactly as the app does. What bounds it is the Android app sandbox and the SAF grants the user gave |
| Man-in-middle on Open VSX downloads                   | **Tampering**              | High   | Low        | HTTPS only, certificate pinning (future)                                            |
| No audit trail for file changes by extensions         | **Repudiation**            | Low    | Medium     | VS Code timeline/git history, extension activity logging (future)                   |
| User denies executing destructive terminal command    | **Repudiation**            | Low    | Low        | Accepted, no audit trail. Each terminal spawns bash directly on a PTY through node-pty, and the only record is bash's own history file in app-private storage, which the user can edit or clear |
| Extension phones home with user data                  | **Information Disclosure** | High   | Medium     | **Not mitigated.** The extension host is a Node process with the app's own network access, and nothing in this app filters what it reaches. "No internet by default for the extension host" was listed here as a planned control until 2026-08-23; nothing was built and the shipped configuration goes the other way, see the row below |
| Optional chat provider sends the user's source to GitHub | **Information Disclosure** | High   | Medium     | **By design, opt-in, and disclosed rather than blocked.** GitHub Copilot Chat is delivered as the optional `toolchain_copilot` pack rather than bundled in the base APK; it is absent from disk and `chat.disableAIFeatures` defaults to `true` until the user installs it from the Toolchains screen and restarts. Once installed, `product.json` makes it the editor's chat provider; it has no account and no chat until the user signs in to GitHub, though while enabled its manifest lists `onStartupFinished` so it activates in the extension host on every start, signed in or not (whether it sends anything before sign-in has not been established here). From sign-in on, a prompt and the context the extension attaches (the open file, and other parts of the project) go to GitHub. It can be removed completely from the Toolchains screen or turned off from the Extensions view (**Disable AI Features**). `docs/PRIVACY_POLICY.md` states this in the terms a user reads |
| SSH key theft via backup                              | **Information Disclosure** | High   | Low        | Backup rules exclude ~/.ssh/ (M1); Android Keystore migration (post-v1.0 hardening) |
| Crash-loop DoS on Node.js server                      | **Denial of Service**      | Low    | Medium     | Auto-restart with exponential backoff, max restart count                            |
| Malicious extension consuming all memory/CPU          | **Denial of Service**      | Medium | Low        | **Nothing caps total memory.** The V8 old-space ceiling the server is started with (`ProcessManager.heapCeilingForDevice`) caps each isolate at that number rather than capping their sum, so the extension host worker gets its own allowance of it rather than drawing on the server's, and a language server the extension host forks sets its own ceiling outside this control (tsserver builds one from `tsserver.maxMemory`, whose default is an eighth of the RAM on a device with at most 4 GB and a third of it, up to 3072 MB, on a larger one). What the ceiling buys is that no single isolate grows without bound. `process-monitor.js` marks idle language servers in the process tree and kills nothing, since a killed server is restarted by its extension within a second. Neither bounds CPU, and a busy loop in the extension host is not reachable from here |
| WebView XSS via malicious file content                | **Elevation of Privilege** | Medium | Low        | VS Code CSP, WebView sandboxing                                                     |
| Extension/webview script abuses AndroidBridge methods | **Elevation of Privilege** | High   | Medium     | Per-session capability token on every bridge method, pinned by a reflection test    |
| Extension reads files outside the app                 | **Elevation of Privilege** | High   | Low        | Android app sandbox, and SAF grants for anything outside it. The worker_thread the extension host runs in is not part of this: it exists so the host does not spend a phantom process slot |
| Config file in an opened folder runs on open          | **Elevation of Privilege** | Medium | Medium     | **Asked once per folder, and a yes is a full trust.** VS Code's own Workspace Trust is off: `assets/server.js` starts the server with `--disable-workspace-trust`, the server parses that once at spawn, and one server here serves every folder the app opens, so the flag cannot follow a folder. Once a folder is open, the bundled `dbaeumer.vscode-eslint` loads and executes its `eslint.config.js`, the bundled Tailwind extension evaluates its `tailwind.config.js`, and extensions read its settings, tasks and launch configurations. The flag also buys activation: eslint and `ms-python.python` both declare `untrustedWorkspaces.supported: false`, so without it neither runs at all. The question is the app's own and is asked on the Android side, where both the folder and a person are at hand. `VSCodroidWebViewClient.shouldInterceptRequest` holds the main-frame request that would load the workbench for a folder or workspace not yet trusted, answers it with a bare page that carries no script, no connection token and no folder name, and `WorkspaceGate` asks in a native dialog (**Trust and open** or Cancel). Every route to a folder ends in that request: Open Folder, Open Recent, Git Clone and then Open, the `vscodroid` command, a `.code-workspace` file, the app's own loads. A `.code-workspace` file is asked about with the folders it lists (`workspaceMemberPaths` reads them the way the workbench does): the question names those not trusted yet, a yes trusts the file and each of them, and a file that cannot be read is not offered at all. An untitled workspace, which Add Folder to Workspace makes of a folder window, is kept by patch 0057 in `files/untitled-workspaces` (named to the server as `VSCODROID_UNTITLED_WORKSPACES`), where the gate can read it: its file is the workbench's own and is not asked about (`WorkspaceTrust.isUntitledWorkspaceFile`: a regular file directly in that directory, judged by its place and never stored), the folders it lists are, and one an earlier version kept in the page's IndexedDB is moved there when it opens. A folder that joins a workspace already open (Add Folder to Workspace, an extension's `updateWorkspaceFolders`, an edit of the workspace file) never reaches that request, so patch 0056 asks the app through `workspaceFoldersTrusted` before the workbench applies it, and one that is not trusted reloads the page, whose load asks. The reload leaves a note in the page's local storage that the next load takes: a load of anything but that workspace means the answer was no, and the folders leave the workspace file, so the workspace opens as it was instead of asking about them at every open. A page that enters another workspace without a load (Add Folder to Workspace in a folder window, Save Workspace As) keeps the folders it has, takes none of that workspace's other untrusted folders and loads it next, and that load asks. A device folder picked from the system picker is asked about before anything of it is granted, copied or watched, so a refusal leaves no copy, grant or claim. A yes is kept per canonical path in the app's preferences (links followed, both spellings of the data directory, a device folder's named path read as its copy) and covers everything inside that folder. Cancel opens the empty window and records nothing, so the folder is asked about again. The default projects directory is trusted as that exact path only, and a folder that holds it covers that folder alone, however it was stored (`WorkspaceTrust.holdsProjects`, read by `covered`, so a key stored before this rule, by an earlier release or the seed, reads the same; a link or a workspace file can lead to one), because a stored path passes the trust down to every folder under it; so a repository cloned into the projects directory later is asked about, and so is the directory itself while it holds one, and so is a folder that holds it: opening either opens every folder in it, so its open asks about the folders in it, and those a link there leads to, that are not trusted yet and names them (`WorkspaceTrust.untrustedWith`, its own `.vscode` directory aside), and about the configuration files directly in it (`ProjectsConfigFiles`: the ESLint, Prettier, Tailwind CSS, PostCSS and Python files the bundled extensions load, a `package.json` that configures ESLint or Prettier, a `package.yaml`, Yarn's `.pnp` files, a stylesheet that Tailwind works from, a `.git` that is a file, and its own `.vscode` settings, tasks and launch files; `.editorconfig` and `extensions.json` run no code), as one item whose key holds their names and a digest of their content, so that an edit asks again and the answer for the older content is replaced; the directory itself is still never stored. The linter, the formatter, PostCSS and pytest look for their configuration in every folder above a file, and find their packages there, so the folders above the one that opens are looked at too (`WorkspaceTrust.untrustedAbove`): the question names each such file and each `node_modules` folder by its path, unless a folder that is trusted holds it, and a yes to a file is kept under `vscodroid:file:<digest>:<path>`, for that file as it is and for nothing beside it. Another app can put such a file above a folder that is open already, so they are looked at again each time the window gets the focus, and what arrived reloads the editor, whose load asks. A file opened without its folder (Open File, the `vscodroid` command, an extension) brings the same with it, and while no folder is open the repository and the Python project it lies in as well, so patch 0064 asks the app before an editor opens it (`fileOpensWithoutQuestion`, then `askAboutFile` for the dialog, **Trust and open** or **Open without extensions**). After a no a text file opens and saves, but its text model is made so that `shouldSynchronizeModel` keeps it from the extension host on every way in, until the file is closed; a notebook needs an extension to be read, so it does not open, and its **Try Again** asks again. A folder with a link to the projects directory directly in it, such as the home directory with its `~/projects`, and a folder that holds the projects directory, ask about the same folders (named under the link, or under the way down to the directory), a workspace that lists the projects directory asks about them as its members, and patch 0056 asks by the same rule (`WorkspaceTrust.opensWithoutQuestion`, which the gate's answer for a folder matches). Every folder that is opened, and each member of a workspace, is also walked for links that lead out of it (`walkForLinks`): real directories only, never through a link, without entering the directories in `SafSyncEngine.SKIP_DIRECTORIES`, within `WalkLimits` (10,000 entries in a folder, 32 levels, and 30,000 entries for all the folders one opened folder brings with it, which only the projects directory, a folder that holds it or a folder with a link to either comes near; counts and not a time, so that the gate, the watcher and the bridge get the same answer from the same disk, and a workspace's member and each folder the bridge is asked about have an allowance of their own). A link to a directory, or one named like a configuration file, whose target lies outside the folder and is not trusted is named in the question by its path in the folder and the place it leads to, and a yes is kept under `vscodroid:exact:<target>`, which matches that place alone and passes nothing to what is under it; a link to the projects directory, or to a folder that holds it, deeper in a folder opens what opens with that directory, which is asked about as its folders and files whether the place the link leads to is trusted or not. What the walk cannot finish (a limit, a directory it cannot list) is named as a folder whose links could not be checked, and a yes is kept under `vscodroid:unchecked:<folder>`, which ends the question about that folder. One question names at most 20 things (folders, files, links and unchecked folders) and a yes trusts only those; the load it permits asks about the rest. An update trusts once what the earlier release had in use (the folders directly under the projects directory, every device folder copy and the folder open last, and the folders that the workspace files among them list; a link among the first two is left out, because what it leads to may be a whole storage volume). **VSCodroid: Manage Trusted Folders** lists each folder trusted so far that no other trusted folder covers and forgets the ones picked (`WorkspaceTrust.forget`, the person's own pick in a native dialog the relay can only open), which are asked about again the next time they open; clearing the app's data forgets every one. A folder that is open stays open until its next load, which asks. **Limits.** A trusted folder still runs its own configuration, which is what a yes means. Trust is per path. Not asked about: the projects directory's own `.vscode` directory as a folder (its settings, tasks and launch files are asked about as configuration files). An answer about a file holds until it is closed, and what it keeps from the extensions is that document, not the file on disk, which an extension can still read by itself. The walk for links is bounded (about 60 to 160 ms for 10,000 entries on a laptop, depending on its load; a phone was not measured), runs off the main thread, and the page waits for it where it answers `workspaceFoldersTrusted`, one folder at a time; the watch is not recursive, so a link added inside a folder while the editor shows it, and an accepted configuration file edited in place, are asked about at the next load; what a link leads to is trusted as that place, by its path and not by its content; and what lies beyond the limits of a folder accepted as unchecked is never checked. A folder that arrives in the projects directory while the editor shows that directory, opened itself, through the home directory's link, through a folder that holds it or in a workspace, reloads the editor once arrivals have settled for 300 ms, and that load asks (`MainActivity.watchProjectsDirectory`, `WorkspaceGate.asksAbout`): a repository cloned in the terminal, a folder made in the Explorer, a configuration file, a link or a folder moved there, and a file that arrives in the directory's own `.vscode`, which is watched as a directory of its own. Until the reload, that window's extensions can read the folder and act on what it holds, and after it the server keeps that window's extension host through its five-minute reconnection grace, as after every reload, so an extension there that watches the directory can still act on the folder; the bundled Tailwind server in it did not run the new folder's configuration (measured on an API 29 emulator). The editor refuses that reload while it holds work it cannot yet recover (an edit not backed up yet, a save in flight), so the reload waits while a key was pressed in an editor within the last 2 s (`MainActivity.editorTypedWithin`, noted by the leave curtain's script) and the page is checked again every 2.5 s, 24 times: it goes through within about 4.5 s of the last key. A refusal that comes all the same keeps the page with no dialog (`VSCodroidWebChromeClient.onJsBeforeUnload`, `reloadWaits`). The last check reloads whatever the typing and leaves a refusal to the person in the platform's leave-page dialog, and a page kept there asks at its next load. The answer rests on a folder name read by a person, not on an inspection of its files |

---

## 3. Security Controls

### 3.1 Network Security

`EditorGateway` keeps the loopback endpoint bound for the app process lifetime, including while the service stops or restarts the editor. The one exception is a port taken only because the usual one was busy at start: a Stop from the notification gives it up, so the next start can bind the usual port again; the usual port itself is never given up. Node listens on a separate filesystem socket for each run under app-private storage. The gateway relays HTTP and WebSocket bytes unchanged, including the `Host` header. Backend replacement closes the old run's connections without releasing the public port; with no backend selected, new connections receive HTTP 503. Another app therefore cannot occupy the workbench origin during an editor restart while this app process is alive. Any app on the device can connect to the port, and the gateway relays at most 32 connections at a time, so it does not let another app hold them: with every one in use, a new client takes the place of the oldest connection that another process opened. A connection the app's own process opened, which the page's are because the WebView's network stack runs in that process, is never closed for a new client, and only when all 32 are the app's own is a new client refused with HTTP 503. A connection that has sent nothing 10 seconds after it was admitted is closed, and so is one with no traffic for two minutes. The relay preserves the server's connection-token checks.

| Control                     | Implementation                                                               |
| --------------------------- | ---------------------------------------------------------------------------- |
| Local editor transport      | The app's gateway binds to `127.0.0.1` exclusively; Node's editor listener uses an app-private filesystem socket |
| Connection token            | Required on every route except `/version`, `/delay-shutdown`, `/callback` and `/vscodroid-server-proof/<nonce>`. The run-proof endpoint signs a fresh challenge with the private per-run key before the app marks a spawned listener ready or adopts an existing one. The connection token is generated by the server on first start, kept in app-private storage, owner-readable only. Replaced by the app before every server start that is not an adoption. The app attaches it, and forwards webview asset requests to the port at all, only while its own server reports ready. Readiness is also withdrawn for the seconds it takes to adopt back a server that outlived its bootstrap, while the page stays connected to that server, so a webview asset requested while the server is not ready waits for it on the request's own thread, for up to four seconds (twice the backoff before the first restart) and no more than two requests at a time, and is then forwarded with the token, or refused with nothing sent to the port. The limit is there because each waiting request holds a worker of the WebView thread pool that serves every request the page makes. A webview refused this way stays blank. Hiding it and showing it again afterwards, for example by switching to another tab and back, loads it afresh; a webview that keeps its content while hidden has to be closed and opened again instead. The page is not reloaded to repair it, because reloading the workbench would cost the open editor that adoption exists to keep. `/callback` is open because it arrives in the system browser, which holds neither the cookie nor the token; what proves such a callback is the per-request secret the workbench mints into the callback URL. That secret goes out to the provider inside the redirect the extension registers and comes back in the query the browser is redirected to, so it proves the callback came back from the sign-in this app launched rather than from an app on the device that guessed the request id. The provider sees it, as it sees the whole redirect, and it is the party the user is signing in to; nothing else is served it, which is what the page behind `/callback` used to do |
| HTTPS for external requests | Open VSX, GitHub, the GitHub Copilot endpoints the optional chat toolchain uses when installed, and the schema and package-registry endpoints the built-in language extensions query (`json.schemastore.org`, the other schema hosts in `json.schemaDownload.trustedDomains`, and `registry.npmjs.org`): all HTTPS |
| No telemetry                | `branding/product.json` sets `enableTelemetry: false` and `telemetryOptIn: false` into the Code - OSS build, `server.js` sets both again at every start, and the default settings pin `telemetry.telemetryLevel: "off"`. The packaged `product.json` carries no telemetry endpoint |
| Optional chat extension telemetry | Not the same claim as the row above, and worth stating separately. When the optional `toolchain_copilot` pack is installed, `usr/libexec/copilot/dist/extension.js` (linked at `extensions/copilot/dist/extension.js`) carries its own senders (`copilot-telemetry.githubusercontent.com`, two Application Insights hosts). They are gated on the editor's own switch, which this build pins off: the extension reads `vscode.env.isTelemetryEnabled` and the `TelemetryLogger` the editor derives from `telemetry.telemetryLevel`. That gate is a setting, not a removal: what the extension sends is decided by the editor's telemetry level at the time, and the row above is what pins it |
| No auto-update phone home   | No update URL in `product.json` and `update.mode: "none"` in the default settings. New versions arrive from the Play Store or a GitHub Release APK |

### 3.2 Application Security

| Control                              | Implementation                                                                                                                                                                                                                     |
| ------------------------------------ | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Android App Sandbox                  | Standard Android process isolation                                                                                                                                                                                                 |
| App-private storage                  | Settings, secrets, server files, runtimes and new installs' projects remain in app-private internal storage. Existing shared-storage projects are retained at their previous location, see 5.2 |
| WebView process isolation            | WebView renderer runs in separate process                                                                                                                                                                                          |
| AndroidBridge access control         | Every bridge method requires the per-session token and refuses without it; a reflection test fails the build if one is added that does not. There is no origin check -- `@JavascriptInterface` does not carry the caller's origin |
| Code signing                         | APK/AAB signed with release key                                                                                                                                                                                                    |
| No self-updating code (Play Store) | Core binaries bundled as .so in the APK; toolchains as on-demand asset packs via Play Store. The app downloads no executable code for itself on a Play install. User programs (compiled, or installed by pip or npm) run inside the sandbox through the system linker, and a program an extension brings with it is started by the musl loader the app ships or, when it is built for Android, by the system loader; the app's server binds loopback only and takes a token, so there is no remote path to that execution. The Google Antigravity extension's engine is the exception in kind: it listens on loopback with a token of its own that its page hands to any local client, so another app on the phone can use it. The app therefore holds back the extension's starts of what it keeps in `~/.gemini`, but the engine's version check, until the person turns on the machine setting `vscodroid.antigravity.runEngine`, which is off by default and is turned off again on a phone that restores it from a backup or a transfer (only what a start spells out is seen, so a program told what to run (including a `fork` given the loader as its `execPath`), a name a shell command builds, or a path that goes through a link and then back up with `..`, gets past it: no barrier against code in the extension host that sets out to run the engine); with it on, the engine's hub starts only with the arguments the extension builds (see the user guide). Sideload installs download toolchain ZIPs from GitHub Releases; `vscodroid pkg` is planned, not shipped |
| Foreground Service notification      | The server runs under a foreground service; notification visibility follows Android's notification permission and system UI rules |

### 3.3 Extension Security

| Control                        | Implementation                                                                                           |
| ------------------------------ | -------------------------------------------------------------------------------------------------------- |
| Extension Host isolation       | Runs as a worker_thread inside the server process, applied by `patches/0004-exthost-as-worker-thread.patch`, so it does not spend one of Android's 32 phantom process slots |
| Extension reach                | **No sandbox.** The extension host is Node, so an extension can `require('fs')` and reach whatever the app can. The `vscode.*` API is a convenience, not a boundary |
| AndroidBridge capability model | All bridge APIs require the valid per-session token; no origin component, and section 3.7 says who shares that origin |
| Extension provenance           | The server relies on HTTPS for VSIX downloads from Open VSX. `FirstRunSetup` sets `extensions.verifySignature` to `false` in the machine defaults because Code - OSS omits `@vscode/vsce-sign`. Without that setting, the server fails to install gallery VSIX packages with `SignatureVerificationInternal` (`downloadExtension` in `out/server-main.js`). Web extensions use individual files over HTTPS as described in section 2.1. There is no revocation feed. `server.js` sets `extensionsGallery.controlUrl` to the empty string, so `getExtensionsControlManifest` reports no malicious or deprecated extensions |
| Extension updates              | The workbench checks Open VSX at startup and every 12 hours on unmetered connections, then installs updates without publisher verification. The server downloads VSIX packages through the proxy in section 2.1. The WebView fetches web extension files directly. Users can disable `extensions.autoCheckUpdates` (default true) and `extensions.autoUpdate` (default `"on"`) in the editor. Both settings have application scope and cannot be changed through the app's machine settings file |
| File system scoping            | Extensions see workspace folder by default                                                               |
| Open VSX moderation            | Open VSX has namespace ownership and abuse reporting                                                     |
| User consent                   | User explicitly installs each extension (from Open VSX) and each optional toolchain pack (including `GitHub.copilot-chat` via `toolchain_copilot` on the Toolchains screen) |

### 3.4 Data Protection

| Data             | Protection                                                                                                  |
| ---------------- | ----------------------------------------------------------------------------------------------------------- |
| User source code | Two locations, see 5.2. Not backed up. Sent nowhere by the app itself; the optional AI toolchains (`toolchain_copilot`, `toolchain_codex`) are user-installed exceptions and section 5.1 names them |
| VS Code settings | App-private storage                                                                                         |
| Git credentials  | Git credential store in app-private home dir                                                                |
| SSH keys         | File permissions 600, app-private storage                                                                   |
| OAuth tokens     | Held by the workbench's `LocalStorageSecretStorageProvider`, which the app switches on with the `vscode-secret-key-path` cookie. They are sealed with AES-GCM into the WebView's localStorage under a 32-byte key kept in `no_backup` (`SecretStorageKey`), which the WebView client answers to a POST on the workbench origin (see 3.7). Neither is backed up. Any script running on the workbench origin, and any process in the app sandbox (extensions, terminals, build scripts, `/vscode-remote-resource` with the token), can obtain both the key and the sealed data, so the sandbox is still the boundary. |
| Clipboard data   | Transient, follows Android clipboard lifecycle                                                              |

### 3.5 Toolchain Delivery Security

There are two delivery paths, chosen at runtime, and they have different integrity stories.
`ToolchainManager` reads `getInstallSourceInfo().installingPackageName` (or
`getInstallerPackageName` on Android 10): an install that came from `com.android.vending` or the
legacy `com.google.android.feedback` installer uses Play Asset Delivery, and every other install
(sideload, debug build, `adb install`) downloads the same toolchains over HTTPS from this
project's GitHub Releases. Play Asset Delivery packs are signed with the same key as the base APK.
On the sideload path, `ToolchainHttpDownloader` pins the release tag, verifies the downloaded ZIP
against `toolchains.sha256`, and verifies a detached ECDSA P-256 (`SHA256withECDSA`) signature in
`toolchains.sha256.sig` over the exact wire bytes of `toolchains.sha256` via
`ToolchainManifestVerifier` whenever a release signing public key is embedded. Fail-closed
signature enforcement activates unconditionally once `TOOLCHAIN_MANIFEST_PUBLIC_KEY_SPKI_BASE64`
is populated and the matching `TOOLCHAIN_SIGNING_KEY_PEM` secret is stored in the `release`
environment that `release.yml` builds in (generated offline via
`scripts/sign-toolchain-manifest.sh --generate-key`); builds compiled without an embedded signing
public key fall back to HTTPS-pinned SHA-256 verification. That environment allows only `main` and
`v*` tags, so a workflow on any other branch cannot read the key.

A signature says which key signed the bytes, not which release they belong to, so a signed manifest
and ZIP set from an older release copied into a newer release's assets would verify. The first line
of `toolchains.sha256` therefore names the release (`# release v<tag>`). Once the signature
verifies, the app refuses a manifest that names no release, or names another than the one it
fetched it from: this build's own release, or the tag `releases/latest` named. Only an install that
could pin no release at all (neither answer was a redirect to a tag) has nothing to compare, and
there the line must still be present. Which release an install uses is decided only by an answer: a
404 for this build's own asset moves it to `releases/latest`, while a probe that times out, is reset
or answers with an error is a network failure and changes nothing. Apps up to 1.11.0 skip the line
as a comment and make no comparison, so they remain open to the replay.

| Control             | Implementation                                                                 |
| ------------------- | ------------------------------------------------------------------------------ |
| Play delivery       | Toolchains delivered as on-demand asset packs: Ruby, Java 25, C/C++, Codex, and GitHub Copilot Chat, those five |
| Code signing        | Asset packs signed with same key as base APK (Play Store enforced)             |
| HTTPS delivery      | For non-Play installs, each ZIP is checked against the sha256 the release publishes in `toolchains.sha256` beside it, before anything is extracted. Redirects stay on HTTPS and allowed GitHub release hosts, and a ZIP the manifest does not name is refused rather than installed unverified |
| Manifest signing    | `ToolchainManifestVerifier` verifies a detached ECDSA P-256 (`SHA256withECDSA`) signature in `toolchains.sha256.sig` over the exact raw bytes of `toolchains.sha256`, failing closed with `ToolchainFailure.DIGEST` on missing, truncated, oversized, or invalid signatures once `TOOLCHAIN_MANIFEST_PUBLIC_KEY_SPKI_BASE64` is provisioned. `release.yml` runs `scripts/sign-toolchain-manifest.sh`, which writes the manifest, signs it with `TOOLCHAIN_SIGNING_KEY_PEM`, holds the signature to the embedded key, and fails when the secret and the embedded key are not both set or both unset; the same script checks, with the tag being published, what the release job downloaded; unprovisioned builds without an embedded key fall back to HTTPS-pinned SHA-256 verification |
| Release identity    | The signed manifest's first line names its release, and `ToolchainHttpDownloader` refuses (`ToolchainFailure.WRONG_RELEASE`) a manifest that names none or another than the release it was fetched from, so a validly signed set from an older release cannot be replayed into a newer one |
| User-initiated only | Toolchains only downloaded when user selects them in Language Picker or on the Toolchains screen |
| App-private storage | Toolchains extracted to /data/data/com.vscodroid/, inaccessible to other apps  |
| Sideload integrity  | GitHub Releases APKs include SHA256 checksums for verification                 |

### 3.6 Backup Security

| Data                                   | Backup Behavior                                |
| -------------------------------------- | ---------------------------------------------- |
| Machine-scoped defaults (`home/.vscodroid/data/Machine`) | Included. It is the only path the allowlist names |
| Themes, keybindings and workbench state the user chose | **Excluded.** They live in the WebView's IndexedDB, which no rule includes, so they do not survive a restore |
| SSH keys (~/.ssh/)                     | Excluded from backup                           |
| Git credentials (~/.gitconfig)         | Excluded from backup                           |
| User workspace files                   | Excluded from backup (too large, user-managed) |
| Installed extensions                   | Excluded (re-downloadable)                     |
| Server logs                            | Excluded                                       |

### 3.7 Origins Inside the WebView

One WebView renders documents from three different origin shapes, and most of what follows is
enforced in `VSCodroidWebViewClient.shouldInterceptRequest` because nothing else is in a position
to: patch 0005 disables the service worker upstream uses to scope each webview to its own
`localResourceRoots`, so the interception is the only place a resource request is judged.

| Origin                                  | What it is                                                                 |
| --------------------------------------- | -------------------------------------------------------------------------- |
| `http://127.0.0.1:<port>`               | The workbench, the only document served by our own server                  |
| `https://<uuid>.vscode-cdn.net`         | Extension webview documents, answered locally by the interception           |
| `https://<scheme>+.vscode-resource.vscode-cdn.net` | Subresources of those documents, read off the filesystem         |

Native responses on the workbench origin require `EditorGateway` to own the client's expected port. Every request the app intercepts on that origin, the secret storage key and translated interface bundles included, is refused with HTTP 503 when that ownership check fails. This check depends on the retained listener, so an unavailable editor backend does not let a different process inherit that origin. The gateway itself answers HTTP 503 to every connection while no editor backend is selected, and to a new connection when all 32 it relays are the app's own (with every slot in use, a new client otherwise takes the place of the oldest connection that another process opened), and it closes a connection whose client has sent nothing 10 seconds after it was admitted, or that makes no progress for two minutes.

- **Two arms answer ahead of all of this, and both are on our own origin.** A request to
  `http://127.0.0.1:<port>/_nls/<commit>/<version>/<locale>/nls.messages.js` is answered out of
  the APK by `interfaceBundleResponse` and never reaches the rules below, which judge
  `*.vscode-cdn.net` and nothing else. It is deliberately unguarded: no `Origin`, `Referer`,
  `parentOrigin` or connection token is consulted, because what it serves is a table of
  translated interface strings that ships identically in every copy of the app and holds nothing
  about the device or its files. The locale is resolved against the bundle names actually present
  in `assets/nls` (`EditorLocale.resolveTag`), so no path in that segment can name another file,
  and a language this build does not carry is a 404 that leaves the interface in English. The
  port must be the one this client was constructed with, so no other loopback service is
  addressable through it, and the response carries no `Access-Control-Allow-Origin`, so only the
  workbench, which is same-origin with it, can read the body.
- **The secret storage key is the second arm.** `POST http://127.0.0.1:<port>/_vscodroid/secret-key`
  is answered by `secretKeyResponse` with the 32 bytes of `SecretStorageKey`,
  `Cache-Control: no-store`, no `Access-Control-Allow-Origin` and no connection token. Any other method gets 403, and
  so does a request whose `Origin` is not the workbench or whose `Sec-Fetch-Site` is not
  `same-origin` (`secretKeyRequest`). A request carrying neither header is answered, because
  refusing the workbench would lose its stored secrets. Measured on an API 33 emulator, WebView
  passes `Origin` to `shouldInterceptRequest` (a sandboxed frame's POST arrived as
  `origin=null` and was refused) and does not pass `Sec-Fetch-Site`. The missing
  `Access-Control-Allow-Origin` stops another origin reading the key either way, and the key opens
  nothing without the workbench origin's localStorage. Every other localhost request returns null here and is answered
  by our own server, which does require the token.
- **Only the workbench is loaded as the page on our own origin.** The server answers more than
  the workbench there: `/vscode-remote-resource` serves any file as its own type, a workspace's
  HTML included, and a page loaded from it shares the workbench's localStorage, the secret storage
  key and, if taken for the workbench, the bridge token. Measured on an emulator before this rule:
  one tap on a link in a Markdown preview replaced the editor with such a page, which decrypted the
  stored secrets and read the token. The `window.open` override, which is how the workbench opens a
  link, now navigates in place only to `/` with a query or fragment and quietly refuses any other
  path on the origin. It has to be refused there: `shouldOverrideUrlLoading` also refuses a
  main-frame load of any path but `/` on the workbench port, but by then the workbench has run
  `beforeunload` and stopped its extension host, which left the editor half dead. `isWorkbenchUrl`,
  which decides who is given the token, requires the same path. A frame is gated the same way, with
  one exception: the web extension host runs in a same-origin iframe under the static path (see the
  web extension host entry below), and that path, `/<quality>-<commit>/static/...`, is the only one a
  frame may load a document from on this origin. `WebResourceRequest.isForMainFrame` is false for
  every subresource of every frame, so a document is told by its `Accept` header (`Sec-Fetch-Mode`
  where it is delivered): `shouldInterceptRequest` answers 403 to a frame's document outside the
  static path, and `shouldOverrideUrlLoading` declines the navigation. Without it a script in a webview
  could navigate its frame to `/vscode-remote-resource?path=<workspace file>` and run that file at
  the workbench origin, and only the cookie's `SameSite=Lax` stood in the way. Extension webview
  documents are on `*.vscode-cdn.net` and keep that origin although the interception serves their
  bytes locally, so this rule never reaches them.
- **Resources are answered to the origin that asked, never with `*`.** The response carries
  `Access-Control-Allow-Origin: <the requesting origin>` and `Vary: Origin`. A request with no
  `Origin` gets no such header: those are the no-cors subresource loads (`<img>`, `<link>`,
  `<script src>`), whose bodies are opaque to the page whatever the response says.
- **Until the page has published its workspace, a webview reads the fixed roots and the folder the
  URL names, and nothing wider.** The fixed roots are the server tree and the extensions directory;
  the projects folder and the device-folder copies are not roots of their own. The workbench
  publishes its members through `publishWorkspaceRoots` (patch 0038) and that call can fail (its
  token can be late, and a failure is only logged), and a page has no published set from every
  main-frame navigation until the new document has made one. That has two costs. A workspace opened
  from a `.code-workspace` file reads only the directory of that file until its members are
  published, so a member folder elsewhere serves nothing to a webview until then. And in a folder
  switch the workbench makes by itself, the folder is derived at `onPageFinished`, so the early
  requests of the new document still see the previous folder, and the new one is refused, until the
  page finishes loading or publishes.
- **A no-cors request is judged by its `Referer`.** Opaque is not inert: a workspace `.js` goes out
  as `application/javascript`, so a page on another origin could name it in `<script src>` and run
  it in its own realm, and `<img onerror>` against a guessed path told that page which files exist.
  `Cross-Origin-Resource-Policy: same-site` is sent and is the right header, but **Android WebView
  does not apply that check to a response `shouldInterceptRequest` synthesises** (measured: the
  same WebView refuses an ordinary network response carrying `same-origin`, and served ours
  regardless). So a request carrying no `Origin` is served only when its `Referer` names the
  workbench or a `*.vscode-cdn.net` document. An absent `Referer` is refused, because a page
  suppresses its own with one `<meta name="referrer">` and measured still read the workspace
  without it. CORS-mode loads (module scripts, fonts) carry an `Origin` and are judged above.
- **The resource authority is not trusted to ask a different origin of ours.** `isOurOrigin`
  accepts the workbench and a webview document and excludes anything under
  `*.vscode-resource.vscode-cdn.net`. An `.html` file under a published root (a checked-out
  repository, routinely) can be loaded as a document from that authority, and this stops it
  reaching the workbench origin or a webview origin with a CORS-mode request.
  **Residual, and wider than it used to say here:** the gate sees only requests carrying an
  `Origin`. A same-origin `fetch` sends none, so a document at that authority asking for another
  file under another published root is judged by the `Referer` rule instead, which accepts the
  resource authority on purpose, because a stylesheet served from there is what asks for its own
  `url(...)` subresources. A navigation carries no origin either, so the same document can frame
  another path and read it back. Closing either needs a test for what the request is for, and the
  only candidate header has not been measured on this WebView.
- **A `*.vscode-cdn.net` request naming a foreign `parentOrigin` is refused.** The webview host page
  takes its parent's origin from its own query string, so a page that can compose a URL could
  otherwise host its script at an origin ending `.vscode-cdn.net`. Asset requests carry no
  `parentOrigin` and pass untouched.
- **Cross-port `127.0.0.1` requests are isolated from the workbench cookie jar.** Because RFC 6265
  cookies (including `vscode-tkn`, which workbench scripts read via `document.cookie`) are shared
  across ports on the same host, `VSCodroidWebViewClient.interceptCrossPortLoopback` intercepts
  every request to `127.0.0.1` on any port other than the active editor port, as well as
  non-canonical IPv4 and IPv6-mapped or IPv6-translated `127.0.0.1` aliases on any port. Safe
  subframe HTTP `GET` document navigations to canonical `127.0.0.1:<otherPort>` receive a `200 OK`
  redirect document pinned by `Content-Security-Policy: default-src 'none'; script-src 'sha256-...'; base-uri 'none'`
  with `Referrer-Policy: no-referrer`, whose static inline script calls `location.replace` onto
  `http://localhost:<otherPort>` while preserving any runtime `#fragment` without interpolating
  fragment bytes into HTML or JavaScript (with a `<noscript>` meta-refresh fallback when scripting
  is disabled).
  All other cross-port `127.0.0.1` requests, aliases, inactive editor ports, and service worker
  fetches fail closed with `403 Forbidden`, and `WebView` third-party cookies remain disabled.
- **The app writes the editor's `vscode-tkn` cookie itself, and only while it holds the port.** The
  server sets that cookie (`Max-Age=604800; SameSite=Lax`, host-only, path `/`) only on the one request
  that carries `tkn`, and every route but `/version`, `/delay-shutdown` and `/callback` needs it, so an
  editor left open for a week reloaded into "Forbidden." The app now writes the same cookie from the
  token it holds, at every load (a restart makes a new token) and on every return to the foreground,
  before any reload. `VSCodroidWebViewClient.connectionTokenCookie` writes nothing unless
  `EditorGateway` holds the port the page was loaded from, and nothing for a token the server would not
  have accepted from its token file (`[0-9A-Za-z_-]+`), which also keeps a rewritten token file from
  adding cookie attributes. The value is never logged. The cookie is shared across ports like any other,
  which is what the cross-port isolation above answers. Not covered: a page that stays on screen, with
  no navigation and no return from the background, for more than a week.
- **The web extension host is same-origin with the workbench.** `product.json` carries no
  `webEndpointUrlTemplate`, and without one the workbench starts that host in a same-origin iframe
  and says so in the console. Browser extensions themselves execute inside a Dedicated Web Worker
  (which has no `window` or DOM access and cannot directly read `window.__vscodroid.authToken` or
  call `AndroidBridge`), but because the worker shares the workbench origin it can open the
  `vscodroid-bridge` `BroadcastChannel`. The page-side relay automatically attaches
  `window.__vscodroid.authToken` when forwarding messages posted to that channel and broadcasts
  replies back to every listener sharing the channel, so the per-session token does not separate
  installed web extensions from one another. `MainActivity.injectBridgeRelay` carries the
  per-command reasoning for what that makes acceptable, and which commands were narrowed because of
  it.

---

## 4. Android Permissions

### 4.1 Required Permissions

| Permission                       | Reason                                          | When Requested |
| -------------------------------- | ----------------------------------------------- | -------------- |
| `INTERNET`                       | Open VSX, GitHub, toolchain downloads, built-in schema and package-registry lookups | Install time   |
| `FOREGROUND_SERVICE`             | Keep Node.js alive in background                | Install time   |
| `FOREGROUND_SERVICE_SPECIAL_USE` | Dev server foreground service type              | Install time   |
| `POST_NOTIFICATIONS`             | Foreground Service notification (API 33+)       | Runtime        |
| `MANAGE_EXTERNAL_STORAGE`        | All files access, so a folder on shared storage opens in place, by its path (`AllFilesAccess`). The app works without it, through SAF and a copy | Only when the person turns its switch on in the system settings; **VSCodroid: Allow All Files Access** explains it first and then shows that switch |
| `WRITE_EXTERNAL_STORAGE` (`maxSdkVersion` 29) | The same on Android 10, which has no All files access; with `requestLegacyExternalStorage` it opens shared storage by path there | Runtime, Android 10 only, from the same command |
| `com.termux.permission.RUN_COMMAND` | Termux's own permission for its `RunCommandService`, which the Run in Termux screen sends a command to (`TermuxSender`) | Runtime, from that screen, and only when Termux is installed |

Those seven are what **this app's own** `AndroidManifest.xml` declares. The last three are held
only once the person gives them, and what each then opens is wide, so it is written down here.
All files access lets the editor server, every terminal and every extension read and change any
file on shared storage, where other apps keep theirs; the app's own files, its tokens and keys
among them, are not on shared storage and are no more reachable than before. A folder opened in
place is asked about by the same trust question as any other folder, once, as a device folder
opened as a copy is: the answer is for the folder, and another app that can write to shared
storage can change what a later open of it runs. Termux's permission lets
this app hand Termux a command, which Termux runs with its own files and permissions. The command
is typed and confirmed by the person on a native screen that takes nothing from the page
(`TermuxCommandWiringTest`), so a page can open that screen and cannot decide what runs; Termux
also refuses until the person has set `allow-external-apps` inside it. The screen is not a barrier
against code that already runs here: Android checks the permission against the app's uid, which
extensions, terminals and the programs they start share, so once both are given any of them can
send Termux an intent of its own (`am startservice` from a terminal is enough) with nothing
confirmed. The guide tells the person to set `allow-external-apps` back while it is not in use.
The **installed** app holds
more, because the manifest merger adds permissions from libraries, and a Play Store listing shows
the merged set rather than ours:

| Merged in                                        | By                                                                         |
| ------------------------------------------------ | -------------------------------------------------------------------------- |
| `FOREGROUND_SERVICE_DATA_SYNC`                    | `com.google.android.play:asset-delivery`, which backs toolchain downloads   |
| `<applicationId>.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` | AndroidX, for its own runtime-registered receivers                 |

Neither table is the authority. `android/app/build/outputs/logs/manifest-merger-release-report.txt`
is, and reading it is the step that catches a library adding a permission nobody asked for.

### 4.2 Permissions this app does not hold

Nothing below is declared. `WAKE_LOCK` was listed in this document as though it were held, until
2026-08-20; the rest have never been in scope.

| Permission                                              | Why not                                                                                                                                                                                                                                                          |
| ------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `WAKE_LOCK`                                             | A consequence worth knowing: a foreground service raises process priority but does not keep the CPU awake, so a long build or test run in the terminal can stall when the screen goes off. Holding a wake lock is a product decision nobody has made yet           |
| `READ_EXTERNAL_STORAGE`                                 | Not declared by name. On Android 10 the write permission above carries reading with it, and later releases use All files access or SAF                                                                                                                                                                    |
| `REQUEST_INSTALL_PACKAGES`                              | Not needed. The app installs no APKs; toolchains land in `filesDir` as plain files                                                                                                                                                                                |
| `CAMERA`, `MICROPHONE`, `LOCATION`, `CONTACTS`, `PHONE` | Not needed by a code editor                                                                                                                                                                                                                                      |

---

## 5. Sensitive Data Handling

### 5.1 Data Classification

| Classification  | Examples                              | Handling                                                              |
| --------------- | ------------------------------------- | --------------------------------------------------------------------- |
| **User Code**   | Source files in workspace             | App-scoped storage, see 5.2. The app uploads none of it. If the user installs the optional GitHub Copilot Chat pack and signs in to GitHub, using it sends the prompt and the source it attaches as context to GitHub (and similarly the optional Codex toolchain sends prompts to OpenAI). Nothing else in this build sends a workspace file anywhere, and a git push is the user's own instruction |
| **Credentials** | Git passwords, SSH keys, OAuth tokens | App-private internal storage. Not included in backups.                |
| **Settings**    | VS Code settings, preferences         | App-private internal storage. No sync store is configured in `product.json`, so Settings Sync has nowhere to send them. |
| **Cache**       | WebView cache, extension cache        | Clearable. The app drops the WebView's cache on the first launch after each update; beyond that only Android's own Clear cache or Clear storage reach it, not `VSCodroid: Clear Caches`. No sensitive data. |
| **Telemetry**   | None from VSCodroid or the editor build | Nothing is collected or transmitted by this app. When the optional Copilot Chat pack is installed, it carries senders of its own, gated on the editor's telemetry level; see 3.1 |

### 5.2 Data at Rest

Two locations, and the difference matters to a user rather than only to a reader of this document.

| Tree                                                                | Where                                                                        |
| ------------------------------------------------------------------- | ---------------------------------------------------------------------------- |
| Settings, secrets, the server tree, bundled runtimes, installed toolchains, and the mirrors of folders opened through SAF | App-private internal storage, `/data/data/com.vscodroid/`. No other app can read it |
| The default workspace, `projects/`                                  | Internal storage, `filesDir/projects`, on a new install. An install that already has `getExternalFilesDir(null)/projects` keeps it (`Environment.getProjectsDir`): shared storage cannot hold a symbolic link, which is what broke `npm install` there, but moving an existing install's files behind the user's back is not a fix |

Android 11 closed `Android/data` to other apps and to the system Files app, so from that release an
install still on the shared-storage location is not sharing in the pre-Android-11 sense. Android 10, the
oldest release supported, did not close it: any app holding the storage permission can create and write
that directory. No install on Android 10 can have a workspace there, since the app did not install on it
while that was the default, so on Android 10 the location is never used, whatever is found in it
(`Environment.projectsDirFor`). What
survives there from Android 11 is MTP over USB and a few OEM file managers, which is enough that such a user can lose
the projects tree from outside the app, and enough that "app-private" is the wrong word for that
location. Clear Data wipes both.

- Both trees are protected by Android's Linux-based file permissions
- Encrypted at rest by Android full-disk encryption (enabled by default on modern devices)

### 5.3 Data in Transit

| Flow                              | Protocol         | Notes                                             |
| --------------------------------- | ---------------- | ------------------------------------------------- |
| WebView ↔ EditorGateway           | HTTP and WebSocket (127.0.0.1) | App-owned endpoint; connection token and origin checks still apply |
| EditorGateway ↔ Server           | HTTP and WebSocket over a private filesystem socket | Raw bytes, with the original HTTP Host header preserved |
| App ↔ Open VSX                    | HTTPS            | TLS 1.2+                                          |
| App ↔ GitHub                      | HTTPS or SSH     | TLS 1.2+ or SSH                                   |
| Extension host ↔ GitHub Copilot   | HTTPS            | Prompts and attached source, only when `toolchain_copilot` is installed and after a GitHub sign-in |
| App ↔ Play Store (Asset Delivery) | HTTPS            | Managed by Play Store                             |
| Antigravity panel ↔ relay in the server | HTTP and WebSocket (127.0.0.1, the port the extension chose) | Only while `vscodroid.antigravity.runEngine` is on; accepts `127.0.0.1` and `localhost` on its own port, maps exact relay `Origin` and `Referer` headers to the engine port while leaving foreign origins untouched, and checks no token, so any app on the phone can connect; 32 connections at most |
| Relay ↔ Antigravity engine        | HTTP and WebSocket (127.0.0.1, a port of the engine's own) | The engine's port answers any app on the phone too, and its page hands out the key its calls need |
| Antigravity engine ↔ its services | HTTPS            | What its extension's own privacy policy covers     |
| Built-in language features ↔ Schema and package registries | HTTPS | `json.schemastore.org`, the other schema hosts in `json.schemaDownload.trustedDomains`, and `registry.npmjs.org` when editing JSON, `package.json`, or JS/TS files; see `docs/PRIVACY_POLICY.md` |

---

## 6. Incident Response

### 6.1 Vulnerability Disclosure

- Reporting channels, response times and disclosure policy: [`SECURITY.md`](../SECURITY.md) holds the single copy, so a reporter who reads both documents is not given two answers

### 6.2 Malicious Extension Response

If a malicious extension is reported:

1. Verify the report
2. Report to Open VSX for removal
3. Add to local blocklist in next app update (if needed)
4. Notify affected users via in-app message (if possible)

---

## 7. Security Testing Checklist

| Test                                   | Method                                                             | Frequency     |
| -------------------------------------- | ------------------------------------------------------------------ | ------------- |
| Local editor transport ownership       | Loopback port scan, private socket checks, and Stop/restart tests that retain the public listener | Every release |
| No telemetry network requests          | Network traffic capture (Charles/mitmproxy)                        | Every release |
| Extension Host isolation               | Install test extension that attempts privilege escalation          | Every release |
| WebView CSP headers                    | Chrome DevTools Network tab                                        | Every release |
| APK signature verification             | `apksigner verify`                                                 | Every release |
| Dependency vulnerability scan          | `npm audit`, `safety check` (Python)                               | Weekly        |
| Binary provenance                      | Checked where a binary enters the tree, not where it ships, and by three different anchors. Termux and Alpine packages resolve through their own signature chains (`scripts/verify-termux-index.sh`). The Node tarball, its headers and the fetched VSIXes are pinned to a sha256 written in the fetching script, as are the `node-pty`, `@parcel/watcher`, `@vscode/sqlite3` and `zeromq` sources `scripts/build-native-addons.sh` compiles, each with `node-addon-api` pinned to an exact version and a sha256, fetched with `npm pack` like the addons. The libzmq that `zeromq` links is a GitHub source archive at a fixed revision, pinned by sha256 in the same script. The Code - OSS server tarball is checked against the digest its GitHub Release carries, which `fetch-vscode-oss.sh` refuses to proceed without; that anchors it to the release rather than to this repository. The Gradle distribution is pinned by the `distributionSha256Sum` in `gradle-wrapper.properties`, which the wrapper checks before unpacking, and `lint.yml` refuses a tree whose wrapper carries none. The wheels pip is pointed at are not in the APK but are served from this project's own release: `wheelhouse.json` pins each one by sha256: Termux User Repository wheels, Termux's `python-psutil`, `python-cryptography` and `python-bcrypt` packages, which `scripts/build-wheelhouse.py` checks against Termux's signed index before repacking them, and the pure-C wheels built here: cffi (`scripts/build-cffi-wheel.py`) plus argon2-cffi-bindings and regex (`scripts/build-native-wheel.py`), each compiled from a PyPI source distribution and Termux header package(s) pinned by sha256 (`built-from` in `wheelhouse.json`). The script runs every shared object through `verify-android-elf.py`, and the find-links page carries each digest, which pip enforces | Every download |
| Bundled ELF integrity                  | `scripts/verify-android-elf.py` checks 16 KB page alignment and refuses any `DT_NEEDED` that Bionic does not provide and this app does not bundle. Each download script runs it on what it fetches; at packaging the Gradle sweep covers every binary in `jniLibs/arm64-v8a` and prints how many it checked, and the ~53 libraries under `assets/usr/lib` are read only as resolution sources there, having been checked when they were written. Most are downloaded. Two scripts build the rest and run the same check on each file they write: `scripts/build-glibc-shim.sh` writes `libglibc-shim.so` and ten stubs named after glibc's libraries (`libc.so.6` among them), and `scripts/build-termux-exec.sh` writes the exec interceptor `libtermux-exec.so` | Download or build, and packaging for `jniLibs` |
| Storage permission scope               | Attempt to read/write outside app directory                        | Every release |
| AndroidBridge token enforcement        | Call bridge methods with a wrong or absent token, verify rejected  | Every release |
| Backup exclusion verification          | Validate backup payload excludes `~/.ssh`, `.gitconfig`, workspace | Every release |
