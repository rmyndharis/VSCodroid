# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Changed

- A file opened without its folder now asks before extensions run what lies around it; **Open without extensions** opens it as plain text, and a notebook stays closed.
- The question before a folder opens also names ESLint, Prettier, PostCSS and pytest files and `node_modules` folders in the folders above it, so a folder trusted earlier may ask once more.
- The app starts sooner, because the check of its installed files at each launch no longer reads the whole file list.
- The warning about an outdated Android System WebView also says that on much older versions the editor does not load at all.

### Fixed

- Moving, deleting and renaming folders in quick succession in a device folder no longer removes the moved files at the next open or leaves a folder behind under its old name.
- Folders that swap names or replace each other through a temporary name in a device folder end up the same on the device, also while one of them is still being made or copied there.
- A folder renamed to a name that another had just left no longer gets that one's files on the device.
- Moving a folder into a directory that already holds its old name, under a new one, no longer leaves a second copy on the device.
- A folder that was just moved or replaced in a device folder is still watched, so later saves in it reach the device.
- A folder moved into one that was just made again and then deleted no longer comes back at the next open.
- An empty folder made at a name another folder had just left is no longer removed at the next open when the app's process ended before it was sent.
- The app's process ending while a folder was being moved under another name no longer leaves a second copy of it on the device.
- Closing a device folder before a folder moved in it has reached the device now says so, and the next open still sends it.
- A folder deleted in the Explorer after it was moved while a file was still being saved into it is deleted on the device too.
- A new folder deleted right after another was moved into it no longer comes back at the next open when the app's process ended before the deletion was sent.
- A name used for a file and then for a folder, or the other way round, no longer leaves the old one or an empty file on the device.
- Folder moves and removals that had not reached the device yet are still sent after the phone restarts.
- A folder renamed or a file deleted while its device folder is being opened is now renamed or deleted on the device too.
- An edit that leaves a file's size and time unchanged is sent to the device at the next open.
- A save made just as opening a device folder brings in a newer copy of the file is kept also when it replaces the whole file, and so is a file made at the name of a new one.
- What a program writes into a file it has open is kept when the device's newer copy takes the place of the file, or when another app has deleted it.
- Downloading a file over 32 MB did nothing; it now saves through Android's save dialog.
- A large download keeps going when you leave the app.
- **Download** is no longer offered on folders, where it did nothing.
- **Save As** on a settings file, or on a file opened with **Show Local**, now saves among the app's files instead of doing nothing.
- The save dialog no longer offers **Show Local**, which did nothing there.
- **Install Plugin from Source** now installs from a folder among the app's files instead of refusing it.
- A file opened with **Show Local** now opens again after the app restarts.
- A download that fails while it is saved over an existing file now puts that file's previous contents back; when it cannot, or the app stopped first, they are kept in `~/recovered-downloads` and a notice says so.
- A save cut short while its file was still empty keeps the device's text in a copy beside it.
- A folder or file already gone from the device is no longer reported as refused or kept.
- A file moved out of a device folder and brought back unchanged is no longer removed at the next open.
- A save that a network or cloud folder accepted but did not upload is sent again instead of being overwritten by the old version.
- A device folder that cannot take a save no longer gains a `.device-` copy at every open.
- A held-back save that cannot be sent no longer keeps the app busy or holds up the other saves.
- A new file that had to wait for another folder's write is sent afterwards, not only at its next save.
- A new file that a full device could not take can be deleted.
- A file renamed or deleted while it was being copied to a device folder no longer leaves an empty file there.
- A file deleted while its device folder briefly did not answer is now deleted there too.
- Removing the local copy of a device folder no longer promises that every file is on the device.
- A tap in a rename box, the search box or Quick Open puts the caret there while the text is selected, instead of making the keyboard drop and come back.
- The menu of a text box stays open while the keyboard is up, and its Cut, Copy and Paste work in a rename box.
- A `.txt` or `.html` file dragged in from another app, such as Files in split screen, is copied into the folder or opened in the editor it is dropped on, as other files already were.
- The page of an extension fits a phone: in portrait its name and buttons are no longer cut off, and in landscape its text gets more than half of the page.
- Loose files in `~/projects/` that can run code (a `package.json` or a stylesheet among them) are asked about.
- A `.code-workspace` file can no longer hide a folder from the question before it opens.
- An editor, a device folder or a list of extensions damaged by a sudden power loss is repaired the next time the app opens.
- A setup cut short by a power loss also checks the bundled Python, ESLint, Prettier and Tailwind CSS extensions.
- A folder, workspace or empty window chosen while the server restarts now opens instead of the one that was open before.
- Opening another folder, stopping the server or closing the app from the recent apps no longer drops an edit, mostly in a notebook, that had no backup yet.
- A server that hangs soon after every start is given up after five restarts instead of being restarted without end.
- An editor server kept from an earlier run that stops answering is replaced without a second wait.
- An app update keeps a linked `~/.ssh` or extensions folder instead of putting an empty folder in its place.
- On devices with 4 GB of RAM or less, the TypeScript memory limit set in Settings is used instead of the app's own.
- On devices with more than 4 GB and less than 9 GB of RAM, the TypeScript server is limited to a third of the RAM instead of 3 GB, so a very large project no longer makes Android close the editor.
- When extensions run out of memory and are restarted, the language servers they had started end with them instead of staying in memory beside the new ones.
- Leaving the first-run download screen no longer makes Google Play refuse the toolchains still to come.
- A toolchain download Google Play holds for Wi-Fi now asks whether to use mobile data.
- A toolchain download Google Play has dropped ends as failed instead of waiting without end.
- Cancelling a toolchain download from Google Play offers Install again, and what Play still delivers is not installed.
- A toolchain removal that was cut short is finished the next time the app starts.
- An update that leaves GitHub Copilot Chat off now says so and where to install it.
- Settings no longer say that updates, release notes or experiments come from a Microsoft online service; extension updates name Open VSX.

## [1.14.2] - 2026-12-20

### Added

- Added directional `← ↑ ↓ →` indicators around the Extra Key Row trackpad crosshair and a **VSCodroid: Arrow Key Layout** command to switch between the trackpad and a dedicated four-button arrow page with hold-to-repeat support.
- Added `vscodroid.runFile.cFlags` and `vscodroid.runFile.cppFlags` settings to pass shell-quoted compiler flags to `cc` and `c++` from **VSCodroid: Run File**.
- Added a **Mobile quick tips** step to the Get Started walkthrough with quick buttons for All Files Access, Local Preview Globe, Arrow Key Layout, Toggle Extra Key Row, UI Scale, and Full Screen.
- Added a `^Z` (Undo) shortcut button to the Extra Key Row quick actions page alongside `^S` (Save).
- Added prebuilt Android Python 3.14 wheels for `bcrypt` 5.1.0, `argon2-cffi-bindings` 26.2.0 (enabling `argon2-cffi`), `watchfiles` 1.3.0, `tiktoken` 0.14.0, and `regex` 2026.12.19 to the mirrored wheelhouse (`wheels-3.14-4`).

### Changed

- GitHub Release downloads are now named `VSCodroid-v<version>-arm64.apk`, `VSCodroid-v<version>.aab`, and `VSCodroid-v<version>-symbols.zip` instead of generic `app-release.*` filenames.

### Fixed

- Copying from the Integrated Terminal now falls back to Android's system clipboard when WebView rejects `navigator.clipboard.writeText()`.
- Repacking the Extra Key Row on layout or configuration changes now keeps the page indicator dots and TalkBack page label synchronized with the active page.
- Play Asset Delivery toolchain installs (such as C/C++) no longer lose their Installed status and revert to Install after the duplicate asset pack cache is removed.

## [1.14.1] - 2026-12-19

### Changed

- The app opts out of the system WebView's usage metrics.

### Fixed

- A first-time setup resumed after an interruption now checks each file it kept against its checksum.
- An older version of a bundled extension installed from a VSIX file is kept across app updates.
- Setup no longer stops on a linked folder among the app's own files; the link is replaced by a folder and what it pointed at is left alone.
- An app update that rewrites few files needs far less free space to start.
- A custom npm or npx function in .bashrc is no longer overridden by the app's own.
- A device folder whose provider reports no modification times now says when a file differs from the copy on the device.
- A save to a device folder with no room left is held back instead of emptying the file on the device.
- Restarting the server from the Toolchains screen keeps the editor's unsaved changes when the usual port was busy at start.
- The editor no longer opens on a bare "Forbidden" page when its access token could not be written; the start fails and says why.
- An extension that starts a program by name or by a relative path now reaches programs kept in the app's storage.
- Switching off `vscodroid.antigravity.runEngine` now also holds back engine launches started through a relative path, `PATH`, or a symlinked working directory.
- Non-root and non-GET main-frame requests on the editor origin are refused before reaching the local server, and stale path-scoped session cookies are cleared before assets load.
- Live server recovery and retry flows now preserve the workbench's unsaved-change prompt instead of replacing the page silently.
- Reopening a device folder on a storage provider with coarse modification timestamps no longer rewrites unchanged files already delivered by the app.
- Setup on devices with 4 GB of RAM or less now caps the TypeScript server heap at 256 to 512 MB unless configured by the user.
- Resuming after an interrupted launch repair now finishes setup cleanly before opening the editor or Toolchains screen.
- Workspace trust now flags symlinked or dangling `.vscode` configuration files pointing outside trusted folders and refreshes its prompt when workspace entries change.
- Device-folder sync now caps receipt journal growth, survives malformed UTF-8 record rows, and preserves ancestor renames across watcher rescans.

## [1.14.0] - 2026-12-16

### Added

- Added a status bar globe button (**VSCodroid: Open Local Server in Browser**) to open active local dev servers or the last opened URL directly in the device browser, and made **VSCodroid: Open in Browser** remember the last opened URL.

### Changed

- Upgraded Code - OSS from 1.141.2 to 1.150.0, refreshing translations across all 13 bundled locales and updating `node-pty` to 1.2.0-beta.19.
- GitHub Copilot Chat now installs on demand from the Toolchains screen instead of shipping in the base APK, reducing the core download by about 80 MB and core extracted storage by about 260 MB; upgrading removes the previous bundled copy before setup checks free space.
- Updated the on-demand GitHub Copilot Chat pack to 0.78.0 (MIT-only bundle, ~9 MB download and ~44 MB installed after upstream removed the bundled Copilot CLI).
- App upgrades now remove dropped server `node_modules` scopes and packages ahead of the storage check.
- App updates and reinstalls now verify existing extracted files against a build-generated SHA-256 manifest and skip unchanged files instead of rewriting the full tree.
- Python's mirrored wheelhouse now uses an OpenSSL 4 page (`3.14-openssl4`) carrying `cryptography` 51.0.1 while keeping the legacy `3.14` page intact for older installs.

### Fixed

- Web extensions can now install from Open VSX without a local HTTP 403 error.
- Moving a device folder preserves Git history and interrupted uploads when a rescan or a busy watcher delays the move.
- Reopening a device folder after an interrupted rename keeps a new empty folder at the old name on filesystems with folder tags.
- Closing a device folder with a full watcher queue now sends pending folder removals.
- Replacing a folder that holds unread content with a file right before the app stops now keeps the file beside it on the first reopen.
- `SECURITY.md` names the permissions 1.13.0 added and says what All files access and Run in Termux open, and a check holds its list to the manifest that ships.

## [1.13.0] - 2026-12-08

### Added

- A triple tap selects the line, and a selection made by touch has a handle at each end to drag it longer or shorter, scrolling at the edge of the editor.
- **VSCodroid: Run a Command in Termux** opens a screen where a command for the Termux app is typed, confirmed and sent, and shows its output and exit status. It needs Termux's own permission and its `allow-external-apps` setting.
- With Android's All files access, which **VSCodroid: Allow All Files Access** explains and only you can switch on, **Open Folder from Device** offers to open a device folder in place, by its path, instead of as a copy. The app works as before without it.

### Fixed

- A folder that an open could not make on the device and made later no longer sends back files the device had deleted.
- A folder renamed and then deleted in the Explorer is deleted on the device too.
- A file or folder deleted in a folder that was renamed right after is deleted on the device, also when the app stopped just after the device had renamed the folder.
- A folder whose rename the watcher saw in part or late is renamed on the device with its history, such as `.git`, instead of being made again.
- A folder made at a renamed folder's old name (`mv repo repo.bak; mkdir repo`) stays apart from the renamed one on the device.
- Nested folder renames and swapped names that the watcher missed reach the device in an order it can carry out.
- Renames and deletes made faster than the app could follow them, such as a script moving folders several times at once, reach the device folder.
- A folder the device kept after a delete is no longer moved along when a new folder made at its name is renamed; only the new folder's files move.
- A folder deleted or renamed right after folders in it moved out, however deep (`mv p/a/b r; mv p/a q; rm -r p`), is deleted or renamed on the device, and the moved folders keep their history.
- Folders moved out of a folder that is then deleted or renamed keep their history on the device also when the app stopped, or watcher events were lost, before the device had either.
- A folder renamed over an empty folder, or onto the name of a deleted folder or file, takes its place on the device with its history, and what another app put there is kept.
- A file replaced by a folder, or a folder by a file, just before the app stopped, while a device folder was opening, or while watcher events were lost is replaced on the device instead of leaving two documents of one name.
- An empty folder, or one whose files were deleted with it, that was deleted or renamed while the watcher missed events or just before the app stopped is deleted or renamed on the device too.
- A folder the device kept after a delete is reported once, also when the app stopped before noting it or the folder moved to another name and back while it opened.
- A folder kept on the device because it holds only what the open never read, such as a lone `.git`, is now reported.
- A folder whose name starts with two dots, such as `..data`, is renamed on the device like any other.
- A file or folder deleted just before the app stopped, while a device folder was opening, or while watcher events were lost is deleted on the device instead of being copied back.
- A folder renamed in VSCodroid before the app stopped, or while events were lost, is renamed on the device with its history instead of ending up under both names.
- An empty folder deleted right after a folder was renamed to or from its name is deleted on the device instead of coming back.
- A folder deleted or moved out, with another made at its name and a rename right after, is deleted on the device instead of being carried to the new name, also when the app stopped first.
- Folders removed from a device folder by another app no longer stay behind empty in VSCodroid.
- A delete that the device folder refused or that another write held up is tried again at the next open, up to three times.
- Notices about deletes that did not reach the device folder now say the file may come back, since the next open tries again.
- Changes in folders past the number VSCodroid can watch, deletions and renames included, reach the device folder at the next open, and the notice says so.
- A folder renamed in VSCodroid while the app was stopped, or while watcher events were lost, is renamed on the device with its history also when every file in it changed or it holds only empty folders, where VSCodroid's own storage keeps file attributes.
- An empty folder made in VSCodroid reaches the device folder at the next open when the app stopped before sending it, instead of only once a file is put in it.
- Deletes waiting for a renamed folder are kept through a second rename, a folder that holds no file, and a record or pending list that cannot be rewritten.
- Opening a device folder fails with a notice, instead of bringing deleted files back, when the list of pending deletes cannot be saved, for instance on a full device.
- A file deleted while watcher events were lost no longer comes back at the next open when the device folder had renamed its folder first.
- A folder replaced by a file while watcher events were lost no longer reports a failed save and leaves an emptied folder on the device.
- A file made in VSCodroid at the name of a device folder the open skips, such as `.env`, is kept beside it as `<name>.local-<time>` instead of being refused at every open.
- A folder that stays inside VSCodroid, such as `.git`, is no longer renamed or sent whole when another app made a file at its name; the file is left alone and named in the notice about unusable names.
- A device file at the name of a link to a folder is left alone and named in that notice, instead of one more copy of it appearing in the device folder at every open.
- An editor that stops answering while its process runs is restarted after a minute instead of ten seconds, so a busy editor keeps its terminals.
- Creating and deleting thousands of files directly in an open folder no longer keeps the editor from answering for seconds.
- A folder that arrives in `~/projects` while the editor cannot reload, such as with unsaved changes, is asked about once it can, with a notice saying why, instead of a leave-page dialog after a minute.
- A reload the editor refused no longer stops it from saving the terminal layout, or takes running tasks out of reconnection.
- Reloading the editor ends the previous extension host within seconds instead of five minutes later, also when the page reloads again while it is still connecting.
- A client that resets its connection to the editor no longer loses what it sent just before.
- After the editor page crashes, the previous session's extension host and file watcher end when the page comes back instead of five minutes later.
- A tap on the search box in the title bar opens Quick Open; it opened nothing.
- A double tap on a file selects the word also when the first tap is still bringing the keyboard up; the second tap was counted as a first.
- On Android 10 with the Termux app installed, a new terminal no longer starts with `bash: /data/data/com.termux/files/usr/etc/bash.bashrc: Permission denied`.
- The terminal uses GNU `xargs` so Gradle wrappers can pass quoted JVM options to Java on Android.
- A project's Gradle wrapper (`./gradlew`) runs in the terminal: Java started by its path, as `$JAVA_HOME/bin/java`, is told its home and temporary folders like `java` is.

### Security

- Opening `~/projects` asks about the configuration files directly in it (ESLint, Prettier, Tailwind CSS, PostCSS, Python and `.vscode` files), and asks again when one changes.
- A link inside a folder that leads out of it to a place that is not trusted is asked about, named by its path and where it leads; a yes trusts that place, not the folders inside it.
- A folder too large or too deeply nested to check for links, or with a directory that cannot be read, is asked about once.
- A configuration file that arrives in an open `~/projects`, or in its `.vscode`, reloads the editor, which asks about it.
- A folder that holds `~/projects` is trusted as itself only, one trusted before included.
- Opening a folder that holds `~/projects`, or a link to one, asks about the folders and files in `~/projects` that are not trusted.
- **VSCodroid: Manage Trusted Folders** lists the configuration files, the places links lead to and the unchecked folders you accepted.

## [1.12.0] - 2026-12-03

### Added

- Bundled OpenSSH `scp` and `sftp` alongside `ssh` and `ssh-keygen`, configured to use `~/.ssh/config` and resolve the bundled `ssh` binary through `PATH`.
- A notice says what opening a device folder left out of the editor: folders it could not read, files over 50 MiB and items with names the editor cannot use.
- A notice says when a device folder has more subfolders than VSCodroid can watch, and when it could not make up changes it missed.
- A workspace file is asked about together with the folders it opens, and a folder added to an open workspace is asked about before it opens; Cancel takes it back out of the workspace.
- Ask before opening a folder the app has not trusted: Trust and open remembers it, and Cancel opens the empty window.
- Opening `~/projects` asks first while a folder in it, or a link there to a folder, has not been trusted, and names them.
- A folder that arrives in `~/projects` while it is open reloads the editor, which asks about it.
- A device folder is asked about right after it is picked, before anything is copied.
- Folders in `~/projects`, device folders and the folder open last are trusted on the first launch after the update.
- **VSCodroid: Manage Trusted Folders** lists the folders you trusted and forgets the ones you pick.

### Changed

- Color picker now opens on swatch click or tap by default (`editor.colorDecoratorsActivatedOn: "click"`) instead of on hover, and uses a compact layout on narrow or short viewports.
- Toolchain launcher shortcut publication now uses the platform `ShortcutManager`, `ShortcutInfo`, and `Icon` APIs directly, removing AndroidX compat `BitmapFactory.decodeStream` calls flagged by Play Console.
- `.venv` is left out of device folder sync like `venv`; one an earlier version copied there stays untouched.
- An untitled workspace, which Add Folder to Workspace makes of a folder window, is kept in app storage, and one from an earlier version moves there when it opens.
- Webviews read only the open folder, not the whole projects folder, until the editor reports its workspace.
- A `.bashrc` you edited is no longer replaced; a half-written one still is, with a notice naming the saved copy.
- Sideloaded toolchain installs stay on the app's own release when a check of it times out or fails, and refuse a signed manifest that names another release.
- Fifteen server packages that ship no licence file are named in `docs/LEGAL_NOTICES.md` and `NOTICE.md`, and the build fails when one is missing.
- Every push to `main` keeps its own CI verdict; a pull request still cancels its superseded runs.
- A release is refused without a committed run of the on-device suite (`DEVICE_RUN_RECORD`) and a `SERVER_SHA256` that matches the published server.
- Gradle dependencies are checked against checksums in `android/gradle/verification-metadata.xml`.
- The release workflow builds in a `release` environment that only `main` and `v*` tags may use, which now holds the toolchain manifest signing key.
- The weekly patch drift check applies every patch and reports the first failure, how many applied and how many it could not judge.

### Fixed

- The editor no longer shows "Forbidden." after a week in the background.
- A frame in a webview can no longer load a workspace file as a page.
- A server that stops answering is ended and restarted.
- Cross-port `127.0.0.1` subframe redirects to `localhost` now preserve URL fragments, and the Antigravity relay rewrites its own `Origin` and `Referer` headers, restoring Antigravity panel authentication.
- Several saves that miss the device folder are told in one counted notice, and each one the provider refused or failed is retried.
- A device folder save or a download that a full disk cut short is reported as failed instead of done, and the save is retried.
- A folder deleted in the Explorer is deleted in the device folder too, under the checks files get.
- After a burst of changes it could not follow, VSCodroid compares the whole copy with the device folder and sends what it missed.
- A device folder listed by a workspace file kept elsewhere is watched and synced.
- A cloud folder still loading when a device folder opens is asked again, so it opens whole and not empty or out of date.
- A device document replaced by an older-dated file (restore, unzip, `rsync -t`) replaces the unedited editor copy instead of being overwritten by it.
- A device folder opened from Open Recent that fails to sync no longer says the folder on screen is unaffected when nothing watches it.
- Copying out a folder with many files makes far fewer provider queries.
- npm, npx, pip, claude, ssh and toolchain commands keep working when `.bashrc` aliases the same name.
- A toolchain list blanked by a power cut no longer blocks installs and removals; unreadable JSON is kept and the message says to rename it.
- Removing a toolchain deletes only paths that belong to it.
- Backspace pressed while a key row chord such as Ctrl+K waits no longer overflows the page's stack, and ends the chord.
- A Ctrl, Alt or Shift latched while a webview has focus is released when focus returns to the editor.
- A lone Shift is released after a letter a committing keyboard types in the editor.
- The Copilot SDK addons on Android get their own numbers for page size, processor count, descriptor limit and cache sizes, where they were answered with other queries' numbers.
- Running a command with a working directory from the Copilot SDK works on Android 10 to 13, where it failed with os error 38.
- Terminal host output no longer sits unread in a buffer that could delay its shutdown.
- Choosing **Stay on this page** in the leave-page dialog no longer blanks the screen for a frame.

## [1.11.0] - 2026-11-24

### Added

- The process monitor warns, naming the file, when Settings shows **Vscodroid > Antigravity: Run Engine** on but the settings file keeps it off: an error VS Code works around, over 1 MiB, or nesting past 64 levels.
- A notice says when sending the changes a program made while a device folder, or another folder, opened fails partway.
- Bundled first-party extensions (`saf-bridge`, `process-monitor`, `serve-network`) now ship full 13-locale translations enforced in CI.
- Sideload toolchain digest manifests now enforce ECDSA P-256 signature verification (`toolchains.sha256.sig`) using the embedded release public key alongside release workflow signing and R8 keep verification.

### Changed

- A dotfile or `~/.vscodroid/data/Machine/settings.json` that links into a missing folder is left alone, without the app's text, until a later launch or setup can write it.
- A one-letter suggestion picked over a word that a keyboard reopened, such as `I` over `is`, is typed after the word on every pick, where from the seventh in a row it replaced the word, because a stale letter from the keyboard looks the same.
- Rebased the Code-OSS server to `1.141.2` with hardened deferred-render IME EditContext synchronization.

### Fixed

- A save made just before a device folder's subfolder is renamed reaches the device under its last name also when the rename reaches the disk first or another rename follows.
- A file made or saved in a subfolder just after it is renamed, or a save held back there, is sent under the new name instead of staying inside VSCodroid.
- A file deleted in a device folder's subfolder just after the subfolder is renamed is deleted on the device too.
- A folder renamed twice in quick succession, or inside a folder just renamed, ends up on the device under its last name only.
- A folder renamed onto a name and deleted there before another folder is renamed onto that name is deleted on the device instead of coming back at the next open, or a notice says it stays.
- Renaming a folder in a device folder no longer sends again files you have not changed since they were sent, a leftover of an earlier rename that gave way to another onto the same name.
- A folder moved out of a device folder is no longer taken for the rename of an unrelated folder arriving within the same second, which overwrote the departed folder's files on the device.
- A folder renamed onto an existing empty folder in a device folder is watched under that name, so saves directly inside it reach the device.
- A folder moved into a folder that reaches the device while a write to the same storage is running is moved whole once that write ends, instead of being dropped with a notice.
- A folder renamed through a name another folder takes right after ends up on the device whole under its last name, instead of staying under its first name beside a copy without its `.git`.
- A folder moved into a folder made just before it is moved whole, instead of also being made again from the copy, also when the new folder is renamed right after.
- Deletes and renames a program makes in a device folder's copy while the folder opens reach the device instead of being undone.
- When opening another device folder fails, what a program saved, deleted or renamed meanwhile in the folder already open reaches the device once its watcher is back.
- A file a program saves while a device folder opens, after the open has read it, is sent once the folder is open.
- A save that lands just as a device folder's open puts the device's newer copy in place is kept beside it as a `.local-` copy instead of being lost, or as far as it could be copied, with a notice, when the disk is full.
- Opening a device folder no longer keeps a `.device-` copy of a save VSCodroid itself delivered and you edited since, also after its folder was renamed.
- A save no longer writes over another app's edit when reading the device file ends before its reported size.
- After a save the device folder refused before writing anything, a shorter device file is kept as a `.device-` copy instead of being written over.
- A delete or new file waiting for another folder's write to the same storage no longer stalls a device folder's saves for up to ten seconds.
- A delete that gives up waiting for another folder's write says so instead of blaming the device folder.
- The first open of a device folder after an update from 1.10.1 or earlier keeps unchanged files only the app's copy holds inside the app, instead of putting back documents deleted on the device.
- A file whose save or creation never reached a device folder is sent at the next open, even where an earlier open kept it inside the app.
- A file only VSCodroid's copy of a device folder holds is sent when the folder opens even behind more than 2,000 files the app keeps inside it, instead of staying behind them without a notice.
- An edit of a file the device held at over 50 MiB reaches the device folder after the device deletes the file, instead of staying inside the app.
- An open that cannot read a device folder's record no longer rewrites it, which kept copies of documents deleted on the device inside the app for good.
- When the device replaces a file with a folder, an app copy that cannot be proved new stays inside the app with a notice instead of being sent into the device folder.
- An edit made to the copy a removal left when the app was killed is kept under a name of its own and sent to the device folder.
- Files an open keeps inside the app because they may have been deleted on the device get a notice of their own that names one and says saving it again sends it.
- An open that lists a device folder only in part and cannot read its record now tells of the files it keeps inside the app, and leaves those in folders it could not list for the first open that can.
- A save still queued or arriving when a device folder closes, or inside a renamed folder the device stored under another name, shows the notice that the only copy is inside VSCodroid.
- Running a file while the offer to reopen a device folder by its name is up no longer makes Reopen and Don't Ask Again do nothing.
- The warning about a folder on shared storage keeps a digest of the editor server's note in the editor's storage instead of the note, which holds the server's run key.
- A change of navigation device, night mode or keyboard no longer ends a word being composed in the editor or brings back a keyboard put away just after it.
- On Android 10 to 14 the extra key row counts the navigation bar and the camera cutout when it measures the page above the keyboard, so it no longer stands down, or stays down, over a page with room for it.
- On Android 10 to 14 the alternates of a long-pressed key line up with their key when the navigation bar or the camera cutout is on the far side of the screen.
- After the screen is turned, a keyboard that underlines words no longer replaces the last letter of a word with another letter when the two differ once accents are ignored, such as é over o: the new letter is typed at the caret.
- Each further letter such a keyboard sends over the same word after a turn is typed at the caret too, while the caret is where the letter before it left it.
- A keyboard that keeps sending one stale letter has the seventh typed at the caret like the six before it, instead of over the word, leaving seven copies of the letter.
- A word before a single space that a keyboard grows by a letter, such as `the` to `then`, takes the letter instead of it landing after the space, though a stale growth now goes into the word too.
- A keyboard taking back its own correction, such as `you` back to `u` after its space is deleted, is applied instead of typing the letter after the word.
- A program built for Android that an extension starts by its full path gets the terminal's exec interceptor and its own path, unless the start names, runs in or searches `~/.gemini`.
- `spawnSync` and `execFileSync` from an extension start such a program through the system loader, as `spawn` and `execFile` do.
- The editor server's start and an extension's start of a program no longer hang when the Antigravity engine's note or the machine settings file is a FIFO.
- With **Vscodroid > Antigravity: Run Engine** off, a start of the engine with the system loader named in front of it, also in a shell command, fails with `EACCES` instead of running the engine.
- A second launch during setup can no longer turn **Vscodroid > Antigravity: Run Engine** back on after setup turned it off for a phone restored from a backup.
- The process monitor no longer offers to turn the Antigravity engine on in a window where the engine is already running.
- The process monitor lists programs started through the system loader, such as clangd, under their own names, and counts clangd as a language server.
- A program an extension starts through the system loader appears under its own name in the process monitor when the extension sets `argv0`.
- The process monitor's status item says it has no process data after 30 seconds without any, instead of showing its loading text for good.
- The editor server's heap ceiling setting says it takes effect when the editor server next starts, not when the app does.
- Loading a glibc native module, such as Copilot's, no longer resets the editor server's environment to the one it started with, which dropped the DNS proxy's variables.
- `xdg-open` in the terminal reports the editor's error status when the answer is cut short after it, instead of exiting as if the link had opened.
- Stop Server from the notification no longer freezes the screen for up to a few seconds.
- The setup notification no longer offers Stop Server, which stopped the service while setup was still unpacking.
- A toolchain install that finds a file, folder or link in the way of one of its files says the install failed, instead of asking for free space; it stops before writing anything, or takes its copy back when a folder holds the name of a command.
- A toolchain removal that cannot take the files says the removal failed and keeps offering Remove, instead of a Retry that downloads the pack again.
- Install is no longer ignored after Cancel on a Play download that Play could not cancel, such as one already delivered.
- After Cancel on a toolchain downloaded from GitHub, Install is offered once the download has stopped, instead of being refused with "That toolchain is already being installed."
- A toolchain install short of space first removes the temporary files a killed copy left and measures again.
- At first run, the reason the last toolchain download failed is shown before the editor opens, instead of being dropped.
- At first run, Play's mobile-data question is asked once the setup screen is back in front, instead of while it is in the background.
- A `~/.bashrc`, `~/.bash_profile`, `~/.tmux.conf`, `~/.ssh/config`, `~/.pip/pip.conf` or `~/.vscodroid/data/Machine/settings.json` that links to a missing file stays a link, and the app's text is written where it points.
- Git over ssh works when `~/.ssh/config` is deleted or links to a missing file, using the default key and known hosts, instead of failing with `Can't open user config file`.
- A `~/.bashrc`, machine `settings.json` or the app's git configuration left full of NUL bytes is written again at the next launch.
- A machine `settings.json` that starts with a byte order mark gets the settings the app adds.
- A download the editor page cannot read, such as one from a webview or a `data:` link, is refused before the save picker opens, instead of failing after you named the file.
- An SSH key generation that was cut short no longer leaves its staging folder, which holds a private key without a passphrase, in the app's storage: the next one removes it.
- The SSH key list no longer blocks on a public key file that is a FIFO or a device, and skips an oversized one.
- The server's output is redacted in linear time: a 32,000-character line with a credential-like name no longer holds up the output for about two seconds.
- An unfinished toolchain reinstall no longer walks the toolchain's whole tree at every launch.
- A projects folder that resolves into `~/.ssh`, `~/.claude` or another location that must stay unreadable, or that a credential link such as `~/.npmrc` points into, also a link to a file that does not exist yet, is no longer served to webviews; a link made after the editor loaded counts from the next page load.
- Webviews can no longer read the SSH key, the key to the extension secrets, the WebView's stores or the connection token through a folder written as `/data/data/<package>`.
- Sizes in translated messages use the language's decimal separator, and French and Russian use their own unit names, such as `Mo` and `МБ`.
- The Spanish, French, Italian and Portuguese notice for kept device edits says they are the device's edits, and smaller wording slips in other translations are corrected.
- The tools picture in Get Started shows C/C++ beside Java and Ruby.
- CI refuses a user guide or `LEGAL_NOTICES.md` naming a mirrored Python wheel without its pinned version, and a `NOTICE.md` without a row for it.
- CI refuses a user guide naming another npm major than the one that ships, and free-space figures that differ between the README, the guide and the requirements document.
- CI refuses a Markdown table that does not render as written.
- CI refuses a release plan, technical specification or bug report form that states another app version than `build.gradle.kts`.
- The release build refuses a user guide whose tool versions differ from what the build resolved, and a documented free space that differs from what setup asks of the APK.
- The release build fails on a lint report carrying the label Play Console blocks on.
- The Ruby toolchain no longer lacks gem code kept in folders named `test`, `spec`, `doc` or `ri`, so `require "test/unit"` works.
- The build takes the musl loader that the Claude Code CLI runs on only from the package data it verified, and refuses a package with bytes after that data.
- The native build scripts read their output and work directories only from names of their own, not from an `OUT_DIR` or `WORK_DIR` a shell exported, which they cleared and wrote into.
- `scripts/fetch-vscode-oss.sh` puts the server tree in place only after its checks pass, so a refused tree is no longer left for the next build.
- The privacy policy says the Antigravity setting governs only what an extension starts by naming the engine, not a program told what to run, and that the editor makes some of the listed connections on its own.
- `NOTICE.md` names `libselfexe.so` as built here, gives ICU's licence as Unicode-3.0 and attributes `libc++_shared.so` to Termux under NCSA.
- `CONTRIBUTING.md`'s steps for bundling a tool name the code and the lists a new binary has to be added to.
- `NOTICE.md` gives numpy's licence as BSD 3-Clause with parts under 0BSD, MIT, Zlib and CC0 1.0, not BSD 2-Clause, and `LEGAL_NOTICES.md` quotes the expression the wheel declares.
- The user guide explains the 800 MB setup asks for as the files plus their allocation on disk and a small margin, not working room, and the README calls its core size the files' own.
- The README and the user guide no longer quote unmeasured figures: 400-700 MB of memory for the app, and the Antigravity engine's download, unpacked and memory sizes.
- Updating `ms-python.python` from Open VSX no longer breaks Python environment activation or shell detection on Android.
- Device-folder synchronization no longer clobbers concurrent mirror files, exhausts cursors on deep trees, or drops edits when inotify overflows.
- Uninstalling an optional toolchain on Play Store builds now releases its asset pack instead of reinstalling it on the next launch, and partial uninstalls or aborted cross-root upgrades leave toolchain metadata consistent.
- Downloads no longer report contradictory outcomes or keep partial files when completion races an active write or open destination picker.
- WebView port switching, main-frame virtual CDN navigation, workspace resource roots, and loopback proxying now track active server restarts and reject unauthorized main-frame or non-read requests.
- Closing or recreating the app now dismisses all modal dialogs, unblocks forced-removal confirmations, and shuts down the bridge disk executor.
- Right status bar items remain reachable with TalkBack and hardware keyboards, portrait Welcome shortcuts wrap without clipping, and `AlertDialog` buttons meet WCAG 2.1 AA contrast in light and dark modes.
- Backward selections in lent keyboard contexts, cancelled `ExtraKeyRow` multi-touch gestures, and `LongPressPopup` inset clamping and rounded corners now behave reliably.
- Bundled extensions clear pending bridge timers on reply and deactivation, restrict Run File to local workspace schemes, avoid `NaN%` storage readings, and prefer resolved LAN addresses when advising dev-server binds.
- Process monitor metrics now survive bootstrap exit and server adoption by preloading into `server-main.js`.
- Cross-port `127.0.0.1` and loopback alias requests inside the WebView are isolated from editor session cookies, redirecting safe subframe navigations to `localhost` and rejecting unsafe or alias requests.
- SSH key generation and lookup bridge methods now strip trailing public key comments before returning keys over the workbench channel.
- PtyHost worker threads close their message port on disconnect and honor immediate `SIGKILL` escalation instead of stalling three seconds on teardown.
- Extension host reconnections clear failed or closed paused pipe sockets instead of locking out subsequent worker dials.

### Security

- Replaced `'unsafe-inline'` in the webview pre-frame CSP with an exact SHA-256 script digest verified during packaging, and dropped wildcard `127.0.0.1` ports from the web worker iframe CSP.

## [1.10.1] - 2026-11-21

### Fixed

- The Toolchains screen quotes Codex at 153 MB to download and 395 MB installed, up from 134 MB and 375 MB, which were below what the pack weighs, and every toolchain's figures leave room for the next build of its package.
- The README, the user guide and the requirements document quote the sizes the app does and measures: a core download of about 210 MB (they said 270 MB), about 840 MB with Ruby and Java and 1,120 MB with C/C++ (830 and 1,090), 840 MB of free space for a Codex install (770), and 50 MiB for the largest file a device folder carries (50 MB).
- An open that keeps a file inside the app because it cannot tell the file from a document deleted on the device now says so once, where it said nothing: over a record that could not be read, and, for a file older than the record in a folder the device lists as empty, at each open.
- On a launch that cannot see shared storage, a `~/projects` link that points anywhere but a folder called `projects` is no longer taken as the folder the install works in, which the editor serves to webviews as a whole.
- The release build refuses a toolchain ZIP larger than the download size the Toolchains screen quotes, and reads each toolchain's sizes from its own entry only, never from a comment or the next toolchain.
- CI refuses a README, user guide or requirements document whose toolchain sizes or totals differ from the registry, and the release build refuses a documented core size that differs from the APK's.

## [1.10.0] - 2026-11-21

### Added

- The Google Antigravity extension starts its engine and shows its panel, once **Vscodroid > Antigravity: Run Engine** is turned on in Settings; the engine is off by default because other apps on the phone can reach it while it runs.
- **Vscodroid > Antigravity: Run Engine** is turned off again on a phone that restores VSCodroid from a backup or a transfer.
- The privacy policy states that the Antigravity engine's version check (`--version`) still runs the downloaded program while the engine is turned off.
- A program built for Android that an extension downloaded into the app's storage starts through the system loader when the extension calls `spawn` or `execFile`, instead of failing with `EACCES`, except one in `~/.gemini` while that setting is off.
- `pip install cryptography` succeeds: prebuilt Android builds of `cryptography` and of `cffi`, which it needs, are among the wheels pip is pointed at. This reaches 1.9.0 as well, which reads the same list.
- OpenSSL's legacy provider ships with the app, so Python's `cryptography` loads without a warning and the algorithms OpenSSL 3 moved out of its default set, such as the RC2 of an old PKCS#12 file, work again.

### Fixed

- Saving a download over a file you already have no longer freezes the editor while a large file is copied into it.
- In the terminal, Ctrl or Alt latched on the extra key row and then a letter typed on a keyboard that underlines words sends the control character alone again, without the letter before it.
- On Android 12 and later the low storage warning is shown; it was dropped before the screen could show it.
- The action button of a toolchain card shows its whole label at the largest font and display sizes.
- An install made on Android 10 keeps its projects folder in the app's storage after the phone is updated, even when another app has made a folder of that name on shared storage.
- On Android 12 and later, a notice shown only once while the app runs, such as the one about a workspace that spans several device folders, waits for the app's return when it arrives in the background instead of being dropped.
- On Android 12 and later, the notice that the server is taking longer than usual to start closes when the server starts instead of staying over the editor, also after a font size or language change, which no longer shows it twice.
- The notice that the server crashed repeatedly or could not start no longer appears for a moment under the page that says so.
- The page that says the server stopped is no longer skipped when the editor starts to reload at that moment, which left a blank screen.
- The notice that another app is using the editor's port comes back until it is answered, after a font size or language change or after closing the app from the recent apps, and no longer comes back wrongly after Stop Server.
- The notice that another app is using the editor's port offers Stop Server itself and names it in its text, for a phone with notifications turned off.
- An install tapped on the Toolchains screen before the setup that follows an update has finished opens the setup screen instead of unpacking over it, and that screen says to wait for setup and install again.
- A save made just before its folder is renamed in the editor, and a file made there, reach the renamed folder on the device; they used to wait for the next save or the next open.
- A keyboard put away after the screen is turned stays down when a text box other than the editor has the focus, such as Quick Open or the find box; the next touch used to bring it back.
- A file another app deleted from a device folder is no longer put back there when the app's copy of it could not be read as the folder opened.
- An edit that lands just as the app removes its copy of a file another app deleted from a device folder, or replaced there with a folder, is kept as `<name>.local-<time>` and a notice says so.
- An edit that lands just as the app is killed while it removes its copy of a file another app deleted from a device folder is kept as `removed.local-<time>` and reaches the device, instead of staying in the app under a name that is never sent.
- A file made in a device folder that is still empty, whose creation was cut short when the app was killed, is sent at the next open instead of waiting for another file to appear there.
- A Backspace on a word of two letters from outside the Basic Multilingual Plane, such as Adlam or Osage, that a keyboard reopened is applied at once instead of being refused six times first.
- The editor's limit of six refused keyboard writes starts again after half a minute without one, so refusals at separate moments no longer add up until a stale write is applied and doubles a word.
- After the screen is turned, the first letter typed on a keyboard that underlines words, such as Gboard 10.8, is typed at the caret instead of being lost, replacing the last letter of the word when both are letters of the basic Latin alphabet, or going into an earlier word with the same text.
- Suggestions appear while a word is typed on a keyboard that underlines it, such as Gboard; they used to wait until the keyboard was put away or the editor was tapped.
- Suggestions open after the key of a Thai tone mark, a vowel sign or a combining accent on a keyboard that underlines words, as they do after a letter; they used to wait for the next letter.
- Clear Caches no longer unlinks the sockets in the editor's temporary directory, so git sign-in prompts and the `vscodroid` command keep working until the next restart.
- The first-run toolchain picker is marked answered when the downloads it started have ended, so a start that ends in the middle of them shows it again instead of dropping the packs not yet fetched, and a screen made again while they run does not ask a second time.
- The Get Started walkthrough no longer says that every TypeScript file runs from the play button; the user guide lists the cases that fail.
- A save after a write the provider cut short no longer keeps the app's own half-written bytes as a `.device-` copy and says another app edited the file, while the file still starts with those bytes.
- The user guide says where settings are kept: the User tab's in the editor's storage, the Remote tab's in `~/.vscodroid/data/Machine/settings.json`.
- The user guide's troubleshooting section explains `Permission denied` from a terminal command on a file another app saved in shared storage, and how to bring the file in.
- The user guide names two limits of device folders and downloads: a program that deletes or renames inside a device folder while it opens, and a download saved over an existing file that the storage fails to finish.
- The privacy policy names both installer package names that mark an install as coming from the Play Store.
- A file deleted from a device folder is no longer put back at a later open when the app's record of that folder was missing or written by an older version.
- A file in a device folder that grew past 50 MB is no longer put back with its old content after it is deleted on the device. A copy whose row 1.9.0 dropped is covered once the folder has been opened on this version while the file is still there.
- For a file in a device folder whose name is too long to take `.local-<time>` whole, the app's copy is kept beside it under a shortened `.local-` name, so the device's newer copy comes in again.
- For a file in a device folder whose name is too long to take `.device-<time>` whole, another app's edit is kept beside it under a shortened `.device-` name, so the app's newer copy reaches the device.
- A device folder picked while the app was being restarted opens once the editor is up, instead of the folder open before it.
- A sign-in that comes back after the editor reloaded says the editor restarted and to sign in again; it used to end in silence.
- The notice that a sign-in was cut off by an editor restart no longer comes back after a font size or language change or an update.
- Leaving the editor just as the folder picker or a download's save dialog was about to open no longer crashes the app.
- The message for a device folder that failed to open names the error instead of ending in "null".
- After an update, the git sign-in prompt and the `vscodroid` command no longer keep running the previous version's script when a toolchain is removed or repaired while setup unpacks.
- A Stop Server pressed while the server was still starting, or while the app was reconnecting to an editor on a temporary port, no longer leaves the editor server running in the background.
- Opening VSCodroid again just after Stop Server no longer leaves "Starting server..." on the screen with the server already running behind it.
- Connecting or removing a game controller, a remote or a keyboard with a D-pad no longer reloads the editor.
- A start of VSCodroid shows the splash while its file checks run, instead of holding the screen until they end.
- A connection to the editor's port that sends nothing is closed after 10 seconds instead of two minutes, so silent connections from another app no longer hold all 32 slots for that long.
- Another app that keeps connections open to the editor's port can no longer keep the editor from starting or loading: with every connection in use, a new one takes the place of the oldest that another app opened.
- An editor connection that ends while its other half is still reading or writing no longer risks that read or write landing on another file or socket.
- A file made in a device folder at the moment the app keeps a copy beside it as `<name>.local-<time>`, or puts a copy back under its own name, is no longer replaced by that copy.
- The server build completes the Copilot extension's `@github/copilot` package from its source, so a build no longer comes out with files missing: one published build had lost two, and the sixteen files of `sdk/queries` were in some builds and not in others.
- A server tree whose `@github/copilot` package is not the expected set of files is refused when it is built and when it is fetched.
- The Codex toolchain card quotes 375 MB, up from 360 MB, so the pack of a newer Codex build still fits its recorded size.
- A .bashrc or machine settings.json that is a link, as when it is kept in a dotfiles repository, stays a link when VSCodroid adds or updates its own lines in it; the repository's file gets them. A linked .bashrc that opens with VSCodroid's header and holds text of your own after it is left as it is.
- A .npmrc that is a link keeps only your own lines: the two npm settings this phone needs go into npm's global file, where your file still overrides them, and a copy of them that VSCodroid wrote into the file before it was linked is taken out.
- A toolchain removal that runs while a file is being written no longer deletes that file's temporary file, which made the write fail.
- A .bashrc that starts with VSCodroid's header but has text of its own after it is kept as ~/.vscodroid/bashrc.before-repair before the repair replaces it, and a text an earlier repair kept there is not written over.
- A toolchain install whose links could not be made fails and asks for free space, instead of being recorded as installed with a tree that does not run.
- After Stop Server, a webview of the earlier editor page is no longer sent the new connection token at the old port.
- A workspace folder that holds the sign-in files of Claude Code, Codex or the cargo, Maven, Gradle, Azure, Google Cloud and git tools is no longer readable by webviews.
- The log no longer carries the device folder named by a failed folder sync, or the document of a download that could not be saved or removed.
- Coming back from the Open Folder picker after more than five minutes no longer reloads the editor ahead of the folder you chose.
- The About dialog is no longer opened on a screen that has already closed, which could end the app.
- The notice about an old system WebView is marked as seen when it is dismissed, so a screen closed under it no longer hides it for good.
- A file deleted on the device is no longer put back there under a made-up name when the app was killed while removing its copy; the copy left behind is deleted at a later open, once it is matched to the deleted file.
- A settings file whose lines end in a bare carriage return is read the way the editor reads it: the readers of the heap ceiling and of the managed settings no longer miss keys that follow a comment.
- A save made while another write to the same device folder was still finishing is no longer held back and announced as kept inside the app; it is sent.
- Behind a manual or global HTTP proxy with an empty bypass list, the Markdown preview and other webview panels showed the proxy's error page, because the editor's own server was fetched through the proxy, which also logged the connection token; that fetch now never uses a proxy.
- Setup and the Python repair remove the temporary file a killed copy left before they refuse for lack of room, so a nearly full phone is no longer asked to free the size of that file.

## [1.9.0] - 2026-11-16

### Added

- **View: Toggle Full Screen** hides the status and navigation bars, and the choice is kept for the next launch.
- Zen Mode hides the status and navigation bars too, and shows them again when it ends unless full screen was already on.

### Changed

- The minimum Android version is now 10, down from 11.
- Enter accepts an editor suggestion by default only when it changes the text, so pressing Enter after a word already in the file starts a new line.
- Format Document uses the bundled Prettier for JavaScript, TypeScript, JSON, CSS, HTML and the other languages it covers without asking which formatter to use; a formatter chosen for one of those languages in Settings still wins, and one chosen for every language does not.
- The Java toolchain checks HTTPS connections against Mozilla's list of trusted certificate authorities instead of OpenJDK's own.
- A Java toolchain installed earlier keeps OpenJDK's certificate list until it is removed and installed again.
- On Android 11 and earlier the low storage warning, and on every version the notice about a workspace that spans several device folders, are shown once while the app runs, instead of at every start of its screen.

### Fixed

- Characters typed on the soft keyboard no longer disappear from terminal commands.
- In the terminal, the first character typed after Enter is no longer lost when typing fast.
- In the terminal, a word still underlined is kept when Enter follows at once or the terminal loses focus.
- The keyboard no longer goes away after a file is opened for the first time from Quick Open.
- The keyboard no longer goes away a moment after the screen is turned, as it did on some phones.
- A keyboard put away with Back stays down when the screen is turned right after, or while a word is still underlined, on a phone where Android gives the app the Back key.
- After the screen is turned with the keyboard put away, a scroll no longer brings the keyboard back.
- Turning the screen while the keyboard underlines a word no longer doubles the word, writes it over another word of the line or deletes text after the caret.
- After a turn of the screen with a word underlined, the next letter typed can still, rarely, be lost or replace the word's last letter.
- Tapping into a word or opening a file no longer counts as an edit on a keyboard that underlines words, so the file is not saved again and Undo gains no empty step.
- The first letter typed into a file just opened no longer repeats the file's first word on a keyboard that underlines words.
- The editor's context menu scrolls with a finger when it does not fit the screen.
- A tap on the color square beside a CSS color opens the color picker.
- A finger can drag the caret while a peek view is open.
- A chord started from the extra key row, such as Esc Esc, Ctrl+K Z or Ctrl+K Ctrl+S, keeps the keyboard up and takes the next key as its second key.
- Ctrl then C or X on the extra key row copies and cuts in the editor and in text boxes.
- Enter on a keyboard that underlines words carries a Ctrl or Alt latched on the extra key row, and the latch no longer reaches the next letter.
- Pasting while the soft keyboard still underlines a word no longer repeats the pasted text or the word.
- Inside a word the soft keyboard underlines, a character or Tab from the extra key row, or Enter on a hardware keyboard, no longer garbles the word.
- On a keyboard that underlines words, a suggestion list that opened by itself follows the letters typed, so Tab from the extra key row or Enter on a hardware keyboard no longer puts an older suggestion over the word.
- With several cursors, a letter or Backspace typed on a keyboard that underlines words acts at every cursor instead of copying the first cursor's word to the others.
- With several cursors, a suggestion or a correction from the keyboard goes to the first cursor, and the other cursors are dropped.
- An inlay hint that appears while a Korean syllable is being typed no longer splits the syllable.
- A touch just outside the editor's suggestion list closes the list instead of accepting its first suggestion.
- A check mark in a menu no longer covers the first letter of its item, and an item's highlight covers its whole row.
- A status bar item at the edge of a narrow screen is hidden whole instead of cut in the middle of a word.
- The Chat buttons in the title bar open and close with one tap.
- The selected item of the activity bar is no longer cut at its edge, and the UI Scale list no longer has a tooltip over its first row.
- At the largest font and display sizes, the buttons of the About, Open Source Licenses and crash report dialogs stay on screen, and so does Cancel while toolchains install.
- The Installed badge on a toolchain card and the Ctrl and Shift labels on the extra key row are no longer cut off at a large font size.
- On Android 12 and later, a notice too long for two lines is shown whole in a dialog while the app is on screen, instead of being cut off.
- A long notice that arrives while the app is in the background is shown whole in a dialog at the next return to the app, unless the app's process ended in between.
- The Chat side bar no longer opens for a moment on the first launch.
- A download saved over an existing file replaces it whole instead of leaving the end of the old file behind.
- A download that fails or is cancelled before it has fully arrived leaves the file it was to replace as it was, unless that file was empty, in which case it is removed; a failure while that file is being replaced can still leave it partly written.
- The notice after a download names the file as it was saved when its name was changed in the save dialog.
- `git log`, `git diff` and other paged git commands print in the terminal instead of stopping with a pager error.
- Clone Repository in Source Control completes, with and without submodules.
- `irb`, `rake` and the other gems bundled with the Ruby toolchain start, on new and existing installs.
- The first start after an install or an update shows the setup screen at once instead of a dark, empty window.
- The setup bar moves from the start instead of standing empty while the app measures the storage space it needs.
- The setup screen shows its progress again after a return from another setup screen.
- A setup error names the step that failed.
- Setup no longer asks for storage space for bundled extensions it will skip.
- Reinstalling the C/C++ toolchain from a GitHub release counts its files already installed when it checks for storage space.
- A restart of the editor's server no longer leaves the previous editor process running when its record file could not be written.
- When another app holds the editor's port at startup, the editor says so and returns to your settings and sign-ins at the next start instead of losing them for good.
- Starting the app no longer removes the files of a toolchain download or install that is still in progress.
- Reading a device folder no longer keeps the processor busy while the app that provides the folder has no data to give.
- A notice says so when a save finds that another app changed the file in the device folder and the device's version is kept beside it as `<name>.device-<time>`.
- A notice says so when a device folder holds a newer version of a file than an edit that never reached it, and the app's edit is kept beside it as `<name>.local-<time>`.
- A file another app deleted from a device folder while an edit made in the app had not reached it is put back with that edit at the next open of the folder, instead of at the one after.
- A delete in a device folder that gives up waiting for another write is reported as not deleted, not as a file another app changed.
- A delete in a device folder that gave up waiting for another write no longer keeps its folder from being deleted later.
- A folder renamed or moved in a device folder that does not reach the device is reported once, with each file edited in it just before, instead of twice or not at all.
- Choosing a recent device folder whose permission was withdrawn no longer blocks removing its local copy in Manage Device Folder Storage until the app restarts.
- With a device folder open, Open Folder > In the app's storage starts in `~/projects` instead of in the folder that holds the app's copies of device folders.
- Returning to the app no longer reloads the editor a second time when it finished loading while the app was in the background.
- The browser's return to the app after a sign-in is accepted once; a repeat of the same return is ignored.
- The Jupyter extension's kernel picker lists its kernels, so notebook cells can run.
- The description of the C/C++ toolchain names clangd beside clang and lld.
- The editor server's log files keep recording after one failed switch to a new file.
- The process count in the status bar no longer shows a reading dated in the future as current.
- The app's log files and crash reports no longer record a password inside a URL, or the editor's internal run key from a page message.
- A Markdown preview or an extension's view can no longer read the editor's internal run key from a temporary file.

## [1.8.0] - 2026-11-09

### Added

- Add the Codex toolchain, which installs the `codex` command, to the Toolchains screen. The first-run picker does not offer it.
- The Codex toolchain is a 134 MB download and 360 MB installed.
- Start the Codex extension's engine from the Codex toolchain, because the engine the extension ships cannot run on Android.

### Changed

- The Java toolchain is OpenJDK 25 instead of 21, at 69 MB to download and 192 MB installed, up from 64 and 186.
- A Java 21 installed earlier keeps working until it is removed and installed again.

### Fixed

- An update removes the ICU libraries an earlier version left on the device, about 38 MB.

## [1.7.0] - 2026-11-07

### Added

- Add `clangd` to the C/C++ toolchain, so the clangd extension works on C and C++ files.
- The C/C++ toolchain is an 80 MB download and 280 MB installed, and needs installing again to get `clangd`.

### Fixed

- Keep the editor origin reserved across backend stops and restarts, using an app-private socket for each editor run.
- Restrict editor credentials and workspace resource access to the reserved IPv4 origin.
- Cancel stale server starts and clean up bootstrap processes when launch preparation fails.
- End a verified surviving editor before moving away from an occupied public port.
- Serialize device-folder mutations across overlapping grants and report files that did not reach the device.
- Stop retired directory watchers from registering after their synchronization session ends.
- Preserve installed toolchain files during failed replacements and keep interrupted installs available for Retry or Remove.
- Keep first-run toolchain queues progressing after their screen closes.
- Prevent delayed workspace lookups and navigation consent from affecting a newer editor page.
- Preserve existing backup files and long filenames during atomic writes.
- Keep cache and toolchain cleanup anchored inside app storage and close remaining descriptors after a close failure.
- Distinguish an explicit terminal `LD_PRELOAD` setting from the same text inside another value.
- Retry the welcome page's secondary sidebar alignment after a workspace-state write fails.
- Honor offline package downloads, the Android NDK root setting, and backslashes in device-launch UI dumps.
- Reject device-folder reads that overlap saves and retry deferred saves without blocking later edits.
- Stop a folder's write-back loop from using a full CPU core after a newer open takes over the folder.
- Retry pending settings migrations after interrupted setup without removing later user preferences.
- Validate the opened file before serving workspace resources, preserving regular-file symlinks and cache behavior.
- End a composing word in the editor when the screen turns.
- Setup that stops on a symbolic link in its way names the path, not only the tree that is incomplete.
- The setup notification no longer says unpacking only happens once, in every language; it runs again after each update.
- A device folder that is still syncing is reported in the app's language instead of an English sentence.
- Setup that finishes while the app is in the background starts the editor when you come back, not from the background.
- The first-run failure message scrolls and the Retry button stays below it, so a long message no longer runs under the button in landscape or at a large font size.
- The first-run failure message says that reinstalling the app deletes the projects stored inside it, instead of only suggesting a reinstall.
- Keep the caret in view when arrow keys move it in a text box without moving focus out of right-to-left and mixed text.
- A terminal `ssh` reads `~/.ssh/config`, uses the default key and saves known hosts, as the user guide describes, instead of looking in a path that does not exist on Android.
- A delete, a new file or a rename in a device folder waits up to ten seconds for another folder of the same provider to finish writing, instead of being refused at once.
- Reinstalling or updating a toolchain over HTTP asks for one installed size plus its largest file of free space, not the first-install figure.
- The status bar's right-hand entries (line and column, indentation, encoding, line ending, language) stay reachable on a narrow touch screen: the row scrolls with a finger instead of clipping them (#594).

### Changed

- Keep device storage tests compatible with Android's hard-link restrictions.
- Clarify which clients stop trusting a system root CA turned off in Android Settings (`git`, Python, Ruby, and the bundled Node.js) and which still trust roots in their own built-in lists (`pip`, extension-host `fetch`/WebSocket, and Java 21).
- The extension version check refuses a shallow clone, and the build requires every `scripts/test-*.py` to run in both the lint and release workflows.
- The release workflow refuses a tag whose commit is not on main.
- Log the storage a first run used, its filesystem and the pre-flight's estimate, so the extraction margin can be checked on a real device.

## [1.6.0] - 2026-10-28

### Added

- A play button in the editor's title bar runs the open JavaScript, TypeScript that Node runs without a build, Ruby, Java, C, C++, `.sh` or `.bash` file in a terminal, as Python files already had.
- Running a Ruby, Java, C or C++ file whose toolchain is not installed offers the toolchains screen.
- A finger can drag the caret: touch it or just under it and drag sideways, and it follows, with the text scrolling at the editor's edge. A drag that starts up or down, or with text selected, scrolls as before.

### Changed

- The Get Started walkthrough has two more steps, after the theme: opening a folder from the phone's storage and running a file.
- On Android, File > Open Folder, Ctrl+K Ctrl+O and the Explorer's Open Folder button ask whether the folder is on the device (Android's picker) or in the app's storage (the path dialog).
- The Java toolchain is OpenJDK 21 instead of 17, at 64 MB to download and 186 MB installed, up from 56.5 and 160.
- A Java 17 installed earlier keeps working until it is removed and installed again.

### Fixed

- Keep the editor and terminal within narrow screens after toggling the side bar.
- Open terminal links that wrap across rows without failing during highlight preview.
- Exclude upstream repository configuration files at the root of each bundled extension, keeping runtime files and licenses.
- Preserve external device-folder edits when provider metadata is missing or unchanged.
- Hold back and retry a second save of one device document reached through overlapping device-folder grants, instead of setting aside an in-flight write or letting two interleave.
- A device-folder deletion sets the file aside and checks its content first, so an edit made meanwhile is kept.
- Authenticate the editor listener before sending its connection token or adopting a saved session.
- Bound editor health checks even when a listener sends headers or body bytes slowly.
- Stop editor processes that finish spawning after shutdown begins or lose their bootstrap before recording ownership.
- Keep named device-folder aliases and cleanup inside their original mirror directory.
- Redact editor ownership secrets from diagnostic output.
- Preserve musl signal validation, handler output, and errno in the CLI compatibility preload.
- Improve contrast for small text on the documentation site.
- Report the required Node.js version before running TypeScript-based self-checks.
- Load the language-detection CPU backend in browser workers without requiring CommonJS.
- Detect a stopped adopted editor even when another process answers its health URL.
- Reload the editor when an adopted server changes during readiness checks.
- Honor empty Android trust stores and keep raw system roots from overriding certificate removals.
- The terminal exports `REQUESTS_CA_BUNDLE` and `CURL_CA_BUNDLE` only when the managed CA bundle exists.
- Preserve visual arrow-key movement in right-to-left and mixed text without moving focus out of text fields.
- Preserve existing SSH public files and keys imported during key generation.
- Stop failed or interrupted SSH generation before cleaning its temporary output.
- Keep device conflict copies and fallback timestamp updates inside their selected device folder mirror.
- Keep newer folder and workspace configuration when earlier reads finish.
- Stop extension-host startup after its connection is disposed.
- Load webview resources from every active workspace member.
- Read startup settings for the final workspace selector in the page URL.
- Refuse redirected device-folder upload sources before opening or truncating provider documents.
- Keep Python runtime repair pending when the packaged standard-library root cannot be read.
- Redact unfinished quoted passwords through the end of their diagnostic line.
- Reject stale sign-in bootstrap metadata before it reaches a replacement editor document.
- Preserve GNU and XPG error-string return values and buffer limits in native compatibility libraries.
- Prevent a delayed server-log page from replacing a newer editor or recovery screen.
- Resolve device-folder filesystem aliases before selecting their synchronization watcher.
- Keep the composition caret at the requested character offset across line breaks.
- Account for activity-bar insets and item gaps when choosing overflow actions.
- Restore closed workspaces from either supported loopback host.

- Use accurate device-folder recovery messages in every supported language.

- A failed write of the named-folder preference no longer raises an unhandled error.
- Increase toolchain action buttons to a minimum 48dp touch target.
- Correct the backup wording in the privacy policy, the compiler card on the site and the build command in the README.

- Recheck unsaved work and workspace identity before reopening a device folder by name.
- Preserve newer carried-editor records when an earlier reopen is canceled or fails.

- Preserve a closed workspace when an earlier recovery lookup finishes.
- Publish adopted server ownership and its watchdog before Stop can retire them.
- Attribute heap-limit death counts to the value used by the process that ended.
- Keep debug environment changes local when a terminal is reused.
- Retry server startup when the editor cannot bind its listener.

- Protect device-folder copies used by workspace members and restored editors before filesystem access.

- Keep toolchain downloads cancellable when concurrent install or removal requests overlap.
- Retain Play download subscriptions until every requested toolchain settles.
- Match toolchain cards to the current HTTP transfer when delayed progress or failure reports arrive.

- Match the editor's final workspace URL selector before remembering or adopting a device folder.

- Setup reports a bundled file that is listed but cannot be opened, and offers Retry.
- Managed settings preserve commented examples while updating active values.
- Reinstalling an app with unchanged version labels refreshes bundled files.
- Older app-owned Claude terminal wrappers receive the current compatibility launcher.
- Setup retries show the current failure cause without an outdated or empty step label.
- Removing an old device-folder copy retains pending saves created after a new folder grant.
- WebSocket proxy upgrades send the target host while retaining authentication and header encoding.
- Process details classify interpreter entrypoints without mistaking input paths or flags for language servers.
- Resource files with literal question marks retain their correct MIME type.
- Download filenames honor supported character encodings and fall back for unsupported encodings.
- Duplicate blob downloads preserve the active save, and revoked previews release their captured bytes.
- Device-folder copies and sync records survive revoked permissions until explicitly removed.
- Removing a device-folder copy always requires confirmation and preserves copies used in the current session.
- Device-folder removals refuse queued requests and ignore expired native confirmations.
- Removal timeouts report an unknown outcome without retrying the request.
- Setup file replacements preserve files linked through a leftover temporary path.
- Python repair remains pending when its standard library cannot be copied.
- Project shortcuts retain their previous directory when the replacement target is a file.
- Older entries of the app's own bundled extensions gain builtin status while preserving profile metadata.
- A reload after the editor has been in the background keeps the unsaved-work confirmation.
- Complete IME text commits survive latched Ctrl or Alt in the editor.
- Plain Enter consumes the key row's Shift latch while preserving physical modifiers.
- A stale navigation cancellation retains the newer loading cover.
- Sign-in callbacks preserve literal percent characters in extension URI components.
- Native addon file copies reject overlapping ranges before modifying the file.
- CLI compatibility waits handle large and invalid timeouts without integer overflow.
- Diagnostic exports redact quoted passwords containing escaped quotes.
- Repeated crashes preserve existing logs when their filename budget is exhausted.
- Recent-folder eviction retains permissions reacquired by a replacement screen.
- Folder removal retires its sync records and permission before a new grant.
- An interrupted removal of a device-folder copy is finished by the next launch.
- Device-folder deletes retain replacement files and pending saves when document IDs are reused.
- Pending child saves retry temporary failures after a directory rename without repeating completed uploads.
- Mirror cleanup retains named paths and opening markers after folder permission is reacquired.
- Settings and notification popups fit short windows and use the space left by hidden title and status bars.
- Resizing or moving a panel in a short window preserves its height across position changes and reloads.
- Toggling the status bar while it is temporarily hidden keeps the chosen visibility when the window grows.
- Moving the editor to a display with a different density preserves its session and rebuilds the key row at the new scale.
- The Get Started walkthrough names C/C++ among the toolchains that install on demand.
- The Settings editor fits a phone-width screen: its list no longer runs 131 px past the right edge at 411 px, and the window it opens in no longer ends past it either.
- The Accounts and Manage buttons stay reachable in the activity bar on a phone in landscape: views that do not fit move into the overflow menu.
- On a phone in landscape, the title bar and the status bar are put away while the keyboard is up, so the editor shows four lines of code instead of one.
- On a phone in landscape, an open terminal panel is put away when the keyboard comes up unless it has the focus, so the editor keeps its four lines.
- On a phone in landscape, a terminal panel put away for the keyboard comes back at its size when the keyboard goes down.
- On a phone in landscape with the keyboard up, Ctrl+J and Ctrl+backtick show a panel that was put away instead of closing it unseen.
- On a phone in landscape, a panel shown or focused while the keyboard is up returns at its height when the keyboard goes down, not at its minimum.
- The Python extension is allowed the editor APIs it declares, so it finishes activating instead of failing at its first test API.
- The process count warning appears from 10 processes instead of 6, so one open file and a terminal no longer raise it.
- The process count warning no longer calls the idle count a target.
- Stopping the editor also ends its surviving server when the bootstrap has already exited.
- Stopping the editor ends a bootstrap process that ignores the stop signal.
- A failed SSH key generation keeps a public key file that was already there.
- Sign-in returns retain their original request identity until the editor page changes.
- A sign-in return without the secret the editor registered for it is refused.
- A sign-in started before the editor page has finished loading waits up to 30 seconds for it, then reports a failure.
- Ctrl or Alt latched on the key row applies to the next key typed in the editor when focus moves there after the latch.
- Python package build failures explain the optional C/C++ toolchain and Android dependency requirements.
- App updates preserve older bundled extension versions still used by named profiles while updating the default profile.
- App updates install a bundled extension's new version for the default profile even when a named profile has its own copy of it.
- App updates move a named profile's entries for the app's own extensions to the new version and remove the old copy.
- Device-folder cleanup retains unrecorded workspace files, including names ending in `.vscodroid-partial`.
- Device-folder opens remove a `.vscodroid-partial` entry that only repeats the start of the file beside it.
- Device-folder imports preserve local edits made while the provider is being read.
- Device-folder imports retain distinct local copies when sync history is missing or unreadable.
- Device-folder cleanup verifies provider bytes before upgrading older sync records.
- Device-folder deletes verify provider content and retain unknown, changed or unreadable files.
- Queued deletes retain their original provider baseline until a directory rename succeeds.
- Device-folder cleanup and replacement compare recorded files by content, protecting edits with unchanged size and timestamps.
- Successfully saved files stay deleted when removed on the device and the folder is reopened.
- Files fetched from incomplete device-folder listings remain writable while unread documents stay protected.
- Incomplete listings and failed record replacements retain the previous sync history.
- Device-folder sync rejects downloads shorter than the provider's reported size and refuses ambiguous lookups.
- Pending files and folders follow directory renames, including provider-normalized names.
- Device-folder upload recovery supports filenames containing line breaks while preserving older recovery paths.
- Saving a file ending in `.tmp` or `~` updates its device folder without reopening it.
- Device-folder sync stops recursive provider loops and bounds excessively deep directory trees.
- Conflict copies use free names so later device-folder syncs retain earlier copies.
- Symbolic links no longer trigger a misleading save-failure notice in device folders.
- Device-folder directory deletes preserve descendants added or changed on the device since the folder was opened.
- Device-folder saves preserve both copies and report a failure when the upload recovery record cannot be written.
- Device-folder saves and new files made just after a folder rename reach the renamed folder.
- A device-folder save or new file whose folder the device lacks is reported.
- Device-folder sync overwrites neither side when it cannot first set a conflicting copy aside.
- Device-folder sync protects documents in directories the provider could not list.
- Reopening a device folder rejects stale saves, deletes and watcher callbacks from the previous sync.
- Device-folder sync no longer skips a folder rename when the renamed folder is deleted before the sync runs.
- Replacing a file with a folder, or a folder with a file, in a device folder takes effect on the device when the original is deleted from the terminal.
- Reopening a device folder reclaims abandoned temporary downloads while retaining active copies and existing workspace files.
- Opening a device folder during an active save or delete reports that the folder is busy instead of waiting for the provider.
- A device folder that is busy when it is opened again leaves the folder already open saving.
- Device-folder saves, deletes and renames that arrive while another write to the folder is still going wait up to two minutes for their turn instead of being dropped.
- A file and a folder that share a name between the device and the editor no longer make every open fail.
- When a file and a folder share a name between the device and the editor, the device's keeps the name and the editor's is set aside as `.local-<time>` and, once the folder has a readable sync record, sent across.
- An unchanged file in the editor that the device replaced with a folder is removed instead of set aside.
- A device folder listing that the provider has not finished loading no longer removes files from the editor or creates them again on the device.
- A device-folder import refuses to install a copy if a parent directory is redirected by a symbolic link during the read.
- Generating SSH keys preserves an existing private key whose public file is missing and explains how to recover the public key.
- Toolchain installation rejects packs with a missing payload directory or required binary instead of marking them installed.
- Toolchain installation and cleanup preserve unreadable installation records.
- Toolchain recovery retains installation markers until all named paths are settled.
- Toolchain removal refuses paths reached through redirected parent directories.
- Asset extraction and toolchain file copies refuse a destination reached through a redirected directory.
- App updates preserve nested user preferences when removing migrated defaults.
- Retired extension cleanup preserves platform-specific gallery installations.
- Legacy server cleanup unlinks symbolic links without deleting their targets.
- Device tests stop before clearing app data when the build or installation fails.
- Device launch checks count only the requested application's Node processes.
- Native addon verification rejects scans containing only unsupported addons.
- Wheelhouse generation accepts relative and external output paths.
- Cancelling a toolchain install no longer deletes a pack during a copy.
- A Play-delivered toolchain install is refused while a pack removal is pending.
- Late callbacks from an old editor server no longer clear its replacement's readiness, restart it or display obsolete heap warnings.
- Building from source retries interrupted bundled-extension extraction instead of accepting a partial extension directory as verified.
- Building from source stops when a Python dependency library's SONAME differs from the name the build ships it under.
- Building from source no longer stops at a dangling Termux link in pip's CA bundle.
- Building the server from source compiles the Copilot extension once more when the first run leaves its SDK entry missing, instead of failing at packaging.
- The server built from source includes the Copilot SDK's definitions and builtin-skills directories, which it lacked.
- A Ruby script can `require` a gem it installed, because the interpreter now starts with RubyGems loaded.
- A Ruby installed earlier starts with RubyGems loaded from the next launch.
- A gem with a native extension that needs no other library, such as `bcrypt`, builds when the C/C++ toolchain is installed: the Ruby toolchain now carries the headers it compiles against.
- A Ruby installed earlier must be removed and installed again to get the headers that native gem extensions compile against.
- The terminal no longer pins the command line over the first lines of its output: terminal sticky scroll is off by default, and can be turned on in Settings.
- Builds retry the downloads from raw.githubusercontent.com when it answers with a rate limit.
- A device folder whose provider lists two documents under one name no longer uploads one document's bytes over the other's, with no copy kept, when the mirror copy is newer.
- JDK commands started from terminals, extensions or build tools receive the app's directories and required JVM options.
- Reinstalling Java removes its obsolete install root; existing Java 17 installs are labeled accurately.
- Cancelling a sideloaded toolchain download no longer removes a Play pack; ZIP installs remain available while Play removes its copy.
- Toolchain downloads give no disk credit for the files of an install that is a different build, such as Java 17 under 21.
- Java toolchains omit commands unsupported on Android.
- Uninstalling Java or Ruby removes their bundled notices.
- Nested bash sessions preserve Bundler options and avoid duplicate toolchain PATH entries.
- C/C++ programs that call `tmpfile()`, `getpwuid()` or `getpwnam()` get app paths for temporary files, home and shell.
- Java, Ruby and C/C++ installed earlier get the fixes for unsupported commands, bundled notices and C/C++ headers after they are removed and installed again.
- Sign-in attempts that never launch no longer occupy a request slot indefinitely.
- Sign-in failures distinguish an editor that is not ready from a request that was never issued.
- Release builds reject ambiguous version declarations.
- Webview resource requests refuse the app's private stores and the credential folders of common developer tools, and a workspace that is or contains one is not published to the webview.
- A link in a rendered document that names the retry or copy-diagnostics control no longer replaces a running editor with the starting page.
- A very long address no longer crashes the app when a Microsoft sign-in address is opened.
- An app that starts VSCodroid with an extra the app cannot read no longer crashes the launch.
- `window.open` accepts a URL object as well as a string.

## [1.5.0] - 2026-10-14

### Added

- The screen shown when the editor server could not be kept running now shows the last lines of the server log, including how each attempt that exited or failed to start ended, and offers Copy Report. The reason was written only to a file the editor could reach, and the editor was what had failed to open.
- Opening a phone folder such as Documents with File > Open Folder or Add Folder to Workspace now warns, once per folder each time the editor server starts, that Android hides the files other apps saved there, and offers **VSCodroid: Open Folder from Device**, which shows them; Don't Show Again silences it for that folder.
- **VSCodroid: Open Folder from Device** is offered in the remote indicator menu and the empty Explorer as well as the Command Palette.
- **VSCodroid: Copy Bug Report** opens the bug report in an editor, to check before copying it into an issue.
- Bug reports list the app's recent exits as Android recorded them, such as an ANR or a low-memory kill, and each renderer death the app recovered from.
- **VSCodroid: UI Scale** sets the size of the whole interface, up to 150% where the screen has room, and keeps it across restarts.
- The terminal runs programs stored in the app's own storage, such as compiled programs, `#!` scripts, Git hooks, `git submodule`, npm's `.bin` commands and the commands pip installs into a virtual environment. Setting `LD_PRELOAD` to `null` under `terminal.integrated.env.linux` in the Settings editor's Remote tab turns this off.
- The key row has a last page of quick actions: Command Palette, Quick Open, the terminal, the side bar, the bottom panel and Save, one tap each.
- The app installs on Android 11 and newer; it needed Android 13.
- A C/C++ toolchain, installed from the toolchains screen like Ruby and Java, gives the terminal `cc`, `c++`, `gcc`, `g++`, `clang`, `clang++`, `ld` and the LLVM binary tools, and lets pip compile a package's C extension. It is 74 MB to download and needs the terminal's exec interceptor, so it does not work with `LD_PRELOAD` set to `null`.

### Changed

- The editor is now Code - OSS 1.139.1, up from 1.133.0.
- The editor no longer carries Windows, macOS, x86 and desktop Linux helper programs that cannot run on Android, which saves about 20 MB of storage on new installs and updates alike.
- Left and Right from the trackpad or a keyboard with arrow keys do not move the caret in a number box such as a number setting, which keeps them from moving focus out of the box at either end; Home, End and a tap still move it.
- A tap on a read-only file, such as one set with File: Toggle Active Editor Read-only in Session or `files.readonlyInclude`, moves the cursor without raising the soft keyboard.
- A save to a device folder whose version of the file changed since the editor last read or wrote it, and cannot be read or set aside, as on a network folder that is offline, is held inside VSCodroid with a notice. It is tried again after 30 seconds, then at waits that double up to 5 minutes while the folder is open, and where the folder reports file times opening the folder tries it again too. The hold is in memory only. A write that simply fails shows a notice and is not held.
- Holding a key row key that has no alternates, such as Tab or Esc, presses it when you lift your finger rather than after the long-press delay; Ctrl, Alt and Shift still switch at the delay.
- A terminal focused from a tap outside it, such as its tab in the panel, opens with the soft keyboard down until it is tapped, as a file opened from the Explorer does; one opened with Enter after typing in the Command Palette keeps it up, and the keyboard is up once a file opened that way from Quick Open, or created with Enter in the Explorer's New File box, has loaded.
- The extra key row steps away once you type a character on a hardware keyboard, so a soft keyboard kept up beside one no longer costs the editor the row's height, and comes back when a finger lifts after touching the app's own screen, such as a tap in the editor.
- The process monitor expects three background processes at idle instead of five and warns above six instead of eight, because the chat agent host no longer starts.
- The Java 17 toolchain is recorded as 160 MB installed, up from 156, to leave room for the next JDK build, so its install asks for 8 MB more free space.

### Removed

- Chat no longer offers the agent host's Copilot harness in its session picker, sessions created with that harness are no longer listed, and the settings `chat.defaultToCopilotHarness` and `chat.editor.preferCopilotHarness` have no effect. The Copilot extension is not changed by this.
- The chat agent host and its Copilot backend, two background processes that started with the editor, no longer start, which frees about 330 MB at idle.
- An empty terminal no longer suggests typing `copilot`, a command that cannot run here.

### Fixed

- The file watcher no longer aborts when one of its watches ends, which it did soon after the editor opened. After five restarts it stayed off, and files changed by a terminal, an extension or another app stopped appearing in the Explorer until the window was reloaded or the app was restarted.
- A commit from the soft keyboard of more than 64 characters, or with a line break before its end, such as text pasted from the strip above Gboard's keys, is inserted as one paste: code keeps its indentation, and about 4,700 characters no longer hold the editor for about a second.
- Signing in with a Microsoft account returns to the editor instead of stopping at a `Missing scheme` error, and its sign-in page opens without a confirmation prompt first.
- Git's credential prompt works for HTTPS remotes from Source Control, Git: Clone and the terminal, including the GitHub sign-in. Its prompt helper could not be started, so Source Control and Git: Clone failed on a remote that needed credentials and the terminal fell back to a plain text prompt.
- The `vscodroid` command, which opens files in the editor from a terminal, starts instead of answering "Permission denied".
- An app update no longer unpacks an unused second copy of a bundled extension, up to 29 MB for Python, beside any version of it installed from the Extensions view.
- The next app update removes such a copy that earlier updates left behind, when nothing lists it and the version installed from the Extensions view is on the device.
- After an update, the WebView's cache is cleared once, so a stylesheet or script the server changed without a VS Code version change is fetched again rather than served from an earlier build's copy.
- The editor starts on a device where Termux is installed and other apps' data directories are visible, as on some rooted phones. The bundled OpenSSL looked for its configuration in Termux's directory, was refused, and the server died before it could listen; it now reads a configuration file of its own.
- An update removes the chat agent host's Copilot runtime that an earlier version left on the device, about 175 MB.
- `jshell` from the Java 17 toolchain starts in the terminal instead of failing to launch its execution engine.
- Dragging the trackpad left or right and the key row's Home and End move the caret in text boxes such as rename, the Command Palette and find, and with PgUp and PgDn they work inside extension panels, instead of only in the editor and the terminal.
- Enter on Gboard accepts in the Command Palette, Quick Open and input boxes such as Open in Browser, where it often did nothing.
- Typing in the editor with a soft keyboard no longer adds reversed or repeated letters, or deletes the wrong ones, after the cursor moves, the editor regains focus or a keyboard suggestion is tapped; text such as `upgradessedargpu` could be saved.
- Moving the cursor with a key or a tap, or accepting one of the editor's suggestions with Tab or a tap, while the soft keyboard still underlines a word no longer makes the keyboard's next edit land where that word was; text such as `alpha delta charlie charlie` could be saved.
- Saving a file in a device folder no longer overwrites changes another app made to it while the folder was open: where the folder reports a different time or size for the file than the editor last read or wrote, and the content differs, the other app's version is kept beside yours as `<name>.device-<time>`. A folder over 64 MB whose provider changes file times on its own can also get such a copy of an unchanged file until each of its files has been read once after the update, 64 MB per opening.
- A save or a delete still being sent when its device folder is opened again no longer replaces or removes the device's version of the file if that open could not read it.
- Deleting a file in a device folder no longer removes changes another app made to it while the folder was open, where the folder reports a different time or size for the file than the editor last read or wrote and the content differs; the file stays in the device folder and a notice says so.
- In a device folder that reports no file times, a change another app made to a file before the folder was opened, which the editor did not show, is kept as `<name>.device-0` beside the file before the next save replaces it, and is no longer removed by deleting the file.
- Deleting a folder you renamed in a device folder no longer removes documents inside it that the editor never had, as when the provider could not list the folder when it was opened.
- In a device folder that reports no file times, a file you edit while the folder is being opened is no longer replaced by the device's older version at the next opening.
- Open Recent keeps a folder's name when the provider does not answer for it at one opening; the list showed the folder's document id until an opening that was answered.
- In a device folder that reports neither file times nor sizes, a file you edited starts receiving device changes again once both sides hold the same content, as it already did where sizes are reported.
- Opening a large device folder no longer fills the phone's storage: copying stops while about 150 MB is still free, and the files left out stay unchanged in the device folder.
- A device folder shows its own name in the Explorer and the title bar instead of a code such as `8e440ff38c8e`. One opened in an earlier version offers to reopen under its name, with its open files.
- The soft keyboard, once put away with Back or the navigation bar's hide key, no longer comes back when the file is scrolled.
- `npm install` installs the Android builds that Rollup, Rolldown, Lightning CSS and oxlint publish; without them Vite 8 stopped at "Cannot find native binding".
- The warning at launch about an outdated Android System WebView now appears below version 125, where Markdown previews and extension panels stay blank, instead of only below 105, as a dialog with an Update button shown once per WebView version.
- `npm` and `npx` start when another program runs them, such as `timeout`, `sh -c` or a tool that runs `npm install` itself, instead of failing with `ENOENT`.
- The process monitor's status bar item stays in place when an extension that runs in the page adds an unnamed status bar item of its own; the two used to share one slot.
- A swipe across the key row that starts slowly turns the page without pressing the key it started on, switching a modifier or leaving that key's alternates open.
- Two quick taps on a key row key press it twice instead of once.
- An Alt chord from the key row no longer leaves toolbar buttons on their Alt action, such as Split Editor Down in place of Split Editor Right, where a tap ran it.
- In text boxes and the terminal, Ctrl or Alt latched on the key row combines with the next letter on a keyboard that underlines words, as some Gboard versions do: Ctrl then C stops a running command instead of typing c.
- A key row chord typed in the terminal that opens a view, such as Ctrl then P, no longer deletes the last letter at the prompt on a keyboard that does not underline words, such as Gboard 18.
- A key row modifier no longer stays lit after a split-screen resize that interrupts a hold on it or a trackpad drag.
- Opening a folder, reloading the window and starting the app no longer show a white screen and then the light theme for a few seconds before the dark theme, except the first load of a folder that names a theme from an extension you installed.
- A folder's own settings, such as a built-in colour theme in its `.vscode/settings.json`, apply from the start of a load, the first time the folder opens included, instead of giving way to your settings for several seconds.
- Under a light theme, the status and navigation bars and the space the keyboard leaves while a folder opens or the window reloads take the theme's background instead of staying dark.
- A reload or a folder switch no longer shows the editor half dismantled, with its terminals emptied and its styles removed, for about half a second; the editor's background shows until the next page paints.
- Under a light theme the app also starts light: the setup screen and the "Starting server..." page take the background the editor last showed, and the launch screen is white from the second start after updating.
- Pressing Enter on Gboard with the cursor inside or at the start of a word no longer writes that word over the next line; text such as `ha1 = 1, aha1a2 = 2` could be saved.
- Backspace on Gboard right after Enter at the start of a line deletes the line break instead of doing nothing.
- Putting the soft keyboard away after tapping a word no longer opens the suggestion list over it.
- In the editor, Ctrl or Alt latched on the key row combines with the next letter, Backspace or space from the soft keyboard: Ctrl then P opens Quick Open instead of typing p. Text the keyboard commits in one piece while one is latched, such as a suggestion, is dropped and the latch is spent.
- A tap outside the text that leaves the editor or the terminal focused, such as on the Explorer or Search icon, puts the soft keyboard away, a slow or slightly sliding tap included; it could stay up, with typing going to the file or the shell behind the view.
- On a phone, a drag along the activity bar, a long press or a tap on a button that opens a menu, such as More Actions, no longer puts the soft keyboard away, so the menu stays open; a touch on a list such as the Explorer still does, because the list takes focus.
- With the terminal focused, a tap outside it no longer brings back a soft keyboard put away with Back.
- A suggestion list closes when a tap lands outside the editor; it stayed open over the view the tap opened, and a tap meant for a file in the Explorer could accept a suggestion into the editor.
- Gboard's suggestion strip follows the text when a tap or a cursor key lands at the same column of another line; it went on offering the old words, and picking one wrote over the text at the cursor.
- The light bulb's Code Action list stays open when tapped with the soft keyboard up; it closed again at once.

### Security

- The editor server's connection token is replaced on every server start except an adopted one, and the app neither sends it nor forwards webview requests to the server's port until the server is ready, so another app that takes the port while the server is down gets no usable token. A webview opened in that time waits up to four seconds for the server, and only two requests wait at once; the rest are refused at once.

## [1.4.0] - 2026-09-18

### Added

- Jupyter notebooks run. The Jupyter extension reaches a kernel in a Python virtual environment and installs `ipykernel` into it, instead of offering a Jupyter server install that cannot succeed.
- `pip install` of `numpy`, `pandas`, `pydantic-core` and `psutil` succeeds, from prebuilt Android builds pip is now pointed at. `pydantic` itself needs `pip install "pydantic<2.13"`, the range that matches the mirrored `pydantic-core`.
- pip prefers a package's newest release with a ready-made build over a newer one it would have to compile, which this device cannot do.
- A `pip install` that fails while building a package ends with a note that the device cannot compile C; asking for `tkinter`, `tk` or `turtle` says they are not included.
- Opening a Python file offers to install the Black Formatter extension, which brings its own copy of black and needs nothing installed with pip. No search in the Extensions view returns it, so it could not be found by looking.
- **VSCodroid: Toggle Extra Key Row**, in the Command Palette and the remote indicator menu, hides the extra key row until it is run again, for typing on a hardware keyboard.
- Long-pressing in the editor offers Select All beside Cut, Copy and Paste.
- Building the app from source now needs CMake. `./scripts/setup.sh` reports it missing before the downloads, and `REQUIRE_NDK=0` skips that check as it does the NDK one.

### Changed

- The Ruby toolchain is now Ruby 4.0, up from 3.4. It installs 37.6 MB rather than 35.7, from a 10.4 MB download.

### Fixed

- A long press opens the editor menu with the keyboard up or down, and it stays open. Tapping an item runs it, a submenu opens, Esc on the key row closes one level, tapping away closes the menu, and the keyboard stays where it was. The menu used to disappear about 60 milliseconds after it appeared, or not open at all with the keyboard down.
- Menu items that open a picker, such as File > New File..., open it on a tap instead of doing nothing, and a menu item no longer leaves the menu open behind what it opened.
- Menus no longer list keyboard shortcuts beside their items on a touch screen. The items run on a tap; the chord was width taken from a phone to advertise a key it does not have.
- Lists no longer overlap their own rows. Every row in the explorer, the search results, the command palette and a settings dropdown was drawn taller than the space it was given, so each one covered the top of the next: option labels in a dropdown stacked on each other, and tapping the lower edge of a filename opened the file below it.
- Editor tabs and status bar entries fit their strips again. Both were drawn taller than the area holding them.
- Enter on the on-screen keyboard confirms a new file name or a rename in the Explorer, and a Command Palette pick. It was ignored while the keyboard still underlined the last word typed.
- A word typed on the on-screen keyboard stays as typed when you then tap a toolbar or the side bar. It was written in again, reversed, so `xyz` became `xyzzyxzyxzyx`.
- Naming a file in the Explorer, or editing a list in Settings, no longer makes the keyboard rise and fall without end when the row sits low on the screen. The box you type in is now scrolled into view, and out from under a sticky folder heading that used to cancel the edit.
- The editor keeps a usable height in landscape with the keyboard up. The extra key row took the last of the space the keyboard left, so the file being renamed and the line being typed were both off screen.
- On a phone, showing a terminal closes the side bar, so the terminal's tabs and panel buttons fit on screen instead of running off its right edge. This follows the same `vscodroid.layout.autoHideSideBar` setting as opening a file, and a terminal nothing puts on screen leaves the side bar alone.
- A confirmation dialog fits a narrow screen. It was drawn wider than the screen and centred, so the button that proceeds hung off the right edge with a letter of it showing.
- Paste works again, in the editor, the terminal, the Command Palette and anything an extension pastes into. Copying put text on the device clipboard and pasting it back raised "Unable to read from the browser's clipboard", asking for a permission a WebView has no way to grant.
- An extension that opens a preview in your browser now opens one. Live Server and everything like it reported "Could not open the default browser" and left the address to be copied by hand.
- Signing in to GitHub no longer goes through a confirmation dialog first. The sign-in ends by opening github.com, and every address outside the extension marketplace was treated as untrusted.
- Tapping a link no app on the device can open now says so, and asking for a device folder where the system picker is turned off does nothing. Both used to close the app, taking the editor session with them.
- Interrupting a Jupyter kernel also interrupts the processes it started, including ones an earlier cell left running, and restarting or closing the kernel ends them instead of leaving them behind.
- Python, pip and the Jupyter kernel start faster: bytecode is cached, under the app's cache, so `python3 -m pip --version` takes about a third of the time it did.
- pip keeps its download cache under the app's cache, where Clear Caches and Android can free it, instead of in the app's files.
- A command `pip` installs outside a virtual environment runs, such as `black`, `pytest` or `httpie`. It installed and then refused to start. One installed while the editor is open works after switching away and back, in a new terminal.
- A command installed with `gem install` runs, the same way. It installed and was then not found.
- `npm install` run by an extension, such as Claude Code's Bash tool, gets the same platform override as in the terminal, so a package whose install script refuses Android installs there too.
- Commands Claude Code runs start. Every `bash` and `node` process it launched aborted with "stack corruption detected", on every Android version.
- Claude Code keeps working on Android 13 and 14 when it asks the system for something the sandbox refuses. The refusal reached it as a value it never asked for, and the next call it depends on ended the process.
- Extension sign-ins, such as GitHub for Copilot, and API keys that extensions store are kept when the app is closed or reloaded. They were held only in memory and had to be entered again every time.
- A sign-in finishing in the browser is accepted only for the request it answers. Another app on the device could read what marked a callback as genuine and answer one of its own.
- A browser sign-in returns only to VSCodroid. Another installed app declaring the same callback link could be offered the result in a chooser.
- A malformed sign-in callback is ignored instead of closing the app.
- A link to a file served on the editor's own address no longer replaces the editor with that file. A page opened that way from a workspace could read the editor's stored sign-ins and the app bridge, and the app stayed on it until force-stopped.
- Updating the app no longer follows a link out of the editor's extensions folder when it clears out an extension it no longer ships. A folder linked in from a project, by `npm link` or by hand, was emptied before the link itself was removed.
- Removing a toolchain no longer deletes files outside it through a folder you linked into its directory.
- First run asks for the space the unpack really takes. The reserve did not cover what the filesystem itself spends on 22,600 files, so a device could pass the check and run out part-way through.
- Opening a device folder from the editor's Open Recent, after the app had released its permission on that folder, now says the permission expired. It opened the local copy instead, which nothing synced back to the device.
- The editor is not reloaded when Android ends only the process that started its server. The server kept running and the page was still connected, but the reload restarted extensions and could drop an edit made a moment before.

## [1.3.0] - 2026-09-06

### Added

- A device folder holding one `.code-workspace` now opens as that workspace. Android's picker can only hand back a folder, so a workspace on device storage was reachable only by finding the file in the explorer and opening it from there.
- **VSCodroid: Open Recent Folder** is now on the remote indicator in the status bar. Typing its name into the Command Palette was the only way to reach the device folder picker, which is why people could not find it.
- The editor's interface now follows your phone's language: Chinese (Simplified and Traditional), Czech, French, German, Italian, Japanese, Korean, Polish, Portuguese (Brazil), Russian, Spanish and Turkish. Nothing to install, and a language nobody has translated the editor into stays English.
- The app's own screens are translated into those same languages, and Android's per-app language picker now lists them.
- VSCodroid's own commands, settings and the Get Started walkthrough are translated into the same thirteen languages as the editor.
- The user guide covers installing an extension from a VSIX file, and what running and debugging does and does not do on the device.
- The user guide explains why a Python package carrying compiled code cannot be installed, `pygame` among them, why `turtle` and `tkinter` are absent, and how to put a drawing on screen without either.
- The user guide covers the two Python surprises that read as broken installs: a command installed by `pip` that will not start, and a named time zone that raises.

### Fixed

- A device folder the app could not fully read is no longer deleted from your device with everything in it. Where a folder refuses to list one of its subdirectories, the editor shows that subdirectory empty; deleting it from the terminal deleted the real one on the device, taking every file the app had never managed to read.
- A sign-in can only be completed by the page the editor opened for it. Any app on the device, and any page in any browser, could answer a sign-in that was in flight: the app accepted a callback naming a sign-in it had started, and what named one was a number counted from one. A forged answer reached the extension that was signing you in and took the real answer with it, so the sign-in hung. Each sign-in now carries a secret only the editor's own page is given.
- A certificate authority you turn off in the device's trusted credentials is no longer trusted in the terminal. `git`, `python`, `pip` and `curl` went on accepting certificates issued under a root the rest of the phone had stopped accepting, because the bundle was built from the certificate files on the device rather than from the list the system actually trusts.
- A request through the app's proxy that a site answers by switching protocols fails instead of hanging for ever. Nothing was written back and nothing timed out, so whatever made the request waited with no answer and no error, holding a connection open at each end.
- A header carrying a byte outside plain ASCII reaches the site unchanged over a websocket. It was re-encoded on the way out, so a cookie or a signed value could arrive altered and the connection was refused with nothing to say a proxy had touched it.
- A toolchain the Play Store refuses to send now says so and moves on. The refusal was never reported, so the row sat on its last message for the rest of the session and every toolchain queued behind it was never even asked for.
- Stop really stops the server when it is pressed while the app is taking over one that was already running. The server was left running with nothing tracking it, and nothing afterwards could reach it.
- An editor that cannot start because the system refused the app its foreground service now offers the Retry page, instead of a loading screen that never changes and a launcher icon that does nothing.
- VSCodroid's own extensions come back if an older version let you uninstall one. The device folder picker, the toolchain screen and the editor defaults the app contributes all travel with those extensions, and once one was removed nothing put it back.
- **Serve on Network** finds a dev server bound to the phone's own address. A server started as `vite --host 192.168.1.50` was reported as not running at all, in the list and when the port was typed in, although it was already answering other devices.
- Python reaches HTTPS sites. The bundled interpreter loaded no certificates at all, so anything relying on OpenSSL's default trust failed to verify every site it tried: `ssl`, `urllib` and the scripts you write yourself. `pip` and `requests` were unaffected, each verifying against a certificate bundle vendored inside it. A certificate authority you installed on the device also reaches `pip` now, so a private package index behind one works.
- Holding Ctrl or Alt on the key row and typing a capital letter sends the chord you asked for. The capital lost its Shift on the way, so Ctrl+Shift+P opened Quick Open instead of the Command Palette, and every other Ctrl+Shift shortcut reached the wrong command.
- The alternates that appear when you hold a key on the key row go away with it. Turning the phone over left them floating over the keyboard, and letting the keyboard go left them over the editor, until you tapped somewhere else.
- A sign-in you finish while the editor is restarting now says so instead of hanging. The callback was handed to the loading page, which cannot receive one.
- A device folder opened twice at once no longer risks the file the second open skipped. Where two syncs of one folder met, the one that stepped aside kept no record that it had not read the document, so a later save could overwrite it.
- The key row notices again when the page takes a modifier it was holding, after a reply that never arrives. One lost answer used to stop it asking for the rest of the session.
- A file downloaded through the app's proxy is no longer reported as complete when the site it came from died halfway. The transfer either finished or hung with no error at all, depending on how the site framed it.
- A device folder you waited for is no longer lost when the server dies while it is being copied. The page the app puts up to carry the new folder could be stopped by the editor's own "changes you made may not be saved" prompt, because the app had not said the navigation was its own doing; cancelling it left the old folder open and the new one forgotten after minutes of copying.
- A folder opened after the editor's page has crashed several times comes back with its Android features working. The editor could be loaded over a rebuilt page whose bridge had not been restored, so Open Folder from Device, the toolchain screen, Open in Browser and every download quietly did nothing, with nothing on screen to say why.
- The editor no longer offers to uninstall VSCodroid's own extensions. Removing one took the device folder picker, the toolchain screen and the storage tools with it, nothing in the editor could put it back, and the only way out was clearing app data.
- `pip` and `pip3` are commands in the terminal. Get Started said "Python + pip: ready" and typing `pip` answered `command not found`, because pip ships as a library rather than as a program.
- A server the device cannot keep running now stops and offers the Retry page. Its five restart attempts were refilled every time it came up, so one that was killed seconds later could never use them up: the workspace reloaded every twenty seconds or so for as long as the app was open, with nothing on screen to say why.
- A file you delete from a device folder no longer comes back silently. When the folder refused the deletion the answer was thrown away, so the file left the editor, stayed on the device, and reappeared the next time the folder was opened.
- The phone screen keeps more of itself for the editor: breadcrumbs, sticky scroll and the layout buttons are off by default, and the tabs, status bar, side bar headings and file lists are a size a phone can read. All of them can be turned back on in Settings.
- Extensions that fetch data over the network work again, and those requests are no longer sent in the clear. Every request inside the app passes through a local proxy that ignored the address's scheme, so an `https` address went out as plain `http` on port 80: servers answered with a redirect back to the secure address instead of the data, and whatever the request carried travelled unencrypted.
- A file you create in a device folder no longer multiplies. Where the folder's provider stored it under a different name, because of a character it will not keep or a name already taken, the app's own copy kept the name it had asked for. Every later open then fetched the stored name as a second file and uploaded the original again as a third, one more on every open. The app's copy now takes the name the folder actually gave it.
- `python3 -m venv` creates an environment with pip in it. The wheel pip is installed from was not bundled at all, so every environment stopped part-way and reported nothing but a child process's exit status. A second fault hit environments created from inside an already-active one: the note venv writes of where Python lives pointed at the active environment, which holds no standard library of its own.
- The keyboard tips no longer offer a pair of shortcuts for changing font size that this build does not have, and name the two settings that do it instead.
- Running and debugging a file works on the device. A launch configuration started a session, put the debug toolbar up and then never ran the program, with nothing on screen to say why. The editor built its terminal command around `/usr/bin/env`, which Android does not have, and behind that the debug adapter started its own helper processes with an environment too small for this device's Node to start under.
- A file you changed on the device is no longer overwritten when the app reopens the folder after an upload was cut short. The app took its own record of the unfinished write as proof that nothing else had touched the file, and replaced it. The check now reads both copies rather than trusting the size the folder provider reports, so a document the interrupted write had emptied is recognised instead of leaving a spare copy of the file in your folder.
- A file you copied in a file manager is no longer opened and read when the editor asks for the clipboard. The check meant to prevent it tested the clip's declared type, and a copied text file declares one that passes.
- Extensions show in Chinese on a Chinese phone. The editor was translated but every extension's commands and settings stayed English, because the language the editor announced was spelled the way the translation packs are named rather than the way extensions name their own translations.
- A setting you change in the Settings editor's Remote tab stays changed. The pass that removes the app's own old preferences was meant to run once and ran on every launch, so it deleted a matching setting you had written yourself.
- A file on your device is no longer overwritten by a later save when the app could not read it while opening the folder. The refusal protected it only for as long as the sync ran.
- Deleting a folder from the terminal no longer takes the `.git` or `node_modules` the app never copied into its own local copy.
- The Retry button survives a crash. If the editor's page crashed after the server had given up, it was replaced by a connection error with no way back.
- Opening a device folder waits for the editor to be ready, instead of loading a connection error when the server stopped during a long copy.
- The page shown when the server gives up can no longer be held back by a browser prompt, which left the app with no control able to start it again.
- A setting you change is the one that applies. The app wrote its own preferences into a file the editor ranks above your settings, so changing the theme, word wrap or the minimap in Settings did nothing, with no error to say why. Those are defaults now, and an existing install has the old overrides removed once.
- A folder you closed stays closed on the next launch. It was only remembered as closed for as long as the editor stayed open.
- Opening a second window reuses the editor's own window. It handed the editor's address to the device browser, which answered Forbidden, and left a blocked-popup message over the editor.
- The setting that closes the side bar when you open a file can be changed in Settings. Its row offered only an "Edit in settings.json" link while its own description told you to set it there; it is now a choice of auto, on or off, with auto following the screen.
- A setting you change in the Settings editor is no longer overridden by a preference a much older version of the app wrote and nothing ever removed.
- Translated string bundles are written only after every language has been fetched and checked, so an interrupted build cannot leave the app holding two VS Code versions of them at once.
- A toolchain install that runs out of storage while unpacking now says so. It reported a download failure and asked you to check your connection, so the retry was on wifi rather than on free space.
- Reinstalling a toolchain over one you already have reserves the space the unpacking actually needs, instead of passing the check and running out of disk after the download.
- A toolchain install interrupted by the system is repaired on the next launch, and an install that finds nothing to install no longer discards the record of an earlier one.
- The local copy of a device folder can be reclaimed again after a copy was interrupted. A half-written file the app left behind counted as work the device folder did not have, so removing the copy was refused with a warning that it held files which are not copies.
- Repairing an upload that was cut short no longer copies a large device file into the app's own storage. The size limit that keeps large files out was applied after that step instead of before it.
- A toolchain install the system stops part-way through no longer leaves its half-copied files behind with nothing able to remove them; the next launch gives the space back.
- The first-run progress screen no longer reports Failed for a toolchain that another install is already putting in place.
- Sizes are counted the way your phone counts them. Every figure the app showed divided by 1,048,576 and wrote MB, including the one asking you to free space, so freeing exactly what it asked for left you about 5 percent short and it refused again. Nothing grew: the same files now read about 5 percent larger.
- An Escape the editor leaves unhandled is no longer handed back to Android. Some keyboard layouts answer it with a Back press, which sends the app to the background mid-keystroke.
- Opening a workspace file no longer costs a filesystem check on every resource the editor loads, and a workspace file that is briefly absent while it is saved no longer cuts off every resource beside it.
- The address of the page is no longer written to the system log on every load. It carried the full path of the folder you had open.
- Edits made in a workspace opened from a device folder now reach the device. Nothing was syncing them back, so they stayed in the app's private copy with nothing on screen to say so.
- A workspace is reopened on the next launch and survives an editor crash. Both dropped you into the default folder, and opening a workspace file looked like it had loaded an empty project.
- A folder whose own name ends in `.code-workspace` opens as a folder. It was sent to the editor as a workspace, and an unreadable workspace opens an empty window, which every later launch reopened because the folder had already been remembered.
- An extension webview's resource requests inside such a folder stop at the folder itself. The root published for it was the folder above, so files sitting beside the folder you opened could be served too.
- Closing the folder now survives an editor crash. It reopened the workspace you had just closed.
- A file changed on the device is no longer replaced by the editor's copy when the sync record cannot account for it. The device version is set aside beside it first, and the write is held back if it cannot be read.
- Installing a toolchain again after one failed part-way now asks only for the space the copy needs. The check charged for bytes the new copy was about to write over, so a device already holding most of the tree was refused every time.
- The badge that says a modifier is still held is readable against the row it sits on. It was drawn in the accent blue, which this project's own contrast rule counts as too faint for text that size.
- The bug report no longer says credentials were removed. It names which shapes are replaced and asks you to check, because a secret that arrives as an ordinary word cannot be told from one.
- A file deleted in the editor that the editor had never read is kept in the device folder, and the notice now names it. It was kept only while the device could be asked: a lookup that failed counted as "already gone", and only an unread folder had a guard of its own.
- An install that copies a toolchain and then cannot record it no longer leaves the copy behind. Roughly 155 MB stayed with nothing able to name or remove it, on the full disk that caused the failure.
- A heap ceiling set in settings is read past strings and comments. A glob such as `**/*.log` in an earlier value swallowed the setting, and one commented out could be applied instead.
- A sign-in waiting for its callback is no longer dropped by a single address naming many requests. The record filled and evicted the entry the sign-in in flight was waiting for, and it hung with no message.
- First-run setup writes its unpack to the medium before recording the run as finished. Losing power in that window left the app marked set up with the tail of the unpack missing, and nothing looked again.
- Leaving the editor while a device folder is opening no longer leaves a file watcher running on the folder you closed. It kept writing the mirror back to the device for the rest of the session, and nothing could stop it.
- The soft keyboard stays down until you tap into text. Opening a file, or the Explorer, used to raise it over half the screen.
- The activity bar is narrower, and on a phone the file tree closes when you open a file. Opening a file from the tree left the editor 193dp of a 411dp screen and now leaves 375dp. `vscodroid.layout.autoHideSideBar` turns the closing off; it is on for phones and off for tablets.

### Changed

- A patch file whose name the manifest cannot key now fails the build. It was applied to the server tree and then left out of every check that tracks patches.

## [1.2.0] - 2026-08-24

### Added

- Toolchain commands now work when a program calls them, not only from bash. Tasks, `make` recipes and extensions previously failed on a correctly installed toolchain.
- Device folder copies can now be listed by size and removed one at a time. Removing one that holds files not on the device deletes them, so it asks first.
- The editor server's memory ceiling is now settable from settings. It is clamped to what the device can hold, and turns itself off after repeated crashes.
- git now trusts certificate authorities you installed through Android Settings. The bundle is rebuilt at launch when that store changes; pages in the editor still use system roots only.
- Bug reports now carry the server's own output. The report always had a section for it, and nothing ever wrote the file it reads, so it was always empty.
- The gesture trackpad now offers four accessibility actions to move the cursor. A drag was the only way to send an arrow, and a screen reader cannot drag.
- Long pressing a key through a screen reader now opens its alternate characters. The layer needed a finger held on the key, so `'` and `\` were unreachable.
- Ctrl+Enter and Alt+Enter now work from the extra key row. The soft keyboard reports Enter as an edit rather than a key, so a latched modifier was spent on a plain newline.
- A closing parenthesis is reachable by long pressing the `()` key. Nothing else on the row could type one.
- The Toolchains screen has a Command Palette entry, **VSCodroid: Manage Toolchains**. The launcher icon's shortcut was the only route to it.
- **VSCodroid: About**, which carries the licence notices and the written offer of source, is now on the remote indicator in the status bar as well as in the Command Palette.
- Files served to extension webviews answer byte-range requests, which is what seeking in a media preview needs.
- The release build can be exercised without publishing one. It cannot publish: the job that writes is gated on the trigger, so a dispatched run reports green having released nothing.
- A unit-test coverage report, on request: `./gradlew :app:createDebugUnitTestCoverageReport -PvscodroidCoverage`. Nothing gates on the figure and the suite CI runs stays uninstrumented.
- The storage screen has a Projects row for the workspace; an install that keeps it on shared storage now counts it in the total.
- Toolchain environment variables reach tasks, `make` recipes and extensions for a toolchain installed while the editor is open; they used to reach only bash until the server restarted.

### Changed
- The toolchain picker is offered until you answer it. An interrupted first run used to skip it permanently, leaving the launcher shortcut as the only way to add a language.
- Packaging now checks every bundled binary is 16 KB page aligned, so a build that could not load on Android 16 fails at build time instead of on a device.
- Toolchain cards now quote sizes in the same unit as the rest of the app, so a card and the storage screen no longer disagree by five percent.
- The secondary side bar, which holds the chat view, starts closed on every install, new or upgraded, so a phone-width editor is not half covered on a first run.
- The process counter no longer shows a warning on an untouched install. Its threshold sat exactly on what the app costs when idle, so it was always lit.
- Download outcome messages and the About dialog's unknown-version wording are now translatable; both were written in code and stayed English in every language.
- Long-press alternates now carry spoken, translatable names, so a screen reader can tell the apostrophe from the backtick instead of reading the bare glyph.
- The key row now says which page is showing, and which modifier is held, instead of leaving unlabelled indicator dots.
- The key row splits into more pages on a narrow phone, so no key falls below the 48dp touch target: five pages at 411dp and above, six at 360dp, seven at 320dp.
- Audio and video in the editor start only on a tap, so nothing can begin playback in a frame you have not touched. `mediaPreview.video.autoPlay` no longer has any effect.
- Idle language servers are also shed as the app nears Android's process limit, not only when the system reports memory pressure.
- A toolchain download that drops now resumes, so a lost connection costs the bytes it did not get rather than the ones it did.
- The onboarding screen, the extension reload prompts and the profile-switch dialog name VSCodroid instead of Visual Studio Code.
- The sign-in callback page is branded as VSCodroid and no longer carries the VS Code logo.
- About 4.8 MB comes off the download: the base module shipped a second copy of the workbench bundle that nothing loaded.
- Toolchain installs record Java 17 at its measured unpacked size, so the storage checks and the card no longer understate it by about 9 MB.
- Idle toolchain file work threads are released, so repeated launches no longer leave one parked per launch for the life of the process.
- The splash icon is no longer announced by a screen reader, which repeated the app name already rendered as text directly below it.
- The start summary in the log and in bug reports now names the requested heap ceiling and says clamped only when the value was actually reduced.
- Bug reports always carry a server-log section, saying explicitly when no server output was recorded instead of dropping the section without a word.
- The server log is written and read under one process-wide lock, so a report taken while the file is being rotated is no longer short, empty or interleaved.
- Packaging now refuses a build whose bundled binaries are incomplete, so a toolchain command cannot reach a device resolving to a file that was never produced.
- The privacy policy now lists the two permissions the manifest merger adds from libraries, matching what the Play Store listing shows, and a check holds it to the manifest that ships.
- The privacy policy now describes the sign-in callback window as the app enforces it: matched against the specific sign-in that produced it, not against the last browser launch.
- The privacy policy and the user guide say a new install keeps its projects in internal storage, and the guide's rescue routes no longer point at a path a new install does not use.
- The document-date and plain-punctuation checks now run on pull requests and on tags alike, so a documentation change no longer surfaces its first failure as an aborted release.
- The process monitor's status bar no longer shows an internal identifier where a readable label belongs, and drops an entry for a process type the editor stopped creating.
- The extra key row's legends are lower case, `tab`, `esc`, `ctrl`, `alt`, `shift`, `home` and `end`, the way a hardware keyboard prints them; `F1` to `F12`, `PgUp` and `PgDn` are unchanged.
- The Gradle distribution is pinned to its published digest, and a build without one is refused. It was the only thing entering the build with nothing checking it.
- The instrumented tests are compiled at tag time as well, so a tag cut from a branch that reached no other workflow cannot ship a suite that does not build.
- The instrumented suite's own README is held to the sources it describes; its test count had been wrong twice.

- Documentation, code comments and the Get Started walkthrough now use ordinary punctuation throughout, and a check keeps new text consistent with it.
- Every dialog, toast and spoken description now comes from a string resource, so the app can be translated. No translation ships yet; sixty-nine texts were unreachable to one.
- A build that packages the app now fails loudly if the checks guarding its bundled tree have come unattached, instead of going quiet and shipping an unchecked tree.
- Two accessibility guards stopped passing on code that is commented out, and one no longer loses its scope to a brace inside a comment.
- The user guide no longer promises that certificate errors should not happen. It says which roots the bundle carries and that npm does not use it.
- The user guide separates a package whose prebuilt binaries have no Android build from one that needs a compiler. The two fail differently and only the second has an alternative.
- The picker's checked state and the Toolchains back-arrow label are now pinned by tests. Both are invisible to a sighted reviewer, so either could be deleted without a symptom.
- Editing a layout or a string no longer leaves the unit suite up to date. Two suites read those files, and both were skipped on exactly the edits they exist to catch.
- A test no longer states that AGP builds no release unit test task. It does build one, and it has run; what is true is that no workflow invokes it.
- The security document no longer calls the extension host a sandbox. It is a fault boundary, and an extension reaches app-private storage exactly as the app does.
- The landing page quotes the storage figure the app computes and says extraction repeats after an update, which every other document already said.
- The design documents now describe the build that ships: two on-demand toolchains, terminals that spawn bash on a real PTY, and how the server is actually patched and built.
- Seven documents named a "Settings > Toolchains" screen the app has never had. They now name the real route, the launcher icon's **Manage toolchains** shortcut.
- Three documents no longer list file-type "Open with" intent filters as shipped. A `content://` URI has no POSIX path, so every save would reach a copy.
- The security document no longer lists two permissions the manifest has never declared, and now separates what this app declares from what the manifest merger adds on top.
- The key row is documented as the five pages it is, with no arrow buttons: a drag on the gesture trackpad is how a finger moves the cursor.
- The user guide says extraction repeats after an app update rather than happening only once, and names the nineteen colour themes that ship instead of claiming none do.
- The technical specification matches the code on WebView settings, the app version, and the 28 environment variables the server process receives before any toolchain adds its own.
- The backup test rows name the path that is really in the payload, and add the connection token and preferences as the near misses worth checking.
- Development no longer needs a physical device in the requirements document: an arm64 emulator works, which is what the contributor guide already said.
- A note in the implementation plan rendered as four full-width headings, because its lines began with `#` outside a code block.
- Five section cross-references pointed at sections that do not exist or do not hold what the pointer promised.
- The milestone checklist no longer names Python 3.12 or a `vscode-web` asset directory. Neither has been true for a long time; the Python version is resolved at build time.
- The install figures match what the app computes: the storage gate quotes its own figure, and the core download is about 270 MB rather than 135 MB.
- Two passages blamed a `noexec` mount for scripts not running under `filesDir`. It is SELinux, and a `noexec` mount would also block the native addons loaded from there.
- The first-run extraction row in the device checklist records an elapsed time instead of failing against a 15-second target nobody has ever measured.
- Two documents said the server build clones VS Code at the tag in `VSCODE_VERSION`. It checks out the commit in `VSCODE_COMMIT`, so a moved tag cannot be followed silently.
- The toolchain check now reads the design documents too, and no longer skips a whole line because it mentions Google Play, which is how the sentences describing toolchain delivery went unread.
- The shrinker runs on pushes to main, not only on pull requests, so a configuration change reaches a minified build the same day.
- The build moves to Android Gradle plugin 9.3.1 and Gradle 9.7.1, which turns on optimized resource shrinking. Play flagged the old configuration for memory and performance.
- Kotlin now comes from the Android Gradle plugin rather than a separate plugin, so the compiler is 2.2.10 and the version catalog no longer names one.
- 97 unused Material and AndroidX resources no longer ship: the date and time pickers, the navigation drawer, fragment transitions and the legacy notification templates.
- A toolchain pack that ships a library its manifest does not list now fails the build, instead of redistributing it with no licence notice.
- The zlib notice names the Java and Ruby toolchains, whose libraries link the copy the base app ships.
- The weekly upstream patch check prints its verdict on the run summary, so a queued rebase is visible without opening the log.
- A build that packages the app without the checks deciding whether its bundled tree may ship now fails, instead of producing an unchecked APK.
- The three deprecated edge-to-edge APIs Play reports are gone. Bar colours, the display cutout and bar contrast move to theme attributes; edge-to-edge and bar icons stay in code.
- The licence check matches each copyleft component against the source offer's own entries. A deleted offer used to pass because a neighbouring entry mentioned the project by name.
- The toolchain check finds the welcome extension by name rather than a pinned version, so the next ordinary bump of that extension no longer fails the build.
- The translatable-text check reports the test it actually applied instead of claiming no user-facing text sits outside the string resources.
- Two tests pinning the write-back notice no longer pass when its wiring is commented out rather than deleted.
- The Kotlin plugin's own build directory is ignored, so a build no longer leaves compiler scratch sitting in the working tree.
- The release plan carries a checklist for an ordinary release, and tagging refuses a version this file has no section for.
- Packaging checks that the documented list of bundled binaries matches what ships, so a binary added without its documentation fails the build.
- The testing document gives the command that measures the suite instead of a figure that goes stale the next time a test is added.
- Packaging refuses a release whose bundled extension tree failed to build, which previously deleted the extension and reported success.
- Kill Idle Servers is removed, along with the automatic kill under memory pressure and at 24 processes: a killed language server is restarted by its extension within a second, so no slot was ever freed.
- Claude Code works on Android 13 and 14 again. Its runtime calls `epoll_pwait2`, which an app may only use from Android 15, and the kernel stops the process there; VSCodroid now answers that call with `epoll_pwait` so sign-in and everyday use work on the older releases too.
- Material Icon Theme is no longer bundled. It was 5.9 MB that nothing enabled: no default setting selected it, so it shipped inactive unless the user picked it. Install it from the Extensions view to keep using it.
- The process tree marks language servers idle after five minutes without CPU and says that disabling the owning extension is what frees a slot.
- The toolchain picker's Skip is a 48dp button, so a screen reader announces it as a control.
- The "Starting server..." placeholder and the repeated-crash explanation are string resources, so translations reach them.
- Build: node-addon-api is fetched with npm pack and pinned by sha256 per addon, like the addon sources.
- Build: verify-android-elf.py refuses an executable naming a non-Android program interpreter in every mode, not only under --tree.
- Build: verify-server-tree.py requires the GitHub Copilot CLI licence text in the server tree and checks the listening line readiness waits for.
- Build: bundleNotices fails the build when a notice or licence text is missing instead of packaging a shorter set.
- CI: release gates must be an equality on github.event_name with no top-level ||, and each gate script carries a --self-test that lint.yml runs.
- CI: the workflows set up Node 24, the major the app ships, and check-build-steps.py holds them there.
- CI: build-vscode-oss.yml builds with a read-only token and publishes from a separate write-scoped job.
- Tooling: deploy.sh always builds (SKIP_BUILD=1 to install as is) and refuses more than one attached device unless ANDROID_SERIAL is set.

### Fixed
- Deleting a folder from the terminal or a script no longer removes files on the device that were never copied into the editor. Such a folder is kept on the device and a notice says so.
- A page can no longer navigate the editor to the app's own `vscodroid://callback` and have it accepted as a finished sign-in. The link route now refuses that address, as the browser route already did.
- The primary side bar can be resized on a phone in portrait. Its minimum and its reachable maximum were the same number, so the divider had nowhere to travel and dragging it did nothing.
- Dragging inside an open submenu scrolls it instead of closing it. The gesture reached the menu behind it as well, and a menu that scrolls dismisses the submenu anchored to it.
- Menu dividers are drawn as lines again, not as blank bands. The touch-target floor applied to them too, which added about 400px to the File menu and is most of why it ran off the screen.
- View dividers are 20px rather than 4px, which is the size the editor already uses on the other touch platform.
- The default workspace is on internal storage. Shared storage cannot hold a symbolic link, so `npm install` failed on the first package shipping an executable, and npm blamed a path in `node_modules/.bin`. An install that already has projects on shared storage keeps them, and npm now says which of the two it hit.
- Extensions survive a dropped connection. Backgrounding the app for a minute killed the extension host, and the workbench came back looking healthy with nothing loaded.
- A first run interrupted part-way keeps the files it already unpacked, instead of writing the whole 800 MB tree again on the retry.
- The storage check reserves enough for the filesystem overhead of an 800 MB tree, so an install can no longer pass it and then meet a full disk part-way through.
- A latched Ctrl or Alt no longer turns a word committed in one keystroke, from a prediction chip, into one shortcut per letter and no text at all.
- The key row shows a latched modifier from every page, not only from the page the modifier keys are on.
- The alternates popup no longer closes the soft keyboard, and it stays on screen at the right-hand edge.
- Keys on the extra key row and in the alternates popup are announced as buttons by a screen reader.
- A second finger on the gesture trackpad no longer jumps the caret, and lifting a finger the drag never belonged to no longer ends it.
- A toolchain install that meets a full disk while copying says so instead of blaming the connection, and takes back the partly copied tree so the retry has the room it needs.
- Confirming a toolchain removal while another toolchain is downloading now shows that it was accepted, instead of leaving the card offering Remove for minutes.
- The execute-bit repair reaches the binaries a toolchain keeps outside its own directory, which for Ruby is the interpreter itself.
- Removing a toolchain no longer deletes a shared library another installed toolchain also ships.
- A toolchain download whose server declares no length fills its progress bar instead of stopping near a third of the way.
- A file created in a device folder while the write-back could not run reaches the device the next time that folder is opened, instead of staying inside VSCodroid until the app is uninstalled.
- An edit that never reached the device folder is kept beside the device's newer copy under a `.local-<time>` name, instead of being overwritten without notice.
- A device document is no longer copied through a symbolic link out of the folder you granted.
- A device folder granted without write access is refused when it is opened, rather than opening and then refusing every save.
- Renaming a folder in the editor no longer leaves a second, partial copy on the device when the provider will not rename a document it has already moved.
- An adopted session no longer warns that extensions, git and npm have no network. The DNS proxy now runs inside the editor server, so a survivor keeps a working one.
- Extension webviews get the right content type for ES modules, WebAssembly, JPEG, GIF, WebP and media files, which all arrived as an unknown type and would not load.
- Link hand-off notices resume after a quiet stretch instead of going silent for the rest of the session once eight have been shown.
- A comment above settings.json's opening brace is no longer mistaken for the document itself when an upgrade adds a setting, which left the file unparseable and dropped every preference.
- The setup screen now keeps the display awake while it unpacks the app, so a screen timeout can no longer strand a first run part-way through an 800 MB extraction.
- Toolchain screen: a download already running on either delivery path is now shown with its progress and a Cancel button instead of an Install button that started nothing.
- Clearing caches now frees the toolchain download staging directories it was already counting, leaving alone any directory a running download is still using.
- Saving a download no longer stops working after the page reloads or the workspace folder changes; the abandoned transfer is released and its part-written file removed.
- The copied crash report is marked sensitive, so Android no longer draws a preview of the server log and crash text over the editor.
- The storage and device-folder screens no longer time out on installs with many files: the commands that walk the disk now get a deadline that fits.
- Refusals the bridge shows in the editor, a link that would not open or a folder copy still in use, moved to string resources so they can be translated.
- Settings files written before this release now gain the secondary side bar default, which previously reached clean installs only and left every upgraded device on the upstream layout.
- A workspace whose saved layout still opens the chat view is corrected once, on the next launch. Opening the bar yourself is remembered and is never undone again.
- The process list now names the program behind each entry, so several rows no longer read identically as the bundled Node runtime and its heap setting.
- The chat agent's model backend is now recognised as a language server, so both the idle reclaim under memory pressure and Kill Idle Servers can reach it.
- Git helper setup no longer follows its own symlinks when setting the execute bit, ending refused permission changes on every launch.
- Extra key row: a Shift latched and then left unused while typing on the soft keyboard no longer changes which character the next row key inserts.
- The first-run toolchain picker subtitle now uses plain punctuation; the escaped dash it carried was expanded into the compiled resource and shown to users.
- The alternates popup is closed when the key row leaves its window, so finishing or recreating the activity with one open no longer leaks that window.
- Fixed a device folder re-opened during startup cleanup having its local copy removed underneath the editor, which reached the device as deletions of the user's real documents.
- A save the device folder refused, followed by deleting or renaming that file, no longer marks the folder's local copy as permanently holding work the device does not have.
- Moving a folder into another directory now reaches the device when its previous location cannot be looked up, instead of being recorded as done with nothing sent.
- Clearing caches now reports the space actually released rather than counting files the filesystem refused to remove.
- Creating directories in a device folder no longer slows down for the rest of a session after a folder is moved out of it.
- Cancel now reaches a toolchain download started before the screen was recreated, and a second tap no longer starts the same transfer over again.
- A Play delivery whose install runs out of room at the record write is kept, so the next launch can finish it without downloading the pack again.
- One toolchain whose delivery cannot be reconciled at launch no longer stops the packs behind it from being installed or reclaimed.
- A toolchain script whose upstream name bash cannot use as a function is skipped rather than written, which used to break every new terminal.
- Staging directories left by a toolchain download the system killed are reclaimed at launch, instead of occupying the space the retry then asks for.
- A selected toolchain card no longer announces its selection twice to a screen reader; the card's own checked state is the single channel.
- Setup no longer stalls the launch thread for the length of one asset copy: atomic writes now exclude per destination instead of sharing a single process-wide lock.
- The storage check no longer charges an upgrade for rewriting a file bigger than everything currently on disk, which refused devices that had room to spare.
- An upgrade across the server-tree change reclaims the old tree once, so a retry after a failed unpack keeps what the previous attempt already wrote.
- Setup clears its own caches before refusing for storage, so a full npm cache no longer strands the user behind a screen the editor never opens.
- The storage check credits only bundled extension directories that are already unpacked, no longer counting gallery installs as space the unpack can reuse.
- A bundled extension is no longer unpacked when a newer copy is installed, which left tens of megabytes that nothing loaded and nothing removed.
- A heap ceiling set below the value derived from device RAM is no longer disabled after three kills, which used to raise the ceiling on the device being killed.
- A WebView provider that is missing or being updated by Play no longer crashes the app at launch, before first-run setup and toolchain repairs can run.
- Stopping the server while it is still starting now ends the process that start spawned, instead of leaving an untracked Node holding the editor port.
- Fix sign-in callbacks whose authorisation code or state contained escaped characters: the relay decoded the payload a second time, rewriting the provider's own values before the extension saw them.
- Opening a vscodroid:// link on an install that had never finished setting up started the editor with no server tree behind it; it now runs setup first and keeps the link.
- The setup screen is no longer dismissed when the display times out, which used to skip the toolchain picker permanently and could cost a full re-extraction on the next launch.
- A download still transferring when the editor window is rebuilt no longer leaves a part-written file in the chosen folder under the name the user picked.
- A download whose page script cannot start now reports a failure instead of stalling silently and blocking every download queued behind it.
- The memory-pressure hint is written again after Android reclaims the app cache directory, so idle language servers are still shed when memory runs short.
- Switching device folders no longer freezes the interface while the previous folder's pending writes drain or the new copy's directory watches are registered.
- Closing the editor no longer waits up to two seconds for pending device-folder writes before the window goes away.
- The sign-in restart notice is shown once per session, so a repeated external link can no longer fill the screen with it.
- The extra key row releases a WebView destroyed by a renderer crash instead of holding it for the rest of the session.
- Requests for editor assets that name the VS Code CDN are now always answered on device; when the local server is unreachable they no longer fall through to the network.
- A page failing certificates on many hosts could cover the editor with toasts almost continuously; past the cap refusals are now throttled to one per interval.
- External links are logged by scheme and host only, so an OAuth code or API key carried in a link's query no longer reaches release logs.
- Download names chosen by the page are now redacted wherever they are logged, matching the download report and closing the paths that still printed them in full.
- Overlong download names are trimmed by byte length, so a name in CJK or emoji no longer exceeds the filesystem limit the chosen folder must create it under.

- A terminal in a window with no folder open now starts in your projects directory, not in the last device folder you ever opened.
- A file you edited on the device is no longer overwritten by the app's copy after a write-back that failed once and later succeeded.
- Cancelling a toolchain download while it installs no longer deletes the files being copied out of it, which left a part-written toolchain behind.
- A selected toolchain in the first-run picker no longer draws two check marks in the same corner.
- A terminal opened on a folder now stays in it. The shell profile moved every new terminal to the last folder the app recorded, whatever was open.
- The Java toolchain now ships OpenJDK's own licence and third-party notices. The download stripped them, so the JDK reached devices with none of its attribution.
- Values the editor page hands the app no longer reach logcat in the clear: a download's name and failure detail, a folder URI, and a toolchain name.
- A link that fails to open now says why. Every refusal blamed a missing app, including a stale session and a URL Android refused outright.
- The connection token no longer reaches logcat when a link fails to open. The URL was logged whole, twice, on a line that ships in release builds.
- A link that fails to open no longer repeats its address inside the exception message. The redaction covered the log line and not the throwable beside it.
- A page in the editor loading an https address with a bad certificate now says which host was blocked and why. The load was refused in silence.
- The system dark theme flipping no longer moves you out of your workspace, or restarts first-run extraction if it lands while setup is running.
- Opening the app no longer discards what `npm config set` wrote. A private registry, its auth token, `cafile` and `strict-ssl` all survive a launch now.
- The menubar no longer closes itself when the on-screen keyboard drops. The resize that follows the tap shut the menu 40ms after it opened, leaving no route to the File or Terminal menus.
- A screen reader now hears the Toolchains back arrow, which toolchain is selected in the picker, that setup failed, and that a download finished.
- Six texts on the setup and toolchain screens were too faint to read, including the Continue button and the word that says a download failed.
- Two write-backs of one device file can no longer interleave. Each opened the document with truncation, so the copy on the device could end up neither version.
- A file the device folder refuses to create now says so. It stayed inside the app looking synced, and the difference only showed after an uninstall.
- A folder copied out that did not arrive whole now says how much is missing, once for the folder rather than once for every file in it.
- A first run that fails now names the step and quotes the error, instead of only "Setup failed" and a Retry that walks into the same wall.
- A link that no installed app can open now says so. The tap did nothing and said nothing, which reads as a broken link rather than a missing app.
- Activating a key on the extra key row through a screen reader now types it. Every key offered activation and none of them did anything.
- A latched Ctrl, Alt or Shift now says so to a screen reader. The latch was carried by colour alone, so it could be switched but not observed.
- Keys on the extra key row are wider to touch. The 2dp gap between them was taken off each key, which left them under Android's minimum target size.
- Dragging a finger inside an application menu now scrolls it instead of closing the submenu. A menu that cannot scroll still reported scrolling, and the submenu closed on it.
- Tapping the editor now raises the keyboard, and what it types now arrives. The app never took Android input focus for its view, so keyboard input was silently discarded.
- Brackets, quotes and other symbols on the extra key row now type into the editor. On recent WebViews they inserted nothing at all.
- A save the sync refuses to write back now says so. It was silent, so an edit that never reached the device folder looked exactly like one that did.
- Closing a device folder while a save is still going out no longer lets the next folder share its write-back queue, which could interleave two writes into one document.
- A file two saves are writing at once stays marked as unfinished until the last one lands, so a crash between them can no longer leave a half-written device copy unrecorded.
- Opening a device folder now says when files did not make it across. They were simply absent from the tree, and the first sign was a later save being refused.
- The editor sees files changed outside it again. One source file was missing from the watcher build, so the addon could not load and nothing in a folder was watched.
- Narrowing the platform-detection patch now fails the build. It could previously be narrowed with every check still green, leaving the marketplace asked for a binary that cannot start on Android.
- The local network check reads the manifest as XML. The permission named in a comment counted as declared, so the first targetSdk 37 build would pass with dev servers unreachable.
- First-run setup now shows progress while it extracts the editor, instead of holding at 5% for minutes and looking like it has hung.
- Installing a toolchain from Play now checks for space first. Without room it failed partway and left a half-installed toolchain behind.
- The storage figures in the README can be re-measured on Linux. The command printed a plausible 0 MB there, because it used the macOS spelling of `stat`.
- Creating a folder no longer overwrites a device document the app could not read, such as one too large to copy. Only the single-file path checked this before.
- On a device folder whose provider reports no modification time, a file you edited starts receiving device changes again once both sides hold the same content.
- Toolchain downloads now come from the release matching the installed app, instead of whichever is newest. A newer release can retire a payload an older app still offers.
- Closing the editor or swiping the app away no longer keeps the destroyed screen and its view tree in memory until the app is next opened.
- A toolchain install started from Play no longer keeps that screen in memory for as long as the download runs.
- A toolchain Play finished downloading after its screen closed is now installed on the next launch, instead of being paid for and never appearing.
- Refusing a toolchain install for lack of space now hands Play's copy back, instead of leaving it on the device that just ran out.
- A toolchain whose release publishes no checksum for it now says so, instead of reporting a connection problem that retrying cannot fix.
- On a device provider that reports no modification time, reopening a folder no longer replaces edits made in the editor. It refreshes only files identical to the last sync.
- Reopening a device folder now writes back an edit the watcher never carried out, instead of leaving it in the app forever.
- A save that cannot reach the device folder now says so, once per burst, instead of failing silently and looking like a save that worked.
- A device folder's local copy is no longer deleted when it falls off the recent list. Anything written there but never sent, a cloned repository included, was the only copy.
- First-run setup asks for the space the unpack needs. A repair that runs before the check made it demand 113 MB more and refuse devices that had room.
- A file being written back to a device folder can no longer be truncated by a second writer after the editor screen is rebuilt.
- Removing a device folder copy stays refused for the whole session the folder was open in, rather than becoming allowed as soon as the editor screen is rebuilt.
- A directory holding exactly the copy limit is no longer reported as partly copied when every file in it arrived.
- Keys on the extra row keep the space above and below their labels, which the rounded background had been replacing with none.
- A setup failure names the real error in release builds. The shrinker renamed the type, so the screen showed a two-letter token instead.
- The download percentage on the first-run screen comes from a string resource, so its sign and digits follow the device's language.
- Installing a toolchain already being installed is declined rather than copying the tree twice, which could run a device out of space and leave a partial install.
- A page can no longer bury the editor under notices about links it could not open. Only navigations you started are announced, and repeats of the same one are dropped.
- Re-adding a device folder while its previous copy is still being removed no longer discards the new copy's record of which files have not reached the device.
- Installing a toolchain another install is already fetching no longer downloads and unpacks it a second time before declining.
- The toolchain screen says an install is already running, instead of answering a tap with nothing at all.
- Certificate notices pause during a burst and resume after it, so a page can no longer silence a genuine certificate fault for the rest of the session.
- A registry token or proxy password in `.npmrc` survives the launch-time repair. Any byte that was not valid UTF-8 was replaced when the file was rewritten.
- Bug reports now name the memory ceiling the server actually started with. The line existed but never reached the file the report carries.
- The storage refusal on first run names the Retry button, so a screen reader user is told it is there.
- A device folder list that fails to load says so, instead of reporting a failed removal the user never asked for.
- Removing a device folder's local copy no longer reports success when the copy could not be set aside. The folder keeps its permission and its recent entry.
- The notice shown when a device folder fails to open comes from a string resource, so it can be translated instead of staying English in every language.
- The server log no longer rewrites itself on every output line once the lines it keeps are large, which stalled the thread draining the server's output.
- A delivered toolchain pack the store did not actually delete is reclaimed at the next launch, instead of occupying a toolchain's worth of storage for good.
- Certificate and link failure notices are capped at eight distinct failures in a session, so a page failing many hosts can no longer bury the editor under them.
- The status badge and the action button on a toolchain card no longer draw over each other when a long label makes both wide.
- Saving a download to a slow storage provider no longer freezes the app. The write held a lock that closing the editor had to wait on.
- Managing device folder storage no longer freezes the editor while it measures the copies on disk.
- Renaming a folder inside a device folder keeps the record of edits that never reached the device, which could otherwise let a part-written device copy overwrite the complete one.
- A save made as a device folder closes now reaches the queue being emptied instead of one nothing drains, where it waited until the folder was next opened.
- Choosing where to save a download no longer reloads the editor out from under the transfer when the picker is left open a long time.
- Reopening the app after Android reclaims its window returns to the folder that was open, rather than to the default projects directory.
- The first-run toolchain picker shows which toolchains are already installed instead of offering them as fresh downloads that would be fetched and unpacked again.
- Toolchain download progress keeps moving after the screen is rebuilt, and the card becomes Installed when the transfer ends rather than staying on Cancel.
- Cancelling a toolchain reinstall no longer hides Remove for a toolchain that is still fully installed.
- A toolchain name supplied by the editor page no longer reaches the log in full when it names nothing the app offers.
- Uninstalling a bundled extension is no longer undone by the next app update when a newer copy of it was installed at the time.
- The custom memory limit is bounded by a share of the device's own memory below three gigabytes, where it previously allowed three times what that device is given by default.
- A first launch after the app process is killed adopts the editor server still holding its port instead of starting a second one behind it.
- A foreground start the system refuses now stops the service, rather than leaving a server running with no notification and no way to stop it.
- Kill Idle Servers kills only idle ones. It ended every language server, including one in the middle of answering.
- A project of your own that depends on a Copilot package is no longer treated as a language server and shed when memory runs short.
- The process counter's warning and its status bar change colour at the same count, instead of the warning arriving two processes early.
- The screen stays awake while a toolchain downloads, which is the longest wait of a first run and the one it was missing.
- A modifier latched on the key row is cleared when the editor page is rebuilt after a crash, instead of staying held for a page that never heard of it.
- Running out of space during setup says how much to free rather than how much the whole unpack needs.
- The storage check no longer counts an installed toolchain's files as space the unpack can reuse, which let a full device through a gate meant to refuse it.
- Files created in the editor inside a device folder no longer arrive on the device with .txt appended to their name.
- A screen reader can reach Cancel during a toolchain download. Every progress report replaced the card, taking accessibility focus with it.
- Cancelling a toolchain download now stops it during extraction and the copy, not only before the checksum, and no longer stalls the packs queued behind it.
- A first run interrupted by the system no longer leaves a bundled extension permanently half-installed, listed but broken on every activation.
- The loading screen is shown while the editor server starts, instead of a blank white page.
- Renaming a folder inside a device folder keeps the record of edits that never reached the device, so a part-written copy can no longer overwrite the complete one.
- Saving a download no longer freezes the app between chunks, and a storage provider that has gone away no longer ends the app when the destination is opened.
- Ctrl+Shift+P and other two-modifier shortcuts no longer lose the modifier just pressed to a stale reading from the page.
- Opening a device folder no longer does two cross-process lookups and a preferences read on the interface thread.
- Workspace images, fonts and other assets edited on disk are served fresh instead of from a one-year cache.
- Kill Idle Servers and the memory-pressure sweep no longer treat a program running from your own device folder as a language server.
- The repair for a truncated .bashrc or settings.json no longer deletes the file before rewriting it, so a failed repair leaves it for the next launch instead of losing it.
- Running out of space during setup says how much to free rather than the size of the whole unpack.
- The process list no longer freezes for the rest of a session when the system reclaims the app's cache directory.
- The toolchain removal dialog is dismissed on rotation instead of leaking its window.
- The editor server is trusted only once the process the app started reports that it bound its port, so a stranger holding the port during a restart is no longer handed the connection token for answering with the public commit.
- A cold start no longer abandons a server of ours that was slow to answer: it is ended and the same port reused, so workbench sign-ins and state keyed to that origin are kept.
- A heap ceiling commented out with a `/* */` block in settings.json is no longer applied.
- A file edited on the device and then in the editor before the folder was reopened keeps the device edit beside it as `<name>.device-<time>` instead of overwriting it.
- Reopening a folder puts every stranded save onto the device in mirrors larger than 2000 entries; the cap counts stranded files, not entries walked.
- A document whose name holds a tab or line break is no longer recreated on the device after being deleted there, and its mirror can be reclaimed.
- A save still resolving when a folder is switched no longer writes the previous folder's directories into the next folder's document cache.
- Cancelling a queued toolchain download on a full device reports it as cancelled rather than as a storage failure.
- A withdrawn toolchain's leftover Play delivery is reclaimed at launch; up to 179 MB could sit in app storage that no screen counted.
- Opening a device folder while another is still being copied no longer leaves write-back on the wrong folder; opens run one at a time, and one the page has already left is skipped.
- The page shown after repeated editor crashes stays up until Reload is tapped, even when the server restarts on its own in the meantime.
- A second splash screen created during first-run setup no longer releases the foreground hold while the unpack is still writing.
- A bundled extension the user uninstalled is no longer unpacked again on the next upgrade as an unlisted directory.
- Extension-record preferences are written synchronously, as every other first-run record already was.
- Extra key row: a latched Ctrl or Alt is spent when a composing keyboard starts a word on the EditContext path, so the space ending the word is no longer Ctrl+Space.
- Extra key row: a latched modifier is spent when focus moves into an extension webview or the Simple Browser, so the first character typed back in the editor is inserted rather than run as a chord.
- An extension host whose client dropped before it finished starting is disposed after the reconnection grace instead of living until the server exits.
- Copying a bug report from the crash dialog no longer builds it on the main thread.
- Instrumented server tests follow the port the app recorded instead of probing 13337.

### Security
- A page in the editor can no longer hand a link to another app from a frame you never touched; a navigation with no gesture behind it is refused.
- Content rendered in the editor can no longer load `content://` addresses, so it cannot spend a device-folder permission you granted the app.
- Symbolic links inside a device folder's local copy are no longer written out to the device, where they arrived as ordinary files carrying whatever their target held.
- Opening a device folder no longer writes that folder's path to the system log; the lines identify it by the name of its local copy instead.
- Toolchain downloads refuse a redirect that leaves HTTPS, so the payload and the digest that vouches for it cannot arrive over cleartext.
- Server output kept for bug reports no longer records credentials an extension prints to stdout or stderr, so a report copied to the clipboard cannot carry them.

- Content rendered in the editor can no longer read workspace files across origins. Served files are readable by anyone, and a page in the built-in browser could fetch one.
- A webview can no longer name an arbitrary file and have the app read it with the editor's own credential. The route that did was reachable but unused.
- The editor can no longer make the app fetch an arbitrary web address on its behalf. The route reached any host, including addresses only this device can see.
- Bug reports redact credentials named the way a server names them. A rule required the name to start at a word boundary, so NPM_TOKEN, DB_PASSWORD and their family were written out in full.
- A device folder's path no longer reaches the system log when the folder is opened from the recent list.
- Content rendered in the editor can no longer steer the address the app fetches when it proxies an editor asset.
- A page opened in the built-in browser can no longer read the open workspace. Files served to extension webviews are refused unless the request comes from the editor, so such a page can neither run a workspace script nor learn which files exist.
- Server output kept for bug reports also removes cookie headers, private keys, and credentials inside a JSON body that was quoted into another string.

## [1.1.0] - 2026-08-19

### Changed

- The build manifest now records the app version, versionCode and commit, so a published artifact can be traced to the build that produced it.
- Release runs for one tag now queue rather than run concurrently, so two runs can no longer interleave asset uploads onto the same release.
- Every workflow step is pinned to a verified commit, and the release build no longer holds write access or a push token while running third-party code.
- Lint and the repository self-checks now run on pushes to main, not only on pull requests.
- **The VS Code server is now built from MIT-licensed Code - OSS source** instead of Microsoft's pre-built server, which could not legally be modified and redistributed inside an APK.
- VS Code upgraded 1.96.4 to 1.133.0.
- Node.js runtime upgraded to 24.18.0, taken from Termux's `nodejs-lts`. The previous hand-cross-compiled 20.18.1 segfaulted inside several CLI tools.
- npm upgraded 10.8.2 to 11.16.0, the version the bundled runtime actually ships with.
- Upgraded androidx.activity to 1.13.0 and Material Components to 1.14.0. Play's edge-to-edge warning comes from those libraries and remains; see `docs/PLAY_EDGE_TO_EDGE.md`.
- Extension signature verification is off by default. The editor build has no signature-checking component, so every marketplace install stopped on a warning that could never clear.
- The Accounts and Manage icons are back at the bottom of the activity bar. A build-time stylesheet had hidden them, leaving touch users no route to Settings or sign-in.
- Holding Ctrl, Alt or Shift on the key row now matches tapping it. Behaviour change: holding a modifier that is already on switches it off.
- When a previous editor server survives, the app serves that one instead of starting a second it cannot use.
- Any address the editor asks to open now opens. Previously a LAN dev server was dropped or opened depending on which internal route the editor used, with nothing said either way.
- The Get Started screen no longer states bundled tool versions, which had been wrong for two releases, and no longer says Java and Ruby are coming; both install today.
- The Get Started terminal step shows command and output in the step text. The illustration carrying them is hidden on any phone under 950 CSS pixels wide.
- The Get Started screen names **Manage toolchains**, the label the launcher actually shows, instead of **Toolchains**.
- VSCodroid no longer offers itself in Android's "Open with" list for source files. It advertised twenty file types and opened none of them.
- Removed an origin check on the Android bridge that nothing called and nothing could satisfy. The session token gates that surface, and every bridge method now validates it.
- Asking the terminal host or extension host to stop immediately no longer gets the graceful path instead. Nothing escalates today, which is why this was invisible.
- Berkeley DB (AGPL-3.0-only) is no longer bundled. Nothing linked it. Four libraries that are used were added to the source offer, and `NOTICE.md` now lists all 39 components.
- Attribution is now checked against every binary in the asset tree, not just the top two directories: 195 more files, including the WebAssembly, Windows and macOS objects an ELF-only scan walks past.
- A binary that moves can no longer be recorded under the wrong licence in silence. An attribution entry that stops matching is reported even when the move took its own directory with it.
- Termux's licence field is now read back per package. When upstream answers, a release stops on a component recorded permissive but declared copyleft, which ships with no source offer.
- A release also stops when that comparison cannot be trusted: too few packages read upstream, or a download script no longer naming the ones it installs.
- The check that the licences screen's documents are packaged now runs when the build script changes, which is the edit that can drop them.
- `NOTICE.md` names each bundled extension by id, and the build fails when that list and the shipped set disagree, or an extension's licence is not the one recorded.
- The About dialog's Source Code link moved onto the new licenses screen, beside the offer of source it answers.

- Builds now verify the packaged server tree carries every patch this repository applies, not just the downloaded copy. The two trees had already diverged on a working checkout.
- The build refuses a server tree missing any Android adaptation, rather than checking only the ones someone listed.
- The server build refuses a pinned commit whose source declares a different VS Code version. Bumping the version without the commit previously shipped the old source under the new name.
- The server build selects source by commit rather than tag. `VSCODE_COMMIT` holds it; a moved tag can no longer change the tree.
- Patch fingerprints no longer depend on minifier formatting, and each must be text the patch itself introduces.
- Every bundled extension must name the version it ships, and the build stops when the marketplace serves a different one.
- Extensions dropped from the bundled set are removed from the build tree instead of shipping in development builds.
- The build fails when a self-check sits in the repository unrun. All JavaScript self-checks must run on both the pull-request and tag paths, and every `check-*.py` must be invoked by something.
- The build no longer treats a check it could not run as a check that passed. A `gh` that was absent or rate-limited previously skipped the tarball digest comparison silently.
- Lint fails the build on new issues. A baseline was configured alongside a setting that discarded the result, so the two cancelled out and hid 22 errors.
- The lint baseline keeps only the 17 issues it still suppresses. Of the 42 removed, 39 could match one developer's checkout alone; one could have re-hidden an unused resource.
- The build now fails when that baseline grows or names one developer's checkout, so regenerating it cannot quietly silence warnings lint is still reporting.
- The three release-only gates (code shrinker, resource shrinker, lintVital) now run weekly and when their inputs change, instead of first running on the day a release is tagged.
- The release checks the bundle against store size limits before publishing, rather than failing at upload with the download release already public.
- Every bundled executable and shared library is checked before packaging for architecture, resolvable dependencies and 16 KB page alignment. Previously only Node and the native addons were.
- The same check now covers the Ruby and Java toolchain downloads, the Python bundling step, and the glibc compatibility layer, each of which previously shipped unexamined.
- The Python bundling step fails when the interpreter's runtime library is absent, installs it under the name the launcher links against, and removes standard libraries from earlier versions.
- The bundled SQLite engine is checked against the JavaScript shipped beside it. A mismatch shows up on device as chat failing to pick a model.
- All toolchain downloads use one package mirror. Three still pointed at a host the others had left while sharing a cached index, so a build could resolve from one and fetch from another.
- The musl loader now comes from a supported Alpine branch, and an index older than 30 days fails the build. The previous branch stopped receiving fixes in April; its signature still verified.
- The loopback bind on the editor server's command line is pinned by a test. A wildcard bind would have put the editor on the phone's network without failing anything.
- Test suites stopped reporting results they had not measured: skipped device tests read as passing, one slept a minute and asserted nothing, and the four toolchain delivery functions had no test at all.
- The on-device suite states when it is meant to run, checks that what shipped actually runs, and reads versions from the build rather than from literals two releases stale.
- The on-device suite now checks toolchain installs and the terminal's shell configuration, and reports skipped rather than passed where adb cannot reach, instead of leaving both to a human checklist.
- The extra key row's trackpad now has tests covering its speed gears and arrow output. It is the only way a touch user moves the cursor, and nothing guarded it.
- Hardware keyboard support is now pinned by tests: no key event is intercepted, and the manifest still keeps a keyboard or a rotation from rebuilding the window.
- A test now pins that the port scan steps over a bound port rather than abandoning the range for an ephemeral one, which costs the workbench origin its stability.
- The extensions and server-log directories the server is launched with are now pinned by name. Moving the extensions one empties the workbench's extension list silently.
- Removed twenty-six tracked files that nothing built, ran or opened, including the cross-compilation scripts replaced when binaries began coming from Termux.
- Six releases that shipped without a changelog entry now have one, reconstructed from commit history and marked as such. Two footer links named a tag that never existed.

- README, the user guide and the requirements specification now carry storage figures that match the gate: 810 MB of assets, 875 MB required before extraction, about 990 MB with both toolchains. The README promised 500 MB while setup refuses under 875 MB.
- The milestone checklist says a ticked box records what was true when it was ticked. It is the only planning document still tracking open work, so it carries a note rather than a historical marker.
- The milestone log and implementation plan no longer record a process-liveness check as the fix for the white screen on reopen. A contributor could reintroduce it as precedent.
- The milestone checklist no longer plans on-device CI as a hosted device lab. Nothing in the workflows starts the app, and arm64 runners cannot boot an emulator.
- The bug report's documented contents match what it emits, and the logging table no longer names a server or extension-host log file that nothing in the app writes.
- The logging table names the Logcat tags in use. It named a tag nothing logs under, and called WebView output debug-only when errors and warnings ship in release.
- The logging table says where Extension Host output lands: the server's log service writes it to `remoteagent.log` and echoes it on the server console.
- The deploy script's closing hint prints a Logcat filter that matches. It named the bare tag, which nothing logs under, so the command returned nothing.
- The requirements table's heap limit is no longer a flat 512 MB; the ceiling has been derived from device RAM since a fixed limit left 3-4 GB phones nothing to work with.
- `CONTRIBUTING.md` no longer describes a URL allow-list the app does not have. VSCodroid is a development environment and reaches LAN hosts on purpose; the session token is what is checked.
- `CONTRIBUTING.md` describes both toolchain delivery paths. It named only Play Asset Delivery, while every non-Play install takes the HTTP path that developers themselves run on.
- The contributing guide's repository map matches the shipped binaries: Python never lived in `jniLibs`, while git's HTTPS helper and the musl loader do.
- The contributing guide records that findings not fixed in the same pull request get an issue, and rejected ones a stated reason.
- The planning-era development guide is now a pointer at `CONTRIBUTING.md`. It named a build script that no longer exists and a launch command that skips first-run extraction.
- `CONTRIBUTING.md`'s asset steps now start with `./scripts/setup.sh`. It refuses a missing NDK before the downloads rather than after them, and nothing else documented the script.
- The contributing guide covers device debugging and the version bump: which log carries the server's output, how to probe readiness, and why `versionCode` alone does not re-extract assets.
- README realigned with how the project builds: local builds fetch the prebuilt server, SSH ships as OpenSSH plus `ssh-keygen`, toolchains install on sideloaded devices, and the size table is measured.
- The user guide no longer documents Command Palette entries that were never registered. Each now describes a route that works or says plainly it is not reachable.
- The user guide no longer claims sideloaded builds carry every toolchain inside the APK. They download on demand and land in app storage.
- Three device test cases expected results that cannot happen. The SSH cases now use the terminal and the folder cases are marked blocked, so an unchecked box means untested.
- The device test checklist covers device folders again. Three storage rows were blocked against a defect since fixed, and five more rows were added.
- The privacy policy describes that opening a device folder makes a copy in app storage, which the old text omitted entirely.
- The privacy policy no longer claims Microsoft's telemetry code was removed. It is disabled and given nowhere to report to, which is the accurate and stronger statement.
- The published privacy page carries the project's trademark notice, and the store listing no longer opens with a Microsoft trademark and carries the disclaimer in full.
- The key row guide now matches the app: the plus key it listed never existed, and the trackpad, extra pages, long-press alternates and Shift's reach were missing or wrong.
- The guide, README and PRD no longer promise first-run extraction in 5-10 seconds. It unpacks about 810 MB, and nothing had ever measured how long that takes.

### Added

- The Explorer's **Upload...** now opens the device file picker. It was on every folder's menu and hung silently, the only route to import a single file from device storage.
- The Explorer's **Download** now asks where to save each file and writes it there. It did nothing at all, and a failure says so instead of leaving a partial file.
- **Open Source Licenses**, on the About dialog: the notices now ship inside the app and read offline, so the GPL written offer of source reaches every device holding those binaries.
- **License Texts**, one tap from that screen: GPL-2.0, GPL-3.0 and LGPL-2.1 now ship verbatim in the app. A gnu.org link is not the copy those licenses require.
- VSCodroid warns when the installed Android System WebView is older than Chrome 105, the version it is tested against. It warns and continues rather than refusing to start, and a version it cannot read is not treated as an old one.
- **Serve on Network**: lists the ports your dev servers are listening on, shows the address other devices can reach them at, and copies it. Loopback-only servers are called out.
- You can preview your own dev server at the device's network address from inside the editor, not only at `localhost`.
- `Simple Browser: Show` opens any loopback address in a tab beside your code. It shipped all along and was documented nowhere.
- The guide documents two silent limits: the interface is English only, and an extension bundling a compiled Linux program can install and never run. The Get Started screen warns of the second.
- **GitHub Copilot Chat works on device**: platform packages aliased under the name Android resolves, the SDK entry ships again, and `@vscode/sqlite3` is rebuilt for Bionic.
- **Claude Code extension support**: the marketplace serves its musl build, the CLI starts through the bundled musl loader, and a loopback DNS proxy gives musl binaries name resolution.
- A glibc compatibility shim so prebuilt glibc-only addons load against Bionic, supplying the `__isoc99_` scanf family, the ctype tables and `copy_file_range`, and translating differently-numbered constants.
- Toolchain downloads, the server tarball, npm, extensions and every bundled tool are verified against a digest pinned in this repository rather than one the serving host supplies alongside the file; a missing digest fails the build.
- Every release carries a manifest of what it was built from: editor version and commit, plus the version and checksum of each bundled tool.
- The privacy policy describes Android backup, which copies `~/.vscodroid/data/Machine` to your Google account. SSH keys, tokens, projects and toolchains are excluded by an allowlist.
- Two checks hold the bridge API documentation to the code: one reads the compiled class for method existence, the other reads source for parameter names, order, nullability and return types.
- Two more key row pages carry F1 to F12, Home, End, PgUp and PgDn. None were reachable by touch, so a shortcut bound to one needed a hardware keyboard.
- Rebuilding the Termux-sourced binaries no longer needs a network: `TERMUX_OFFLINE=1` checks the cached index against a stored signature, re-judged in full rather than trusted for having passed once.

### Security

- The on-device editor server requires a connection token, generated on first start and kept in private storage. Binding to `127.0.0.1` is not access control on Android.
- The connection token no longer reaches the Android system log, which other software on the device can read.
- Crash text reaching the clipboard, the crash dialog and the page now has the connection token stripped from the `tkn=` parameter it travels in.
- The address the editor is opened at is redacted by the shared routine before logging, replacing a hand-maintained token-free copy that could drift from the real one.
- Deciding whether the server on the port is ours no longer sends it the connection token. Ownership is settled from a record this app writes; a holder we have no record for is treated as a stranger.
- A server already on the port must now report the build it is before the app reuses it. Answering at all used to be enough, so a stranger holding the port could be handed the session token.
- Startup readiness is judged by the one endpoint answered before the token check. The previous check treated any non-error reply as healthy, including "forbidden".
- The session token is compared in constant time. Nothing was reachable through the old comparison; the point is that the property belongs in the comparison rather than in the token length.
- Every editor-to-Android call now requires the session token. Six took none, and a test enumerates them so a new one cannot skip it.
- Signing in to an extension only completes if this app started the sign-in, and only in the minutes after it sent you to a browser. An unsolicited callback could previously be answered on your behalf.
- Callbacks are matched to the sign-in request they name, not to any recent browser launch, so opening a link no longer widens the window an unsolicited one is accepted in.
- Content rendered inside the editor can only read files from directories the app publishes to it, rather than anywhere in app storage. Opening the home directory as a workspace now costs preview images rather than exposing the SSH key.
- The loopback DNS proxy requires a per-boot token. Any installed app could previously use it as an open forwarder attributed to VSCodroid, and a rejected tunnel no longer leaves a connection pinned open.
- The musl loader is anchored to Alpine's signing key and the signed chain followed to the payload. An Alpine index checksum covers only metadata, so the old check would have accepted a modified loader.
- Bundled binaries are traced to a signature from the project that built them, not a checksum served by the same host. A signed index older than a month is refused to stop replay.
- That index must also name the repository this build takes packages from. One key signs all of Termux's repositories, so a sibling repository's index verified clean.
- A server tarball downloaded from a release is checked against the digest that release records. Only a cached copy was, so freshly fetched bytes reached the APK unexamined.
- The bundled npm tarball and the Node headers are checked against digests recorded here, not a checksum the same host serves. That catches later substitution, not a first one.
- Each bundled extension is checked against a digest recorded here, not one the registry serves beside the VSIX. A digest that moves under a fixed version fails the build.

### Fixed

**Setup and storage**

- Selecting a Python virtual environment now activates it in the terminal. The extension classified this platform as unknown and quietly composed no activation command.
- Generating an SSH key stops blocking the app when it hangs. The wait was twelve times longer than the editor's, so every other bridge call queued behind it.
- A build whose native addons were left as the desktop Linux versions is now refused at packaging. Nothing checked them, and the failure only appeared on a device.
- Show Storage Usage says which rows can be cleared and clears only those. Every row ran the cache clear, which freed nothing and then reported success.
- Device folders you have not opened for a while stop holding disk for ever. Their local copies were unreachable by any action in the app.
- Edits reach the device folder when reopened from Open Recent or Get Started. Only the folder picker started syncing, so those saves stayed on the app's side.
- A device file over 50 MB is no longer replaced by a smaller one you create with the same name. The sync skips such files and then wrote over them.
- A file the sync could not copy is reported rather than passed over in silence, and it is no longer overwritten later by anything created at that path.
- A device folder whose access has lapsed keeps its mirror when that mirror holds an edit which never reached the device. Launch used to delete it unasked.
- Reopening such a folder no longer writes a stale mirror back over the device copy. The record meant to prevent that outlived the mirror and caused it instead.
- The Try again button on the server-stopped page works after the editor has loaded. It answered only before the first successful start.
- Reopening the app after the server stopped shows what happened. It kept the starting screen up indefinitely behind a toast that expired in three seconds.
- The session token is no longer written into the error page, which cannot use it and which then absorbed sign-in callbacks meant for the editor.
- Closing the editor releases it. The background service held the closed window and its view tree until another one opened.
- Upgrading re-extracts even when the version name is unchanged. Setup compared the name alone, and two builds have carried 1.1.0, so the first would have kept the old server tree.
- The storage check counts a withdrawn toolchain's space. It read sizes through the registry, which no longer lists Go, so a device holding it could run out of disk mid-setup.
- First run asks for as much free space as unpacking needs, measured from what the app carries. The old figure was 500 MB against a tree now over 800 MB, so devices in between failed partway with "Setup failed".
- Updating no longer asks for room the install already occupies. What is unpacked is credited, so an update asks about 177 MB instead of 874 MB.
- That credit now covers `usr/` and the extensions directory too, not just the server tree. Both are shared with installed toolchains and gallery extensions, which are subtracted, so a device with 177 MB free is no longer refused an update that needed 334 MB only on paper.
- A setup interrupted partway can be retried. The retry now counts what is already on disk rather than demanding the full amount again.
- A first run that cannot unpack the editor stops and offers to retry instead of reporting success, which previously left an app that opened but could never start its server.
- An installation left broken by an interrupted setup repairs itself on the next launch. Files partly written but still plausible are left untouched.
- An interrupted save no longer leaves settings or shell configuration permanently broken. These files are written in full or not at all.
- Running out of storage can no longer leave `npm install` permanently broken. The npm settings file is now written atomically like the others.
- A file being unpacked when something goes wrong no longer leaves a half-written copy in place of the real one.
- The list of bundled extensions can no longer be lost to an interrupted write, on a fresh install or an upgrade.
- Accented characters in `.bashrc` are no longer destroyed when the app updates its own section of that file.
- A Python installation left by an earlier version is removed even when the device is short of storage, which is the one case where the clean-up was needed and did not run.
- Python stopped working after some app updates, because the interpreter is replaced every time while its libraries were unpacked only on a version change. The app now repairs that at launch.
- Two app instances could run first-run setup concurrently; setup is now single-flight.
- Deleting the projects folder from a file manager no longer leaves the app permanently broken until you clear app data.
- An unreadable `toolchains.json` no longer deletes `toolchain-env.sh` on every launch, which took working toolchain commands out of every new terminal.

**Server lifecycle**

- A crashed editor window no longer leaves a file watcher running for three hours. Enough of them and Android kills the whole app.
- A server that has stopped for good now says so on the page, with a Try again button, instead of leaving "Starting server..." on screen for the life of the app.
- A session that adopted a surviving server now says on its notification that extensions, git and npm cannot reach the network, and that restarting fixes it. It failed silently.
- Reopening the app while the server is still coming up no longer lands on a connection-refused page. Readiness now comes from the health check rather than from whether a process exists.
- A start that fails while no window is open is reported to the next window that opens, instead of leaving a loading screen that never changes.
- A server that is merely slow is no longer treated as failed. At two minutes the app says the start is taking longer than usual and keeps waiting.
- The app no longer hangs forever when something else holds its port. A start that cannot bind is detected, reported, and the processes behind it shut down.
- The editor no longer adopts a server that is not answering. The app asks the port whether anything responds before reusing what its record names.
- A start that ends this app's own stuck server no longer records the healthy replacement as unable to bind, which could spend a restart on a server that was merely slow.
- Stopping the app now ends an adopted server instead of leaving it running. A bootstrap killed by the system leaves its editor server behind, and that survivor used to hold its memory and one of the 32 process slots Android allows until the app was force-stopped.
- A server of ours that holds the port without answering is ended before a new one starts, rather than being spawned over into a launch that cannot bind.
- An emergency port taken from the ephemeral range is no longer remembered, which used to move the workbench to a new address and empty its stored state.
- **Everything you set was forgotten on every cold start**, because the port changed each launch and the browser keys storage to the address. The port is now kept between launches.
- Stopping the server and starting again no longer leaves the new start unable to finish, and stopping the editor can no longer restart it.
- Starting the editor after it had given up no longer leaves it on the loading screen in front of a working server.
- A server that keeps failing says so once rather than once per attempt, and when it stops for good the notification carries a Stop button that lets the next launch start it.
- A start that cannot succeed no longer leaves the app behind a notification claiming the server is running.
- The Stop action on the notification stops the server. While the editor was open, which is nearly always, it stopped nothing and said nothing.
- Relaunching after repeated crashes recovers properly; the service had never marked itself stopped, so a relaunch waited for a signal that would never come.
- App froze and had to be force-restarted after the server process was killed; automatic recovery never actually ran.
- A server restart returns to the folder you had open instead of the default projects directory.
- A server killed while rewriting its own configuration no longer leaves the app unable to start.
- When the system kills the editor server for memory or the background-process limit, the log says so instead of reporting a clean exit.
- The editor's memory ceiling is sized from the device. A fixed limit left 3-4 GB phones being killed repeatedly while larger devices never used what they had.
- Switching to another app no longer kills your language servers. Android's window-hidden signal numerically outranks its real out-of-memory warning.
- A script of yours whose name merely contains a language server's, such as `run-eslint.js`, is no longer classed as one and killed under memory pressure.
- Low-memory warnings now reach the background server after the app is swiped away, so idle language servers are still reclaimed instead of holding memory and process slots.
- The toolchain picker states download and installed size separately. It showed only the unpacked figure, so every toolchain read as three times what it costs to fetch.
- Stopping the app from its notification no longer freezes the screen for several seconds or shows the "isn't responding" dialog.

**Device folders (SAF)**

- **Opening a folder from your device now works.** The commands hung for five seconds and reported `Bridge timeout` on every device; the extension carrying them ran on the server, where its channel reaches nothing.
- Renaming a folder inside a device folder no longer empties it. Android reports a rename as an unrelated delete and create, and the delete used to remove the subtree.
- A folder that appears is copied across with its contents, which also covers creating a folder that already has files in it. Symbolic links are not followed, since a synced folder is routinely a checked-out repository, and very large moves stop at a bound and say so.
- Renaming a folder no longer leaves a second copy behind. The two halves are joined where possible and the device folder is moved, carrying everything under it.
- Moving a folder into a different folder is carried across too, not just renaming one in place. Dragging `src/util` into `src/legacy/` used to leave the old copy on the device, reappearing beside the new one every time the folder was reopened.
- Where the halves still cannot be joined, a provider that supports neither move nor rename, a folder moved out of the workspace, or the second half of a two-step swap such as `mv dist dist.old; mv dist.new dist`, the old copy stays, because losing it would cost files that exist nowhere else.
- **Edits you had not saved back to a device folder are kept.** The guard compared size before timestamps, and almost every edit changes length, so almost every unsaved edit was overwritten.
- Reopening a folder no longer discards edits made since it was opened. Files are replaced only when the device copy differs in size, carries no timestamp, or is newer.
- Saving a file inside a subfolder of a device folder reaches the device. The mirror was watched at its top level only.
- Workspace settings and dotfiles travel both ways. `.vscode/`, `.gitignore` and `.editorconfig` were copied in but never written back.
- Files you delete on the device no longer reappear from the stale local copy.
- Renaming a file onto an existing name no longer leaves a "file (1)" copy, and copying in from the device no longer uploads a half-written file.
- Opening the list of recent folders no longer deletes the copy of the folder you have open.
- Closing a device folder can no longer close the app, and no longer discards writes still queued.
- Opening a device folder no longer leaves a watcher and thread running after the screen they belong to is gone. Rotation during a sync used to restart the watcher that had just been shut down.
- A folder re-granted while the app is reclaiming lapsed folders is no longer wiped. Each candidate is checked against permissions as they stand at that moment.
- A folder synced from a device copies only into its own mirror. A provider-supplied name that was not a single path segment could place the file outside it.
- A folder-sync upload interrupted mid-copy can no longer pass as a device edit on the next open; the mirror is kept and the upload attempted again.
- A symbolic link inside a mirrored folder is no longer followed by the watcher, which could watch and copy content from outside the granted folder.
- `mkdir d && mv x d` now moves in one piece once `d` reaches the device, instead of silently leaving the old parent holding everything.
- A file deleted in the editor no longer leaves a stale record that blocks the rename replacing it or swallows the next save of it.
- "Open Recent Folder" no longer closes the app. Commands arriving from the editor now move to the main thread before building a dialog.

**Terminal, keyboard and layout**

- Shutting down the terminal host waits for it to finish, up to three seconds, instead of stopping it after 200 ms. Output still being written was lost mid-write.
- Shortcuts using a punctuation key work from the on-screen keyboard. Both input routes now answer from one key table, which gained comma, full stop, hyphen, plus, asterisk, percent, question mark, caret and dollar.
- Tapping Shift on the key row and then typing on the soft keyboard inserts the character. The interceptor now takes over for Ctrl and Alt chords only.
- Ctrl+comma opens Settings and Ctrl+space asks for suggestions; both were previously unreachable by touch.
- The backslash key works. It is reached by holding `/` on the second page of the key row, and the script built for it was not valid.
- Terminal profile picker was empty, leaving no way to switch terminals ([#3](https://github.com/rmyndharis/VSCodroid/issues/3)).
- Chat panels were unusable: the extra key row covered the bottom of the page, exactly where VS Code anchors the chat toolbar.
- Tap targets stay finger-sized whichever way you hold the device, and are reconsidered on every rotation and resize rather than fixed at page load. Sizing now follows the pointer rather than screen width.
- In landscape the editor no longer extends under the punch-hole camera, which is a separate inset from the system bars.
- The Toolchains screen no longer draws its title under the status bar or its grid under the navigation bar, and an instrumented test pins it.
- The first-run toolchain picker no longer anchors Skip and Continue where a 3-button navigation bar covers them.
- Status bar icons were invisible in light mode. The app is always dark, but the bars followed the device theme; they are now pinned to light-on-dark.
- A crash in the page renderer during startup no longer takes the whole app with it, and the recovered window keeps its spacing below the status bar.
- A WebView rebuilt after a renderer crash no longer comes back without its Android bridge.
- Cold start no longer crashes while the WebView still shows its placeholder URL. Thanks [@4in4in](https://github.com/4in4in) ([#6](https://github.com/rmyndharis/VSCodroid/pull/6)).
- The editor starts without waiting on the launcher shortcut being published. Cold-start handoff fell from 50 ms to 15 ms, and from 129 ms to 24 ms at worst.

**Toolchains**

- The Go toolchain is withdrawn. It ran but could not compile, and an install that still has it is removed on first launch, freeing 179 MB.
- The Get Started screen no longer offers Go, and neither do the README, user guide or privacy policy. The picker had already dropped it.
- A toolchain install that fails now says why: out of space, no connection, not in this release, or a download that did not match. It said only "Failed".
- On a Play Store install that reason is given too. Play's error code went only to the log, so a full disk and a dropped connection read alike there.
- A sideloaded toolchain install resolves `latest` once and takes both the digest and the payload from that release, so a release published mid-download no longer refuses the install.
- Installed toolchains can be run. Android refuses to execute any file in an app's data directory, so terminal commands are handed to the system loader. **The redirect is shell functions, so its reach is the shell's reach**: `make`, directly executed scripts and extension-spawned processes still hit the binary directly and are refused.
- Tasks, npm scripts and anything run through `bash -c` now find npm, npx and the toolchain commands, which existed only in interactive shells. Direct execution and `sh -c` still cannot.
- You can add and remove languages after first run. Touch and hold the app icon and choose **Manage toolchains**. The picker is shown once and previously had no other way in.
- **The Ruby toolchain was missing six commands**, `rake` among them. It shipped a fixed list; it now installs whatever the Ruby release provides.
- Ruby's `fiddle` could never load, because the library it links was not part of the download.
- **The Java toolchain could not start on 16 KB page devices.** A JDK dependency was built for 4 KB pages, and three further libraries that could never load no longer ship.
- Uninstalling Ruby no longer removes a library Python depends on. An uninstall now leaves alone anything the base installation also provides.
- A toolchain installed by an earlier version is repaired in place on upgrade, without re-downloading.
- Installing a toolchain reports failure when its record cannot be written, instead of claiming success while leaving the toolchain absent from the picker.
- Installed toolchains can no longer disappear from the app while their files stay on disk, which also lost the file list that removal needs.
- Removing a toolchain from inside the editor works; the editor passes the full pack name and removal recognised only the short one.
- Cancelling one toolchain download no longer cancels the others queued behind it.
- A toolchain download that ends early is refused rather than installed as complete, where the server reports a length.
- Installing from inside the editor no longer stops silently on Play installs, where a large download needs a confirmation nothing was listening for.
- First-run setup no longer gets stuck on the download screen when a pack is cancelled or Play reports nothing. Skipped packs are named rather than failing silently.

**Extensions and commands**

- An extension retired from the bundle is cleaned up once instead of on every app update, so reinstalling it from the marketplace no longer loses it at the next upgrade.
- **Open in Browser, Generate SSH Key, Copy SSH Public Key and About now exist.** All four were registered through a loader API the editor does not ship, so every attempt failed silently.
- **Open in Browser** told you it had worked when it had not. The bridge method returned nothing, so the relay answered success unconditionally.
- A link opened from inside the editor no longer disappears when the bridge declines it; the click falls through to the WebView's own handling.
- A browser launch that failed left the sign-in callback window open for ten minutes, during which any `vscodroid://callback` on the device was accepted.
- A sign-in page on plain http now completes. Only the Custom Tabs hand-off was recording itself, so a self-hosted provider reached through the system browser had its return refused.
- A sign-in opened by a link navigation rather than by the editor's own route now completes. That hand-off recorded nothing, so its return was refused with nothing said.
- Signing in when Android has closed the app mid-browser now tells you what happened instead of silently doing nothing.
- A sign-in that outlasts its window now says so instead of failing silently, and coming back after five minutes no longer discards a callback the editor was collecting.
- The **Browse Extensions** step on Get Started could never complete, so the walkthrough stayed permanently unfinished. It waited on a view identifier the workbench does not register.
- **Serve on Network** appears for people upgrading, not only on a clean install. The app now records which extensions it bundled last time, so a never-bundled identifier cannot read as one you removed.
- **Serve on Network** can find your dev server again. It read a system file Android does not let an app open, and the failure was indistinguishable from finding nothing.
- Extensions maintained by this project update when the app updates. What to unpack was decided from the version in the folder name, so a code change without a version change reached only new installs.
- Bundled extensions updated by an app upgrade are visible again after the manifest is reconciled, and uninstalling one sticks across upgrades.
- The web walkthrough greets users with VSCodroid branding again, and the hamburger menu returned to touch-friendly sizing.
- **Every folder opened in Restricted Mode**, and the setting meant to turn that off has never worked on this platform. The server's own switch is now used.
- **None of the app's own settings ever took effect**; they were written to a file the editor does not read.
- Python discovery no longer runs through a native locator that is missing from the extension build available here, which found no interpreters and warned on every Python command.
- The Tailwind CSS language server is visible to the process monitor again, so it can be reclaimed and appears under its own name.
- The HTML, CSS, JSON and Markdown language servers can now be reclaimed under memory pressure. All four launch without a file extension, so no name had ever matched them.
- Language server processes are identified correctly. The guard reported them fine throughout because it compared a different form of the name, and the same matching could shut down your own script whose path contained `eslint`.
- The process count in the status bar includes the server's bootstrap process, which the system counts against the same limit. Every threshold had fired one process late.

**Network and native components**

- **Git over HTTPS now works.** The helper git runs for HTTPS was installed where Android does not permit execution, and the bundled curl looked for a CA bundle at a path that does not exist here.
- A certificate store interrupted while being written no longer breaks HTTPS cloning permanently. An interrupted write leaves the previous store and rebuilds next time.
- Git subcommands pointed into a previous installation after an app update, and were repaired only on a fresh install.
- The editor writes its log files again. The logger it ships is a native component built against a C++ library Android lacks, so it failed quietly and held every message in memory.
- Claude Code sign-in died with "Socket is closed": Node abandoned each connection attempt after 250 ms, which the handshake regularly exceeded from a phone.
- HTTPS through the name-resolution proxy no longer gets a plain-HTTP error page spliced into an encrypted stream; the proxy closes the connection instead.
- Tunnelling to an IPv6 address through the local proxy failed, because the target was split on every colon. A malformed port there could take the server down at startup.
- Plain HTTP to an IPv6 address through the local proxy failed with a bad gateway.
- Closing a tab mid-transfer no longer leaves the proxy pulling the rest from the network with nothing to receive it.
- Prebuilt glibc addons could not load on Android 13 at all: the compatibility library referenced a symbol that does not exist before Android 14.
- The glibc shim's ctype table misclassified five of twelve character classes, and its `environ`, `stdout` and `stderr` exports loaded as NULL.
- Python's compression and database modules were dead on device: `bz2`, `lzma`, `compression.zstd`, `curses.panel` and `dbm.gnu` all failed on missing libraries.
- Native terminal and file-watcher addons are built from the same versions as the JavaScript beside them, and the build fails on a mismatch.
- Every shell command an extension runs failed. The bundled runtime's default shell was a path inside Termux's data directory, which this app cannot reach; it now uses Android's own.
- Every make target that runs a command failed, and git hooks, `!` aliases, filters and the pager with it: five more bundled tools carried that same unreachable shell.
- Anything the bundled Python or Ruby ran through a shell failed on a path inside another app's data directory: `subprocess(shell=True)`, Ruby's `system` and backticks. A Ruby toolchain installed before this release keeps the old files until it is removed and installed again.

**Storage management and reporting**

- The cache clear no longer deletes files outside the cache. A shortcut left in the temporary directory was followed out of it, and the project it pointed at was deleted and counted as reclaimed.
- The storage breakdown stops counting the same files repeatedly through links; it was reporting several hundred megabytes that are not in your storage.
- The low-storage warning names something you can do. It pointed at a Settings screen that does not exist; **VSCodroid: Show Storage Usage** and **VSCodroid: Clear Caches** are now reachable.
- Crash logs are written again on Android 13, 14 and 15. The report asked the thread for an identifier that only exists on Android 16, inside a catch that swallowed the failure.
- Crash reports from a release build can be read again. The mapping file was produced during the build and discarded; it is now kept with the release.

**Build and release**

- Release builds run again. Packaging the licence documents left a step nothing declared, and the only build that reaches it is the one a tag starts.
- A stalled package mirror no longer eats a whole build. Refreshing the index was unbounded, so it could consume the job's entire budget and report every later step as skipped.
- Unit tests re-run when a patch, the bootstrap script, a bundled extension manifest or a documented requirement changes. None was a declared input, so incremental runs served stale verdicts.
- A server tree built before the current terminal-host shutdown is refused rather than packaged; the patch check matched text an earlier version of that patch had already added.
- A server build release could take over the `latest` release pointer, which breaks toolchain downloads for every non-Play install. It is now kept out of that pointer permanently.
- A release can no longer be published with one of its files missing. Upload and publish both defaulted to warning rather than failing.
- Builds no longer re-download every bundled package. The cache pointed one directory above where packages are written, so it matched none of the 72 files there.
- The release manifest can no longer name a version the run did not install; the runtime and musl loader lines are written after verification, and cleared when their step begins.
- A check that examined nothing no longer reports a clean result. The server-tree architecture check printed its count unchanged when the count was zero.
- Every binary in the native library directory is checked at packaging, not only by the installer. Search's ripgrep had never been checked for page alignment, and that failure makes Search silently return nothing.
- The build's checks name the file they failed on instead of ending in a stack trace, carry on to the end of a tree rather than stopping at one damaged file, and no longer hang on a named pipe.
- The next VS Code upgrade will build. One of the twelve patches had prose rewritten without its hunk header adjusted, which `git apply` refuses to read. Pull requests now parse every patch.
- Five checks that could not fail now can, each confirmed by breaking what it guards and watching it go red.
- The on-device suite no longer passes git's HTTPS helper when the helper is absent, or when the check could not run at all.
- Two on-device checks no longer report a working install as broken, and the toolchain shortcut check now proves the shortcut opens its screen, not merely that it exists.
- Building from source reports a missing Android NDK immediately instead of twenty minutes in. Set `REQUIRE_NDK=0` to skip.
- Following the contributing guide's build steps produces the same app CI builds. Three steps were missing, and a check now fails the build when the documented steps and CI diverge.
- Build and release workflows no longer fail when the runner's package index is out of date.
- Launching no longer crashes outright if refreshing tool paths fails, and comments and formatting in `settings.json` survive that refresh.
- A Claude Code wrapper you pointed somewhere yourself is no longer overwritten on every launch.
- The bundled npm tree keeps its licence files. A sweep aimed at READMEs took npm's own LICENSE and 28 dependency notices with it; the build now counts what survives.

**Documentation**

- The white-screen fix no longer sends readers to Clear Data without saying it deletes every project, and now lists how to rescue unsaved work first.
- The user guide's list of bundled extensions matches what ships. It named two that are not included and listed an included one under "extensions to install".
- The on-device toolchain checklist can be followed. Its five rows pointed at a Settings screen that does not exist.
- Fourteen disagreements between the bridge API documentation and the bridge, including an SSH argument documented as a key type when it is the comment, and seven methods missing entirely.
- Several documents described things the app no longer does: a fork rather than an MIT build, Rust and C/C++ toolchains, Play-only delivery, and a release-asset list omitting the toolchain downloads.
- The attribution for Code - OSS reproduces the copyright line exactly as the shipped licence file has it.
- Legal notices no longer list fixed versions for Node.js, Python, Bash, tmux and Make, none of which this repository pins.
- The placeholder page shown before the editor is installed no longer points at a build script that does not exist.

### Removed

- GitLens, bundled by earlier versions, is cleared from devices that still have it, roughly 22 MB. Installing it yourself from the marketplace is unaffected.
- An unused layout and seventeen unused strings left over from an earlier key row. No user-visible change.

## [1.0.0] - 2026-04-21

### 🎉 First Production Release on Google Play Store!

VSCodroid is now publicly available on Google Play. This release represents the cumulative work across milestones M0 to M6, bringing a full VS Code IDE experience to Android.

### Added
- CI/CD pipeline: test job in CI, tag-triggered release workflow, GitHub Pages deployment
- Privacy policy hosted on GitHub Pages
- "VSCodroid: About" command in command palette with version info and legal links
- Third-party attribution file (NOTICE.md)
- User guide documentation
- Full changelog with milestone history

### Fixed
- Edge-to-edge display: upgrade AGP 8.9.1 + Activity 1.12.4 + Core 1.16.0 for proper edge-to-edge support
- Material library updated to 1.14.0-alpha09 to resolve edge-to-edge warnings
- Remove deprecated edge-to-edge theme attributes and fitsSystemWindows from layouts

### Changed
- Google Play production access granted: app now publicly available

## [0.2.9] - 2026-02-27

The last of four releases in twelve days that each corrected one part of the same
problem: the app drew behind the system bars without accounting for them. This one
moved to AGP 8.9.1 with Activity 1.12.4 and Core 1.16.0.

## [0.2.8] - 2026-02-27

Material updated to 1.14.0-alpha09, which cleared the edge-to-edge warnings the
previous release surfaced.

## [0.2.5] - 2026-02-27

Removed theme attributes for edge-to-edge handling that the platform had
deprecated.

## [0.2.4] - 2026-02-26

Removed `fitsSystemWindows` from the layouts, where it worked against the
edge-to-edge handling rather than with it.

## [0.2.3] - 2026-02-15

Edge-to-edge layout corrections, the Manage section hidden, and the Activity Bar
no longer overflowing. Release signing gained a local configuration and a
`build-aab.sh` script, so a bundle could be produced outside CI.

## [0.2.2-m6] - 2026-02-14

The release that got the app onto Google Play, and the last one before 1.0.0.

Extensions could sign in and stay signed in: OAuth callbacks now return from
Chrome to the WebView through an intent, and extension secrets survive a restart
instead of being asked for again. Reopening the app while its server was already
running no longer showed a white screen. The mobile menu and the on-screen
keyboard stopped fighting each other over the same space.

An OpenSSH client was bundled, with its libraries and corrected paths. App
upgrades gained migration hooks, so an update preserves what the previous version
wrote. Cleartext traffic was restricted to localhost and URL validation tightened.

Verified on four physical devices rather than an emulator -- a Redmi on Android
13, a POCO with 4 GB of RAM on Android 14, and a OnePlus on Android 16 -- along
with the toolchain download, its HTTP fallback, uninstall cleanup, and a release
build with R8 enabled.

---

**About the six entries above, this one included.** They were written retroactively, reconstructed
from the commit history, because these releases shipped without changelog entries
at the time. What each one says is what its commits did; none of it was recorded
as a release note when it happened. Two of the fixes -- the AGP and Material
upgrades -- also appear under 1.0.0, which was written as a cumulative note
covering everything since 0.1.0.

There is no 0.2.6 or 0.2.7. No such tag was ever created, so nothing is missing
between 0.2.5 and 0.2.8.

## [0.1.0-m0] - 2026-02-10

This release represents the cumulative work across milestones M0 through M5, bringing VSCodroid from initial project structure to a fully functional IDE on Android.

### M5: Quick Wins & Developer Experience
- SSH key management: generate ed25519 keys and copy public key from command palette
- "Open in Browser" command for previewing localhost dev servers (Vite, NestJS, etc.)
- Selective `platform-fix.js` preload for npm/node-gyp compatibility (no longer breaks Rollup/esbuild)
- Enhanced process monitor with tiered warnings, kill idle servers command, and storage display
- Bundled debug launch configurations (Attach to Node.js, NestJS Debug, Run Current File)
- `diffEditor.wordWrap` enabled by default
- `npm --prefer-offline` for faster installs

### M4: Polish & Stability
- On-demand toolchains via Play Asset Delivery (Go, Ruby, Java)
- Language Picker UI for first-run toolchain selection
- Toolchain settings screen for install/remove management
- npm 10.8.2 bundled with bash shell functions (noexec workaround)
- Python 3.12.12 bundled from Termux with full stdlib and pip
- Welcome walkthrough extension
- OAuth flow for GitHub authentication via Chrome Custom Tabs
- Storage management: breakdown display, cache clearing
- Crash reporter with bug report generation
- AAPT `ignoreAssetsPattern` fix for underscore-prefixed directories

### M3: SAF & Extensions
- SAF (Storage Access Framework) integration for opening device folders
- SAF two-way sync with file watcher for external storage
- Bundled extensions: One Dark Pro, ESLint, Prettier, Tailwind CSS, GitLens, Python
- Extension version pinning for VS Code 1.96.4 compatibility
- Process monitor extension with status bar indicator and phantom process tree

### M2: Terminal & Mobile UX
- Native node-pty (cross-compiled for ARM64 Android) replacing pipeTerminal.js shim
- Real PTY terminals via `/dev/pts/*`: vim, tmux, readline, colors, job control all work
- Extra Key Row with Ctrl, Alt, Tab, Esc, arrows, brackets, parens, semicolons
- Touch target enlargement CSS for phone-sized screens
- Safe area padding for round-corner devices and display cutouts
- WebView crash recovery with folder context restoration
- Back button navigation integration
- ptyHost as worker_thread (saves phantom process slot)
- Stale symlink detection and recreation on APK reinstall

### M1: Extension Host & Process Management
- Extension Host converted from child_process.fork() to worker_thread
- Phantom process monitor scanning by UID across all processes
- Memory pressure signal path: Kotlin onTrimMemory to process-monitor.js
- Idle language server cleanup (5-minute timeout)
- BroadcastChannel relay for browser extension access to AndroidBridge

### M0: Foundation
- VS Code 1.96.4 Web Client + Server running locally on Android
- Pre-built VS Code Server from Microsoft CDN with Android-specific patches
- Node.js 20.18.1 cross-compiled for ARM64 Android (48 MB libnode.so)
- vsda signing bypass (regex-replace signService.validate with Promise.resolve)
- Native module shims for spdlog and native-watchdog
- CDN URL interception in WebViewClient (rewrite vscode-cdn.net to localhost)
- Webview service worker disabled (Android WebView lifecycle incompatibility)
- Browser extension stubs for 17 built-in extensions
- Workspace Trust bypass for local remote connections
- process.platform "android" → "linux" patching (5 pattern types in minified code)
- product.json branding (VSCodroid, Open VSX marketplace)
- Foreground Service with specialUse for server persistence
- Bundled tools: Bash 5.3.9, Git 2.53.0, tmux 3.6a, Make 4.4.1, OpenSSH, ripgrep
- Open VSX extension marketplace integration
- SSL certificate configuration for HTTPS in Node.js
- Git path configuration for VS Code Git extension
- Health check polling for server readiness
- Android intent handling for "Open with VSCodroid"

[Unreleased]: https://github.com/rmyndharis/VSCodroid/compare/v1.14.2...HEAD
[1.14.2]: https://github.com/rmyndharis/VSCodroid/compare/v1.14.1...v1.14.2
[1.14.1]: https://github.com/rmyndharis/VSCodroid/compare/v1.14.0...v1.14.1
[1.14.0]: https://github.com/rmyndharis/VSCodroid/compare/v1.13.0...v1.14.0
[1.13.0]: https://github.com/rmyndharis/VSCodroid/compare/v1.12.0...v1.13.0
[1.12.0]: https://github.com/rmyndharis/VSCodroid/compare/v1.11.0...v1.12.0
[1.11.0]: https://github.com/rmyndharis/VSCodroid/compare/v1.10.1...v1.11.0
[1.10.1]: https://github.com/rmyndharis/VSCodroid/compare/v1.10.0...v1.10.1
[1.10.0]: https://github.com/rmyndharis/VSCodroid/compare/v1.9.0...v1.10.0
[1.9.0]: https://github.com/rmyndharis/VSCodroid/compare/v1.8.0...v1.9.0
[1.8.0]: https://github.com/rmyndharis/VSCodroid/compare/v1.7.0...v1.8.0
[1.7.0]: https://github.com/rmyndharis/VSCodroid/compare/v1.6.0...v1.7.0
[1.6.0]: https://github.com/rmyndharis/VSCodroid/compare/v1.5.0...v1.6.0
[1.5.0]: https://github.com/rmyndharis/VSCodroid/compare/v1.4.0...v1.5.0
[1.4.0]: https://github.com/rmyndharis/VSCodroid/compare/v1.3.0...v1.4.0
[1.3.0]: https://github.com/rmyndharis/VSCodroid/compare/v1.2.0...v1.3.0
[1.2.0]: https://github.com/rmyndharis/VSCodroid/compare/v1.1.0...v1.2.0
[1.1.0]: https://github.com/rmyndharis/VSCodroid/compare/v1.0.0...v1.1.0
[1.0.0]: https://github.com/rmyndharis/VSCodroid/compare/v0.2.9...v1.0.0
[0.2.9]: https://github.com/rmyndharis/VSCodroid/compare/v0.2.8...v0.2.9
[0.2.8]: https://github.com/rmyndharis/VSCodroid/compare/v0.2.5...v0.2.8
[0.2.5]: https://github.com/rmyndharis/VSCodroid/compare/v0.2.4...v0.2.5
[0.2.4]: https://github.com/rmyndharis/VSCodroid/compare/v0.2.3...v0.2.4
[0.2.3]: https://github.com/rmyndharis/VSCodroid/compare/v0.2.2-m6...v0.2.3
[0.2.2-m6]: https://github.com/rmyndharis/VSCodroid/compare/v0.1.0-alpha...v0.2.2-m6
[0.1.0-m0]: https://github.com/rmyndharis/VSCodroid/releases/tag/v0.1.0-alpha
