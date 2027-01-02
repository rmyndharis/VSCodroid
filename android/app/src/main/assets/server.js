#!/usr/bin/env node
/**
 * VSCodroid Server Bootstrap
 * Launches VS Code Server (vscode-reh) with VSCodroid configuration.
 */

const path = require('path');
const fs = require('fs');
const os = require('os');
const crypto = require('crypto');

// Parse command-line arguments
const args = {};
process.argv.slice(2).forEach(arg => {
    const [key, value] = arg.split('=');
    args[key.replace(/^--/, '')] = value || true;
});

const HOST = args.host || '127.0.0.1';
const PORT = parseInt(args.port) || 13337;
const LOG_LEVEL = args.log || 'info';

const SERVER_DIR = path.dirname(__filename);
const REH_DIR = path.join(SERVER_DIR, 'vscode-reh');
const SOCKET_PATH = args['socket-path'];
if (SOCKET_PATH) {
    const owner = process.env.VSCODROID_SERVER_RUN_ID || '';
    const name = crypto.createHash('sha256').update(owner).digest('hex').slice(0, 32);
    if (!process.env.TERMUX_APP__DATA_DIR) throw new Error('The private app data root is unavailable');
    const appRoot = fs.realpathSync(process.env.TERMUX_APP__DATA_DIR);
    const filesRoot = fs.realpathSync(path.dirname(SERVER_DIR));
    const relative = path.relative(appRoot, filesRoot);
    const expected = path.join(filesRoot, `e-${name}.sock`);
    if (!/^[A-Za-z0-9-]{1,128}$/.test(owner) || SOCKET_PATH !== expected ||
        !relative || relative === '..' || relative.startsWith(`..${path.sep}`) || path.isAbsolute(relative) ||
        Buffer.byteLength(SOCKET_PATH) >= 108) {
        throw new Error('The editor backend socket is not an app-private run path');
    }
}

// The tail of the intent address the same page navigates to, with or without the
// package a previous start pinned into it, for the same idempotence.
const CALLBACK_INTENT = /#Intent;scheme=vscodroid;(?:package=[A-Za-z0-9._]+;)?end/;

// Which external addresses open without the "Do you want VSCodroid to open the
// external website?" confirmation.
//
// github.com is not a convenience. The GitHub sign-in this build tries first is the
// device-code flow, and it ends in env.openExternal("https://github.com/login/device"),
// so without this entry the one screen between a user and a signed-in editor is a
// confirmation dialog. login.microsoftonline.com is the same case for the Microsoft
// sign-in, whose authorisation page is opened the same way. Everything else the
// workbench opens keeps the prompt.
//
// Loopback is deliberately absent. The matcher answers for localhost, *.localhost,
// 127.0.0.1 and [::1] on any port before it ever consults this list, so a dev-server
// preview already opens without a prompt and an entry here would only look like it
// was doing the work.
//
// Written with the scheme, so a bare host cannot also match plain http.
const TRUSTED_LINK_DOMAINS = ['https://open-vsx.org', 'https://github.com', 'https://login.microsoftonline.com'];

// What says the workbench page has already been given the list above, so a second
// start does not stack a second copy of the same script into it.
const TRUSTED_DOMAINS_MARKER = 'vscodroid-trusted-domains';

// The extensions the editor offers to install, and the reason this list exists at
// all rather than leaving people to search.
//
// Open VSX does not return ms-python.black-formatter for any text search, its own
// /api/-/search included, so the Extensions view cannot surface it however the
// query is phrased. Looking it up by identifier does return it, which is the route
// a recommendation takes, so a recommendation reaches an extension a search cannot.
// The one a search does return, mikoz.black-py, formats only once black has been
// installed separately with pip and stays silent when it has not.
//
// `languages` rather than a `**/*.py` glob: it also catches a file the editor knows
// is Python without the suffix saying so, and the workbench re-evaluates it when the
// language of an open file changes. `whenNotInstalled` names the extension itself so
// the offer stops once it is accepted, stated here rather than left to the
// notification service's own filtering, which is not measured.
const EXTENSION_RECOMMENDATIONS = {
    'ms-python.black-formatter': {
        onFileOpen: [
            {
                languages: ['python'],
                important: true,
                whenNotInstalled: ['ms-python.black-formatter'],
            },
        ],
    },
};

// What says the page already carries the recommendations. Separate from the marker
// above so either script can be added to a page that already has the other.
const RECOMMENDATIONS_MARKER = 'vscodroid-extension-recommendations';

const EXTENSION_RESOURCES_MARKER = 'vscodroid-extension-resources';

// What says the page already starts on the last theme; see the block that adds it.
const INITIAL_THEME_MARKER = 'vscodroid-initial-theme';

// What says the page already carries the first-layout defaults; see the block that
// adds them.
const CONFIGURATION_DEFAULTS_MARKER = 'vscodroid-configuration-defaults';

// What says the page carries the dynamic Copilot availability default, refreshed
// on every server start when the optional toolchain_copilot pack is installed or
// removed.
const COPILOT_AVAILABILITY_MARKER = 'vscodroid-copilot-availability';

// What says the page already knows where untitled workspaces go; see the block
// that adds it.
const UNTITLED_WORKSPACES_MARKER = 'vscodroid-untitled-workspaces';

// The object the app gives the page to post the colour it paints itself with,
// PAGE_COLOR_OBJECT in VSCodroidWebView.kt; see the block that adds the script.
const PAGE_COLOR_OBJECT = 'vscodroidPageColor';

// The theme type for each base theme, as the workbench names it in its splash
// and in a class of its own element.
const SPLASH_THEME_TYPES = { 'vs': 'light', 'vs-dark': 'dark', 'hc-black': 'hcDark', 'hc-light': 'hcLight' };

// The splash colours the starting theme is given and a folder's record keeps,
// keyed to the colour id each is.
// The parts that fill the screen, and no more: everything else takes the registry
// default for the theme type until the real theme arrives a few seconds later.
const SPLASH_COLOR_IDS = {
    foreground: 'foreground',
    editorBackground: 'editor.background',
    titleBarBackground: 'titleBar.activeBackground',
    activityBarBackground: 'activityBar.background',
    sideBarBackground: 'sideBar.background',
    panelBackground: 'panel.background',
    statusBarBackground: 'statusBar.background',
    statusBarNoFolderBackground: 'statusBar.noFolderBackground',
};

// The older names a setting may still give a theme of the server's own, and the
// id each now has: the names upstream's migrateThemeSettingsId maps, which the
// theme service finds a theme by but its first comparison does not.
const RENAMED_THEMES = {
    'Default Dark Modern': 'Dark Modern',
    'Default Light Modern': 'Light Modern',
    'Default Dark+': 'Dark+',
    'Default Light+': 'Light+',
    'Experimental Dark': 'Dark 2026',
    'VS Code Dark': 'Dark 2026',
    'Experimental Light': 'Light 2026',
    'VS Code Light': 'Light 2026',
};

/**
 * The look of each colour theme the server tree's own extensions contribute, by
 * the id a `workbench.colorTheme` setting names it with: its base theme and the
 * splash colours its file and the files it includes set, in the shape of a
 * folder's record in the page script below. A colour a theme leaves to the
 * registry is left out, as the workbench would leave it.
 *
 * Read from the tree once, when the script is written into the page: these
 * themes change only with the tree. A theme an installed extension contributes
 * is not here, and a folder naming one starts on what its own record holds.
 */
function builtInThemeLooks(extensionsDir) {
    const looks = {};
    const colorsOf = (file, depth) => {
        const theme = JSON.parse(fs.readFileSync(file, 'utf8'));
        const included = theme.include && depth < 4 ? colorsOf(path.join(path.dirname(file), theme.include), depth + 1) : {};
        return Object.assign(included, theme.colors);
    };
    let dirs;
    try {
        dirs = fs.readdirSync(extensionsDir);
    } catch (e) {
        return looks;
    }
    for (const dir of dirs) {
        let themes;
        try {
            themes = JSON.parse(fs.readFileSync(path.join(extensionsDir, dir, 'package.json'), 'utf8')).contributes.themes;
        } catch (e) {
            continue;
        }
        for (const theme of Array.isArray(themes) ? themes : []) {
            // The id the workbench gives a theme, its label when it has none; a
            // label still to be localized cannot be what a setting holds.
            const id = theme.id || theme.label;
            if (typeof id !== 'string' || id.startsWith('%')) continue;
            try {
                const colors = colorsOf(path.join(extensionsDir, dir, theme.path), 0);
                // In lower case, as the workbench writes a colour: the page posts
                // its colour only when it changes, and once the workbench shows
                // this theme its colour is then the same string.
                const color = (colorId) => (typeof colors[colorId] === 'string' ? colors[colorId].toLowerCase() : undefined);
                const colorInfo = { background: color('editor.background') };
                for (const [key, colorId] of Object.entries(SPLASH_COLOR_IDS)) colorInfo[key] = color(colorId);
                looks[id] = { baseTheme: theme.uiTheme || 'vs-dark', colorInfo };
            } catch (e) {
                // A theme whose file does not read is left to its record.
            }
        }
    }
    return looks;
}

/**
 * Replaces a file in one step, the way the product.json rewrite below does.
 *
 * This process is killed as a matter of routine, by the OOM killer and by
 * Android's phantom-process limit, so an in-place write interrupted partway
 * leaves a truncated file. rename(2) lands either side of a kill and never
 * inside it, and a write that cannot finish leaves the existing file untouched.
 *
 * Flushed before the rename, for a phone that loses power: a file renamed into
 * place while its bytes are still in memory can come back empty or full of NULs.
 * A file that holds these contents already, as each does on every start but the
 * first after an update, is not written at all.
 */
function writeThroughRename(target, contents, mode) {
    if (fs.existsSync(target) && fs.readFileSync(target, 'utf8') === contents) return;
    const tmp = `${target}.tmp`;
    try {
        fs.writeFileSync(tmp, contents, { mode, flush: true });
        fs.renameSync(tmp, target);
    } catch (e) {
        try { fs.unlinkSync(tmp); } catch { /* nothing was written */ }
        throw e;
    }
}

/**
 * Writes a damaged list of installed extensions again, from the extensions on disk,
 * before the editor server reads it: the default profile's and each named one's.
 *
 * The server writes a list in place, so a kill or a power cut during the write
 * leaves it empty, cut short or full of NULs. An empty one it takes for a profile
 * with nothing installed, and as it starts it deletes what the gallery installed
 * and no list names off the disk; one that does not parse leaves the editor without
 * extensions. Which of them a profile had is not known any more, so it is given
 * them all. Read as the server reads it; `[]` is a list, and so is none.
 */
function repairExtensionLists(extensionsDir, profilesDir) {
    const profiles = fs.existsSync(profilesDir) ? fs.readdirSync(profilesDir) : [];
    for (const dir of [extensionsDir, ...profiles.map((name) => path.join(profilesDir, name))]) {
        const list = path.join(dir, 'extensions.json');
        if (!fs.existsSync(list)) continue;
        try {
            if (Array.isArray(JSON.parse(fs.readFileSync(list, 'utf8').trim()))) continue;
        } catch { /* not a list */ }
        writeThroughRename(list, JSON.stringify(extensionsOnDisk(extensionsDir)));
        log('warn', `${list} was damaged; written again from the extensions on disk`);
    }
}

/** An entry for each extension directory, in the form the server writes its own. One it would refuse costs it the list. */
function extensionsOnDisk(extensionsDir) {
    return fs.readdirSync(extensionsDir).sort().flatMap((name) => {
        const location = path.join(extensionsDir, name);
        let manifest;
        try {
            manifest = JSON.parse(fs.readFileSync(path.join(location, 'package.json'), 'utf8'));
        } catch {
            return [];
        }
        // A name with a leading dot is a directory the server is still unpacking.
        if (name.startsWith('.') || !manifest?.publisher || !manifest.name || typeof manifest.version !== 'string') return [];
        return [{
            identifier: { id: `${manifest.publisher}.${manifest.name}`.toLowerCase() },
            version: manifest.version,
            location: { $mid: 1, path: location, scheme: 'file' },
            relativeLocation: name,
            // The app's own are part of it: without the mark the Extensions view offers to uninstall them.
            metadata: name.startsWith('vscodroid.') ? { isBuiltin: true } : manifest.__metadata,
        }];
    });
}

/**
 * Adds one script to the workbench page, once. Answers whether it added it.
 *
 * Everything the page needs that `product.json` cannot carry arrives this way, so
 * the shape is shared rather than written out per caller. The caller supplies the
 * lines that read and mutate `settings`, or a function answering them for lines
 * that cost something to build, which runs only when the script is added; the
 * wrapper around them, the marker that makes a second start a no-op, and the
 * write are the same every time.
 *
 * The tag is written the way the page's own inline scripts are, because the policy
 * the server sends with the page trusts only that shape. From 1.138 each of them
 * carries `nonce="{{WORKBENCH_SCRIPT_NONCE}}"`, which the server fills with a fresh
 * nonce per request and names in `script-src`, and a script without it is refused.
 * Before that the server hashed every BARE `<script>` out of the page it had built,
 * so a tag carrying any attribute was the one refused.
 *
 * A page that is not there is not a page this can fix, and a missing server tree is
 * already a failed start and a build-time gate in verify-server-tree.py. A page that
 * is there but carries no configuration element is a tree this does not understand,
 * and that is worth reporting rather than passing over.
 */
function extendWorkbenchPage(pagePath, marker, lines) {
    const html = fs.existsSync(pagePath) ? fs.readFileSync(pagePath, 'utf8') : null;
    if (html === null || html.includes(marker)) {
        return false;
    }
    const anchor =
        '<meta id="vscode-workbench-web-configuration" data-settings="{{WORKBENCH_WEB_CONFIGURATION}}">';
    if (!html.includes(anchor)) {
        throw new Error('the workbench page does not carry the configuration element this extends');
    }
    const nonce = '{{WORKBENCH_SCRIPT_NONCE}}';
    const open = html.includes(`<script nonce="${nonce}">`) ? `<script nonce="${nonce}">` : '<script>';
    const script = [
        '',
        `\t\t${open}`,
        `\t\t\t/* ${marker} */`,
        '\t\t\t(function () {',
        "\t\t\t\tvar el = document.getElementById('vscode-workbench-web-configuration');",
        '\t\t\t\tif (!el) { return; }',
        '\t\t\t\ttry {',
        "\t\t\t\t\tvar settings = JSON.parse(el.getAttribute('data-settings'));",
        ...(typeof lines === 'function' ? lines() : lines),
        "\t\t\t\t\tel.setAttribute('data-settings', JSON.stringify(settings));",
        '\t\t\t\t} catch (e) { /* a broken configuration is the workbench own report to make */ }',
        '\t\t\t})();',
        '\t\t</script>',
    ].join('\n');
    writeThroughRename(pagePath, html.replace(anchor, () => anchor + script));
    return true;
}

/**
 * Adds or updates a marker-bounded script block on the workbench page.
 * Returns true if workbench.html was modified, false if it already matched.
 *
 * Used for defaults that depend on runtime installation state (such as whether
 * the on-demand toolchain_copilot pack is linked under extensions/copilot) and
 * therefore need to toggle cleanly across restarts without re-extracting assets.
 */
function syncWorkbenchPageExtension(pagePath, marker, lines) {
    const html = fs.existsSync(pagePath) ? fs.readFileSync(pagePath, 'utf8') : null;
    if (html === null) {
        return false;
    }
    const anchor =
        '<meta id="vscode-workbench-web-configuration" data-settings="{{WORKBENCH_WEB_CONFIGURATION}}">';
    const nonce = '{{WORKBENCH_SCRIPT_NONCE}}';
    const open = html.includes(`<script nonce="${nonce}">`) ? `<script nonce="${nonce}">` : '<script>';
    const endMarker = `/${marker}`;
    const script = [
        '',
        `\t\t${open}`,
        `\t\t\t/* ${marker} */`,
        '\t\t\t(function () {',
        "\t\t\t\tvar el = document.getElementById('vscode-workbench-web-configuration');",
        '\t\t\t\tif (!el) { return; }',
        '\t\t\t\ttry {',
        "\t\t\t\t\tvar settings = JSON.parse(el.getAttribute('data-settings'));",
        ...(typeof lines === 'function' ? lines() : lines),
        "\t\t\t\t\tel.setAttribute('data-settings', JSON.stringify(settings));",
        '\t\t\t\t} catch (e) { /* a broken configuration is the workbench own report to make */ }',
        '\t\t\t})();',
        `\t\t\t/* ${endMarker} */`,
        '\t\t</script>',
    ].join('\n');

    const escaped = marker.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    const existingPattern = new RegExp(
        `\\n\\t\\t<script(?: nonce="\\{\\{WORKBENCH_SCRIPT_NONCE\\}\\}")?>\\n\\t\\t\\t/\\* ${escaped} \\*/[\\s\\S]*?/\\* /${escaped} \\*/\\n\\t\\t</script>`
    );
    const match = html.match(existingPattern);
    if (match) {
        if (match[0] === script) {
            return false;
        }
        writeThroughRename(pagePath, html.replace(existingPattern, () => script));
        return true;
    }
    if (!html.includes(anchor)) {
        throw new Error('the workbench page does not carry the configuration element this extends');
    }
    writeThroughRename(pagePath, html.replace(anchor, () => anchor + script));
    return true;
}

// How long the editor server gets to answer a SIGTERM before it is SIGKILLed.
// Bounded from outside: ProcessManager force-kills this process a second after
// sending the signal, so anything at or beyond that never runs at all.
const CHILD_KILL_AFTER_SIGTERM_MS = 700;

// Product configuration override. Applied with a shallow Object.assign, so each
// nested object here replaces the built one whole. One key below, nlsCoreBaseUrl,
// is built from the port, and why it has to be is written beside it; nothing else
// here depends on it, and the comment used to say that of the whole object.
const productOverrides = {
    nameShort: 'VSCodroid',
    nameLong: 'VSCodroid',
    applicationName: 'vscodroid',
    dataFolderName: '.vscodroid',
    quality: 'stable',
    extensionsGallery: {
        serviceUrl: 'https://open-vsx.org/vscode/gallery',
        itemUrl: 'https://open-vsx.org/vscode/item',
        resourceUrlTemplate: 'https://open-vsx.org/vscode/unpkg/{publisher}/{name}/{version}/{path}',
        controlUrl: '',
        nlsBaseUrl: ''
    },
    linkProtectionTrustedDomains: TRUSTED_LINK_DOMAINS,
    telemetryOptIn: false,
    enableTelemetry: false,
    // Where the page is told to fetch its translated interface strings.
    //
    // `out/server-main.js` appends `<commit>/<version>/<locale>/nls.messages.js`
    // to this and puts the result in a script tag, and hands the page an empty
    // src when the key is missing, which is why the interface used to be English
    // whatever language the device was in. The address is a path on the app's own
    // origin, and nothing serves it over HTTP: the Android WebView answers it
    // from the bundles in the APK. See VSCodroidWebViewClient.NLS_PATH_PREFIX,
    // which is the other half of this contract.
    //
    // Only ever requested when the locale does not start with "en", so an
    // English device never asks for it at all.
    //
    // A whole address rather than the bare path, because the same value is put
    // into the page's `script-src` Content-Security-Policy by the same function
    // that builds the script tag. A path is not a valid CSP source: the browser
    // drops that entry, says so in the console on every load, and the bundle
    // then loads only because 'self' happens to be in the list beside it. It is
    // this app's own origin either way, so naming it in full costs nothing and
    // stops the interface from silently falling back to English the day that
    // list gets stricter.
    nlsCoreBaseUrl: `http://${HOST}:${PORT}/_nls/`
    // CDN URLs (webEndpointUrl, webviewContentExternalBaseUrlTemplate) are hardcoded
    // in workbench.js and cannot be overridden via product.json. The Android WebView
    // intercepts *.vscode-cdn.net requests and redirects them to localhost instead.
};

function log(level, message) {
    const levels = { error: 0, warn: 1, info: 2, debug: 3 };
    if (levels[level] <= levels[LOG_LEVEL]) {
        const timestamp = new Date().toISOString();
        console.log(`[${timestamp}] [${level}] ${message}`);
    }
}

// Check if vscode-reh exists
//
// A missing entry point ends this process rather than binding the port with
// something else. What used to stand in was a minimal HTTP server answering 200
// to every path -- `/version` included, which is exactly what ProcessManager's
// readiness probe accepts -- serving a page that told whoever was holding the
// phone to run two shell scripts from this repository. So a broken install
// reported a healthy start and put developer instructions in front of a user,
// which is a worse outcome than the failure it was standing in for. Exiting
// non-zero leaves the port unbound, the readiness poll fails, and the log names
// the file that is missing.
const rehEntryPoint = path.join(REH_DIR, 'out', 'server-main.js');
if (!fs.existsSync(rehEntryPoint)) {
    log('error', `vscode-reh entry point not found at ${rehEntryPoint}`);
    log('error', 'The server tree was never unpacked, or was removed after setup ' +
        'recorded it. Clearing app data re-runs the extraction; in a checkout, ' +
        './scripts/fetch-vscode-oss.sh && ./scripts/package-assets.sh builds it.');
    process.exit(1);
} else {
    // Launch VS Code Server
    log('info', `Starting VS Code Server on http://${HOST}:${PORT}`);

    // Inject product overrides

    // English, and not because the device might not be: this variable cannot
    // decide the language whatever is written into it. `out/server-main.js`
    // resolves its own configuration with `userLocale` and `osLocale` hardcoded
    // to "en" and then assigns the result over this variable, before anything
    // reads it, so the value here reaches nothing. The node extension host is
    // not a way round it for the host's own messages: the server builds that
    // child's environment through `resolveNLSConfiguration`, which answers
    // `resolvedLanguage: "en"` without a `languagepacks.json`. What an extension
    // reads through `vscode.env.language` and `vscode.l10n` is another path: the
    // shipped `extensionHostProcess.js` takes it from `appLanguage`, which the web
    // client sends (read there, not measured on a device).
    //
    // An extension MANIFEST takes a different path and needs no language pack:
    // `RemoteExtensionsScannerService.scanExtensions` is keyed on the language
    // the client sends, and reads `package.nls.<language>.json` beside each
    // `package.json`. That is how the bundled extensions' commands, settings and
    // walkthrough are translated, and why the bundle names this app resolves are
    // also filenames those manifests have to match.
    //
    // What the device's language does reach is the page, which gets its strings
    // over HTTP (see nlsCoreBaseUrl above), so the interface is translated and
    // the strings this process logs are not. Removing this line is not the
    // cleanup it looks like: it predates the translations and the shape it
    // writes is what the loader expects if upstream ever stops overwriting it.
    process.env.VSCODE_NLS_CONFIG = JSON.stringify({ locale: 'en', availableLanguages: {} });

    // Remove leftover temporary files from prior interrupted starts (including
    // legacy pid-suffixed names) before any rewrite, even if a page needs no update.
    const STALE_TMP_PATTERN = /^(product\.json|workbench\.html|callback\.html)(?:\.\d+)?\.tmp$/;
    for (const dir of [REH_DIR, path.join(REH_DIR, 'out/vs/code/browser/workbench')]) {
        try {
            for (const name of fs.readdirSync(dir)) {
                if (!STALE_TMP_PATTERN.test(name)) continue;
                try { fs.unlinkSync(path.join(dir, name)); } catch { /* ignore */ }
            }
        } catch {
            // Directory absent or unreadable; individual rewrites report any real failure.
        }
    }

    // Override product.json.
    //
    // Through a temporary file and a rename, because this process is killed as a
    // matter of routine -- ProcessManager's watchdog exists to notice SIGKILL
    // from the OOM killer and from Android's phantom-process limit. An in-place
    // writeFileSync interrupted partway leaves truncated JSON, and rename(2)
    // replaces the file in one step instead: a kill lands either side of it and
    // never inside it. It also means a write that cannot finish -- no space, a
    // directory that turned read-only -- leaves the existing file untouched
    // rather than half-replaced. The editor server does not start without this
    // file, so one that does not parse is put back from the APK as the app opens
    // (FirstRunSetup.needsInstallRepair).
    const productJsonPath = path.join(REH_DIR, 'product.json');
    if (fs.existsSync(productJsonPath)) {
        try {
            const product = JSON.parse(fs.readFileSync(productJsonPath, 'utf8'));
            Object.assign(product, productOverrides);
            writeThroughRename(productJsonPath, JSON.stringify(product, null, 2));
            log('info', 'Product configuration updated');
        } catch (e) {
            // Carrying on beats exiting. The watchdog restarts this process, so
            // an uncaught throw here is a crash loop that ends on the page saying
            // the server could not be restarted, with no editor at all; the
            // server below will report the same file in its own terms, after this
            // line has already named it.
            log('error', `Could not apply the product configuration to ${productJsonPath}: ${e.message}`);
            log('error', 'If the file is damaged, closing the app and opening it again puts the ' +
                'shipped one back.');
        }
    }

    // Pin the sign-in callback intent to this app's package.
    //
    // The `vscodroid://callback` scheme is one any installed app can declare, and
    // `callback.html` runs in the browser, so an unpinned intent resolves to every
    // app declaring it and the browser shows a chooser: picking the wrong entry
    // hands that app the provider's result. A debug and a release build installed
    // side by side declare it twice with nothing malicious involved.
    //
    // VSCODROID_PACKAGE comes from Environment.kt, so a debug build pins its own
    // `.debug` id. A missing or malformed value leaves the intent unpinned, which
    // is how it always was.
    //
    // What proves a callback is the browser's and not some other app's is no
    // longer written here. It used to be a per-run secret bound into this same
    // page, and `/callback` is answered before the connection-token check (patch
    // 0012), so a plain GET over loopback from another uid returned the page with
    // that secret in it, measured on an API 33 emulator. The secret is minted per
    // request by the workbench instead (patch 0019), travels out in the callback
    // URL the extension redirects to and comes back in its query; nothing serves
    // it.
    //
    // Rewritten on every start, like product.json above and through the same
    // temporary file and rename, and idempotent: the pattern matches the page
    // whether it is pristine or already pinned.
    const callbackHtmlPath = path.join(REH_DIR, 'out/vs/code/browser/workbench/callback.html');
    // An upgrade from a build that bound a secret into the page leaves that
    // secret on disk, where nothing reads it any more. Removed here rather than
    // left: it is the value those builds accepted a callback on, and an install
    // that keeps it keeps a live secret for a mechanism that is gone.
    try { fs.unlinkSync(path.join(SERVER_DIR, 'auth-callback.nonce')); } catch { /* already gone */ }
    try {
        const html = fs.readFileSync(callbackHtmlPath, 'utf8');
        const pkg = process.env.VSCODROID_PACKAGE || '';
        if (!/^[A-Za-z]\w*(\.[A-Za-z]\w*)+$/.test(pkg)) {
            throw new Error('VSCODROID_PACKAGE is missing or malformed');
        }
        if (!CALLBACK_INTENT.test(html)) {
            throw new Error('the callback page does not build the intent this pins');
        }
        writeThroughRename(
            callbackHtmlPath,
            html.replace(CALLBACK_INTENT, `#Intent;scheme=vscodroid;package=${pkg};end`)
        );
        log('info', 'Sign-in callback intent pinned to ' + pkg);
    } catch (e) {
        log('error', `Could not pin the sign-in callback intent: ${e.message}`);
        log('error', 'Sign-in still works; the intent may offer a chooser.');
    }

    // Give the page the trusted-domain list, which the product.json rewrite above
    // cannot reach.
    //
    // That rewrite reaches THIS process's IProductService and stops there. The page
    // never reads the file: the product object is inlined into the workbench bundle
    // at build time, and the only product the server hands the page at runtime is a
    // three-key object that does not carry this list. So what the confirmation
    // dialog consults is branding/product.json as it stood at the last server build,
    // and widening it there alone would reach a device only after a server
    // rebuild and a new server release.
    //
    // The workbench adds `additionalTrustedDomains` from its web construction
    // options to whatever the product lists, and those options are JSON in a meta
    // element of a page this server rebuilds FROM A TEMPLATE ON EVERY REQUEST. So a
    // script added to that template arrives with an ordinary app update, where
    // editing the bundle would not: /static is served `max-age=31536000` with no
    // ETag and no Last-Modified under a URL that does not change between runs, so a
    // WebView that has loaded this build once would keep its cached bundle for a
    // year and never see the edit. The document carries no caching headers at all.
    //
    // branding/product.json carries open-vsx.org and github.com for the next server
    // build, but not login.microsoftonline.com: a branding list the published tree
    // does not carry fails fetch-vscode-oss.sh, so that entry joins it with the next
    // server rebuild. Whatever the branding holds, this still adds every entry: the
    // membership test below sees only `additionalTrustedDomains`, which the server
    // never sets, and the workbench appends that list to the inlined one without
    // removing repeats. A repeated entry matches the same addresses, so it is
    // harmless, and the script can go only once the oldest server release shipped
    // carries every entry of TRUSTED_LINK_DOMAINS in its branding.
    // How the script is inserted, and which tag it has to use, is at
    // [extendWorkbenchPage].
    const workbenchHtmlPath = path.join(REH_DIR, 'out/vs/code/browser/workbench/workbench.html');
    try {
        const added = extendWorkbenchPage(workbenchHtmlPath, TRUSTED_DOMAINS_MARKER, [
            '\t\t\t\t\tvar trusted = settings.additionalTrustedDomains || [];',
            `\t\t\t\t\tvar wanted = ${JSON.stringify(TRUSTED_LINK_DOMAINS)};`,
            '\t\t\t\t\tfor (var i = 0; i < wanted.length; i++) {',
            '\t\t\t\t\t\tif (trusted.indexOf(wanted[i]) === -1) { trusted.push(wanted[i]); }',
            '\t\t\t\t\t}',
            '\t\t\t\t\tsettings.additionalTrustedDomains = trusted;',
        ]);
        if (added) {
            log('info', 'Trusted link domains given to the workbench page');
        }
    } catch (e) {
        log('error', `Could not widen the trusted link domains: ${e.message}`);
        log('error', 'External links still open, behind the confirmation dialog.');
    }

    // The server rewrites the gallery template to a local URL. Its resource
    // handler reads the leading slash as an empty host and returns 403. Open VSX
    // supports cross-origin requests, so let the page fetch the files directly.
    try {
        const added = extendWorkbenchPage(workbenchHtmlPath, EXTENSION_RESOURCES_MARKER, [
            '\t\t\t\t\tvar gallery = settings.productConfiguration && settings.productConfiguration.extensionsGallery;',
            '\t\t\t\t\tif (gallery) {',
            `\t\t\t\t\t\tgallery.resourceUrlTemplate = ${JSON.stringify(productOverrides.extensionsGallery.resourceUrlTemplate)};`,
            '\t\t\t\t\t}',
        ]);
        if (added) {
            log('info', 'Open VSX resource URL given to the workbench page');
        }
    } catch (e) {
        log('error', `Could not set the web extension resource URL: ${e.message}`);
    }

    // Give the page the extension recommendations, which reach it the same way and
    // for the same reason: the product the workbench consults is inlined into its
    // bundle at build time, and the three-key product this server hands the page at
    // runtime does not carry them.
    //
    // Merged under `productConfiguration` rather than set over it. The page deep
    // merges that object into the inlined product, so an entry added here joins the
    // built one instead of replacing it, and an identifier the page already carries
    // is left alone by the membership test below.
    //
    // Deliberately NOT also in branding/product.json, where the trusted-domain list
    // above does live. That list is read by this process too, through the
    // product.json rewrite; recommendations are read only by the page, so a build-time
    // copy would buy nothing and give the two places to drift. It would also have to
    // be added to the locked product.json key set that build-vscode-oss.sh checks.
    // A later build that inlined them anyway would not be seen by the membership
    // test, which reads only the page's settings; the deep merge would then write
    // the same entry over itself, which changes nothing.
    try {
        const added = extendWorkbenchPage(workbenchHtmlPath, RECOMMENDATIONS_MARKER, [
            '\t\t\t\t\tvar product = settings.productConfiguration || {};',
            '\t\t\t\t\tvar have = product.extensionRecommendations || {};',
            `\t\t\t\t\tvar wanted = ${JSON.stringify(EXTENSION_RECOMMENDATIONS)};`,
            '\t\t\t\t\tfor (var id in wanted) {',
            '\t\t\t\t\t\tif (!Object.prototype.hasOwnProperty.call(have, id)) { have[id] = wanted[id]; }',
            '\t\t\t\t\t}',
            '\t\t\t\t\tproduct.extensionRecommendations = have;',
            '\t\t\t\t\tsettings.productConfiguration = product;',
        ]);
        if (added) {
            log('info', 'Extension recommendations given to the workbench page');
        }
    } catch (e) {
        log('error', `Could not add the extension recommendations: ${e.message}`);
        log('error', 'The editor still works; a formatter is just never suggested.');
    }

    // Keep the Chat side bar shut from the first layout.
    //
    // The workbench decides which side bars to open once, while it builds its
    // services, from the configuration it has then. The welcome extension
    // contributes `workbench.secondarySideBar.defaultVisibility: hidden`, but an
    // extension's contributed defaults are registered only after the extension
    // host is up. The browser keeps the defaults registered in one start and
    // replays them at the next, which is why only the first load of a profile
    // falls back to upstream's `visibleInWorkspace` and draws the bar for the
    // seconds until the extension closes it. The construction options'
    // `configurationDefaults` are registered when the browser's default
    // configuration is built, before the layout reads the setting (read from the
    // 1.139.1 bundle, `DefaultConfiguration`'s constructor and its cache of the
    // registered defaults, against the layout state's AUXILIARYBAR_HIDDEN default).
    //
    // The same value the extension contributes, for every device, so where a
    // device ends up does not change; only when the workbench learns it. A profile
    // that has a stored layout keeps it, and a value the user or the page already
    // gave for the key is left alone by the membership test below. The test script
    // checks this against the extension's own package.json so the two cannot drift.
    //
    // Beside it, where the app has one for the device's memory, the limit for the TypeScript
    // server, whose upstream default is 3 GB on any device. The extension takes the default of
    // the old name when neither is set; the new one is what the Settings editor shows.
    try {
        const wanted = { 'workbench.secondarySideBar.defaultVisibility': 'hidden' };
        const tsServerMemoryMb = Number(process.env.VSCODROID_TSSERVER_MEMORY_MB);
        if (tsServerMemoryMb > 0) {
            wanted['js/ts.tsserver.maxMemory'] = tsServerMemoryMb;
            wanted['typescript.tsserver.maxTsServerMemory'] = tsServerMemoryMb;
        }
        const added = extendWorkbenchPage(workbenchHtmlPath, CONFIGURATION_DEFAULTS_MARKER, [
            '\t\t\t\t\tvar defaults = settings.configurationDefaults || {};',
            `\t\t\t\t\tvar wanted = ${JSON.stringify(wanted)};`,
            '\t\t\t\t\tfor (var key in wanted) {',
            '\t\t\t\t\t\tif (!Object.prototype.hasOwnProperty.call(defaults, key)) { defaults[key] = wanted[key]; }',
            '\t\t\t\t\t}',
            '\t\t\t\t\tsettings.configurationDefaults = defaults;',
        ]);
        if (added) {
            log('info', 'First-layout defaults given to the workbench page');
        }
    } catch (e) {
        log('error', `Could not add the first-layout defaults: ${e.message}`);
        log('error', 'The editor still works; the Chat bar shows until the welcome extension closes it.');
    }

    // Gate built-in AI chat defaults on whether the optional toolchain_copilot pack
    // is installed. Without extensions/copilot on disk, Code - OSS's inlined
    // defaultChatAgent metadata would offer a Copilot sign-in flow that queries Open
    // VSX for github.copilot-chat and fails with HTTP 404. Setting the default
    // configuration layer keeps user-configured settings untouched while hiding the
    // dead-end prompt until the user installs GitHub Copilot Chat from Toolchains.
    try {
        const copilotInstalled = fs.existsSync(path.join(REH_DIR, 'extensions', 'copilot', 'package.json'));
        const updated = syncWorkbenchPageExtension(workbenchHtmlPath, COPILOT_AVAILABILITY_MARKER, [
            '\t\t\t\t\tvar defaults = settings.configurationDefaults || {};',
            "\t\t\t\t\tif (!Object.prototype.hasOwnProperty.call(defaults, 'chat.disableAIFeatures')) {",
            `\t\t\t\t\t\tdefaults['chat.disableAIFeatures'] = ${copilotInstalled ? 'false' : 'true'};`,
            '\t\t\t\t\t}',
            '\t\t\t\t\tsettings.configurationDefaults = defaults;',
        ]);
        if (updated) {
            log('info', copilotInstalled
                ? 'GitHub Copilot Chat pack detected; default AI chat features enabled'
                : 'GitHub Copilot Chat pack not installed; default AI chat features disabled');
        }
    } catch (e) {
        log('error', `Could not update Copilot availability defaults: ${e.message}`);
    }

    // Keep untitled workspaces where the app can read them.
    //
    // A window that gains a second folder, or loses its only one, moves into an
    // untitled workspace the workbench writes itself. Upstream keeps that file in
    // the page's IndexedDB, where the app cannot read which folders it opens, so
    // the app could only refuse it. Patch 0057 keeps it in the directory named
    // here, on the server's disk, when the page is given one. The path is the
    // install's own and does not move (the app declares no installLocation).
    try {
        const dir = process.env.VSCODROID_UNTITLED_WORKSPACES || '';
        if (!path.isAbsolute(dir)) {
            throw new Error('VSCODROID_UNTITLED_WORKSPACES is missing or not an absolute path');
        }
        const added = extendWorkbenchPage(workbenchHtmlPath, UNTITLED_WORKSPACES_MARKER, [
            `\t\t\t\t\tsettings.vscodroidUntitledWorkspacesHome = ${JSON.stringify(dir)};`,
        ]);
        if (added) {
            log('info', 'Untitled workspace directory given to the workbench page');
        }
    } catch (e) {
        log('error', `Could not give the page the untitled workspace directory: ${e.message}`);
        log('error', 'The editor still works; a window that gains a second folder opens empty.');
    }

    // Start every page load on the theme it is about to show.
    //
    // Two gaps. On every reload, folder switch and cold start the page paints
    // nothing of its own until the 18 MB workbench.js has loaded and applied a
    // theme, about a second on an API 36 emulator, and the WebView's own
    // background shows through, which is the colour the page before it painted
    // (lastPageColor in VSCodroidWebView.kt): wrong whenever this page is to
    // show another theme, as a folder with a theme of its own does. And a load
    // that cannot use the theme the workbench stored starts on the web default,
    // the light one, for the one to three seconds until the extensions register.
    // The stored theme is the last window's, one per profile, and is dropped
    // whenever the theme this window is configured for is another: on a fresh
    // install, which has none stored; on the first load after an update that
    // renamed the configured default, which is read from a cache holding the old
    // name until then; in a folder whose own settings name another theme than
    // the window before it showed; and in any folder entered from one like that.
    //
    // Which theme a window shows is the user's unless the settings of the folder
    // or workspace it opens name one, so the script reads that file first, the
    // folder's .vscode/settings.json or the workspace file, through the server's
    // /vscode-remote-resource. Synchronously, because both things it does with
    // the answer have to be done before the page goes on: the root has to be
    // coloured before the first paint, and the workbench reads its configuration
    // element once, when workbench.js runs. The request is one more round trip
    // to the server on this device per load, ahead of the stylesheet, and for a
    // folder without a settings file one more line in server.log, "File not
    // found:" and the file's path, which the server prints for every file it
    // cannot find.
    // The text goes to the workbench as initialWorkspaceSettings (patch 0027),
    // which its configuration starts from. Without it a remote folder's
    // configuration held the folder's own settings only as the copy its last
    // load cached, so a folder opened for the first time showed the user's
    // theme, and gave every other setting of its own to the user's, until the
    // file had been read through the remote file system: 8.5 to 20.6 s into the
    // load on an API 36 emulator.
    //
    // The look a load starts on is recorded per folder or workspace, as the
    // workbench records its own splash, the one for the whole app, in
    // localStorage: the base theme, which the workbench writes as a class of
    // its element, and the colours of each part, read back from what the
    // workbench shows, so a folder's own customizations, Peacock's bar colours
    // among them, are kept with it; and for a folder whose settings name a
    // theme, that name. A folder whose settings name a theme starts on its own
    // record when that was taken under the same name, and otherwise on that
    // theme's look among the server's own themes (builtInThemeLooks above),
    // which a folder opened for the first time, or for the first time since
    // this script came with an update, has to start on.
    // Any other window starts on the record of the window shown most recently
    // that follows the user's theme, which is that theme as it is now. Before
    // the script has recorded any window it starts on the workbench's splash,
    // the last window's look; once it has recorded only windows with a theme of
    // their own, that splash is one of theirs, and it starts on the dark default
    // this app configures, as a fresh install does. Whichever it is colours the
    // root before the first paint.
    //
    // The same look is handed to the workbench as initialColorTheme, which it
    // uses only when its stored theme is unusable, so it can always be handed:
    // where the stored theme is the one this window is configured for, it is
    // kept. With nothing to start on, that is the dark default. Nothing is
    // handed for a theme of the folder's own that the script has no look for,
    // one an installed extension contributes on the folder's first load, where
    // the workbench starts on its own default as upstream does. Hex colours only,
    // because the workbench parses each one with Color.fromHex, which turns
    // anything else into red, and a theme can hold a translucent colour, written
    // as rgba(). Always with a colours object, an empty one included: without it
    // the workbench colours the theme it starts on from the light map of "Light
    // 2026", the web build's own default, which is the setting's value until the
    // extensions register.
    //
    // Nothing is handed over when the device has switched between light and dark
    // since the last load. With window.autoDetectColorScheme on, the stored theme
    // is unusable on exactly that load because the workbench is following the
    // device, and the type it picks for itself is then the right one, where the
    // record holds the other. The page cannot read that setting, so the switch is
    // what this goes by, and each load records the device's mode for the next one
    // to compare. The root is still coloured from the record, which is right for
    // everyone the setting does not apply to. The first load this script runs has
    // no mode to compare, so with the setting on and the device switched since the
    // last session, it starts on the old mode's theme until the extensions
    // register.
    //
    // The root shows again after the first paint. When the window grows, as it
    // does when the soft keyboard goes down, the space given back shows the root
    // until the workbench has laid itself out again, a tenth of a second or more
    // on an API 36 emulator: the usual case when a folder is opened from a box
    // that had the keyboard up. So the root follows the theme the workbench shows
    // rather than keeping the one the page started on, and the record is taken
    // from the same reading. Where the page has not painted at the new size at
    // all, as below the last frame that a reload or a folder opened that way
    // holds until the next page paints, what shows is the window behind the
    // view, so each colour the root is given is also posted to the app, which
    // gives that window the colour and the bars on it icons that read on it
    // (addPageColorListener in VSCodroidWebView.kt). A theme change adds,
    // removes, or rewrites a style or link element in the head, so the observer
    // ignores other head mutations such as window title updates and only reads
    // the workbench's colours when a stylesheet element changes. Storage is
    // written on a load's first reading and then only when what it records
    // changed, and a colour is posted only when it changed. Taking the colour
    // as the page is left was tried and is too late: the keyboard starts to go
    // down before the workbench navigates.
    //
    // Twenty folders are kept, the most recently shown, so the record cannot grow
    // into the storage the workbench's sealed secrets share. A window whose
    // settings file could not be read, whose address names it by a URI rather than
    // a path, or whose request failed, starts as one following the user's theme
    // would and is not recorded, since whether it follows the user's theme is not
    // known. Loads that still start on the wrong colour: a folder naming a theme
    // of an installed extension, on its first load or its first after twenty other
    // folders were shown, which takes the user's colour and, where the workbench
    // cannot use its stored theme, its light default until the extensions
    // register; a window following the user's theme while every window recorded
    // has a theme of its own, which happens once after the update when the first
    // window it opens has one and after twenty such windows in a row, and which
    // starts on the dark default whatever the user's theme, so under a light one
    // it is dark until the workbench paints and, where the workbench cannot use
    // its stored theme, until the extensions register; the first window after
    // the update when it follows the user's theme and the window shown last
    // before the update had a theme of its own, which starts on that theme, from
    // the workbench's splash, until the extensions register, and is rare because
    // MainActivity reopens the folder last open; a load after the device
    // switched, as above, which is handed nothing with the setting off as well;
    // with the setting on, the first load of a folder naming a theme of its own,
    // which starts on that theme where the workbench shows the one it picks for
    // the device's mode; and the first window after the user's theme changed in a
    // folder with a theme of its own, by an edit of the user's settings rather
    // than the theme picker, which writes the folder's, since the record of the
    // user's theme is then older than the theme. A record keeps the colours its
    // folder showed, that folder's own customizations included, so a load started
    // on another folder's record starts on those too: the blank page takes its
    // editor colour, and a workbench that takes the record as its starting theme
    // shows the parts that folder coloured in its colours until the extensions
    // register.
    //
    // Anything that throws in here leaves the page as upstream ships it.
    try {
        // A function, so the theme files are read only when the page is given the
        // script, once per extraction, and not on the way to every server start.
        const added = extendWorkbenchPage(workbenchHtmlPath, INITIAL_THEME_MARKER, () => {
            const looks = builtInThemeLooks(path.join(REH_DIR, 'extensions'));
            return [
                '\t\t\t\t\tvar query = new URLSearchParams(location.search);',
                "\t\t\t\t\tvar kind = '', where = '';",
                "\t\t\t\t\tquery.forEach(function (value, key) {",
                "\t\t\t\t\t\tif (key === 'folder' || key === 'workspace' || key === 'ew') { kind = key; where = key === 'ew' ? '' : value; }",
                "\t\t\t\t\t});",
                "\t\t\t\t\tvar named = where ? undefined : '';",
                "\t\t\t\t\tif (where.charAt(0) === '/') {",
                '\t\t\t\t\t\ttry {',
                "\t\t\t\t\t\t\tvar file = kind === 'folder' ? where.replace(/\\/$/, '') + '/.vscode/settings.json' : where;",
                '\t\t\t\t\t\t\tvar request = new XMLHttpRequest();',
                "\t\t\t\t\t\t\trequest.open('GET', '/vscode-remote-resource?path=' + encodeURIComponent(file), false);",
                '\t\t\t\t\t\t\trequest.send();',
                '\t\t\t\t\t\t\tvar text = request.status === 200 ? request.responseText : request.status === 404 ? null : undefined;',
                "\t\t\t\t\t\t\tif (text !== undefined) { settings.initialWorkspaceSettings = text; named = ''; }",
                '\t\t\t\t\t\t\tif (text) {',
                // Neither pattern can fail once it has met its opener: a string or a
                // comment left open takes the rest of the text, so a file cut off in the
                // middle is one pass. Required to close, they were tried again at every
                // later quote and comment opener, which is quadratic in such a file.
                "\t\t\t\t\t\t\t\tvar keep = function (match, string) { return string || ''; };",
                '\t\t\t\t\t\t\t\tvar json = text.replace(/^\\uFEFF/, \'\')',
                '\t\t\t\t\t\t\t\t\t.replace(/("(?:[^"\\\\]|\\\\[\\s\\S])*"?)|\\/\\/[^\\n]*|\\/\\*[\\s\\S]*?(?:\\*\\/|$)/g, keep)',
                '\t\t\t\t\t\t\t\t\t.replace(/("(?:[^"\\\\]|\\\\[\\s\\S])*"?)|,(?=\\s*[}\\]])/g, keep);',
                '\t\t\t\t\t\t\t\tvar parsed = /\\S/.test(json) ? JSON.parse(json) : {};',
                "\t\t\t\t\t\t\t\tvar value = ((kind === 'folder' ? parsed : parsed.settings) || {})['workbench.colorTheme'];",
                "\t\t\t\t\t\t\t\tnamed = typeof value === 'string' ? value : '';",
                '\t\t\t\t\t\t\t}',
                '\t\t\t\t\t\t} catch (e) { named = undefined; }',
                '\t\t\t\t\t}',
                "\t\t\t\t\tvar seen = JSON.parse(localStorage.getItem('vscodroid-folder-themes')) || {};",
                '\t\t\t\t\tvar keys = Object.keys(seen), mine = seen[where];',
                "\t\t\t\t\tvar shared = JSON.parse(localStorage.getItem('monaco-parts-splash'));",
                '\t\t\t\t\tvar user = seen[keys.filter(function (k) { return !seen[k].own; }).pop()] || (keys.length ? undefined : shared);',
                `\t\t\t\t\tvar themes = ${JSON.stringify(looks)}, renamed = ${JSON.stringify(RENAMED_THEMES)};`,
                '\t\t\t\t\tvar own = !!named;',
                '\t\t\t\t\tvar look = own ? (mine && mine.own && mine.name === named ? mine : themes[renamed[named] || named]) : undefined;',
                '\t\t\t\t\tvar splash = look || user || {};',
                '\t\t\t\t\tvar info = splash.colorInfo || {};',
                `\t\t\t\t\tvar types = ${JSON.stringify(SPLASH_THEME_TYPES)}, type = types[splash.baseTheme] || 'dark';`,
                `\t\t\t\t\tvar ids = ${JSON.stringify(SPLASH_COLOR_IDS)};`,
                '\t\t\t\t\tvar hex = /^#[0-9a-f]{6}([0-9a-f]{2})?$/i;',
                "\t\t\t\t\tvar mode = function () { return matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light'; };",
                "\t\t\t\t\tvar scheme = mode(), last = localStorage.getItem('vscodroid-device-scheme');",
                "\t\t\t\t\tlocalStorage.setItem('vscodroid-device-scheme', scheme);",
                "\t\t\t\t\tvar blank = type === 'light' || type === 'hcLight' ? '#ffffff' : '#1e1e1e';",
                `\t\t\t\t\tvar sink = window.${PAGE_COLOR_OBJECT}, told;`,
                '\t\t\t\t\tvar paint = function (color) {',
                '\t\t\t\t\t\tdocument.documentElement.style.backgroundColor = color;',
                '\t\t\t\t\t\tif (sink && color !== told) { told = color; sink.postMessage(color); }',
                '\t\t\t\t\t};',
                '\t\t\t\t\tpaint(hex.test(info.background) ? info.background : blank);',
                '\t\t\t\t\tif (!settings.initialColorTheme && (last === null || last === scheme) && (look || !own)) {',
                '\t\t\t\t\t\tvar colors = {};',
                '\t\t\t\t\t\tfor (var key in ids) { if (hex.test(info[key])) { colors[ids[key]] = info[key]; } }',
                '\t\t\t\t\t\tsettings.initialColorTheme = { themeType: type, colors: colors };',
                '\t\t\t\t\t}',
                '\t\t\t\t\tvar written, synced = false;',
                "\t\t\t\t\tvar tag = function (n) { return n && n.tagName ? String(n.tagName).toUpperCase() : ''; };",
                "\t\t\t\t\tvar isSheet = function (n) { var t = tag(n); return t === 'STYLE' || t === 'LINK'; };",
                '\t\t\t\t\tvar affectsTheme = function (mutations) {',
                '\t\t\t\t\t\tfor (var i = 0; i < mutations.length; i++) {',
                '\t\t\t\t\t\t\tvar m = mutations[i];',
                '\t\t\t\t\t\t\tif (!m) { continue; }',
                "\t\t\t\t\t\t\tif (tag(m.target) === 'STYLE' || (m.type === 'characterData' && tag(m.target && m.target.parentNode) === 'STYLE')) { return true; }",
                '\t\t\t\t\t\t\tif (m.addedNodes) { for (var j = 0; j < m.addedNodes.length; j++) { if (isSheet(m.addedNodes[j])) { return true; } } }',
                '\t\t\t\t\t\t\tif (m.removedNodes) { for (var k = 0; k < m.removedNodes.length; k++) { if (isSheet(m.removedNodes[k])) { return true; } } }',
                '\t\t\t\t\t\t}',
                '\t\t\t\t\t\treturn false;',
                '\t\t\t\t\t};',
                '\t\t\t\t\tnew MutationObserver(function (mutations) {',
                '\t\t\t\t\t\tif (synced && !affectsTheme(mutations)) { return; }',
                "\t\t\t\t\t\tvar wb = document.querySelector('.monaco-workbench');",
                '\t\t\t\t\t\tvar style = wb && getComputedStyle(wb);',
                "\t\t\t\t\t\tvar now = style ? style.getPropertyValue('--vscode-editor-background').trim() : '';",
                '\t\t\t\t\t\tif (!now) { return; }',
                '\t\t\t\t\t\tsynced = true;',
                '\t\t\t\t\t\tpaint(now);',
                '\t\t\t\t\t\tvar base = Object.keys(types).filter(function (t) { return wb.classList.contains(t); })[0];',
                '\t\t\t\t\t\tvar shown = { baseTheme: base, colorInfo: { background: now } };',
                "\t\t\t\t\t\tfor (var key in ids) { shown.colorInfo[key] = style.getPropertyValue('--vscode-' + ids[key].replace(/\\./g, '-')).trim(); }",
                '\t\t\t\t\t\tvar entry = JSON.stringify(shown);',
                '\t\t\t\t\t\tif (entry === written || named === undefined) { return; }',
                '\t\t\t\t\t\twritten = entry;',
                '\t\t\t\t\t\tif (own) { shown.own = true; shown.name = named; }',
                '\t\t\t\t\t\tdelete seen[where];',
                '\t\t\t\t\t\tseen[where] = shown;',
                '\t\t\t\t\t\tvar kept = Object.keys(seen);',
                '\t\t\t\t\t\tif (kept.length > 20) { delete seen[kept[0]]; }',
                "\t\t\t\t\t\ttry { localStorage.setItem('vscodroid-folder-themes', JSON.stringify(seen)); } catch (e) { /* full: only the record is lost */ }",
                '\t\t\t\t\t}).observe(document.head, { childList: true, subtree: true, characterData: true });',
            ];
        });
        if (added) {
            log('info', 'The workbench page starts on the last theme');
        }
    } catch (e) {
        log('error', `Could not give the workbench page its starting theme: ${e.message}`);
        log('error', 'The editor still works; a page load may show another theme for a moment first.');
    }

    // Build server arguments.
    //
    // No connection-token flag of any kind, and that absence is the security
    // property rather than an omission. With none of --without-connection-token,
    // --connection-token or --connection-token-file present, the server reads
    // <user-data-dir>/token (which ProcessManager sets to <server-data-dir>/data
    // so Code - OSS 1.150.0+ keeps the same layout earlier releases derived from
    // --server-data-dir), generates one with crypto.randomUUID
    // if it is absent, writes it back with mode 0600, and then requires it on
    // editor routes except /version, /delay-shutdown and /callback. The callback
    // is reached by the system browser at the end of an OAuth redirect and carries
    // neither cookie nor token. The bounded /vscodroid-server-proof/<nonce> route
    // also precedes that check and returns only a per-run keyed challenge response.
    // Passing --connection-token-file here instead would be
    // worse in a specific way: the forwarding list below is a whitelist, so an
    // unlisted flag is dropped silently and the server would run wide open with
    // nothing in the log to say so.
    const serverArgs = [
        rehEntryPoint,
        '--host', HOST,
        '--port', String(PORT),
        '--accept-server-license-terms',
        // Stops the server pointing BROWSER at a script that cannot run.
        //
        // Without the flag the extension host is handed
        // BROWSER=<appRoot>/bin/helpers/browser.sh, and every Node helper that
        // opens a browser prefers $BROWSER over anything else. That script is a
        // shebang file under filesDir, which SELinux refuses to execve, and it
        // execs a `$ROOT/node` the packaged tree does not carry, so it could never
        // have worked. Leaving it set means the helpers stop at a dead end instead
        // of falling through to `xdg-open`, which is the name this build now
        // answers to through the execution trampoline.
        '--without-browser-env-var',
        // Without this every folder opens in Restricted Mode, which blocks most
        // extensions from activating.
        //
        // The security.workspace.trust.enabled setting cannot do it, and for two
        // reasons rather than one. The setting is registered with
        // ConfigurationScope.APPLICATION, and the remote side contributes only
        // REMOTE_MACHINE_SCOPES: MACHINE, WINDOW, RESOURCE, LANGUAGE_OVERRIDABLE,
        // MACHINE_OVERRIDABLE (configuration.ts:387), so an application-scoped
        // setting is ignored here whatever file it is in. Separately, until
        // 2026-08-12 the file this app wrote was not read at all: the workbench
        // takes remote settings from <server-data-dir>/data/Machine/settings.json
        // (server.main.ts:39-40, environmentService.ts:86,
        // remoteAgentEnvironmentImpl.ts:112), and we were writing a sibling
        // User/settings.json. Fixing the path made every other default take
        // effect; it does not make this one work.
        // isWorkspaceTrustEnabled() checks environmentService.disableWorkspaceTrust
        // before it consults the configuration at all, so the flag is the only
        // route that works, and webClientServer passes it through to the web
        // client as enableWorkspaceTrust.
        //
        // Deliberate trade-off, not an oversight: the default workspace is the
        // user's own projects directory inside the app sandbox, where a trust
        // prompt asks about files they created themselves on their own device.
        // What this accepts is that an open folder runs its own configuration:
        // the bundled ESLint extension loads and executes its eslint.config.js.
        // The editor server does not ask; the app does, before the folder is
        // opened (see the last paragraph).
        //
        // It cannot be decided per folder from here, and that is a fact about
        // where the flag is read rather than a shortcut taken in this file. The
        // server parses it once at spawn and answers every page load from that
        // single value -- `enableWorkspaceTrust: !args["disable-workspace-trust"]`
        // in vscode-reh/out/server-main.js -- while this app spawns the server
        // before any folder has been chosen and switches folders by navigating
        // the same WebView on the same port. Following the folder would mean
        // restarting the server on every switch, which throws away the session
        // that reused port exists to keep. The place with both the folder and a
        // user to ask is the Android side, and the app asks there: the request
        // that would open a folder it has not been told to trust is held, and
        // the person is asked once before the workbench is served for it (see
        // WorkspaceGate in the app). A yes is remembered per folder; this flag
        // only decides whether the extensions run in a folder that is open.
        //
        // And the flag buys more than convenience: dbaeumer.vscode-eslint and
        // ms-python.python both declare `untrustedWorkspaces.supported: false`
        // in their manifests, so without it neither activates at all, for the
        // user's own projects directory just as much as for a device folder.
        '--disable-workspace-trust',
        // Lets ms-python.python, ms-toolsai.jupyter, and ms-toolsai.jupyter-renderers use the
        // proposed APIs their manifests declare. The workbench strips them from every extension the
        // server does not name, which Microsoft's builds avoid with a list in product.json, failing
        // activation (testObserver, notebookKernelSource) and dropping notebook static preloads
        // (contribNotebookStaticPreloads). Always with an id: the bare flag turns the check off
        // for every extension.
        '--enable-proposed-api', 'ms-python.python',
        '--enable-proposed-api', 'ms-toolsai.jupyter',
        '--enable-proposed-api', 'ms-toolsai.jupyter-renderers',
        '--log', LOG_LEVEL
    ];

    if (SOCKET_PATH) serverArgs.push('--socket-path', SOCKET_PATH);

    // Forward relevant CLI args
    ['extensions-dir', 'user-data-dir', 'server-data-dir', 'logsPath'].forEach(key => {
        if (args[key]) serverArgs.push(`--${key}`, args[key]);
    });

    try {
        if (args['extensions-dir'] && args['user-data-dir']) {
            repairExtensionLists(args['extensions-dir'], path.join(args['user-data-dir'], 'User', 'profiles'));
        }
    } catch (e) {
        log('error', `Could not check the lists of installed extensions: ${e.message}`);
    }

    // Launch server
    const { fork } = require('child_process');

    // The DNS proxy is preloaded INTO the child rather than started here, and
    // the child binds it and sets its own HTTP(S)_PROXY. This process is
    // SIGKILLed as a matter of routine and the child survives it holding the
    // port, which is the case ProcessManager adopts on the next launch; a proxy
    // bound here died with this process and left that survivor pointing at a
    // closed port for its whole session, with nothing able to change the
    // environment of a process already running. See dns-proxy.js for the rest.
    //
    // `--require` costs no extra process. It would ride into every helper the
    // editor server forks, because fork passes execArgv on by default and the
    // server hands it to `new Worker` as well, so the module takes both the
    // option and the flag back out of that process before anything else runs;
    // see the self-start block at the bottom of dns-proxy.js.
    //
    // The file is loaded here before it is asked for over there, and existing is
    // not the property that matters. A `--require` module that does not parse, or
    // that throws while it is being evaluated, stops the child loading its main
    // script at all: a truncated dns-proxy.js would then cost the app its editor
    // server, where the contract is that it costs musl clients their DNS and
    // nothing else. Loading it here proves it parses and does nothing further --
    // the self-start block at the bottom of that file gates on
    // VSCODROID_DNS_PROXY, which is set on the child's environment below and
    // never on this process's.
    //
    // One token, not `--require` followed by the path. process-monitor.js names
    // a process by the first argument that is not an option, so a path standing
    // on its own becomes the editor server's identity: its row in the process
    // tree and the status bar tooltip both read `libnode.so dns-proxy.js`, which
    // is the very confusion that naming rule was written to end. Attached to the
    // option it stays an option, and the row names server-main.js again.
    const childEnv = { ...process.env };
    const execArgv = [...process.execArgv];
    delete process.env.VSCODROID_DNS_PROXY;
    delete childEnv.VSCODROID_DNS_PROXY;
    const dnsProxyPath = path.join(SERVER_DIR, 'dns-proxy.js');
    try {
        require(dnsProxyPath);
        execArgv.push(`--require=${dnsProxyPath}`);
        childEnv.VSCODROID_DNS_PROXY = '1';
    } catch (e) {
        log('warn', `dns-proxy not usable at ${dnsProxyPath} (${e.message}); ` +
            'musl clients will not resolve names');
    }

    // The process monitor is preloaded into the editor server for the same
    // reason as dns-proxy.js: this bootstrap is SIGKILLed routinely while the
    // forked editor server survives and is adopted on the next launch. Running
    // the monitor in the bootstrap left TMPDIR/vscodroid-processes.json stale
    // for the rest of an adopted session. Loading it here first proves it
    // parses without starting a scan (its self-start block gates on
    // VSCODROID_PROCESS_MONITOR, set only on childEnv), and passing one
    // `--require=<path>` token keeps process-monitor.js naming the row
    // server-main.js.
    // Clear any inherited flag from this process's own environment before
    // requiring process-monitor.js so the parse check never triggers its
    // self-start branch inside the bootstrap and creates a second writer.
    delete process.env.VSCODROID_PROCESS_MONITOR;
    delete childEnv.VSCODROID_PROCESS_MONITOR;
    const monitorPath = path.join(SERVER_DIR, 'process-monitor.js');
    try {
        require(monitorPath);
        execArgv.push(`--require=${monitorPath}`);
        childEnv.VSCODROID_PROCESS_MONITOR = '1';
    } catch (e) {
        log('warn', `process-monitor not usable at ${monitorPath} (${e.message}); ` +
            'process monitoring will be unavailable');
    }

    // platform-fix.js is in NODE_OPTIONS, which is how this process and the
    // server get it, but VS Code deletes NODE_OPTIONS from the extension host's
    // environment before starting it. The extension host takes the server's
    // execArgv instead, so the preload rides there as well; it is what lets the
    // Jupyter extension signal the processes its kernels started. Not loaded
    // here first the way dns-proxy.js is: NODE_OPTIONS already preloaded this
    // same file into this process, so one that does not load has stopped the
    // app before this line runs.
    execArgv.push(`--require=${path.join(SERVER_DIR, 'platform-fix.js')}`);

    // Shutting down means the editor server too, and this is the only side that
    // holds a handle on it.
    //
    // ProcessManager sends this SIGTERM, waits GRACEFUL_STOP_TIMEOUT_MS and then
    // force-kills THIS process; Java's destroyForcibly signals one pid, and
    // fork() sets no PDEATHSIG, so a child still unwinding when that second
    // elapsed was left running with no service, no notification and no way for
    // the user to end it, after a Stop that reported success. Escalating from
    // here closes it: the timer has to fire inside that window or never, which is
    // why it is well under the second ProcessManager allows, and
    // scripts/test-server-bootstrap.js reads that constant and refuses a delay
    // that is not.
    //
    // Registered before fork(), so no Stop can fall between the two. A SIGTERM
    // before this line ends this process by the default action, with no child
    // yet; one after it waits in the event loop until this script's synchronous
    // part has forked the child and written its note. Registered after fork(), a
    // Stop in between met the default action, which forwards nothing, and left
    // the child just forked running with no note.
    //
    // Unref'd so it cannot hold this process open on its own; the child's exit
    // handler below calls process.exit long before it matters.
    let server = null;
    process.on('SIGTERM', () => {
        log('info', 'Received SIGTERM, shutting down...');
        // No child yet: leave with the status the default action gives.
        if (!server) process.exit(128 + os.constants.signals.SIGTERM);
        server.kill('SIGTERM');
        const escalate = setTimeout(() => {
            log('warn', 'VS Code Server did not exit; sending SIGKILL');
            server.kill('SIGKILL');
        }, CHILD_KILL_AFTER_SIGTERM_MS);
        if (escalate.unref) escalate.unref();
    });

    server = fork(serverArgs[0], serverArgs.slice(1), {
        env: childEnv,
        execArgv,
        stdio: 'inherit'
    });

    // Who holds the port, recorded from the side that knows.
    //
    // This process can be SIGKILLed while the child it forked keeps running
    // and keeps the socket, routine here, and the reason the Kotlin side
    // adopts a surviving server rather than spawning one that cannot bind.
    // But the survivor is anonymous to the next launch: the Process handle
    // died with the parent, and Android denies an app any read of
    // /proc/net/tcp, so the port cannot be mapped back to a pid.
    //
    // So write the pid down while it is still known. The alternative the
    // Kotlin side used was to ask over HTTP whether the port holder accepted
    // our connection token, which meant sending the token to whoever held
    // the port, before knowing whether they were ours. Anything on Android
    // can bind a loopback port; that made the test hand the secret to the one
    // party it was meant to identify.
    //
    // The port is written with the pid on purpose: a stale file from an
    // earlier run on a different port must not vouch for this one.
    const pidFile = path.join(SERVER_DIR, 'editor-server.pid');
    const pidNote = JSON.stringify({
        pid: server.pid, port: PORT, runId: process.env.VSCODROID_SERVER_RUN_ID,
        ...(SOCKET_PATH ? { socketPath: SOCKET_PATH } : {}),
    });

    const clearPidFile = () => {
        try {
            if (fs.readFileSync(pidFile, 'utf8') === pidNote) {
                fs.unlinkSync(pidFile);
                if (SOCKET_PATH && fs.lstatSync(SOCKET_PATH).isSocket()) fs.unlinkSync(SOCKET_PATH);
            }
        } catch {
            // Already gone, or never written. Either way there is nothing to
            // clean up, and a stale file is handled by the reader anyway.
        }
    };

    // Goes on before the note is written. Node runs it from the event loop, so
    // it cannot run before this script has written the note it clears.
    server.on('exit', (code, signal) => {
        // A killed child reports code === null and the signal separately, and
        // `code || 0` collapsed that to a clean zero -- so a server killed for
        // running out of memory, or by Android's phantom-process limit, was
        // logged as having exited cleanly while the watchdog restarted it. The
        // log then said both, one line apart.
        //
        // 128 + signum is the shell convention, and it is what the Kotlin side
        // already expects: its 137 branch exists to name SIGKILL and could
        // never be reached.
        // Cleared on the child's exit rather than on this process's, because
        // this process being killed is exactly the case the file exists for.
        clearPidFile();
        if (signal) {
            const signum = os.constants.signals[signal] || 0;
            log('warn', `VS Code Server killed by ${signal}`);
            process.exit(128 + signum);
        }
        log('info', `VS Code Server exited with code ${code}`);
        process.exit(code ?? 0);
    });

    try {
        const tmp = pidFile + '.tmp';
        fs.writeFileSync(tmp, pidNote);
        fs.renameSync(tmp, pidFile);
    } catch (e) {
        // Not fatal: adoption is an optimisation, and its absence costs a
        // restart rather than a session.
        log('warn', 'Could not record the editor server pid: ' + e.message);
    }

    server.on('error', (err) => {
        log('error', `Failed to start VS Code Server: ${err.message}`);
        process.exit(1);
    });
}
