// @ts-check

/**
 * VSCodroid SAF Bridge Extension (Browser)
 *
 * Runs in the Web Extension Host (Web Worker) and communicates with the
 * AndroidBridge in the main WebView page via BroadcastChannel relay.
 *
 * The relay script is injected by MainActivity.injectBridgeRelay() into the
 * main page, where it listens on BroadcastChannel 'vscodroid-bridge' and
 * forwards commands to the AndroidBridge JavascriptInterface.
 *
 * Commands:
 * - vscodroid.openFolderFromDevice : Opens SAF folder picker, or with All files access a folder in place
 * - vscodroid.allowAllFilesAccess  : Explains All files access and shows Android's switch for it
 * - vscodroid.openRecentFolder     : Shows Quick Pick of recently opened folders
 * - vscodroid.openInBrowser        : Opens a URL in the device browser
 * - vscodroid.generateSshKey       : Creates ~/.ssh/id_ed25519
 * - vscodroid.copySshPublicKey     : Copies the public key to the clipboard
 * - vscodroid.showStorageUsage     : Per-component storage breakdown
 * - vscodroid.manageDeviceFolders  : Lists the local copies of device folders and removes one
 * - vscodroid.manageTrustedFolders : Opens the Android list of trusted folders, to forget some
 * - vscodroid.clearCaches          : Deletes cached data, reports bytes freed
 * - vscodroid.manageToolchains     : Opens the Android Toolchains screen
 * - vscodroid.runInTermux          : Opens the Android Run in Termux screen
 * - vscodroid.toggleExtraKeyRow    : Hides or shows the key row above the keyboard
 * - vscodroid.arrowKeyLayout       : Switches between swipe trackpad and separate arrow keys
 * - vscodroid.uiScale              : Sets the size of the whole interface
 * - vscodroid.about                : Opens the Android About dialog
 * - vscodroid.copyBugReport        : Opens a bug report to read, then copies it
 * - vscodroid.runFile              : Runs the open file in a terminal, from the editor title bar
 *
 * It also warns about a workspace folder opened by path on shared storage, and
 * offers Open Folder from Device instead; and it offers to reopen a device
 * folder still shown by its copy's hash under the folder's own name.
 */

const vscode = require('vscode');

/** @type {BroadcastChannel | undefined} */
let _channel;

/** @type {Map<string, {resolve: Function, reject: Function, timer?: ReturnType<typeof setTimeout>}>} */
const _pending = new Map();

/**
 * Returns the shared BroadcastChannel, creating it on first call.
 * Installs a message handler to route responses to pending promises.
 */
function getChannel() {
    if (_channel) return _channel;
    _channel = new BroadcastChannel('vscodroid-bridge');
    _channel.onmessage = (e) => {
        const { id, ok, data, error } = e.data || {};
        const cb = _pending.get(id);
        if (!cb) return;
        _pending.delete(id);
        clearTimeout(cb.timer);
        if (ok) cb.resolve(data);
        else cb.reject(new Error(error || vscode.l10n.t('Bridge error')));
    };
    return _channel;
}

/**
 * How long to wait for a command that only has to be relayed.
 *
 * The relay posts back from the page's main thread as soon as the bridge method
 * returns, and for most commands that is a field read or a hand-off to an
 * Activity, so anything past a moment means the relay is not there at all.
 */
const BRIDGE_TIMEOUT_MS = 5000;

/** Non-destructive storage calls may traverse the user's complete directory trees. */
const DISK_WALK_TIMEOUT_MS = 120000;

/**
 * Sends a command to the main page relay and returns a promise for the response.
 * @param {string} cmd
 * @param {Record<string, *>} [extra]
 * @param {number} [timeoutMs]
 * @returns {Promise<*>}
 */
function sendBridgeCommand(cmd, extra = {}, timeoutMs = BRIDGE_TIMEOUT_MS) {
    return new Promise((resolve, reject) => {
        const id = Math.random().toString(36).slice(2);
        /** @type {{resolve: Function, reject: Function, timer?: ReturnType<typeof setTimeout>}} */
        const entry = { resolve, reject };
        _pending.set(id, entry);

        try {
            getChannel().postMessage({ cmd, id, ...extra });
        } catch (/** @type {*} */ err) {
            _pending.delete(id);
            reject(err);
            return;
        }

        if (!_pending.has(id)) return;

        entry.timer = setTimeout(() => {
            if (_pending.delete(id)) {
                const error = new Error(vscode.l10n.t('Bridge timeout: is the app running on Android?'));
                error.name = 'BridgeTimeoutError';
                reject(error);
            }
        }, timeoutMs);
    });
}

/**
 * The top of the device's shared storage when the person has given the app
 * Android's All files access, and '' when not. Asked each time: the switch is
 * in Android's settings and can change while the editor is open.
 * @returns {Promise<string>}
 */
async function allFilesAccessRoot() {
    const root = await sendBridgeCommand('getAllFilesAccessRoot');
    return typeof root === 'string' ? root : '';
}

/** How often, and for how long, the app is asked about the access after Android's switch was shown. */
const ACCESS_POLL_MS = 1500;
const ACCESS_WAIT_MS = 3 * 60 * 1000;
/** Moved by every run of Allow All Files Access, so an earlier wait stops. */
let accessWait = 0;

/**
 * Reads the Explorer again once All files access is on, when a folder on
 * shared storage is open, and gives up after [ACCESS_WAIT_MS] or when [current]
 * says the wait is over. Never rejects: nobody waits for it.
 * @param {() => boolean} current
 */
async function refreshOnceAccessIsGiven(current) {
    // By the clock and not by turns: a turn is as long as the app takes to answer.
    const until = Date.now() + ACCESS_WAIT_MS;
    while (Date.now() < until) {
        await new Promise((resolve) => setTimeout(resolve, ACCESS_POLL_MS));
        if (!current()) return;
        let root = '';
        try {
            root = await allFilesAccessRoot();
        } catch (_) {
            // No answer this turn: asked again at the next.
        }
        if (!current()) return;
        if (root) {
            // Only for a folder whose files were hidden: the command also brings
            // the Explorer forward, which nobody asked for with no such folder open.
            const hidden = (vscode.workspace.workspaceFolders || [])
                .some((folder) => sharedStorageFolder(folder.uri.path));
            if (hidden) {
                try {
                    await vscode.commands.executeCommand('workbench.files.action.refreshFilesExplorer');
                } catch (_) {
                    // The Explorer shows the files at its next refresh.
                }
            }
            return;
        }
    }
}

/** Moved by every activation and deactivation: work begun for an older page stops. */
let actionGeneration = 0;
/**
 * Moved by every run, so a newer run stops an older one still on its way, and a run stops a move
 * to a named path already chosen. Its own counter: a run moved the one above, so a run made while
 * the reopen-by-name offer was up left Reopen and Don't Ask Again doing nothing, and the second
 * not even kept.
 */
let runGeneration = 0;

/** The record of installed on-demand toolchains, from this extension's own directory. */
const TOOLCHAIN_STATE = ['..', '..', 'toolchains.json'];

/**
 * Reads compiler flags for C or C++ from `vscodroid.runFile`, splits them into
 * individual arguments (honoring single/double quotes and backslash escapes),
 * and rejects control characters or unclosed quotes. Each token is later quoted
 * with `shellQuote` so no shell metacharacter can execute in bash.
 * @param {string} key
 * @param {vscode.Uri} documentUri
 * @returns {{ tokens: string[], error?: 'control' | 'unclosed' }}
 */
function readCompilerFlags(key, documentUri) {
    const raw = vscode.workspace.getConfiguration?.('vscodroid.runFile', documentUri)?.get?.(key);
    if (Array.isArray(raw)) {
        const tokens = [];
        for (const entry of raw) {
            if (typeof entry !== 'string') continue;
            if (/[\u0000-\u001f\u007f]/.test(entry)) return { tokens: [], error: 'control' };
            const trimmed = entry.trim();
            if (trimmed) tokens.push(trimmed);
        }
        return { tokens };
    }
    if (typeof raw !== 'string') return { tokens: [] };
    if (/[\u0000-\u001f\u007f]/.test(raw)) return { tokens: [], error: 'control' };
    const tokens = [];
    let current = '';
    let inToken = false;
    let quote = null;
    for (let i = 0; i < raw.length; i += 1) {
        const ch = raw[i];
        if (quote === "'") {
            if (ch === "'") {
                quote = null;
            } else {
                current += ch;
            }
            continue;
        }
        if (quote === '"') {
            if (ch === '"') {
                quote = null;
            } else if (ch === '\\' && i + 1 < raw.length && /["\\$`]/.test(raw[i + 1])) {
                i += 1;
                current += raw[i];
            } else {
                current += ch;
            }
            continue;
        }
        if (ch === ' ') {
            if (inToken) {
                tokens.push(current);
                current = '';
                inToken = false;
            }
        } else if (ch === "'" || ch === '"') {
            quote = ch;
            inToken = true;
        } else if (ch === '\\' && i + 1 < raw.length) {
            i += 1;
            current += raw[i];
            inToken = true;
        } else {
            current += ch;
            inToken = true;
        }
    }
    if (quote !== null) return { tokens: [], error: 'unclosed' };
    if (inToken) tokens.push(current);
    return { tokens };
}

/**
 * What the Run button runs, by language id. `toolchain` is the name in toolchains.json of
 * the on-demand toolchain the language needs, `label` what to call it when it is missing.
 * The keys are the languages named in the button's `when` in package.json; a test keeps the
 * two equal. A C or C++ binary goes to $TMPDIR, so that a folder opened from the device
 * never gets one written into it.
 */
const RUN_COMMANDS = {
    javascript: { command: (/** @type {string} */ file) => `node ${file}` },
    typescript: { command: (/** @type {string} */ file) => `node ${file}` },
    shellscript: { command: (/** @type {string} */ file) => `bash ${file}` },
    ruby: { toolchain: 'ruby', label: 'Ruby', command: (/** @type {string} */ file) => `ruby ${file}` },
    java: { toolchain: 'java', label: 'Java 25', command: (/** @type {string} */ file) => `java ${file}` },
    c: { toolchain: 'cpp', label: 'C/C++', flagKey: 'cFlags', command: (/** @type {string} */ file, /** @type {string} */ flags = '') => `cc ${file}${flags ? ' ' + flags : ''} -o "$TMPDIR/vscodroid-run" && "$TMPDIR/vscodroid-run"` },
    cpp: { toolchain: 'cpp', label: 'C/C++', flagKey: 'cppFlags', command: (/** @type {string} */ file, /** @type {string} */ flags = '') => `c++ ${file}${flags ? ' ' + flags : ''} -o "$TMPDIR/vscodroid-run" && "$TMPDIR/vscodroid-run"` },
};

/** A path as a single shell word. */
function shellQuote(/** @type {string} */ path) {
    return `'${path.replace(/'/g, `'\\''`)}'`;
}

/**
 * The names of the installed toolchains, or undefined when the record cannot be read for a
 * reason other than there being none yet: the first install writes the file.
 * @param {vscode.ExtensionContext} context
 * @returns {Promise<string[] | undefined>}
 */
async function installedToolchains(context) {
    try {
        const record = await vscode.workspace.fs.readFile(vscode.Uri.joinPath(context.extensionUri, ...TOOLCHAIN_STATE));
        return JSON.parse(new TextDecoder().decode(record)).map((/** @type {{name: string}} */ t) => t.name);
    } catch (/** @type {*} */ err) {
        return err && err.code === 'FileNotFound' ? [] : undefined;
    }
}

/**
 * @param {vscode.ExtensionContext} context
 */
function activate(context) {
    const activation = ++actionGeneration;

    // -- Open Folder from Device --

    // With All files access a device folder has two ways to open: in place, by its
    // path, or as before through Android's picker, as a copy this app keeps in
    // step. The question is asked only once the access is given, so a person who
    // never gave it gets the picker exactly as before.
    const openFolderCmd = vscode.commands.registerCommand(
        'vscodroid.openFolderFromDevice',
        async () => {
            let root = '';
            try {
                root = await allFilesAccessRoot();
            } catch (_) {
                // No answer about the access: the picker needs none.
            }
            if (root) {
                // A dialog and not a pick list: a list shows one line of each choice
                // and cuts it at the width of a phone, where the difference is said.
                const inPlace = vscode.l10n.t('Open in Place');
                const copy = vscode.l10n.t('Open a Copy');
                const pick = await vscode.window.showInformationMessage(
                    vscode.l10n.t('How should the folder open?'),
                    {
                        modal: true,
                        detail: vscode.l10n.t("In place opens the folder itself, by its path: programs in it cannot be run directly, and it cannot hold links. A copy goes through Android's folder picker: VSCodroid works on a copy in the app and writes your changes back."),
                    },
                    inPlace, copy
                );
                if (!pick) return;
                if (pick === inPlace) {
                    try {
                        const picked = await vscode.window.showOpenDialog({
                            canSelectFolders: true,
                            canSelectFiles: false,
                            canSelectMany: false,
                            defaultUri: context.extensionUri.with({ path: root }),
                            openLabel: inPlace,
                            title: vscode.l10n.t('Open Device Folder in Place'),
                        });
                        if (picked && picked.length) {
                            await vscode.commands.executeCommand(
                                'vscode.openFolder', picked[0], { forceReuseWindow: true }
                            );
                        }
                    } catch (/** @type {*} */ err) {
                        vscode.window.showErrorMessage(
                            vscode.l10n.t('Failed to open the folder in place: {0}', err.message)
                        );
                    }
                    return;
                }
            }
            try {
                await sendBridgeCommand('openFolderPicker');
            } catch (/** @type {*} */ err) {
                vscode.window.showWarningMessage(
                    vscode.l10n.t('Failed to open folder picker: {0}', err.message)
                );
            }
        }
    );

    // -- All files access --

    // Says what the access is for and what it lets the app do before Android's
    // own switch is shown. The switch is Android's and only the person can turn
    // it: the bridge call puts that screen up and gives nothing. Once the access
    // is on, the Explorer is read again, so a folder on shared storage that is
    // open shows the files it was hiding. The app is asked every so often for a
    // few minutes, because nothing tells the page that the person is back: with
    // Android's screen in front it is hidden and shown, and never loses the
    // focus, measured on an API 36 emulator.
    const allFilesAccessCmd = vscode.commands.registerCommand(
        'vscodroid.allowAllFilesAccess',
        async () => {
            try {
                if (await allFilesAccessRoot()) {
                    vscode.window.showInformationMessage(
                        vscode.l10n.t('All files access is on. Open Folder from Device now offers to open a folder in place.')
                    );
                    return;
                }
                const go = vscode.l10n.t('Continue');
                const action = await vscode.window.showInformationMessage(
                    vscode.l10n.t('Allow VSCodroid to open device folders in place?'),
                    {
                        modal: true,
                        detail: vscode.l10n.t("With Android's All files access, a folder in Documents, Download or on an SD card opens by its path, with no copy inside the app. VSCodroid can then read and change every file on shared storage. Android asks you next, and you can switch the access off in its settings at any time."),
                    },
                    go
                );
                if (action !== go) return;
                await sendBridgeCommand('requestAllFilesAccess');
                // Only once Android's screen is up: there is nothing to wait for otherwise.
                const wait = ++accessWait;
                refreshOnceAccessIsGiven(() => wait === accessWait && activation === actionGeneration);
            } catch (/** @type {*} */ err) {
                vscode.window.showErrorMessage(
                    vscode.l10n.t('Could not show the All files access setting: {0}', err.message)
                );
            }
        }
    );

    // -- Open Recent Folder --

    const recentFolderCmd = vscode.commands.registerCommand(
        'vscodroid.openRecentFolder',
        async () => {
            try {
                const json = /** @type {string} */ (
                    await sendBridgeCommand('getRecentFolders')
                );
                const folders = JSON.parse(json || '[]');

                if (folders.length === 0) {
                    const openFolderBtn = vscode.l10n.t('Open Folder');
                    const action = await vscode.window.showInformationMessage(
                        vscode.l10n.t('No recent folders. Would you like to open a folder from your device?'),
                        openFolderBtn
                    );
                    if (action === openFolderBtn) {
                        vscode.commands.executeCommand('vscodroid.openFolderFromDevice');
                    }
                    return;
                }

                /** @type {vscode.QuickPickItem[]} */
                const items = folders.map(
                    (/** @type {{ name: string; uri: string; lastOpened: number }} */ f) => ({
                        label: `$(folder) ${f.name}`,
                        description: formatRelativeTime(f.lastOpened),
                        detail: f.uri
                    })
                );

                // Add "Browse..." option at the bottom
                items.push({
                    label: `$(folder-opened) ${vscode.l10n.t('Browse device...')}`,
                    description: vscode.l10n.t('Open SAF folder picker'),
                    detail: ''
                });

                const selected = await vscode.window.showQuickPick(items, {
                    placeHolder: vscode.l10n.t('Select a recent folder or browse device'),
                    matchOnDescription: true,
                    matchOnDetail: true
                });

                if (!selected) return;

                const selectedDetail = selected.detail || '';
                if (!selectedDetail) {
                    vscode.commands.executeCommand('vscodroid.openFolderFromDevice');
                } else {
                    await sendBridgeCommand('openRecentFolder', { uri: selectedDetail });
                }
            } catch (/** @type {*} */ err) {
                vscode.window.showErrorMessage(
                    vscode.l10n.t('Failed to load recent folders: {0}', err.message)
                );
            }
        }
    );

    // -- Open in Browser --

    let lastBrowserUrl = typeof context.globalState?.get === 'function'
        ? String(context.globalState.get(LAST_BROWSER_URL, '') || '')
        : '';

    // Compact right-side shortcut to reopen active localhost servers or the last
    // opened URL without restarting a dev server extension. Keeps an explicit id
    // so it never shares a table slot with another extension host's items, and
    // invokes `vscodroid.openLocalServer` on demand so `serve-network` stays lazy.
    const openInBrowserItem = vscode.window.createStatusBarItem(
        'openInBrowser',
        vscode.StatusBarAlignment ? vscode.StatusBarAlignment.Right : 2,
        -90
    );
    /** @param {string} url */
    const updateOpenInBrowserItem = (url) => {
        const title = vscode.l10n.t('Open in Browser');
        openInBrowserItem.name = title;
        openInBrowserItem.text = '$(globe)';
        openInBrowserItem.tooltip = url
            ? vscode.l10n.t('Open in Browser ({0})', url)
            : title;
        openInBrowserItem.command = {
            title,
            command: 'vscodroid.openInBrowser',
            arguments: [{ fromStatusBar: true }]
        };
    };
    updateOpenInBrowserItem(lastBrowserUrl);
    if (typeof openInBrowserItem.show === 'function') {
        openInBrowserItem.show();
    }

    const openInBrowserCmd = vscode.commands.registerCommand(
        'vscodroid.openInBrowser',
        async (/** @type {unknown} */ arg) => {
            if (arg && typeof arg === 'object') {
                const opts = /** @type {*} */ (arg);
                if (opts.queryLastUrl === true) {
                    return lastBrowserUrl;
                }
                if (opts.fromStatusBar === true) {
                    try {
                        await vscode.commands.executeCommand(
                            'vscodroid.openLocalServer',
                            lastBrowserUrl || undefined
                        );
                        return true;
                    } catch {
                        // Remote Node extension host unavailable or serve-network disabled;
                        // fall through to the direct URL prompt on this browser host.
                    }
                }
            }
            const returnOpenedUrl = Boolean(arg && typeof arg === 'object' && /** @type {*} */ (arg).returnUrl === true);
            const directUrl = typeof arg === 'string'
                ? arg
                : (arg && typeof arg === 'object' && typeof /** @type {*} */ (arg).url === 'string'
                    ? /** @type {*} */ (arg).url
                    : undefined);
            const rawUrl = typeof directUrl === 'string' && directUrl.trim()
                ? directUrl
                : await vscode.window.showInputBox({
                    title: vscode.l10n.t('Open in Browser'),
                    prompt: vscode.l10n.t('Enter a URL to open in your device browser'),
                    value: lastBrowserUrl || 'http://localhost:'
                });
            if (!rawUrl || !rawUrl.trim()) return returnOpenedUrl ? null : false;
            const targetUrl = rawUrl.trim();

            try {
                await sendBridgeCommand('openExternalUrl', { url: targetUrl });
            } catch (/** @type {*} */ err) {
                vscode.window.showErrorMessage(
                    vscode.l10n.t('Failed to open browser: {0}', err.message)
                );
                return returnOpenedUrl ? null : false;
            }

            // Persist only after Android accepts the URL so typos and declined
            // links never replace a working address.
            lastBrowserUrl = targetUrl;
            updateOpenInBrowserItem(targetUrl);
            try {
                if (typeof context.globalState?.update === 'function') {
                    await context.globalState.update(LAST_BROWSER_URL, targetUrl);
                }
            } catch {
                // Browser already opened; ignore storage errors.
            }
            return returnOpenedUrl ? targetUrl : true;
        }
    );

    // -- SSH keys --

    const generateSshKeyCmd = vscode.commands.registerCommand(
        'vscodroid.generateSshKey',
        async () => {
            try {
                const json = /** @type {string} */ (await sendBridgeCommand('generateSshKey'));
                const result = JSON.parse(json || '{}');
                if (result.success) {
                    // The bridge raises `existed` for a whole pair it found rather
                    // than made, and it never overwrites one. Reporting a creation
                    // either way told a user their key had just been replaced, which
                    // is the one thing that would break every host they had already
                    // added the old one to.
                    vscode.window.showInformationMessage(
                        result.existed
                            ? vscode.l10n.t('An SSH key is already set up at ~/.ssh/id_ed25519. Run "VSCodroid: Copy SSH Public Key" to add it to your Git host.')
                            : vscode.l10n.t('SSH key created at ~/.ssh/id_ed25519. Run "VSCodroid: Copy SSH Public Key" to add it to your Git host.')
                    );
                } else {
                    vscode.window.showErrorMessage(
                        vscode.l10n.t(
                            'SSH key generation failed: {0}',
                            result.error || vscode.l10n.t('unknown error')
                        )
                    );
                }
            } catch (/** @type {*} */ err) {
                vscode.window.showErrorMessage(
                    vscode.l10n.t('SSH key generation failed: {0}', err.message)
                );
            }
        }
    );

    const copySshPublicKeyCmd = vscode.commands.registerCommand(
        'vscodroid.copySshPublicKey',
        async () => {
            try {
                const pubKey = /** @type {string} */ (await sendBridgeCommand('getSshPublicKey'));
                if (!pubKey || !pubKey.trim()) {
                    vscode.window.showWarningMessage(
                        vscode.l10n.t('No SSH key yet. Run "VSCodroid: Generate SSH Key" first.')
                    );
                    return;
                }
                // The editor's own clipboard, so this needs nothing from Android.
                await vscode.env.clipboard.writeText(pubKey.trim());
                vscode.window.showInformationMessage(
                    vscode.l10n.t('SSH public key copied to clipboard.')
                );
            } catch (/** @type {*} */ err) {
                vscode.window.showErrorMessage(
                    vscode.l10n.t('Could not read the SSH public key: {0}', err.message)
                );
            }
        }
    );

    // -- Storage --

    const storageUsageCmd = vscode.commands.registerCommand(
        'vscodroid.showStorageUsage',
        async () => {
            try {
                const json = /** @type {string} */ (
                    await sendBridgeCommand('getStorageBreakdown', {}, DISK_WALK_TIMEOUT_MS)
                );
                const b = JSON.parse(json || '{}');

                // Total first, then the parts largest-first: on a device that is out of
                // space the question is which one to act on, and an alphabetical or
                // declaration-ordered list makes that a reading exercise.
                // Which rows the clear action can actually reach. Sent by the
                // Kotlin side, which is the only place that knows what
                // clearCaches deletes; a copy here would go stale the first time
                // that method changed.
                const clearable = new Set(
                    Array.isArray(b.clearable) ? b.clearable : []
                );

                const parts = Object.keys(b)
                    .filter((k) => k !== 'total' && k !== 'clearable')
                    .map((k) => ({
                        key: k,
                        bytes: Number(b[k]) || 0,
                        clearable: clearable.has(k)
                    }))
                    .sort((x, y) => y.bytes - x.bytes);

                /** @type {(vscode.QuickPickItem & { key?: string })[]} */
                const items = [
                    {
                        label: `$(database) ${vscode.l10n.t('Total: {0}', formatBytes(Number(b.total) || 0))}`,
                        description: vscode.l10n.t('app storage in use')
                    },
                    ...parts.map((p) => ({
                        key: p.key,
                        label: `$(circle-filled) ${storageLabel(p.key)}`,
                        description: p.clearable
                            ? vscode.l10n.t('{0} (can be cleared)', formatBytes(p.bytes))
                            : formatBytes(p.bytes)
                    }))
                ];

                const picked = await vscode.window.showQuickPick(items, {
                    placeHolder: vscode.l10n.t('Storage in use; select a row that can be cleared')
                });
                if (!picked) return;
                // Only the rows the action can reach. Running it for the others
                // freed nothing and then reported success or "nothing to clear",
                // neither of which was about the row picked, so a user out of
                // space was told their largest directory had already been dealt
                // with.
                if (picked.key && clearable.has(picked.key)) {
                    vscode.commands.executeCommand('vscodroid.clearCaches');
                } else if (picked.key === 'saf_mirrors') {
                    // The one unclearable row that has somewhere to go. It is
                    // usually the largest, it is never freed automatically once
                    // anything has been built inside it, and until this branch
                    // existed choosing it produced a sentence and a dead end.
                    // The key is compared rather than a new flag added to the
                    // breakdown: `clearable` means "keys clearCaches empties",
                    // and widening it to mean "keys that do something" is how
                    // that set would come to include one this action cannot free.
                    vscode.commands.executeCommand('vscodroid.manageDeviceFolders');
                } else if (picked.key) {
                    vscode.window.showInformationMessage(
                        vscode.l10n.t(
                            '{0} is not cached data and cannot be cleared from here.',
                            storageLabel(picked.key)
                        )
                    );
                } else {
                    // The Total row, the only item built without a key. Every
                    // other unactionable row explains itself above, and this one
                    // is the first and largest thing on a screen a person opens
                    // because they are out of space: with no arm of its own it
                    // closed the picker in silence, which reads as a screen that
                    // does not work rather than as a row with nothing to do.
                    //
                    // It is NOT the sum of the rows, which is what this sentence
                    // said first: Total is every byte under the app's data and
                    // cache directories, while the rows name the subtrees that
                    // can be identified and acted on. The same change widened
                    // that gap, narrowing the cache row to the four directories
                    // the clear action reaches while leaving the whole cache
                    // directory in Total. A person out of disk adds the rows up,
                    // and is owed the two figures rather than an equality the
                    // breakdown does not maintain.
                    //
                    // Both numbers, rather than a sentence about the difference.
                    // A sentence would be one more claim to keep true as rows are
                    // added and narrowed, which is exactly what went wrong here;
                    // these are read off the same breakdown the rows are drawn
                    // from and cannot disagree with them.
                    const named = parts.reduce((sum, p) => sum + p.bytes, 0);
                    vscode.window.showInformationMessage(
                        vscode.l10n.t(
                            'That is every byte this app is using: {0}. The rows below account for {1} of it. Pick one of those to see what can be freed.',
                            formatBytes(Number(b.total) || 0),
                            formatBytes(named)
                        )
                    );
                }
            } catch (/** @type {*} */ err) {
                vscode.window.showErrorMessage(
                    vscode.l10n.t('Could not read storage usage: {0}', err.message)
                );
            }
        }
    );

    // -- Device folder storage --

    /**
     * Lists local copies, including those without a current device-folder permission.
     * Ordinary copies stay on disk until explicitly removed. Each removal warns about
     * potentially unsynced files and obtains a separate native confirmation.
     */
    const manageDeviceFoldersCmd = vscode.commands.registerCommand(
        'vscodroid.manageDeviceFolders',
        async () => {
            /** @type {*[]} */
            let mirrors;
            // Reading the list gets its own catch. It fails for reasons that have
            // nothing to do with removing anything: the relay is not there, or the
            // bridge times out. The catch below composes a sentence naming a failed
            // removal, so sharing one with the listing told the user a folder's copy
            // had survived a removal they were never offered and never confirmed.
            try {
                const json = /** @type {string} */ (
                    await sendBridgeCommand('listSafMirrors', {}, DISK_WALK_TIMEOUT_MS)
                );
                mirrors = JSON.parse(json || '[]');

                if (mirrors.length === 0) {
                    vscode.window.showInformationMessage(
                        vscode.l10n.t('No device folders have been copied into VSCodroid yet.')
                    );
                    return;
                }
            } catch (/** @type {*} */ err) {
                vscode.window.showErrorMessage(
                    vscode.l10n.t('Could not read the list of device folder copies: {0}', err.message)
                );
                return;
            }

            try {
                /** @type {(vscode.QuickPickItem & { mirror?: * })[]} */
                const items = mirrors.map((/** @type {*} */ m) => {
                    const size = formatBytes(Number(m.bytes) || 0);
                    return {
                        mirror: m,
                        // A copy whose folder fell off the recent list has no name
                        // left anywhere, so say that rather than showing the hash,
                        // which reads like a folder name and is not one.
                        label: `$(folder) ${m.name || vscode.l10n.t('Unnamed folder')}`,
                        description: m.granted
                            ? size
                            : vscode.l10n.t('{0} · no longer accessible', size),
                        detail: vscode.l10n.t('May hold files that have not reached the device folder')
                    };
                });

                const picked = await vscode.window.showQuickPick(items, {
                    placeHolder: vscode.l10n.t('Local copies of device folders; select one to remove')
                });
                if (!picked || !picked.mirror) return;

                const m = picked.mirror;
                const size = formatBytes(Number(m.bytes) || 0);
                const message = m.name
                    ? vscode.l10n.t(
                        "Remove VSCodroid's local copy of {0} and free {1}? THIS DELETES FILES. The copy may hold files that have not reached the device folder. Stop terminals and other work using it, and save anything you need elsewhere before continuing. This cannot be undone.",
                        m.name,
                        size
                    )
                    : vscode.l10n.t(
                        "Remove VSCodroid's local copy of this folder and free {0}? THIS DELETES FILES. The copy may hold files that have not reached the device folder. Stop terminals and other work using it, and save anything you need elsewhere before continuing. This cannot be undone.",
                        size
                    );
                const removeBtn = vscode.l10n.t('Remove');
                const confirm = await vscode.window.showWarningMessage(
                    message, { modal: true }, removeBtn
                );
                if (confirm !== removeBtn) return;

                await sendBridgeCommand('reclaimSafMirror', {
                    hash: m.hash,
                    force: true
                }, DISK_WALK_TIMEOUT_MS);
                // Straight back to the list: the usual reason for opening this is
                // to free space, and one folder is rarely the whole answer.
                vscode.commands.executeCommand('vscodroid.manageDeviceFolders');
            } catch (/** @type {*} */ err) {
                if (err.name === 'BridgeTimeoutError') {
                    vscode.window.showWarningMessage(
                        vscode.l10n.t('Android has not reported the removal result yet. The request may still finish. Check Manage Device Folder Storage before trying again.')
                    );
                    return;
                }
                // The refusal reasons arrive here, and each names something that
                // has to change before the removal can happen: a folder that is
                // open, one still syncing, or one this session has had open,
                // which needs a restart before its copy can be removed safely.
                vscode.window.showErrorMessage(
                    vscode.l10n.t("Could not remove that folder's local copy: {0}", err.message)
                );
            }
        }
    );

    const clearCachesCmd = vscode.commands.registerCommand(
        'vscodroid.clearCaches',
        async () => {
            try {
                const freed = Number(await sendBridgeCommand('clearCaches', {}, DISK_WALK_TIMEOUT_MS)) || 0;
                // Say the number. A command that claims to free space without saying how
                // much is indistinguishable from one that did nothing, and "already
                // clear" is a useful answer rather than a failure.
                vscode.window.showInformationMessage(
                    freed > 0
                        ? vscode.l10n.t('Freed {0} of cached data.', formatBytes(freed))
                        : vscode.l10n.t('Nothing to clear: no cached data was using space.')
                );
            } catch (/** @type {*} */ err) {
                vscode.window.showErrorMessage(
                    vscode.l10n.t('Could not clear caches: {0}', err.message)
                );
            }
        }
    );

    // -- Toolchains --

    // The Toolchains screen had one way in: the launcher shortcut SplashActivity
    // publishes. A user who skipped the first-run picker, or who cleared the
    // shortcut, had no route from inside the editor at all, while the bridge
    // method and its relay branch have both been there the whole time with no
    // sender. This is that sender.
    const toolchainsCmd = vscode.commands.registerCommand(
        'vscodroid.manageToolchains',
        async () => {
            try {
                await sendBridgeCommand('openToolchainSettings');
            } catch (/** @type {*} */ err) {
                vscode.window.showErrorMessage(
                    vscode.l10n.t('Failed to open Toolchains: {0}', err.message)
                );
            }
        }
    );

    // -- Termux --

    // Opens the Android screen where a command for the Termux app is typed and
    // confirmed. Nothing is passed along: the bridge method takes the session
    // token only, so neither this extension nor another one can say what runs.
    const termuxCmd = vscode.commands.registerCommand(
        'vscodroid.runInTermux',
        async () => {
            try {
                await sendBridgeCommand('openTermuxCommand');
            } catch (/** @type {*} */ err) {
                vscode.window.showErrorMessage(
                    vscode.l10n.t('Failed to open Run in Termux: {0}', err.message)
                );
            }
        }
    );

    // -- Extra Key Row --

    // A hardware keyboard carries every key the row offers, and the row takes its
    // height out of the editor whenever the soft keyboard is up, which some
    // keyboard apps keep up beside a hardware one. Listed on the remote indicator
    // as well as the palette: with the row hidden and no hardware keyboard, the
    // palette's Ctrl+Shift+P cannot be typed, and the way back has to be a tap.
    const toggleKeyRowCmd = vscode.commands.registerCommand(
        'vscodroid.toggleExtraKeyRow',
        async () => {
            try {
                const hidden = (await sendBridgeCommand('toggleExtraKeyRow')) === true;
                // The row only ever shows above the soft keyboard, and running a
                // command usually takes that keyboard down, so "shown" has nothing
                // to point at yet. Say when it will appear instead, and no more than
                // that: the row still stands down where the keyboard leaves the page
                // no height, which is a phone in landscape.
                vscode.window.showInformationMessage(
                    hidden
                        ? vscode.l10n.t('Extra key row hidden. Run "VSCodroid: Toggle Extra Key Row" again to bring it back.')
                        : vscode.l10n.t('Extra key row shown. It appears above the keyboard while you type, when the screen has room for it.')
                );
            } catch (/** @type {*} */ err) {
                vscode.window.showErrorMessage(
                    vscode.l10n.t('Could not toggle the extra key row: {0}', err.message)
                );
            }
        }
    );

    const arrowKeyLayoutCmd = vscode.commands.registerCommand(
        'vscodroid.arrowKeyLayout',
        async () => {
            try {
                const separate = (await sendBridgeCommand('getArrowKeyLayout')) === true;
                const picked = await vscode.window.showQuickPick(
                    [
                        {
                            label: vscode.l10n.t('Trackpad'),
                            description: !separate ? vscode.l10n.t('current') : undefined,
                            detail: vscode.l10n.t('Swipe ← ↑ ↓ → on a single pad'),
                            separate: false
                        },
                        {
                            label: vscode.l10n.t('Separate Arrow Keys'),
                            description: separate ? vscode.l10n.t('current') : undefined,
                            detail: vscode.l10n.t('Dedicated ← ↑ ↓ → buttons on their own page'),
                            separate: true
                        }
                    ],
                    { placeHolder: vscode.l10n.t('Choose how arrow keys appear in the extra key row') }
                );
                if (!picked) return;
                const now = (await sendBridgeCommand('setArrowKeyLayout', { separate: picked.separate })) === true;
                vscode.window.showInformationMessage(
                    now
                        ? vscode.l10n.t('Arrow key layout set to separate arrow keys.')
                        : vscode.l10n.t('Arrow key layout set to trackpad.')
                );
            } catch (/** @type {*} */ err) {
                vscode.window.showErrorMessage(
                    vscode.l10n.t('Could not change the arrow key layout: {0}', err.message)
                );
            }
        }
    );

    // -- UI scale --

    // The editor and terminal font sizes reach those two and nothing else, and
    // the side bar, tabs, menus and status bar are drawn at a fixed size that is
    // small on a phone. This sets the size of the whole page, which the page
    // keeps and applies on every load. The page also says which sizes to offer,
    // since it is the side that knows the screen: those that leave the page at
    // least 320 pixels wide.
    const uiScaleCmd = vscode.commands.registerCommand('vscodroid.uiScale', async () => {
        try {
            const { scale, choices } = /** @type {{ scale: number, choices: number[] }} */ (
                await sendBridgeCommand('getUiScale')
            );
            if (choices.length < 2) {
                vscode.window.showInformationMessage(
                    vscode.l10n.t('This screen is too narrow to show the interface any larger.')
                );
                return;
            }
            const picked = await vscode.window.showQuickPick(
                choices.map((s) => ({
                    label: `${Math.round(s * 100)}%`,
                    description: s === scale ? vscode.l10n.t('current') : undefined,
                    scale: s
                })),
                { placeHolder: vscode.l10n.t('Size of the whole interface: side bar, tabs, menus and editor') }
            );
            if (!picked || picked.scale === scale) return;
            // The page answers with the size in force, which is 100% when the one
            // picked did not take effect on this device.
            const now = await sendBridgeCommand('setUiScale', { scale: picked.scale });
            if (now === picked.scale) {
                vscode.window.showInformationMessage(
                    vscode.l10n.t('UI scale set to {0}.', picked.label)
                );
            } else {
                vscode.window.showWarningMessage(
                    vscode.l10n.t('{0} did not take effect on this device, so the UI scale is back at 100%.', picked.label)
                );
            }
        } catch (/** @type {*} */ err) {
            vscode.window.showErrorMessage(
                vscode.l10n.t('Could not change the UI scale: {0}', err.message)
            );
        }
    });

    // -- About --

    const aboutCmd = vscode.commands.registerCommand('vscodroid.about', async () => {
        try {
            await sendBridgeCommand('showAboutDialog');
        } catch (/** @type {*} */ err) {
            vscode.window.showErrorMessage(
                vscode.l10n.t('Failed to open About: {0}', err.message)
            );
        }
    });

    // -- Trusted folders --

    // A folder the app was told to trust opens without asking, and before this
    // the only way to take that back was clearing the app's data. The list is a
    // native dialog: the record it changes is the app's, not the editor's.
    const trustedFoldersCmd = vscode.commands.registerCommand('vscodroid.manageTrustedFolders', async () => {
        try {
            await sendBridgeCommand('manageTrustedFolders');
        } catch (/** @type {*} */ err) {
            vscode.window.showErrorMessage(
                vscode.l10n.t('Failed to open Trusted Folders: {0}', err.message)
            );
        }
    });

    // -- Bug report --

    // The relay has answered generateBugReport all along and nothing sent it,
    // so a user whose editor froze or reloaded by itself had no report to send.
    // Opened in an editor rather than put straight on the clipboard: the report
    // quotes the server's output, which can name the user's files and folders,
    // and asks to be read before it is shared. Copy then takes what the editor
    // holds, so a line the user deleted stays out of what they paste.
    //
    // The notice hides itself after ten seconds, long before a report of a few
    // hundred lines has been read, so Copy also waits in the status bar for as
    // long as the newest report is open. The item needs an id: the workbench
    // keeps every extension host's items in one table, and an item without one
    // is numbered per host, so it took the process monitor's slot and lost it
    // again at that item's next update.
    const copyReportItem = vscode.window.createStatusBarItem('copyBugReport');
    copyReportItem.text = `$(copy) ${vscode.l10n.t('Copy Bug Report')}`;
    /** @type {vscode.TextDocument | undefined} */
    let openReport;
    /** @param {vscode.TextDocument} doc */
    const copyReport = async (doc) => {
        await vscode.env.clipboard.writeText(doc.getText());
        vscode.window.showInformationMessage(vscode.l10n.t('Bug report copied.'));
    };
    const reportClosedListener = vscode.workspace.onDidCloseTextDocument((closed) => {
        // A language change is reported as a close too, of a document that
        // stays open.
        if (closed !== openReport || vscode.workspace.textDocuments.includes(closed)) return;
        openReport = undefined;
        copyReportItem.hide();
    });
    const bugReportCmd = vscode.commands.registerCommand(
        'vscodroid.copyBugReport',
        // The status bar entry runs it with the report to copy; the palette
        // runs it with nothing, for a new report.
        async (/** @type {vscode.TextDocument | undefined} */ report) => {
            if (report) {
                await copyReport(report);
                return;
            }
            /** @type {vscode.TextDocument} */
            let doc;
            try {
                const report = /** @type {string} */ (await sendBridgeCommand('generateBugReport'));
                // Empty only when the bridge refused the session token.
                if (!report) {
                    throw new Error(
                        vscode.l10n.t('VSCodroid did not accept the request. Reload the window and try again.')
                    );
                }
                // Plain text, so the editor does not run language detection on it.
                doc = await vscode.workspace.openTextDocument({ content: report, language: 'plaintext' });
                await vscode.window.showTextDocument(doc);
            } catch (/** @type {*} */ err) {
                vscode.window.showErrorMessage(
                    vscode.l10n.t('Could not create the bug report: {0}', err.message)
                );
                return;
            }
            openReport = doc;
            const copyReportTitle = vscode.l10n.t('Copy Bug Report');
            copyReportItem.text = `$(copy) ${copyReportTitle}`;
            copyReportItem.command = { title: copyReportTitle, command: 'vscodroid.copyBugReport', arguments: [doc] };
            copyReportItem.show();
            const copyBtn = vscode.l10n.t('Copy');
            const action = await vscode.window.showInformationMessage(
                vscode.l10n.t('Read the bug report before you share it: the server log can name your files and folders. Delete what you want kept private, then tap Copy, here or in the status bar.'),
                copyBtn
            );
            if (action === copyBtn) await copyReport(doc);
        }
    );

    // -- Shared storage opened by path --

    // Without All files access, Android lets the app list every directory on
    // shared storage and hides every file another app saved there.
    // The workbench's own Open Folder and Add Folder to Workspace dialogs reach
    // those directories by path, and the folder then opens with its subfolders
    // and none of its files, with nothing on screen to say why. Run once here,
    // which covers every route that loads the page (Open Folder, Open Recent,
    // the folder reopened at launch, a workspace file), and again when a folder
    // is added to an open workspace in place.
    //
    // Once per folder each time the editor server starts. Every reload and every
    // folder switch loads a new page, and with it a new extension host, so a set
    // kept here alone raised the same warning on each of them. The server
    // outlives its pages, and server.js writes a note for every editor server it
    // starts, so the folders already warned about are kept in global state with a
    // digest of that note and forgotten once it changes. A digest and not the
    // note: the note also holds the key the app proves the run with, which has
    // no business in the workbench's storage. A server adopted after its
    // bootstrap died keeps its note, and it is the same server.
    //
    // A dialog, not a notification. The warning matters at the moment the folder
    // opens, and a warning toast hides itself after 12 seconds and is then only
    // a dot on the bell, which a phone user has no reason to open; on a first
    // open the toast is up while the user is reading the Explorer for the
    // missing files. Shown once per folder per start, stopping the user once
    // costs less than files that seem to be gone. Don't Show Again silences a
    // folder for good, for a user who works there knowingly, such as in a folder
    // whose files this app made and can see. The folders warned about and the
    // ones silenced are both kept by the key sharedStorageFolder gives them, so
    // opening a folder again under another spelling undoes neither.
    const readWarnedThisServer = async () => {
        let server = '';
        try {
            const note = await vscode.workspace.fs.readFile(
                vscode.Uri.joinPath(context.extensionUri, ...EDITOR_SERVER_NOTE)
            );
            if (note.length) {
                server = Array.from(
                    new Uint8Array(await crypto.subtle.digest('SHA-256', note)),
                    (byte) => byte.toString(16).padStart(2, '0')
                ).join('');
            }
        } catch (_) {
            // No note, or no digest of it, to tie the warnings to, so they last as
            // long as this page, which is no worse than before there was one.
        }
        const shown = /** @type {{ server?: string, folders?: string[] } | undefined} */ (
            context.globalState.get(SHOWN_SHARED_STORAGE)
        );
        return {
            server,
            folders: new Set(server && shown && shown.server === server ? shown.folders : []),
        };
    };
    // Read when the first folder on shared storage turns up, not on every page
    // load: most never open one.
    /** @type {ReturnType<typeof readWarnedThisServer> | undefined} */
    let warnedThisServer;
    const silencedSharedStorage = () =>
        /** @type {string[]} */ (context.globalState.get(SILENCED_SHARED_STORAGE, []));
    const warnSharedStorage = async () => {
        // Asked once per run of this, and only when a folder on shared storage turns up.
        /** @type {Promise<boolean> | undefined} */
        let filesShow;
        for (const folder of vscode.workspace.workspaceFolders || []) {
            const where = sharedStorageFolder(folder.uri.path);
            if (!where || silencedSharedStorage().includes(where.key)) continue;
            // With All files access the files show, and the folder is open in place
            // on purpose. Not in the folders Android keeps private to one app each,
            // which no access opens.
            const canShow = where.picker !== 'none';
            if (canShow) {
                filesShow = filesShow || allFilesAccessRoot().then((root) => !!root, () => false);
                if (await filesShow) continue;
            }
            const warned = await (warnedThisServer = warnedThisServer || readWarnedThisServer());
            if (warned.folders.has(where.key)) continue;
            // Marked before the dialog, which stays up for as long as the user
            // takes and may end in a page load: Open Folder from Device opens
            // the device folder in place of this one.
            warned.folders.add(where.key);
            if (warned.server) {
                context.globalState.update(
                    SHOWN_SHARED_STORAGE, { server: warned.server, folders: [...warned.folders] }
                );
            }
            const { message, detail, buttons, openFromDevice, allowAllFiles, dontShowAgain } =
                sharedStorageWarning(where, folder.name);
            const action = await vscode.window.showWarningMessage(
                message, { modal: true, detail }, ...buttons
            );
            if (action === openFromDevice) {
                vscode.commands.executeCommand('vscodroid.openFolderFromDevice');
            } else if (action === allowAllFiles) {
                vscode.commands.executeCommand('vscodroid.allowAllFilesAccess');
            } else if (action === dontShowAgain) {
                context.globalState.update(
                    SILENCED_SHARED_STORAGE, [...silencedSharedStorage(), where.key]
                );
            }
        }
    };
    // Nobody waits for it, here or from the event: a failure, of the extension's
    // storage say, leaves the folder to be warned about another time.
    const warnAboutSharedStorage = () => { warnSharedStorage().catch(() => {}); };
    warnAboutSharedStorage();
    const workspaceFoldersListener =
        vscode.workspace.onDidChangeWorkspaceFolders(warnAboutSharedStorage);

    // -- A device folder shown by its copy's hash --

    // A device folder is copied to saf-mirrors/<hash>, and the workbench names a
    // folder after the last segment of its path, so a copy opened there showed
    // the hash in the Explorer and the title. The app opens a copy through
    // saf-mirrors/by-name/<hash>/<the folder's name> instead, a link to it. A
    // copy made before that still opens by its hash, as the folder reopened at
    // launch after an update does, and moving it is not the app's to do
    // unasked: the workbench keeps a folder's open editors, unsaved changes and
    // terminals under the path it was opened by, so whatever was left unsaved
    // under the hash would stay there, out of sight. So the move is offered, and
    // made once nothing unsaved is held and no terminal is open; the editors
    // that were open are opened again under the new path.
    const copyAtActivation = copyOpenByHash();
    const ownsCarriedEditors = (/** @type {{ id?: string }} */ carried) => {
        const current = /** @type {{ id?: string } | undefined} */ (context.globalState.get(CARRIED_EDITORS));
        return carried.id ? current?.id === carried.id : JSON.stringify(current) === JSON.stringify(carried);
    };
    const forgetCarriedEditors = (/** @type {{ id?: string }} */ carried) => {
        if (ownsCarriedEditors(carried)) return context.globalState.update(CARRIED_EDITORS, undefined);
        return Promise.resolve();
    };
    const offerNamedPath = async () => {
        if (activation !== actionGeneration) return;
        const open = copyAtActivation;
        if (!open) return;
        const sameWorkspace = () => activation === actionGeneration && sameUri(copyOpenByHash()?.uri, open.uri);
        if (!sameWorkspace()) return;
        const hash = open.copy.slice(open.copy.lastIndexOf('/') + 1);
        const declined = /** @type {string[]} */ (context.globalState.get(DECLINED_NAMED_PATH, []));
        if (declined.includes(hash)) return;
        const named = await namedPathOf(open);
        if (!sameWorkspace() || !named) return;
        const name = named.slice(named.lastIndexOf('/') + 1);
        const reopenBtn = vscode.l10n.t('Reopen');
        const dontAskAgainBtn = vscode.l10n.t("Don't Ask Again");
        const action = await vscode.window.showInformationMessage(
            vscode.l10n.t(
                'This device folder is shown as {0}, the name of its copy in VSCodroid. Reopen it as {1}?',
                hash,
                name
            ),
            reopenBtn, dontAskAgainBtn
        );
        if (!sameWorkspace()) return;
        if (action === dontAskAgainBtn) {
            await context.globalState.update(DECLINED_NAMED_PATH, [...declined, hash]);
            return;
        }
        if (action !== reopenBtn) return;
        // From here a run is newer than the choice, and the move gives way to it.
        const runs = runGeneration;
        const stillWanted = () => sameWorkspace() && runs === runGeneration;
        const hasBackups = await holdsBackups(context);
        if (!stillWanted()) return;
        if (moveWouldLose() || hasBackups) {
            vscode.window.showWarningMessage(
                vscode.l10n.t(
                    'Save or close the files with unsaved changes and close the terminals first, or they stay behind with {0}. The folder offers this again the next time it opens.',
                    hash
                )
            );
            return;
        }
        const target = open.uri.with({ path: open.file ? `${named}/${open.file}` : named });
        const carried = {
            id: `${Date.now()}:${Math.random()}`,
            to: target.path, root: named, files: editorsUnder(open.copy), at: Date.now()
        };
        let opened = false;
        try {
            await context.globalState.update(CARRIED_EDITORS, carried);
            if (!stillWanted() || !ownsCarriedEditors(carried)) return;
            const backupsNow = await holdsBackups(context);
            if (!stillWanted() || !ownsCarriedEditors(carried) || moveWouldLose() || backupsNow) return;
            await vscode.commands.executeCommand('vscode.openFolder', target, { forceReuseWindow: true });
            opened = true;
        } finally {
            if (!opened) await forgetCarriedEditors(carried);
        }
    };
    // The page the move lands on opens the editors carried to it.
    const reopenCarriedEditors = async () => {
        if (activation !== actionGeneration) return;
        const carried = context.globalState.get(CARRIED_EDITORS);
        if (!carried) return;
        if (!(Date.now() - carried.at < CARRY_MS)) {
            await forgetCarriedEditors(carried);
            return;
        }
        const currentWorkspace = () => vscode.workspace.workspaceFile ||
            ((vscode.workspace.workspaceFolders || [])[0] || {}).uri;
        const here = currentWorkspace();
        if (!here || here.path !== carried.to) return;
        await forgetCarriedEditors(carried);
        for (const file of carried.files) {
            if (activation !== actionGeneration || !sameUri(currentWorkspace(), here)) return;
            try {
                await vscode.window.showTextDocument(
                    here.with({ path: `${carried.root}/${file}` }), { preview: false }
                );
            } catch (_) {
                // Deleted since the move: nothing to open.
            }
        }
    };
    reopenCarriedEditors().then(offerNamedPath).catch(() => {});

    // -- Run File --

    // Python puts a Run button in the editor title bar. Nothing else the app can run
    // does, and what is left, the Run and Debug view or the palette, takes several taps
    // and a keyboard to find. This is the button for the rest.
    const runFileCmd = vscode.commands.registerCommand('vscodroid.runFile', async (/** @type {vscode.Uri | undefined} */ resource) => {
        // The title bar passes the file of the tab it sits in, which need not be the
        // active one when the editor is split; the palette passes nothing.
        const document = resource instanceof vscode.Uri
            ? vscode.workspace.textDocuments.find((d) => d.uri.toString() === resource.toString())
            : vscode.window.activeTextEditor?.document;
        const runner = document && /** @type {Record<string, any>} */ (RUN_COMMANDS)[document.languageId];
        if (!document || !runner) {
            vscode.window.showInformationMessage(
                vscode.l10n.t('Open a JavaScript, TypeScript, Ruby, Java, C, C++ or shell file to run it.')
            );
            return;
        }
        if (document.isUntitled) {
            vscode.window.showInformationMessage(
                vscode.l10n.t('Save the file before running it.')
            );
            return;
        }
        if (document.uri.scheme !== 'file' && document.uri.scheme !== 'vscode-remote') {
            vscode.window.showInformationMessage(
                vscode.l10n.t('Only files saved on disk can be run.')
            );
            return;
        }
        // A control character reaches the terminal as a keystroke: Ctrl-U and Ctrl-C act on the line
        // being typed, so the rest of the name would run as a command of its own, and quoting
        // cannot stop that. Such a name is refused before anything is saved or started.
        if (/[\u0000-\u001f\u007f]/.test(document.uri.path)) {
            vscode.window.showErrorMessage(
                vscode.l10n.t('The file name has a control character, so it was not run.')
            );
            return;
        }

        const generation = ++runGeneration;
        const superseded = () => generation !== runGeneration || activation !== actionGeneration;

        // Unknown (undefined) counts as installed: a record that cannot be read is no
        // reason to refuse, and the shell says plainly when a program is missing.
        const installed = runner.toolchain && await installedToolchains(context);
        if (superseded()) return;
        if (installed && !installed.includes(runner.toolchain)) {
            const manage = vscode.l10n.t('Manage Toolchains');
            const choice = await vscode.window.showInformationMessage(
                vscode.l10n.t('{0} is not installed. Add it from the toolchains screen.', runner.label),
                manage
            );
            if (superseded()) return;
            if (choice === manage) {
                await vscode.commands.executeCommand('vscodroid.manageToolchains');
            }
            return;
        }

        // save() answers false for a document that was not dirty, so the outcome is read
        // from the document: a failed save must not run the older file on disk.
        await document.save();
        if (superseded()) return;
        if (document.isDirty) {
            vscode.window.showErrorMessage(
                vscode.l10n.t('Could not save the file, so it was not run.')
            );
            return;
        }
        const parsedFlags = runner.flagKey ? readCompilerFlags(runner.flagKey, document.uri) : { tokens: [] };
        if (parsedFlags.error === 'control') {
            vscode.window.showErrorMessage(
                vscode.l10n.t('The compiler flags setting has a control character, so the file was not run.')
            );
            return;
        }
        if (parsedFlags.error === 'unclosed') {
            vscode.window.showErrorMessage(
                vscode.l10n.t('The compiler flags setting has an unclosed quote, so the file was not run.')
            );
            return;
        }
        const quotedFlags = parsedFlags.tokens.map(shellQuote).join(' ');
        const folder = vscode.workspace.getWorkspaceFolder(document.uri);
        const runTerminal = vscode.l10n.t('VSCodroid Run');
        vscode.window.terminals.find((t) => t.name === runTerminal)?.dispose();
        const terminal = vscode.window.createTerminal({
            name: runTerminal,
            cwd: folder ? folder.uri.path : document.uri.path.replace(/\/[^/]*$/, '')
        });
        // Without taking focus: the keyboard would come up over the output.
        terminal.show(true);
        terminal.sendText(runner.command(shellQuote(document.uri.path), quotedFlags));
    });

    context.subscriptions.push(
        workspaceFoldersListener,
        openFolderCmd,
        allFilesAccessCmd,
        recentFolderCmd,
        openInBrowserItem,
        openInBrowserCmd,
        generateSshKeyCmd,
        copySshPublicKeyCmd,
        storageUsageCmd,
        manageDeviceFoldersCmd,
        clearCachesCmd,
        toolchainsCmd,
        termuxCmd,
        toggleKeyRowCmd,
        arrowKeyLayoutCmd,
        uiScaleCmd,
        aboutCmd,
        trustedFoldersCmd,
        copyReportItem,
        reportClosedListener,
        bugReportCmd,
        runFileCmd
    );
}

function deactivate() {
    actionGeneration++;
    for (const entry of _pending.values()) {
        clearTimeout(entry.timer);
        entry.reject(new Error(vscode.l10n.t('Extension deactivated')));
    }
    _pending.clear();
    if (_channel) {
        _channel.close();
        _channel = undefined;
    }
}

// -- Helpers --

/** The globalState key holding the last URL opened successfully in the device browser. */
const LAST_BROWSER_URL = 'openInBrowser.lastUrl';

/** The globalState key holding the folders Don't Show Again silenced, by key. */
const SILENCED_SHARED_STORAGE = 'sharedStorageWarning.silenced';

/**
 * The globalState key holding the folders warned about while one editor server
 * runs, with the SHA-256 of that server's note, in hex: `{ server, folders }`.
 */
const SHOWN_SHARED_STORAGE = 'sharedStorageWarning.shown';

/**
 * The editor server's note, from this extension's own directory.
 *
 * Bundled extensions live in the server's `--extensions-dir`,
 * `<files>/home/.vscodroid/extensions/<this one>`, and server.js writes a note for
 * each editor server it starts, `{ pid, port, runId, socketPath }`, to
 * `<files>/server/editor-server.pid` (`Environment.getExtensionsDir`,
 * `Environment.getServerDir`, `EDITOR_PID_FILE`). `runId` is the key the app
 * proves the run with, so only a digest of the note is kept.
 * Read through the editor's own file access, which reaches the server's files.
 */
const EDITOR_SERVER_NOTE = ['..', '..', '..', '..', 'server', 'editor-server.pid'];

/**
 * Where a workspace folder sits on shared storage, where this app sees the
 * directories and not the files other apps saved, or null for a folder the app
 * sees in full. `below` is its path below the storage volume, '' at the top of
 * the volume, and `key` names the folder however its path was spelled.
 *
 * `/sdcard`, `/mnt/sdcard` and `/storage/self/primary` lead to
 * `/storage/emulated/<user>`, and the workbench keeps whichever spelling the
 * user typed, a trailing slash included; any other `/storage/<name>` is an SD
 * card or a USB drive, which a path cannot tell apart (`removable`).
 * `/storage/emulated` and `/storage/self` themselves are neither. Below the
 * volume, shared storage ignores case. So the key is the volume and the path
 * below it in lower case: `/sdcard/Documents/notes` and
 * `/storage/emulated/0/documents/notes/` are one folder, and the folders already
 * warned about and the ones silenced are matched by it.
 *
 * `picker` is what Android's folder picker does with the folder, in
 * ExternalStorageProvider from Android 11: on the device's storage and on an SD
 * card it does not grant the top of the volume, its Download folder or its
 * Android folder, though it grants a folder inside them ('inside'), and it does
 * not even list Android/data, Android/obb or Android/sandbox, so nothing in
 * those can be granted ('none'). A USB drive is granted whole, its top included.
 *
 * A device folder's copy never matches: it lives in the app's files directory
 * under `/data`. Nor does `Android/data/<package>/` at the top of a volume, the
 * old home of `~/projects`, whose files the app created and can see; any
 * package there is this one, since Android 11 keeps an app out of every other
 * app's directory there.
 * @param {string} folderPath
 * @returns {{ key: string, below: string, removable: boolean, picker: 'open' | 'inside' | 'none' } | null}
 */
function sharedStorageFolder(folderPath) {
    const volume =
        /^\/(?:(storage\/emulated\/\d+|storage\/self\/primary|sdcard|mnt\/sdcard)|storage\/(?!(?:emulated|self)(?:\/|$))([^/]+))(?:\/(.*))?$/
            .exec(folderPath);
    if (!volume) return null;
    const below = (volume[3] || '').replace(/\/+$/, '');
    if (/^Android\/data\/[^/]+(\/|$)/i.test(below)) return null;
    return {
        key: `${volume[1] ? 'primary' : volume[2]}:${below}`.toLowerCase(),
        below,
        removable: !volume[1],
        picker: /^Android\/(data|obb|sandbox)(\/|$)/i.test(below) ? 'none'
            : /^(Download|Android)?$/i.test(below) ? 'inside' : 'open',
    };
}

/**
 * What the shared-storage warning says about a folder, and the buttons it offers.
 *
 * Open Folder from Device is offered wherever it can show the files, which is
 * not in Android/data, Android/obb or Android/sandbox. The wording for an SD
 * card or a USB drive covers both, since the path cannot say which it is.
 * @param {{ below: string, removable: boolean, picker: string }} where
 * @param {string} folderName
 *
 * Allow All Files Access is offered beside it: with that access the files show
 * in the folder as it is open now. Not in those three folders, which no access
 * opens.
 * @returns {{ message: string, detail: string, buttons: string[], openFromDevice: string, allowAllFiles: string, dontShowAgain: string }}
 */
function sharedStorageWarning(where, folderName) {
    const openFromDevice = vscode.l10n.t('Open Folder from Device');
    const allowAllFiles = vscode.l10n.t('Allow All Files Access');
    const dontShowAgain = vscode.l10n.t("Don't Show Again");
    const message = where.below
        ? vscode.l10n.t('Android hides the files other apps saved in {0}.', folderName)
        : where.removable
            ? vscode.l10n.t('Android hides the files other apps saved on this SD card or USB drive.')
            : vscode.l10n.t('Android hides the files other apps saved on your device storage.');
    if (where.picker === 'none') {
        return {
            message,
            detail: vscode.l10n.t(
                "They do not show here and cannot be opened. Android keeps each folder in Android/data, Android/obb and Android/sandbox private to the app it belongs to, and on the device's storage and SD cards, Open Folder from Device cannot open them either."
            ),
            buttons: [dontShowAgain],
            openFromDevice,
            allowAllFiles,
            dontShowAgain,
        };
    }
    const detail = where.picker === 'open'
        ? vscode.l10n.t(
            'They do not show here and cannot be opened. Open Folder from Device shows them, apart from files over 50 MB and folders such as .git and node_modules.'
        )
        : where.removable
            ? vscode.l10n.t(
                'They do not show here and cannot be opened. Open Folder from Device shows them, apart from files over 50 MB and folders such as .git and node_modules. It can open this folder itself on a USB drive; on an SD card Android does not allow that, so pick a folder inside it.'
            )
            : vscode.l10n.t(
                'They do not show here and cannot be opened. Android does not let an app open this folder itself from the device, so pick a folder inside it with Open Folder from Device, which shows them, apart from files over 50 MB and folders such as .git and node_modules.'
            );
    return {
        message, detail, buttons: [openFromDevice, allowAllFiles, dontShowAgain],
        openFromDevice, allowAllFiles, dontShowAgain,
    };
}

/** The globalState key holding the copies whose move to a named path was declined. */
const DECLINED_NAMED_PATH = 'namedPath.declined';

/**
 * The globalState key carrying the open editors across that move:
 * `{ id, to, root, files, at }`: record token, destination, named root, relative
 * editor paths (active last), and publication time.
 */
const CARRIED_EDITORS = 'namedPath.carried';

/** How long carried editors wait for their page, which a slow start can delay. */
const CARRY_MS = 120000;

/** Where the copies' named paths live under saf-mirrors: SafStorageManager.NAMED_DIR. */
const NAMED_DIR = 'by-name';

/** Whether two workspace URIs still name the same page. */
function sameUri(/** @type {*} */ left, /** @type {*} */ right) {
    return !!left && !!right && left.scheme === right.scheme && left.authority === right.authority &&
        left.path === right.path && left.query === right.query && left.fragment === right.fragment;
}

/**
 * The device folder copy this page has open by its hash: the folder itself, or
 * a workspace file at the top of one. `uri` is what is open, `copy` the copy's
 * path and `file` the workspace file's name, or '' for the folder. Null for
 * anything else, a workspace of several folders included.
 * @returns {{ uri: *, copy: string, file: string } | null}
 */
function copyOpenByHash() {
    const workspaceFile = vscode.workspace.workspaceFile;
    if (workspaceFile) {
        const m = /^(.*\/saf-mirrors\/[0-9a-f]{12})\/([^/]+\.code-workspace)$/.exec(workspaceFile.path);
        return m ? { uri: workspaceFile, copy: m[1], file: m[2] } : null;
    }
    const folders = vscode.workspace.workspaceFolders || [];
    if (folders.length !== 1 || !/\/saf-mirrors\/[0-9a-f]{12}$/.test(folders[0].uri.path)) return null;
    return { uri: folders[0].uri, copy: folders[0].uri.path, file: '' };
}

/**
 * The copy's named path, `saf-mirrors/by-name/<hash>/<name>`, which the app
 * makes when a page opens the copy, or null while there is not exactly one.
 * @param {{ uri: *, copy: string }} open
 * @returns {Promise<string | null>}
 */
async function namedPathOf(open) {
    const at = open.copy.lastIndexOf('/');
    const dir = open.uri.with({
        path: `${open.copy.slice(0, at)}/${NAMED_DIR}/${open.copy.slice(at + 1)}`
    });
    try {
        const links = (await vscode.workspace.fs.readDirectory(dir)).filter(([, type]) =>
            (type & vscode.FileType.SymbolicLink) && (type & vscode.FileType.Directory));
        return links.length === 1 ? `${dir.path}/${links[0][0]}` : null;
    } catch (_) {
        return null;
    }
}

/** Whether moving this page would lose a terminal or unsaved changes it shows. */
function moveWouldLose() {
    return vscode.window.terminals.length > 0 ||
        vscode.workspace.textDocuments.some((d) => d.isDirty) ||
        (vscode.workspace.notebookDocuments || []).some((d) => d.isDirty) ||
        vscode.window.tabGroups.all.some((g) => g.tabs.some((t) => t.isDirty));
}

/**
 * Whether the workbench holds a backup of unsaved changes for this page's folder.
 *
 * The editors with unsaved changes are reopened by the workbench after this
 * extension starts, so `moveWouldLose` can miss them for a moment, and a Reopen
 * chosen then would leave them behind. Their backups can be asked for at once:
 * the workbench keeps them under `Backups/<id>`, beside `workspaceStorage/<id>`,
 * which holds this extension's storageUri for the folder. A layout that moves
 * reads as no such directory, which leaves the check above as the guard it was.
 * Any other failure reads as yes.
 * @param {vscode.ExtensionContext} context
 * @returns {Promise<boolean>}
 */
async function holdsBackups(context) {
    const storage = context.storageUri;
    if (!storage) return true;
    const id = storage.path.split('/').slice(-2)[0];
    const backups = vscode.Uri.joinPath(storage, '..', '..', '..', 'Backups', id);
    try {
        for (const [name, type] of await vscode.workspace.fs.readDirectory(backups)) {
            if (!(type & vscode.FileType.Directory)) return true;
            if ((await vscode.workspace.fs.readDirectory(vscode.Uri.joinPath(backups, name))).length) {
                return true;
            }
        }
        return false;
    } catch (/** @type {*} */ err) {
        return !(err && err.code === 'FileNotFound');
    }
}

/**
 * The files open in text editors under `copy`, as paths relative to it, each
 * once, with the active editor's file last so that it ends up in front.
 * @param {string} copy
 * @returns {string[]}
 */
function editorsUnder(copy) {
    const groups = vscode.window.tabGroups;
    const active = groups.activeTabGroup && groups.activeTabGroup.activeTab;
    const tabs = groups.all.flatMap((g) => g.tabs).filter((t) => t !== active);
    const files = [...tabs, active]
        .map((t) => (t && t.input instanceof vscode.TabInputText ? t.input.uri.path : ''))
        .filter((p) => p.startsWith(`${copy}/`))
        .map((p) => p.slice(copy.length + 1));
    return files.filter((f, i) => files.lastIndexOf(f) === i);
}

/**
 * Human names for the keys StorageManager.getStorageBreakdown returns. A key with no
 * entry falls back to the raw key rather than being hidden, so a new component added on
 * the Kotlin side still shows up here instead of silently going missing from the total.
 * @param {string} key
 * @returns {string}
 */
function storageLabel(key) {
    switch (key) {
        case 'vscode_server': return vscode.l10n.t('Editor server');
        case 'extensions': return vscode.l10n.t('Extensions');
        case 'user_data': return vscode.l10n.t('Settings and history');
        case 'logs': return vscode.l10n.t('Logs');
        case 'tools': return vscode.l10n.t('Toolchains and tools');
        case 'saf_mirrors': return vscode.l10n.t('Device folder mirrors');
        case 'projects': return vscode.l10n.t('Projects');
        case 'cache': return vscode.l10n.t('Cache');
        default: return key;
    }
}

/**
 * Formats a byte count for people, not for machines.
 *
 * Decimal, matching the app's own StorageManager.formatSize and the phone's
 * storage screen. This screen's total is the one figure a user can hold beside
 * Settings > Apps > VSCodroid > Storage, so it has to be counted the same way.
 * @param {number} bytes
 * @returns {string}
 */
function formatBytes(bytes) {
    if (!bytes || bytes < 0) return '0 B';
    if (bytes < 1000) return `${bytes} B`;
    const units = ['KB', 'MB', 'GB'];
    let value = bytes / 1000;
    let unit = 0;
    while (value >= 1000 && unit < units.length - 1) {
        value /= 1000;
        unit++;
    }
    return `${value < 10 ? value.toFixed(1) : Math.round(value)} ${units[unit]}`;
}

/**
 * Formats a timestamp into a human-readable relative time string.
 * @param {number} timestamp
 * @returns {string}
 */
function formatRelativeTime(timestamp) {
    if (!timestamp) return '';
    const diff = Date.now() - timestamp;
    const seconds = Math.floor(diff / 1000);
    const minutes = Math.floor(seconds / 60);
    const hours = Math.floor(minutes / 60);
    const days = Math.floor(hours / 24);

    if (days > 0) return vscode.l10n.t('{0}d ago', days);
    if (hours > 0) return vscode.l10n.t('{0}h ago', hours);
    if (minutes > 0) return vscode.l10n.t('{0}m ago', minutes);
    return vscode.l10n.t('just now');
}

module.exports = { activate, deactivate };
