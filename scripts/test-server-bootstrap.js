/**
 * Self-check for the product.json rewrite in the server bootstrap.
 *
 * server.js rewrites product.json on every start, and the platform treats
 * SIGKILL on this process as routine -- the watchdog in ProcessManager exists
 * for it. A kill landing inside that write leaves truncated JSON behind, and
 * the next start used to throw an uncaught SyntaxError before anything was
 * logged, so the watchdog restarted straight into the identical crash.
 *
 * The bootstrap resolves everything from its own __filename, so the fixture
 * holds a copy of the shipped file rather than a symlink -- Node resolves a
 * symlinked entry point back to its target and the copy would defeat itself.
 * The bytes are copied at test time, so what runs is what ships.
 *
 * process-monitor.js is deliberately left out of the fixture: server.js treats
 * it as optional, and without it nothing here reads /proc. dns-proxy.js is
 * copied in only for the cases about the proxy, which are the ones that need a
 * port bound.
 *
 *   node scripts/test-server-bootstrap.js
 */

const assert = require('assert');
const fs = require('fs');
const http = require('http');
const os = require('os');
const path = require('path');
const crypto = require('crypto');
const { URL } = require('url');
const { spawn, spawnSync } = require('child_process');

const ASSETS = path.resolve(__dirname, '../android/app/src/main/assets');
const SERVER_JS = path.join(ASSETS, 'server.js');
const DNS_PROXY_JS = path.join(ASSETS, 'dns-proxy.js');
const PROCESS_MONITOR_JS = path.join(ASSETS, 'process-monitor.js');
const PLATFORM_FIX_JS = path.join(ASSETS, 'platform-fix.js');
const PROCESS_MANAGER = path.resolve(
    __dirname, '../android/app/src/main/kotlin/com/vscodroid/service/ProcessManager.kt',
);

/**
 * A fixture the bootstrap will accept: a server entry point and a product.json.
 *
 * `serverMain` replaces the entry point's body, and `null` leaves it out
 * altogether. `dnsProxy` and `processMonitor` copy the real modules in beside
 * the bootstrap, which is what makes the preloads reach them; a string writes
 * that text as the file instead, for the cases about what the bootstrap does
 * with the file rather than about what the module does once loaded.
 */
function fixture(productJson, { serverMain = 'process.exit(0);\n', dnsProxy = false, processMonitor = false } = {}) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'vscodroid-bootstrap-'));
    fs.mkdirSync(path.join(dir, 'vscode-reh', 'out'), { recursive: true });
    fs.copyFileSync(SERVER_JS, path.join(dir, 'server.js'));
    if (typeof dnsProxy === 'string') {
        fs.writeFileSync(path.join(dir, 'dns-proxy.js'), dnsProxy);
    } else if (dnsProxy) {
        fs.copyFileSync(DNS_PROXY_JS, path.join(dir, 'dns-proxy.js'));
    }
    if (typeof processMonitor === 'string') {
        fs.writeFileSync(path.join(dir, 'process-monitor.js'), processMonitor);
    } else if (processMonitor) {
        fs.copyFileSync(PROCESS_MONITOR_JS, path.join(dir, 'process-monitor.js'));
    }
    // Always beside the bootstrap, as in the app, where NODE_OPTIONS preloads it
    // and server.js hands it on to the editor server.
    fs.copyFileSync(PLATFORM_FIX_JS, path.join(dir, 'platform-fix.js'));
    if (serverMain !== null) {
        fs.writeFileSync(path.join(dir, 'vscode-reh', 'out', 'server-main.js'), serverMain);
    }
    fs.writeFileSync(path.join(dir, 'vscode-reh', 'product.json'), productJson);
    return dir;
}

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

/** Waits for a condition, and names it rather than timing out anonymously. */
async function until(predicate, what, timeoutMs = 15_000) {
    const deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline) {
        if (predicate()) return;
        await sleep(25);
    }
    assert.fail(`timed out after ${timeoutMs} ms waiting for ${what}`);
}

/** Signal 0 asks the kernel whether a pid exists without disturbing it. */
function alive(pid) {
    try {
        process.kill(pid, 0);
        return true;
    } catch {
        return false;
    }
}

/** The status an unauthenticated request through the proxy comes back with. */
function proxyAnswers(port) {
    return new Promise((resolve) => {
        const req = http.request(
            { host: '127.0.0.1', port, path: 'http://127.0.0.1:1/', agent: false },
            (res) => {
                res.resume();
                resolve(res.statusCode);
            },
        );
        req.on('error', () => resolve(null));
        req.end();
    });
}

function boot(dir, env = {}) {
    const result = spawnSync(process.execPath, [path.join(dir, 'server.js'), '--host=127.0.0.1'], {
        encoding: 'utf8',
        timeout: 20_000,
        env: { ...process.env, ...env },
    });
    return { ...result, output: `${result.stdout || ''}${result.stderr || ''}` };
}

async function privateSocketBackend() {
    const dir = fixture(UPSTREAM, { serverMain: [
        "const socket = process.argv[process.argv.indexOf('--socket-path') + 1];",
        "require('http').createServer((req, res) => res.end(req.headers.host)).listen(socket);",
    ].join('\n') });
    const owner = crypto.randomUUID();
    const socketPath = path.join(fs.realpathSync(path.dirname(dir)),
        `e-${crypto.createHash('sha256').update(owner).digest('hex').slice(0, 32)}.sock`);
    const notePath = path.join(dir, 'editor-server.pid');
    const bootstrap = spawn(process.execPath, [path.join(dir, 'server.js'), '--port=45831',
        `--socket-path=${socketPath}`], {
        stdio: 'ignore', env: {
            ...process.env, VSCODROID_SERVER_RUN_ID: owner,
            TERMUX_APP__DATA_DIR: path.dirname(fs.realpathSync(path.dirname(dir))),
        },
    });
    let childPid;
    try {
        await until(() => fs.existsSync(socketPath) && fs.existsSync(notePath), 'the private editor socket');
        const note = JSON.parse(fs.readFileSync(notePath, 'utf8'));
        childPid = note.pid;
        assert.strictEqual(note.socketPath, socketPath);
        assert.strictEqual(note.port, 45831);
        assert.strictEqual(note.runId, owner);
        const host = await new Promise((resolve, reject) => {
            const request = http.get({ socketPath, path: '/', headers: { Host: '127.0.0.1:45831' } }, (res) => {
                let body = '';
                res.on('data', (part) => { body += part; });
                res.on('end', () => resolve(body));
                res.on('error', reject);
            });
            request.setTimeout(1000, () => request.destroy(new Error('Private backend request timed out')));
            request.on('error', reject);
        });
        assert.strictEqual(host, '127.0.0.1:45831');
        bootstrap.kill('SIGTERM');
        await until(() => !alive(bootstrap.pid), 'the private backend shutdown');
        assert.ok(!fs.existsSync(socketPath), 'shutdown left its private socket behind');
    } finally {
        if (childPid) { try { process.kill(childPid, 'SIGKILL'); } catch { /* already gone */ } }
        bootstrap.kill('SIGKILL');
        fs.rmSync(socketPath, { force: true });
        fs.rmSync(dir, { recursive: true, force: true });
    }
}

function redirectedPrivateSocketParentIsRefused() {
    const app = fs.mkdtempSync(path.join(os.tmpdir(), 'vscodroid-app-'));
    const outside = fs.mkdtempSync(path.join(os.tmpdir(), 'vscodroid-shared-'));
    const server = path.join(outside, 'server');
    fs.renameSync(fixture(UPSTREAM, {
        serverMain: "require('fs').writeFileSync(require('path').join(__dirname, '../../child-ran'), 'unexpected');\n",
    }), server);
    fs.symlinkSync(outside, path.join(app, 'files'));
    const owner = crypto.randomUUID();
    const socketPath = path.join(outside,
        `e-${crypto.createHash('sha256').update(owner).digest('hex').slice(0, 32)}.sock`);
    try {
        const result = spawnSync(process.execPath, [path.join(app, 'files/server/server.js'),
            `--socket-path=${socketPath}`], {
            encoding: 'utf8', timeout: 20_000,
            env: { ...process.env, VSCODROID_SERVER_RUN_ID: owner, TERMUX_APP__DATA_DIR: app },
        });
        assert.notStrictEqual(result.status, 0, 'a redirected private backend was started');
        assert.ok(!fs.existsSync(path.join(server, 'child-ran')), 'the invalid parent reached the child');
        assert.ok(!fs.existsSync(socketPath), 'an outside backend socket was created');
    } finally {
        fs.rmSync(app, { recursive: true, force: true });
        fs.rmSync(outside, { recursive: true, force: true });
    }
}

// The formatter a marketplace search cannot surface; see EXTENSION_RECOMMENDATIONS.
const BLACK_FORMATTER = 'ms-python.black-formatter';

// The script that starts the page on the last theme; see INITIAL_THEME_MARKER.
const INITIAL_THEME_MARKER = 'vscodroid-initial-theme';

// The script that hands the workbench its first layout decision; see
// CONFIGURATION_DEFAULTS_MARKER.
const CONFIGURATION_DEFAULTS_MARKER = 'vscodroid-configuration-defaults';
const SECONDARY_SIDE_BAR = 'workbench.secondarySideBar.defaultVisibility';

// The script that tells the page where untitled workspaces go; see
// UNTITLED_WORKSPACES_MARKER. The setting is the one patch 0057 reads, taken from
// the patch so that the two cannot drift apart.
const UNTITLED_WORKSPACES_MARKER = 'vscodroid-untitled-workspaces';
const UNTITLED_WORKSPACES_ENV = { VSCODROID_UNTITLED_WORKSPACES: '/data/user/0/com.vscodroid/files/untitled-workspaces' };
const UNTITLED_WORKSPACES_SETTING = (() => {
    const patches = path.resolve(__dirname, '../patches');
    const patch = fs.readdirSync(patches).filter((n) => n.startsWith('0057-'));
    assert.strictEqual(patch.length, 1, `expected one patch 0057, found ${patch.length}`);
    const found = /\['(vscodroid\w+)'\]/.exec(fs.readFileSync(path.join(patches, patch[0]), 'utf8'));
    assert.ok(found, 'patch 0057 names no vscodroid setting, so nothing says what the page is given');
    return found[1];
})();

// The object the app gives the page to post its colour to, read from the Kotlin
// side, so that a page script posting under another name fails here.
const PAGE_COLOR_OBJECT = (() => {
    const kotlin = path.resolve(__dirname, '../android/app/src/main/kotlin/com/vscodroid/webview/VSCodroidWebView.kt');
    const found = /internal const val PAGE_COLOR_OBJECT = "([^"]+)"/.exec(fs.readFileSync(kotlin, 'utf8'));
    assert.ok(found, 'PAGE_COLOR_OBJECT is gone from VSCodroidWebView.kt, so nothing says what the page posts to');
    return found[1];
})();

const UPSTREAM = JSON.stringify({ nameShort: 'Code - OSS', version: '1.133.0', quality: 'oss' }, null, 2);

{
    const dir = fixture(UPSTREAM, { serverMain: "require('fs').writeFileSync(require('path').join(__dirname, '../../child-run-id'), process.env.VSCODROID_SERVER_RUN_ID || '');\n" });
    try {
        const result = spawnSync(process.execPath, [path.join(dir, 'server.js')], {
            encoding: 'utf8', timeout: 20_000,
            env: { ...process.env, VSCODROID_SERVER_RUN_ID: 'fixture-private-run-id' },
        });
        assert.strictEqual(result.status, 0, result.stderr);
        assert.strictEqual(fs.readFileSync(path.join(dir, 'child-run-id'), 'utf8'), 'fixture-private-run-id');
    } finally {
        fs.rmSync(dir, { recursive: true, force: true });
    }
}

// 1. A valid file is rewritten with the overrides, and nothing is left beside it.
{
    const dir = fixture(UPSTREAM);
    const run = boot(dir);
    assert.strictEqual(run.status, 0, `a valid product.json should boot cleanly:\n${run.output}`);

    const product = JSON.parse(fs.readFileSync(path.join(dir, 'vscode-reh', 'product.json'), 'utf8'));
    assert.strictEqual(product.nameShort, 'VSCodroid', 'the overrides were not applied');
    assert.strictEqual(product.version, '1.133.0', 'an upstream key was lost');
    assert.strictEqual(
        product.extensionsGallery.serviceUrl,
        'https://open-vsx.org/vscode/gallery',
        'the Open VSX gallery was not written',
    );
    // Every field, not just the one that is obviously load-bearing. The rewrite
    // is a shallow Object.assign, so this nested object replaces whatever was
    // built rather than merging into it: a field dropped from the literal in
    // server.js becomes undefined in the shipped product.json, silently, and
    // controlUrl and nlsBaseUrl appear nowhere else in the repository to say so.
    assert.deepStrictEqual(
        Object.keys(product.extensionsGallery).sort(),
        ['controlUrl', 'itemUrl', 'nlsBaseUrl', 'resourceUrlTemplate', 'serviceUrl'],
        'the gallery configuration does not carry the fields it did; a shallow assign replaces ' +
            'the whole object, so anything missing here is missing from the shipped product.json',
    );

    const strays = fs.readdirSync(path.join(dir, 'vscode-reh')).filter((n) => n !== 'product.json' && n !== 'out');
    assert.deepStrictEqual(strays, [], `the rewrite left files behind: ${strays.join(', ')}`);
    fs.rmSync(dir, { recursive: true, force: true });
}

// 2. A file truncated by a kill mid-write must be named, not thrown. The
//    watchdog restarts this process, so an uncaught throw here is a crash loop
//    rather than an error.
{
    const dir = fixture('{\n  "nameShort": "Code - OS');
    const run = boot(dir);
    assert.ok(
        !/SyntaxError/.test(run.output),
        `a truncated product.json still throws an uncaught SyntaxError:\n${run.output}`,
    );
    assert.ok(
        /product\.json/.test(run.output),
        `nothing in the output names the file that is broken:\n${run.output}`,
    );
    assert.strictEqual(run.status, 0, `the bootstrap should carry on and let the server report:\n${run.output}`);
    fs.rmSync(dir, { recursive: true, force: true });
}

// 3. A write that cannot complete must leave the existing file intact. That is
//    the property the temp-file-then-rename buys, and the one a partial
//    writeFileSync did not have.
if (process.getuid && process.getuid() !== 0) {
    const dir = fixture(UPSTREAM);
    const rehDir = path.join(dir, 'vscode-reh');
    fs.chmodSync(rehDir, 0o500);
    let run;
    try {
        run = boot(dir);
    } finally {
        fs.chmodSync(rehDir, 0o700);
    }
    const after = fs.readFileSync(path.join(rehDir, 'product.json'), 'utf8');
    assert.strictEqual(after, UPSTREAM, `an unwritable directory damaged product.json:\n${run.output}`);
    assert.ok(!/Error: EACCES/.test(run.output), `the failed write was not handled:\n${run.output}`);
    fs.rmSync(dir, { recursive: true, force: true });
} else {
    console.log('note -- skipping the unwritable-directory case; root ignores the mode');
}

// 4. A missing server entry point ends the bootstrap rather than standing in for
//    it. What stood in was a minimal HTTP server answering 200 to every path,
//    `/version` included, which is exactly what ProcessManager.probeVersion
//    accepts as readiness: a broken install reported a healthy start and the app
//    navigated the WebView to a page telling whoever held the phone to run two
//    shell scripts.
{
    const dir = fixture(UPSTREAM, { serverMain: null });
    const run = boot(dir);
    assert.notStrictEqual(
        run.status, 0,
        `a bootstrap with no server to launch exited cleanly:\n${run.output}`,
    );
    assert.match(
        run.output,
        /server-main\.js/,
        `nothing in the output names the entry point that is missing:\n${run.output}`,
    );
    assert.ok(
        !/<html>|<!DOCTYPE/i.test(run.output),
        `the bootstrap still serves a page in place of the server:\n${run.output}`,
    );
    fs.rmSync(dir, { recursive: true, force: true });
}

// 5. A dns-proxy.js that does not load costs musl clients their DNS and nothing
//    else. Preloading is the one thing the bootstrap asks of that file that can
//    take the whole editor server with it: a module named by `--require` that
//    throws while it is evaluated stops the process loading its main script at
//    all, so a truncated copy would leave the app with no server and a watchdog
//    restarting straight into the same failure. Checking the path exists does not
//    answer this; only loading it does.
{
    const dir = fixture(UPSTREAM, {
        serverMain: "require('fs').writeFileSync(require('path').join(__dirname, 'ran'), '1');\n",
        dnsProxy: 'this file was truncated mid-write(\n',
    });
    const run = boot(dir);
    assert.ok(
        fs.existsSync(path.join(dir, 'vscode-reh', 'out', 'ran')),
        `a dns-proxy.js that does not parse stopped the editor server starting:\n${run.output}`,
    );
    assert.strictEqual(run.status, 0, `the bootstrap should carry on without the proxy:\n${run.output}`);
    assert.match(
        run.output,
        /dns-proxy/,
        `nothing in the output names the proxy that could not be loaded:\n${run.output}`,
    );
    fs.rmSync(dir, { recursive: true, force: true });
}

// 5a. A broken or missing process-monitor.js costs process metrics and nothing
//     else: a truncated or unparseable preload must never prevent server-main.js
//     from starting.
{
    const dir = fixture(UPSTREAM, {
        serverMain: "require('fs').writeFileSync(require('path').join(__dirname, 'ran'), '1');\n",
        processMonitor: 'this file was truncated mid-write(\n',
    });
    const run = boot(dir);
    assert.ok(
        fs.existsSync(path.join(dir, 'vscode-reh', 'out', 'ran')),
        `a process-monitor.js that does not parse stopped the editor server starting:\n${run.output}`,
    );
    assert.strictEqual(run.status, 0, `the bootstrap should carry on without the monitor:\n${run.output}`);
    assert.match(
        run.output,
        /process-monitor/,
        `nothing in the output names the monitor that could not be loaded:\n${run.output}`,
    );
    fs.rmSync(dir, { recursive: true, force: true });
}

{
    const dir = fixture(UPSTREAM, {
        serverMain: "require('fs').writeFileSync(require('path').join(__dirname, 'ran'), '1');\n",
        processMonitor: false,
    });
    const run = boot(dir);
    assert.ok(
        fs.existsSync(path.join(dir, 'vscode-reh', 'out', 'ran')),
        `a missing process-monitor.js stopped the editor server starting:\n${run.output}`,
    );
    assert.strictEqual(run.status, 0, `the bootstrap should carry on when process-monitor.js is absent:\n${run.output}`);
    fs.rmSync(dir, { recursive: true, force: true });
}

// 5a2. An inherited VSCODROID_PROCESS_MONITOR=1 in server.js's environment must
//      not trigger process-monitor.js's self-start branch during the bootstrap
//      parse check: only server-main.js may self-start, keeping one writer.
{
    const dir = fixture(UPSTREAM, {
        serverMain: [
            "require('fs').writeFileSync(require('path').join(__dirname, 'child-pid'), String(process.pid));",
            'process.exit(0);',
            '',
        ].join('\n'),
        processMonitor: [
            "const fs = require('fs');",
            "const path = require('path');",
            "if (process.env.VSCODROID_PROCESS_MONITOR === '1') {",
            "    fs.appendFileSync(path.join(__dirname, 'self-started.log'), `${process.pid}\\n`);",
            '}',
            'module.exports = { start() {}, stop() {} };',
            '',
        ].join('\n'),
    });
    try {
        const result = spawnSync(process.execPath, [path.join(dir, 'server.js'), '--host=127.0.0.1'], {
            encoding: 'utf8',
            timeout: 20_000,
            env: { ...process.env, VSCODROID_PROCESS_MONITOR: '1' },
        });
        assert.strictEqual(result.status, 0, `bootstrap exited ${result.status}:\n${result.stdout}${result.stderr}`);
        const childPid = fs.readFileSync(path.join(dir, 'vscode-reh', 'out', 'child-pid'), 'utf8').trim();
        const startedPids = fs.readFileSync(path.join(dir, 'self-started.log'), 'utf8')
            .trim()
            .split('\n')
            .filter(Boolean);
        assert.deepStrictEqual(
            startedPids,
            [childPid],
            `expected only server-main.js (${childPid}) to self-start when VSCODROID_PROCESS_MONITOR=1 ` +
                `was inherited, but got: ${JSON.stringify(startedPids)}`,
        );
    } finally {
        fs.rmSync(dir, { recursive: true, force: true });
    }
}

// 5b. The Python, Jupyter, and Jupyter Renderers extensions are let use the proposed APIs their
//     manifests declare, and nothing else is. The workbench strips a declared proposal from every
//     extension the server does not name, causing testObserver / notebookKernelSource failures or
//     dropping contribNotebookStaticPreloads. The server names an extension by
//     `--enable-proposed-api <id>`, collected into a string[] across repeated flags; the same flag
//     with no id turns the check off for every extension on the phone, so what matters here is the
//     shape the bootstrap emits: the flag three times, each followed by one of those three ids.
{
    const dir = fixture(UPSTREAM, {
        serverMain: "require('fs').writeFileSync(require('path').join(__dirname, 'argv.json'), " +
            'JSON.stringify(process.argv.slice(2)));\n',
    });
    const run = boot(dir);
    const argvFile = path.join(dir, 'vscode-reh', 'out', 'argv.json');
    assert.ok(fs.existsSync(argvFile), `the editor server was never launched:\n${run.output}`);
    const argv = JSON.parse(fs.readFileSync(argvFile, 'utf8'));
    const flagIndices = argv.reduce((acc, arg, i) => (arg === '--enable-proposed-api' ? [...acc, i] : acc), []);
    assert.deepStrictEqual(
        flagIndices.map((i) => argv[i + 1]),
        ['ms-python.python', 'ms-toolsai.jupyter', 'ms-toolsai.jupyter-renderers'],
        `the flag must appear three times naming Python, Jupyter, and Jupyter Renderers: ${JSON.stringify(argv)}`,
    );
    assert.ok(
        !argv.some((arg) => /^--enable-proposed-api=/.test(arg)),
        `a joined form of the flag appears beside the separate one: ${JSON.stringify(argv)}`,
    );
    assert.ok(
        !argv.some((a) => a === '--without-connection-token' || a.startsWith('--connection-token')),
        `the server was started without its connection token guard: ${JSON.stringify(argv)}`,
    );
    fs.rmSync(dir, { recursive: true, force: true });
}

// 5c. A server killed by SIGKILL must cause the bootstrap to exit 137 (128 + 9).
{
    const dir = fixture(UPSTREAM, {
        serverMain: "process.kill(process.pid, 'SIGKILL');\n",
    });
    const run = boot(dir);
    assert.strictEqual(
        run.status, 137,
        `a SIGKILLed server must make the bootstrap exit 137, got ${run.status}:\n${run.output}`,
    );
    fs.rmSync(dir, { recursive: true, force: true });
}

/**
 * The preload rides as one token, because its shape decides what the process
 * monitor calls the editor server.
 *
 * `scriptArgument` in process-monitor.js names a process by the first argument
 * that is not an option, which is how the details view and the status bar
 * tooltip stopped reading `libnode.so --max-old-space-size=488` for five rows out
 * of six. `--require` followed by the path puts that path in exactly that
 * position, so the editor server's row reads `libnode.so dns-proxy.js` and the
 * one process a reader is looking for is named after a module it preloads.
 *
 * Asserted against a stand-in proxy rather than the real one: the real file's
 * first act is to take this option back out of its own process, so by the time
 * anything it exports can be asked, the evidence is gone. What is being measured
 * here is what the bootstrap emits.
 */
async function preloadRidesAsOneToken() {
    const dnsProxy = [
        '// Only the child records. This file is loaded in the bootstrap too, to',
        '// prove it parses, and that copy sees no preload option at all.',
        "if (process.env.VSCODROID_DNS_PROXY === '1') {",
        "    require('fs').writeFileSync(",
        "        require('path').join(__dirname, 'preload.json'),",
        '        JSON.stringify(process.execArgv),',
        '    );',
        '}',
        'module.exports = { start: () => Promise.resolve({}) };',
        '',
    ].join('\n');
    const processMonitor = [
        "if (process.env.VSCODROID_PROCESS_MONITOR === '1') {",
        "    require('fs').writeFileSync(",
        "        require('path').join(__dirname, 'monitor-preload.json'),",
        '        JSON.stringify(process.execArgv),',
        '    );',
        '}',
        'module.exports = { start() {}, stop() {} };',
        '',
    ].join('\n');

    const dir = fixture(UPSTREAM, { serverMain: 'setInterval(() => {}, 1000);\n', dnsProxy, processMonitor });
    const preloadPath = path.join(dir, 'preload.json');
    const monitorPreloadPath = path.join(dir, 'monitor-preload.json');
    const pidFile = path.join(dir, 'editor-server.pid');
    const bootstrap = spawn(process.execPath, [path.join(dir, 'server.js'), '--host=127.0.0.1'], {
        stdio: 'ignore',
    });
    let childPid = 0;
    try {
        await until(
            () => fs.existsSync(preloadPath) && fs.existsSync(monitorPreloadPath),
            'the editor server to report its preloads',
        );
        if (fs.existsSync(pidFile)) childPid = JSON.parse(fs.readFileSync(pidFile, 'utf8')).pid;
        const execArgv = JSON.parse(fs.readFileSync(preloadPath, 'utf8'));
        const monitorExecArgv = JSON.parse(fs.readFileSync(monitorPreloadPath, 'utf8'));

        const proxyArgs = execArgv.filter((arg) => arg.includes('dns-proxy.js'));
        assert.strictEqual(
            proxyArgs.length, 1,
            `the editor server was given ${proxyArgs.length} preload arguments naming the proxy, ` +
                `so nothing below is measuring the one: ${JSON.stringify(execArgv)}`,
        );
        assert.ok(
            proxyArgs[0].startsWith('--require='),
            'the proxy path is a preload argument of its own, so it is the first non-option ' +
                'argument on the editor server\'s command line and the process monitor names ' +
                `that row after the proxy rather than after server-main.js: ${proxyArgs[0]}`,
        );
        const monitorArgs = monitorExecArgv.filter((arg) => arg.includes('process-monitor.js'));
        assert.strictEqual(
            monitorArgs.length, 1,
            `the editor server was given ${monitorArgs.length} preload arguments naming the monitor: ` +
                JSON.stringify(monitorExecArgv),
        );
        assert.ok(
            monitorArgs[0].startsWith('--require='),
            `the process monitor path was not passed as a single --require= token: ${monitorArgs[0]}`,
        );
        assert.ok(
            !execArgv.includes('--require'),
            `a bare --require survives beside the joined form: ${JSON.stringify(execArgv)}`,
        );
        // The extension host inherits this execArgv; NODE_OPTIONS is deleted
        // from its environment, so this is the only way platform-fix.js reaches it.
        const fixArgs = execArgv.filter((arg) => arg.includes('platform-fix.js'));
        assert.strictEqual(
            fixArgs.length === 1 && fixArgs[0].startsWith('--require=') && fixArgs[0].endsWith('/platform-fix.js'), true,
            `the editor server was not given platform-fix.js as one preload token: ${JSON.stringify(execArgv)}`,
        );
    } finally {
        if (childPid) { try { process.kill(childPid, 'SIGKILL'); } catch { /* already gone */ } }
        bootstrap.kill('SIGKILL');
        fs.rmSync(dir, { recursive: true, force: true });
    }
}

/**
 * The process monitor outlives the bootstrap, because it runs inside the editor
 * server rather than in the bootstrap that Android SIGKILLs routinely.
 *
 * Also verifies that server-main.js sees neither VSCODROID_PROCESS_MONITOR in
 * its environment nor the monitor preload in process.execArgv, so forked
 * helpers and worker_threads never inherit it and duplicate snapshot writes.
 */
async function processMonitorSurvivesTheBootstrap() {
    const serverMain = [
        "const fs = require('fs');",
        "const path = require('path');",
        "fs.writeFileSync(path.join(__dirname, 'monitor-report.json'), JSON.stringify({",
        '    envFlag: process.env.VSCODROID_PROCESS_MONITOR ?? null,',
        '    execArgv: process.execArgv,',
        '}));',
        'setInterval(() => {}, 1000);',
        '',
    ].join('\n');

    const dir = fixture(UPSTREAM, { serverMain, processMonitor: true });
    const tmpOut = path.join(dir, 'tmp');
    const fakeProc = path.join(dir, 'fake-proc');
    fs.mkdirSync(tmpOut, { recursive: true });
    fs.mkdirSync(fakeProc, { recursive: true });

    const uid = process.getuid();
    const writeFakeProc = (pid, argv) => {
        const procDir = path.join(fakeProc, String(pid));
        fs.mkdirSync(procDir, { recursive: true });
        fs.writeFileSync(
            path.join(procDir, 'status'),
            `Name:\tnode\nPPid:\t1\nUid:\t${uid}\t${uid}\t${uid}\t${uid}\n`,
        );
        fs.writeFileSync(path.join(procDir, 'cmdline'), argv.join('\0') + '\0');
        fs.writeFileSync(path.join(procDir, 'stat'), `${pid} (node) S 1 ${'0 '.repeat(9)}7 3\n`);
    };

    const NODE = '/data/data/com.vscodroid/lib/arm64/libnode.so';
    writeFakeProc(4001, [
        NODE, `--require=${dir}/process-monitor.js`,
        `${dir}/vscode-reh/out/server-main.js`, '--host', '127.0.0.1',
    ]);

    const procHook = path.join(dir, 'proc-hook.js');
    fs.writeFileSync(procHook, [
        "const fs = require('fs');",
        "const path = require('path');",
        `const FAKE_PROC = ${JSON.stringify(fakeProc)};`,
        'const realReaddirSync = fs.readdirSync;',
        'const realReadFileSync = fs.readFileSync;',
        'fs.readdirSync = function (target, ...rest) {',
        "    if (target === '/proc') return realReaddirSync.call(this, FAKE_PROC, ...rest);",
        '    return realReaddirSync.call(this, target, ...rest);',
        '};',
        'fs.readFileSync = function (target, ...rest) {',
        "    const s = String(target);",
        "    if (s.startsWith('/proc/')) return realReadFileSync.call(this, path.join(FAKE_PROC, s.slice(6)), ...rest);",
        '    return realReadFileSync.call(this, target, ...rest);',
        '};',
        'const realSetInterval = global.setInterval;',
        'global.setInterval = function (fn, delay, ...rest) {',
        '    return realSetInterval.call(this, fn, delay === 10000 ? 100 : delay, ...rest);',
        '};',
        '',
    ].join('\n'));

    const reportPath = path.join(dir, 'vscode-reh', 'out', 'monitor-report.json');
    const pidFile = path.join(dir, 'editor-server.pid');
    const snapshotPath = path.join(tmpOut, 'vscodroid-processes.json');
    const bootstrap = spawn(
        process.execPath,
        [`--require=${procHook}`, path.join(dir, 'server.js'), '--host=127.0.0.1'],
        { stdio: 'ignore', env: { ...process.env, TMPDIR: tmpOut } },
    );
    let childPid = 0;
    try {
        let report = null;
        await until(() => {
            try {
                report = JSON.parse(fs.readFileSync(reportPath, 'utf8'));
                return true;
            } catch {
                return false;
            }
        }, 'the editor server to write its monitor report');

        assert.strictEqual(
            report.envFlag, null,
            `VSCODROID_PROCESS_MONITOR leaked into server-main.js env: ${JSON.stringify(report.envFlag)}`,
        );
        assert.deepStrictEqual(
            report.execArgv.filter((arg) => arg.includes('process-monitor') || arg === '--require'),
            [],
            'server-main.js still carries the process-monitor preload option, so forked helpers ' +
                `and worker_threads would duplicate writes: ${JSON.stringify(report.execArgv)}`,
        );
        assert.ok(
            report.execArgv.some((arg) => arg.includes('platform-fix.js')),
            `stripping process-monitor.js dropped platform-fix.js from execArgv: ${JSON.stringify(report.execArgv)}`,
        );

        let initial = null;
        await until(() => {
            try {
                initial = JSON.parse(fs.readFileSync(snapshotPath, 'utf8'));
                return Array.isArray(initial.tree) && initial.tree.some((e) => e.pid === 4001);
            } catch {
                return false;
            }
        }, 'the initial process monitor snapshot');

        childPid = JSON.parse(fs.readFileSync(pidFile, 'utf8')).pid;
        bootstrap.kill('SIGKILL');
        await until(() => !alive(bootstrap.pid), 'the bootstrap to exit after SIGKILL');
        assert.ok(alive(childPid), 'the editor server did not survive bootstrap SIGKILL');

        writeFakeProc(4002, ['/data/data/com.vscodroid/lib/arm64/libbash.so', '-l']);
        let updated = null;
        await until(() => {
            try {
                const candidate = JSON.parse(fs.readFileSync(snapshotPath, 'utf8'));
                if (candidate.timestamp > initial.timestamp && candidate.tree.some((e) => e.pid === 4002)) {
                    updated = candidate;
                    return true;
                }
                return false;
            } catch {
                return false;
            }
        }, 'vscodroid-processes.json to keep updating after bootstrap SIGKILL', 3_000);

        assert.strictEqual(
            updated.tree.find((e) => e.pid === 4001).type, 'server',
            'preloaded server-main.js was not classified as server in the surviving monitor snapshot',
        );
        assert.strictEqual(
            updated.tree.find((e) => e.pid === 4002).type, 'terminal',
            'the newly spawned process was not classified in the surviving monitor snapshot',
        );
    } finally {
        if (childPid) { try { process.kill(childPid, 'SIGKILL'); } catch { /* already gone */ } }
        bootstrap.kill('SIGKILL');
        fs.rmSync(dir, { recursive: true, force: true });
    }
}

/**
 * The proxy outlives the bootstrap, because it is not in the bootstrap.
 *
 * dns-proxy.js binds a port and mints a token per boot, and the editor server
 * gets that address once, in its environment, which nothing can change while it
 * runs. This process is SIGKILLed as a matter of routine -- the OOM killer and
 * Android's phantom-process limit both do it -- and the forked server survives
 * holding the port, which is the survivor ProcessManager adopts on the next
 * launch rather than losing the user's session. With the listener in the
 * bootstrap, that adopted server spent its whole session pointing at a closed
 * port: the Open VSX gallery, extension installs, the agent host and git, npm and
 * curl in every terminal all failed to reach the network, while the workbench
 * looked healthy because it is reached by address through NO_PROXY.
 *
 * So the bootstrap is killed the way Android kills it and the proxy is asked
 * whether it is still there. 407 rather than merely accepting a connection: it
 * proves the answer came from this proxy and not from something else that has
 * since taken the port.
 */
async function proxySurvivesTheBootstrap() {
    const serverMain = [
        "const fs = require('fs');",
        "const path = require('path');",
        '// The proxy binds on the event loop, so the environment it sets is',
        '// readable a tick after this module is loaded rather than during it.',
        'setTimeout(() => {',
        "    fs.writeFileSync(path.join(__dirname, 'report.json'), JSON.stringify({",
        "        proxy: process.env.HTTPS_PROXY || '',",
        '        execArgv: process.execArgv,',
        '    }));',
        '}, 300);',
        '// Outlives its parent, which is the whole point of the case.',
        'setInterval(() => {}, 1000);',
        '',
    ].join('\n');

    const dir = fixture(UPSTREAM, { serverMain, dnsProxy: true });
    const reportPath = path.join(dir, 'vscode-reh', 'out', 'report.json');
    const pidFile = path.join(dir, 'editor-server.pid');
    const bootstrap = spawn(process.execPath, [path.join(dir, 'server.js'), '--host=127.0.0.1'], {
        stdio: 'ignore',
    });
    let childPid = 0;
    try {
        // Parsed inside the wait rather than after it: the report is written
        // without a rename, so a read that lands mid-write is a parse error and
        // not a case worth failing on.
        let report = null;
        await until(() => {
            try {
                report = JSON.parse(fs.readFileSync(reportPath, 'utf8'));
                return true;
            } catch {
                return false;
            }
        }, 'the editor server to report its environment');
        assert.match(
            report.proxy,
            /^http:\/\/vscodroid:[0-9a-f]+@127\.0\.0\.1:\d+$/,
            `the editor server was given no usable proxy address: ${JSON.stringify(report.proxy)}`,
        );
        // The option that brought the proxy into this process is taken back out
        // of it. fork() passes execArgv on by default and the editor server hands
        // it to `new Worker` too, so anything left here is preloaded into the file
        // watcher, the agent host, the extension host and the pty host as well.
        assert.deepStrictEqual(
            report.execArgv.filter((arg) => arg.includes('dns-proxy') || arg === '--require'),
            [],
            'the editor server still carries the preload option, so every helper it forks ' +
                `loads the proxy module too: ${JSON.stringify(report.execArgv)}`,
        );

        const proxyPort = Number(new URL(report.proxy).port);
        assert.strictEqual(
            await proxyAnswers(proxyPort), 407,
            'the proxy did not answer while everything was still running, so nothing below is ' +
                'being measured',
        );

        childPid = JSON.parse(fs.readFileSync(pidFile, 'utf8')).pid;
        bootstrap.kill('SIGKILL');
        await until(() => !alive(bootstrap.pid), 'the bootstrap to go');
        assert.ok(alive(childPid), 'the editor server did not outlive its bootstrap, so the ' +
            'adoption case this is about was never reached');

        assert.strictEqual(
            await proxyAnswers(proxyPort), 407,
            'the address in the surviving editor server\'s HTTPS_PROXY stopped answering when ' +
                'the bootstrap was killed, so every request that honours it fails for the whole ' +
                'of the session the next launch adopts',
        );
    } finally {
        if (childPid) { try { process.kill(childPid, 'SIGKILL'); } catch { /* already gone */ } }
        bootstrap.kill('SIGKILL');
        fs.rmSync(dir, { recursive: true, force: true });
    }
}

/**
 * Stopping the bootstrap stops the editor server it forked.
 *
 * ProcessManager sends SIGTERM, waits GRACEFUL_STOP_TIMEOUT_MS and then
 * force-kills the bootstrap alone -- destroyForcibly signals one pid, and fork()
 * sets no PDEATHSIG -- so a child still unwinding after that second was left
 * running with no service, no notification and no lever, after a Stop that
 * reported success. The escalation has to happen inside that second or it never
 * happens, which is what the delay is checked against here.
 */
async function stoppingTakesTheEditorServerWithIt() {
    const serverMain = [
        "const fs = require('fs');",
        "const path = require('path');",
        '// Traps the signal and keeps running, which is the case that produced',
        '// the orphan: a loaded device, many extensions, a pty host mid-write.',
        "process.on('SIGTERM', () => {});",
        "fs.writeFileSync(path.join(__dirname, 'child-run-id'), process.env.VSCODROID_SERVER_RUN_ID || '');",
        'setInterval(() => {}, 1000);',
        '// Announced only once the handler is installed. The pid note is written',
        '// by the bootstrap at fork time, so waiting on that alone signals a',
        '// process that may not have run a line yet -- and a SIGTERM arriving',
        '// then is answered by the default handler, which ends it whatever this',
        '// file says.',
        "fs.writeFileSync(path.join(__dirname, 'trapping'), '1');",
        '',
    ].join('\n');

    const grace = /GRACEFUL_STOP_TIMEOUT_MS = ([0-9_]+)L/.exec(
        fs.readFileSync(PROCESS_MANAGER, 'utf8'),
    );
    assert.ok(grace, 'GRACEFUL_STOP_TIMEOUT_MS was not found in ProcessManager.kt, so the delay ' +
        'below is being compared against nothing. Find what it is called now and fix the pattern.');
    const escalation = /CHILD_KILL_AFTER_SIGTERM_MS = (\d+)/.exec(fs.readFileSync(SERVER_JS, 'utf8'));
    assert.ok(escalation, 'CHILD_KILL_AFTER_SIGTERM_MS was not found in server.js');
    assert.ok(
        Number(escalation[1]) < Number(grace[1].replace(/_/g, '')),
        `the bootstrap waits ${escalation[1]} ms before force-killing the editor server, and ` +
            `ProcessManager force-kills the bootstrap after ${grace[1]} ms. The escalation never ` +
            'runs, and a slow editor server is orphaned exactly as it was before.',
    );

    const dir = fixture(UPSTREAM, { serverMain });
    const pidFile = path.join(dir, 'editor-server.pid');
    const trapping = path.join(dir, 'vscode-reh', 'out', 'trapping');
    const bootstrap = spawn(process.execPath, [path.join(dir, 'server.js'), '--host=127.0.0.1'], {
        stdio: 'ignore',
        env: { ...process.env, VSCODROID_SERVER_RUN_ID: 'shutdown-fixture' },
    });
    let childPid = 0;
    try {
        await until(() => fs.existsSync(pidFile), 'the bootstrap to record the editor server pid');
        const recorded = JSON.parse(fs.readFileSync(pidFile, 'utf8'));
        childPid = recorded.pid;
        assert.strictEqual(recorded.runId, 'shutdown-fixture', 'the PID note must identify its bootstrap run');
        await until(() => fs.existsSync(trapping), 'the editor server to install its SIGTERM trap');
        assert.strictEqual(
            fs.readFileSync(path.join(dir, 'vscode-reh', 'out', 'child-run-id'), 'utf8'),
            'shutdown-fixture',
            'the editor child must inherit the same run identity as its PID note',
        );

        bootstrap.kill('SIGTERM');
        await until(
            () => !alive(childPid),
            'the editor server to be ended by the bootstrap that forked it',
            5_000,
        );
        await until(() => !alive(bootstrap.pid), 'the bootstrap to exit once its child had gone');
    } finally {
        if (childPid) { try { process.kill(childPid, 'SIGKILL'); } catch { /* already gone */ } }
        bootstrap.kill('SIGKILL');
        fs.rmSync(dir, { recursive: true, force: true });
    }
}

// A Stop can reach the bootstrap after it has forked the editor server and
// written the pid note, before the bootstrap finishes starting. The hook here
// holds the bootstrap right after the pid note rename until the signal has been
// sent, so the case does not depend on timing: a bootstrap that had not yet
// registered its SIGTERM handler died of the default action and left its child
// running.
async function aStopWhileTheBootstrapStartsEndsTheEditorServer() {
    const dir = fixture(UPSTREAM, { serverMain: 'setInterval(() => {}, 1000);\n' });
    const pidFile = path.join(dir, 'editor-server.pid');
    const stalled = path.join(dir, 'post-note-stall');
    const release = path.join(dir, 'post-note-release');
    const hook = path.join(dir, 'pid-note-hook.js');
    fs.writeFileSync(hook, [
        "const fs = require('fs');",
        'const realRenameSync = fs.renameSync;',
        'fs.renameSync = function (oldPath, newPath) {',
        '    const result = realRenameSync.call(this, oldPath, newPath);',
        `    if (String(newPath).endsWith('/editor-server.pid')) {`,
        `        fs.writeFileSync(${JSON.stringify(stalled)}, '1');`,
        '        const pause = new Int32Array(new SharedArrayBuffer(4));',
        `        while (!fs.existsSync(${JSON.stringify(release)})) Atomics.wait(pause, 0, 0, 10);`,
        '    }',
        '    return result;',
        '};',
        '',
    ].join('\n'));
    const bootstrap = spawn(
        process.execPath,
        [`--require=${hook}`, path.join(dir, 'server.js'), '--host=127.0.0.1'],
        {
            stdio: 'ignore',
            env: { ...process.env, VSCODROID_SERVER_RUN_ID: 'starting-run' },
        },
    );
    let childPid = 0;
    try {
        await until(() => fs.existsSync(stalled), 'the bootstrap to write the editor pid note');
        childPid = JSON.parse(fs.readFileSync(pidFile, 'utf8')).pid;
        bootstrap.kill('SIGTERM');
        await sleep(200);
        fs.writeFileSync(release, '1');
        await until(() => !alive(childPid), 'the editor server to be ended by a bootstrap stopped while starting', 5_000);
        await until(() => !alive(bootstrap.pid), 'the bootstrap to exit once its child had gone');
        assert.ok(!fs.existsSync(pidFile), 'the note of an editor server that was stopped was left behind');
    } finally {
        if (childPid) { try { process.kill(childPid, 'SIGKILL'); } catch { /* already gone */ } }
        bootstrap.kill('SIGKILL');
        fs.rmSync(dir, { recursive: true, force: true });
    }
}

// The same Stop one step earlier: fork() has returned and the bootstrap has not
// reached its next line. The preload here holds fork's caller in that span until
// the signal has been sent, so the case does not depend on timing: a bootstrap
// that registered its SIGTERM handler after the fork died of the default action
// there, before writing the note, and left the child it had just forked running.
async function aStopRightAfterTheForkEndsTheEditorServer() {
    const dir = fixture(UPSTREAM, { serverMain: 'setInterval(() => {}, 1000);\n' });
    const pidFile = path.join(dir, 'editor-server.pid');
    const forked = path.join(dir, 'forked');
    const release = path.join(dir, 'fork-release');
    const hook = path.join(dir, 'fork-hook.js');
    fs.writeFileSync(hook, [
        "const fs = require('fs');",
        "const childProcess = require('child_process');",
        'const fork = childProcess.fork;',
        'childProcess.fork = function (...rest) {',
        '    const child = fork.apply(this, rest);',
        '    fs.writeFileSync(' + JSON.stringify(forked) + ', String(child.pid));',
        '    const pause = new Int32Array(new SharedArrayBuffer(4));',
        '    while (!fs.existsSync(' + JSON.stringify(release) + ')) Atomics.wait(pause, 0, 0, 10);',
        '    return child;',
        '};',
        '',
    ].join('\n'));
    const bootstrap = spawn(process.execPath, ['--require', hook, path.join(dir, 'server.js'), '--host=127.0.0.1'], {
        stdio: 'ignore',
        env: { ...process.env, VSCODROID_SERVER_RUN_ID: 'forking-run' },
    });
    let childPid = 0;
    try {
        await until(() => fs.existsSync(forked), 'the bootstrap to fork the editor server');
        childPid = Number(fs.readFileSync(forked, 'utf8'));
        bootstrap.kill('SIGTERM');
        await sleep(200);
        fs.writeFileSync(release, '1');
        await until(() => !alive(childPid), 'the editor server forked just before a stop to be ended', 5_000);
        await until(() => !alive(bootstrap.pid), 'the bootstrap to exit once its child had gone');
        assert.ok(!fs.existsSync(pidFile), 'the note of an editor server that was stopped was left behind');
    } finally {
        if (childPid) { try { process.kill(childPid, 'SIGKILL'); } catch { /* already gone */ } }
        bootstrap.kill('SIGKILL');
        fs.rmSync(dir, { recursive: true, force: true });
    }
}

async function exitingBootstrapPreservesReplacementNote() {
    const dir = fixture(UPSTREAM, { serverMain: 'setInterval(() => {}, 1000);\n' });
    const pidFile = path.join(dir, 'editor-server.pid');
    const bootstrap = spawn(process.execPath, [path.join(dir, 'server.js'), '--host=127.0.0.1'], {
        stdio: 'ignore',
        env: { ...process.env, VSCODROID_SERVER_RUN_ID: 'previous-run' },
    });
    let childPid = 0;
    try {
        await until(() => fs.existsSync(pidFile), 'the previous PID note');
        childPid = JSON.parse(fs.readFileSync(pidFile, 'utf8')).pid;
        const replacement = JSON.stringify({ pid: 1, port: 13400, runId: 'replacement' });
        fs.writeFileSync(pidFile, replacement);
        bootstrap.kill('SIGTERM');
        await until(() => !alive(bootstrap.pid), 'the previous bootstrap to exit');
        assert.ok(fs.existsSync(pidFile), 'the previous bootstrap removed the replacement note');
        assert.strictEqual(fs.readFileSync(pidFile, 'utf8'), replacement);
    } finally {
        if (childPid) { try { process.kill(childPid, 'SIGKILL'); } catch { /* already gone */ } }
        bootstrap.kill('SIGKILL');
        fs.rmSync(dir, { recursive: true, force: true });
    }
}

// The workbench page is given the trusted-domain list, exactly once, and a page
// that does not carry the element it extends is reported rather than thrown.
//
// The page is where this has to land. product.json beside it is read by the
// bootstrap's own process and never by the browser: the product the workbench
// consults is inlined into its bundle at build time, so the list that decides
// whether a link opens without a confirmation reaches the editor only through the
// construction options in this page.
{
    const pageDir = ['vscode-reh', 'out', 'vs', 'code', 'browser', 'workbench'];
    const anchor =
        '<meta id="vscode-workbench-web-configuration" data-settings="{{WORKBENCH_WEB_CONFIGURATION}}">';
    const page = (head) => [
        '<!DOCTYPE html>', '<html>', '\t<head>', `\t\t${head}`, '\t</head>', '</html>', '',
    ].join('\n');

    const dir = fixture(UPSTREAM);
    const pagePath = path.join(dir, ...pageDir, 'workbench.html');
    fs.mkdirSync(path.dirname(pagePath), { recursive: true });
    fs.writeFileSync(pagePath, page(anchor));

    const run = boot(dir, UNTITLED_WORKSPACES_ENV);
    assert.strictEqual(run.status, 0, `a tree carrying a workbench page should boot cleanly:\n${run.output}`);

    const once = fs.readFileSync(pagePath, 'utf8');
    assert.ok(once.includes('additionalTrustedDomains'), 'the page was not given a trusted-domain list');
    assert.ok(once.includes('https://github.com'), 'github.com did not reach the page');
    // A BARE <script>. The server hashes exactly that shape out of the page it has
    // just built and puts the hashes in the CSP it serves with it, so a tag that
    // carries any attribute is a script the page's own policy then refuses to run.
    assert.ok(/\n\t\t<script>\n/.test(once), 'the injected script is not the bare form the CSP hashing matches');
    // And it has to parse. The script is assembled from string fragments in
    // server.js, where nothing else would notice a missing bracket until a device
    // silently stopped applying the list.
    const bodies = [...once.matchAll(/<script>\n([\s\S]*?)\n\t\t<\/script>/g)].map((m) => m[1]);
    assert.strictEqual(bodies.length, 7, `expected the seven injected scripts, got ${bodies.length}`);
    bodies.forEach((b) => new Function(b)); // eslint-disable-line no-new-func -- a parse check

    // The page is also given the extension recommendations, and they have to land
    // UNDER productConfiguration: the workbench deep merges that object into the
    // product inlined in its bundle, and a recommendation written anywhere else in
    // the settings is read by nothing.
    assert.ok(once.includes(BLACK_FORMATTER), `${BLACK_FORMATTER} did not reach the page`);

    // Run the scripts the way the page would, rather than trusting the text. A
    // recommendation that parses but writes to the wrong key would pass a string
    // check and reach a device suggesting nothing. The starting theme reads the
    // page's storage and has a case of its own below.
    {
        let settings = {
            additionalTrustedDomains: ['https://example.invalid'],
            productConfiguration: {
                extensionsGallery: {
                    serviceUrl: 'https://open-vsx.org/vscode/gallery',
                    itemUrl: 'https://open-vsx.org/vscode/item',
                    controlUrl: '',
                    nlsBaseUrl: '',
                    resourceUrlTemplate: 'http://127.0.0.1:13337/stable-abc/web-extension-resource/' +
                        'open-vsx.org/vscode/unpkg/{publisher}/{name}/{version}/{path}',
                },
            },
        };
        const el = {
            getAttribute: () => JSON.stringify(settings),
            setAttribute: (_name, value) => { settings = JSON.parse(value); },
        };
        const document = { getElementById: (id) => (id === 'vscode-workbench-web-configuration' ? el : null) };
        bodies
            .filter((b) => !b.includes(INITIAL_THEME_MARKER))
            .forEach((b) => new Function('document', b)(document)); // eslint-disable-line no-new-func

        assert.ok(
            settings.additionalTrustedDomains.includes('https://example.invalid'),
            'the trusted-domain script dropped a domain the page already carried',
        );
        assert.ok(
            settings.additionalTrustedDomains.includes('https://github.com'),
            'the trusted-domain script did not add github.com',
        );
        assert.ok(
            settings.additionalTrustedDomains.includes('https://login.microsoftonline.com'),
            'the trusted-domain script did not add login.microsoftonline.com',
        );
        assert.deepStrictEqual(settings.productConfiguration.extensionsGallery, {
            serviceUrl: 'https://open-vsx.org/vscode/gallery',
            itemUrl: 'https://open-vsx.org/vscode/item',
            controlUrl: '',
            nlsBaseUrl: '',
            resourceUrlTemplate: 'https://open-vsx.org/vscode/unpkg/{publisher}/{name}/{version}/{path}',
        }, 'web extensions need the Open VSX resource URL without the local server prefix');
        const recommended = settings.productConfiguration?.extensionRecommendations;
        assert.ok(recommended, 'no extensionRecommendations under productConfiguration');
        const entry = recommended[BLACK_FORMATTER];
        assert.ok(entry, `${BLACK_FORMATTER} is not among the recommendations`);
        // The shape the workbench actually reads: it keeps `onFileOpen` and then
        // tests `languages`, so an entry without both is carried and never fires.
        assert.ok(Array.isArray(entry.onFileOpen) && entry.onFileOpen.length, 'the entry carries no onFileOpen');
        assert.ok(
            entry.onFileOpen.every((c) => Array.isArray(c.languages) && c.languages.length),
            'an onFileOpen condition names no language, so the workbench never matches it',
        );
        assert.ok(
            entry.onFileOpen.some((c) => c.languages.includes('python')),
            'nothing recommends the formatter for Python',
        );

        // The layout decides which side bars to open once, before the welcome
        // extension's contributed defaults exist, so the one that keeps the Chat bar
        // shut has to be in the construction options themselves. Under
        // `configurationDefaults`, which the browser's default configuration
        // registers when it is built; anywhere else in the settings is read by
        // nothing.
        assert.strictEqual(
            settings.configurationDefaults?.[SECONDARY_SIDE_BAR], 'hidden',
            `${SECONDARY_SIDE_BAR} did not reach the page's configurationDefaults`,
        );
        assert.strictEqual(
            settings.configurationDefaults?.['chat.disableAIFeatures'], true,
            'without extensions/copilot, chat.disableAIFeatures must default to true',
        );

        // The same script on a page that already carries defaults of its own: the
        // entries stay, and a value already given for the key is the page's choice.
        const body = bodies.find((b) => b.includes(CONFIGURATION_DEFAULTS_MARKER));
        assert.ok(body, 'no injected script carries the configuration defaults marker');
        const carried = { configurationDefaults: { 'editor.fontSize': 20, [SECONDARY_SIDE_BAR]: 'visible' } };
        const carriedEl = {
            getAttribute: () => JSON.stringify(carried),
            setAttribute: (_name, value) => Object.assign(carried, JSON.parse(value)),
        };
        new Function('document', body)({ // eslint-disable-line no-new-func
            getElementById: (id) => (id === 'vscode-workbench-web-configuration' ? carriedEl : null),
        });
        assert.strictEqual(carried.configurationDefaults['editor.fontSize'], 20,
            'the script dropped a default the page already carried');
        assert.strictEqual(carried.configurationDefaults[SECONDARY_SIDE_BAR], 'visible',
            'the script overwrote a value the page already gave for the key');

        // The extension contributes the same default for the same key, and that is the
        // value a device ends up on once the extension host is up. A second copy that
        // drifts would start the page one way and settle it another, which is the flash
        // this removes turned into a different one.
        const extensions = path.join(__dirname, '..', 'android/app/src/main/assets/extensions');
        const welcome = fs.readdirSync(extensions).filter((n) => n.startsWith('vscodroid.vscodroid-welcome-'));
        assert.strictEqual(welcome.length, 1, `expected one bundled welcome extension, got ${welcome.length}`);
        const contributed = JSON.parse(fs.readFileSync(path.join(extensions, welcome[0], 'package.json'), 'utf8'))
            .contributes.configurationDefaults[SECONDARY_SIDE_BAR];
        assert.strictEqual(settings.configurationDefaults[SECONDARY_SIDE_BAR], contributed,
            `the page starts on a different ${SECONDARY_SIDE_BAR} than the welcome extension contributes`);

        // Where the workbench writes an untitled workspace: the directory the app
        // reads, under the setting patch 0057 reads. Anywhere else, or under another
        // name, the workbench keeps the file in IndexedDB and the app refuses it.
        assert.strictEqual(
            settings[UNTITLED_WORKSPACES_SETTING], UNTITLED_WORKSPACES_ENV.VSCODROID_UNTITLED_WORKSPACES,
            `the page was not given the untitled workspaces directory under ${UNTITLED_WORKSPACES_SETTING}`,
        );
    }

    const twice = boot(dir, UNTITLED_WORKSPACES_ENV);
    assert.strictEqual(twice.status, 0, `a second start should boot cleanly:\n${twice.output}`);
    assert.strictEqual(
        fs.readFileSync(pagePath, 'utf8'),
        once,
        'a second start stacked another copy of the script into the page',
    );

    const strays = fs.readdirSync(path.dirname(pagePath)).filter((n) => n !== 'workbench.html');
    assert.deepStrictEqual(strays, [], `the rewrite left files behind: ${strays.join(', ')}`);

    // Dynamic Copilot availability toggle: when the optional toolchain_copilot
    // pack is linked under extensions/copilot, the next server start replaces the
    // existing vscodroid-copilot-availability block in place so AI chat features
    // re-enable without re-extracting assets, and switches back when removed.
    const evalDefaults = (htmlText, marker, initialDefaults) => {
        const scripts = [...htmlText.matchAll(/<script(?: nonce="\{\{WORKBENCH_SCRIPT_NONCE\}\}")?>\n([\s\S]*?)\n\t\t<\/script>/g)]
            .map((m) => m[1]);
        assert.strictEqual(scripts.length, 7, `expected 7 scripts after toggle, got ${scripts.length}`);
        let cfg = { configurationDefaults: { ...initialDefaults } };
        const el = {
            getAttribute: () => JSON.stringify(cfg),
            setAttribute: (_name, value) => { cfg = JSON.parse(value); },
        };
        const script = scripts.find((b) => b.includes(marker));
        assert.ok(script, `missing ${marker} script`);
        new Function('document', script)({ // eslint-disable-line no-new-func
            getElementById: (id) => (id === 'vscode-workbench-web-configuration' ? el : null),
        });
        return cfg.configurationDefaults;
    };
    const evalCopilotDefault = (htmlText, initialDefaults = {}) =>
        evalDefaults(htmlText, 'vscodroid-copilot-availability', initialDefaults)['chat.disableAIFeatures'];

    const copilotPkg = path.join(dir, 'vscode-reh', 'extensions', 'copilot', 'package.json');
    fs.mkdirSync(path.dirname(copilotPkg), { recursive: true });
    fs.writeFileSync(copilotPkg, '{"name":"copilot-chat","version":"0.69.0"}');
    const withPack = boot(dir, UNTITLED_WORKSPACES_ENV);
    assert.strictEqual(withPack.status, 0, `boot with Copilot pack failed:\n${withPack.output}`);
    const pageWithPack = fs.readFileSync(pagePath, 'utf8');
    assert.strictEqual(evalCopilotDefault(pageWithPack), false,
        'installing extensions/copilot must set chat.disableAIFeatures default to false');
    assert.strictEqual(evalCopilotDefault(pageWithPack, { 'chat.disableAIFeatures': true }), true,
        'an explicit page default must not be overwritten');

    fs.rmSync(path.join(dir, 'vscode-reh', 'extensions', 'copilot'), { recursive: true, force: true });
    const withoutPack = boot(dir, UNTITLED_WORKSPACES_ENV);
    assert.strictEqual(withoutPack.status, 0, `boot after removing Copilot pack failed:\n${withoutPack.output}`);
    const pageWithoutPack = fs.readFileSync(pagePath, 'utf8');
    assert.strictEqual(evalCopilotDefault(pageWithoutPack), true,
        'removing extensions/copilot must restore chat.disableAIFeatures default to true');

    // The TypeScript server's memory limit, where the app has one for the RAM. A default, so
    // that a limit the person sets wins; without one the extension reads the default of
    // its old name, and the Settings editor shows that of the new one.
    const tsServerLimits = ['js/ts.tsserver.maxMemory', 'typescript.tsserver.maxTsServerMemory'];
    const limitsOf = (htmlText, given = {}) => {
        const defaults = evalDefaults(htmlText, CONFIGURATION_DEFAULTS_MARKER, given);
        assert.strictEqual(defaults[SECONDARY_SIDE_BAR], 'hidden', 'the side bar default was lost');
        return tsServerLimits.map((key) => defaults[key]);
    };
    assert.deepStrictEqual(limitsOf(pageWithoutPack), [undefined, undefined],
        'the page of a device with enough RAM must leave the limit to upstream');
    fs.writeFileSync(pagePath, page(anchor));
    const small = boot(dir, { ...UNTITLED_WORKSPACES_ENV, VSCODROID_TSSERVER_MEMORY_MB: '384' });
    assert.strictEqual(small.status, 0, `boot with a TypeScript memory limit failed:\n${small.output}`);
    const smallPage = fs.readFileSync(pagePath, 'utf8');
    assert.deepStrictEqual(limitsOf(smallPage), [384, 384], 'the page was not given the TypeScript memory limit');
    assert.deepStrictEqual(limitsOf(smallPage, { 'js/ts.tsserver.maxMemory': 900 }), [900, 384],
        'a default the page already carries must stay');
    fs.rmSync(dir, { recursive: true, force: true });
}

// Every page load starts on the theme it is about to show: a folder whose own
// settings name a theme on that theme, as its own record or the server's own
// themes have it, any other window on the one the window that most recently
// followed the user's theme showed, or else on the splash the workbench saved,
// or, where only windows with a theme of their own are recorded, on the dark
// default.
// The page reads the folder's settings file, or the workspace file, for that,
// and hands the text to the workbench, whose configuration starts from it
// (patch 0027). Without it the page shows the WebView's own background until
// the workbench has loaded, the colour the page before it painted, which is
// wrong for a page that is to show another theme, and a load that cannot use
// the stored theme (the first start, the first load after an update renamed
// the configured default, a folder whose own settings name another theme, any
// folder entered from one) shows the light theme before a dark one, or the dark
// one before a light one.
//
// NEGATIVE CONTROL: without the script in server.js the first assertion fails;
// with `initialColorTheme` handed over after the device switched to light mode,
// that case fails; without the observer of the head, the case of a theme changed
// while the page is open fails; with each folder that follows the user's theme
// started on its own record, the case of a theme picked in one folder and
// another opened fails; without the read of the settings file, or with it
// asynchronous, the cases of a folder with a theme of its own opened for the
// first time fail; without the text handed to the workbench, the case of a
// folder never opened fails; without the server's own themes, the case of a
// folder opened before the update fails; with comments or trailing commas left
// in the text, the case of a settings file that has them fails; recording a
// window whose settings could not be read fails that case; handing over nothing
// without any record or splash fails the case of a load before any splash;
// without the bound, or without moving a folder shown again to the end, the
// case of twenty folders fails; writing on every change of the head fails the
// title case; without the catch around the write, the case of full storage
// fails; and reading the theme files on every start, the case of a second start
// fails.
{
    const anchor =
        '<meta id="vscode-workbench-web-configuration" data-settings="{{WORKBENCH_WEB_CONFIGURATION}}">';
    const dir = fixture(UPSTREAM);
    const pagePath = path.join(dir, 'vscode-reh', 'out', 'vs', 'code', 'browser', 'workbench', 'workbench.html');
    fs.mkdirSync(path.dirname(pagePath), { recursive: true });
    fs.writeFileSync(pagePath, `<!DOCTYPE html>\n<html>\n\t<head>\n\t\t${anchor}\n\t</head>\n</html>\n`);

    // The server tree's own themes, the way theme-defaults contributes them:
    // each by an id, with a file that sets some colours and includes another
    // for the rest, and a theme of another extension beside them. Dark+ and
    // Visual Studio Dark set only the editor background, to the same colour.
    const contribute = (extension, themes) => {
        const root = path.join(dir, 'vscode-reh', 'extensions', extension);
        fs.mkdirSync(path.join(root, 'themes'), { recursive: true });
        fs.writeFileSync(path.join(root, 'package.json'), JSON.stringify({
            name: extension,
            contributes: {
                themes: themes.map(([id, uiTheme, file]) => ({ id, label: '%themeLabel%', uiTheme, path: `./themes/${file}` })),
            },
        }));
        for (const [, , file, theme] of themes) fs.writeFileSync(path.join(root, 'themes', file), JSON.stringify(theme));
    };
    contribute('theme-defaults', [
        ['Visual Studio Dark', 'vs-dark', 'dark_vs.json', { colors: { 'editor.background': '#1E1E1E' } }],
        ['Dark+', 'vs-dark', 'dark_plus.json', { include: './dark_vs.json' }],
        ['Dark Modern', 'vs-dark', 'dark_modern.json', {
            include: './dark_plus.json',
            colors: {
                foreground: '#CCCCCC', 'editor.background': '#1F1F1F', 'titleBar.activeBackground': '#181818',
                'activityBar.background': '#181818', 'sideBar.background': '#181818', 'panel.background': '#181818',
                'statusBar.background': '#181818', 'statusBar.noFolderBackground': '#1F1F1F',
            },
        }],
        ['Light Modern', 'vs', 'light_modern.json', {
            colors: {
                foreground: '#3B3B3B', 'editor.background': '#FFFFFF', 'titleBar.activeBackground': '#F8F8F8',
                'activityBar.background': '#F8F8F8', 'sideBar.background': '#F8F8F8', 'panel.background': '#F8F8F8',
                'statusBar.background': '#F8F8F8', 'statusBar.noFolderBackground': '#F8F8F8',
            },
        }],
    ]);
    // A theme whose file does not parse is left out rather than costing the rest.
    contribute('theme-broken', [['Broken', 'vs-dark', 'broken.json', null]]);
    fs.writeFileSync(path.join(dir, 'vscode-reh', 'extensions', 'theme-broken', 'themes', 'broken.json'), '{ "colors": ');

    const run = boot(dir);
    assert.strictEqual(run.status, 0, `a tree carrying a workbench page should boot cleanly:\n${run.output}`);
    const body = [...fs.readFileSync(pagePath, 'utf8').matchAll(/<script>\n([\s\S]*?)\n\t\t<\/script>/g)]
        .map((m) => m[1])
        .find((b) => b.includes(INITIAL_THEME_MARKER));
    assert.ok(body, 'the page was not given a script that starts it on the last theme');

    // What Dark Modern's splash holds, measured on a device, with one colour made
    // translucent: the workbench reads every colour with Color.fromHex, which
    // turns rgba() into red.
    const darkModern = {
        baseTheme: 'vs-dark',
        colorInfo: {
            foreground: '#cccccc', background: '#1f1f1f', editorBackground: '#1f1f1f',
            titleBarBackground: '#181818', activityBarBackground: '#181818', sideBarBackground: '#181818',
            panelBackground: 'rgba(24, 24, 24, 0.5)', statusBarBackground: '#181818',
            statusBarNoFolderBackground: '#1f1f1f', editorGroupBorder: 'rgba(255, 255, 255, 0.09)',
        },
    };

    // A theme as the workbench shows it: its id, which the workbench writes as
    // classes of its element, the base theme first, and its colours in the CSS
    // variables of its stylesheet. A theme the workbench makes up, when it cannot
    // use the one it stored, has the base theme alone for an id.
    const vars = (colors) =>
        Object.fromEntries(Object.entries(colors).map(([id, c]) => [`--vscode-${id.replace(/\./g, '-')}`, c]));
    const shown = (id, colors) => ({ id, base: id.split(' ')[0], vars: vars(colors) });
    const lightModernColors = {
        foreground: '#3b3b3b', 'editor.background': '#ffffff', 'titleBar.activeBackground': '#f8f8f8',
        'activityBar.background': '#f8f8f8', 'sideBar.background': '#f8f8f8', 'panel.background': '#f8f8f8',
        'statusBar.background': '#f8f8f8', 'statusBar.noFolderBackground': '#f8f8f8',
    };
    const lightModern = shown('vs vscode-theme-defaults-themes-light_modern-json', lightModernColors);
    const darkModernShown = shown('vs-dark vscode-theme-defaults-themes-dark_modern-json',
        { 'editor.background': '#1f1f1f', 'statusBar.background': '#181818' });

    /**
     * Runs the script the way the page does, before the workbench reads its
     * settings, on a page whose address carries `search`. Pass the same `items`
     * to successive loads and they share the page's storage, the way loads of
     * one origin do. `files` is what the server answers for a path through
     * /vscode-remote-resource, 404 for any other, and `answer` replaces that
     * with a status of its own, or with a request that fails when it is
     * 'error'. Answers what the workbench is then handed, what the page paints
     * before anything else, what it asked the server for, and what is left in
     * storage for the next load.
     */
    const load = ({
        splash, last, dark, settings = {}, refuse = false, full = false, items = {}, search = '', sink = true,
        files = {}, answer,
    }) => {
        if (splash) items['monaco-parts-splash'] = JSON.stringify(splash);
        if (last) items['vscodroid-device-scheme'] = last;
        let writes = 0;
        const localStorage = {
            getItem: (k) => { if (refuse) throw new Error('SecurityError'); return k in items ? items[k] : null; },
            setItem: (k, v) => {
                if (full && k === 'vscodroid-folder-themes') throw new Error('QuotaExceededError');
                writes += k === 'vscodroid-folder-themes' ? 1 : 0;
                items[k] = String(v);
            },
        };
        let data = JSON.stringify(settings);
        const el = { getAttribute: () => data, setAttribute: (_name, value) => { data = value; } };
        const root = { style: {} };
        // The workbench the page builds later, showing a theme the way `shown`
        // does. Its classes come in the order workbench.js 1.139.1 writes them:
        // the first theme's before the workbench adds its own, and each theme
        // after that in place of the one before, at the end.
        const workbench = { classList: Object.assign([], { contains(c) { return this.includes(c); } }), vars: {} };
        const head = { tagName: 'HEAD' };
        const styleEl = { tagName: 'STYLE' };
        const titleEl = { tagName: 'TITLE' };
        const document = {
            getElementById: (id) => (id === 'vscode-workbench-web-configuration' ? el : null),
            querySelector: (selector) => (selector === '.monaco-workbench' && workbench.built ? workbench : null),
            documentElement: root,
            head,
        };
        const matchMedia = (query) => ({
            matches: query === '(prefers-color-scheme: dark)' && (typeof dark === 'function' ? dark() : dark),
        });
        const observers = [];
        class MutationObserver {
            constructor(callback) { this.callback = callback; }
            observe(target, options) { observers.push({ target, options, callback: this.callback }); }
        }
        let styleReads = 0;
        const getComputedStyle = (node) => {
            styleReads++;
            return { getPropertyValue: (name) => node.vars[name] || '' };
        };
        // The server, answering a path the way server-main.js does: the file, or
        // 404 where there is none.
        const requests = [];
        class XMLHttpRequest {
            open(method, url, async) { Object.assign(this, { method, url, async }); }
            send() {
                requests.push({ method: this.method, url: this.url, async: this.async });
                if (answer === 'error') throw new Error('NetworkError');
                const file = new URL(this.url, 'http://127.0.0.1:13337').searchParams.get('path');
                const found = new URL(this.url, 'http://127.0.0.1:13337').pathname === '/vscode-remote-resource' && file in files;
                this.status = answer || (found ? 200 : 404);
                this.responseText = this.status === 200 ? files[file] : 'Not found';
            }
        }
        // The object the app adds for the page's colour, which a WebView without
        // message listeners does not have.
        const posted = [];
        const window = sink ? { [PAGE_COLOR_OBJECT]: { postMessage: (color) => posted.push(color) } } : {};
        // What else a page has that a script could reach for, here so that one
        // that does fails on what it does rather than on a name the case left out.
        const performance = { getEntriesByName: () => [] };
        const addEventListener = () => {};
        // eslint-disable-next-line no-new-func
        new Function('document', 'localStorage', 'matchMedia', 'MutationObserver', 'getComputedStyle', 'location',
            'window', 'XMLHttpRequest', 'performance', 'addEventListener', body)(
            document, localStorage, matchMedia, MutationObserver, getComputedStyle, { search }, window, XMLHttpRequest,
            performance, addEventListener);
        const notify = (mutations) => {
            const isCharData = mutations.some((m) => m && m.type === 'characterData');
            observers
                .filter((o) => o.target === head && o.options.subtree && (isCharData ? o.options.characterData : o.options.childList))
                .forEach((o) => o.callback(mutations));
            return root.style.backgroundColor;
        };
        const retitle = () => notify([{ target: titleEl, addedNodes: [{ nodeType: 3 }], removedNodes: [{ nodeType: 3 }] }]);
        return {
            settings: JSON.parse(data),
            painted: root.style.backgroundColor,
            /** Every colour posted to the app, which gives it to the window behind the view. */
            posted,
            /** Every request the page made of the server. */
            requests,
            recorded: items['vscodroid-device-scheme'],
            writes: () => writes,
            styleReads: () => styleReads,
            /**
             * The head changes the way a theme change rewrites its style element,
             * with the workbench then showing `theme`, or not built yet when that
             * is undefined. Answers the root's colour after.
             */
            changeHead: (theme, mutations = [{ target: head, addedNodes: [styleEl], removedNodes: [] }]) => {
                if (theme) {
                    const list = workbench.classList;
                    const before = workbench.id ? workbench.id.split(' ') : [];
                    const others = list.filter((c) => !before.includes(c));
                    list.length = 0;
                    list.push(...others, ...theme.id.split(' '));
                    if (!list.includes('monaco-workbench')) list.push('file-icons-enabled', 'monaco-workbench', 'linux', 'web');
                }
                Object.assign(workbench, theme ? { built: true, ...theme } : { built: false });
                return notify(mutations);
            },
            notify,
            /** The window title changes, which changes the head and leaves the theme alone. */
            retitle,
        };
    };

    // The first load after this update, on a phone in light mode, running the
    // default dark theme: the stored theme is unusable once, and the workbench
    // has to start dark rather than on the web default.
    {
        const page = load({ splash: darkModern, last: undefined, dark: false });
        assert.deepStrictEqual(page.settings.initialColorTheme, {
            themeType: 'dark',
            colors: {
                foreground: '#cccccc', 'editor.background': '#1f1f1f', 'titleBar.activeBackground': '#181818',
                'activityBar.background': '#181818', 'sideBar.background': '#181818',
                'statusBar.background': '#181818', 'statusBar.noFolderBackground': '#1f1f1f',
            },
        }, 'a load that cannot use the stored theme does not start on the dark one the splash recorded, ' +
            'or it was handed a colour that is not hex');
        assert.strictEqual(page.painted, '#1f1f1f', 'the page is not coloured before the workbench paints');
        assert.deepStrictEqual(page.posted, ['#1f1f1f'],
            'the colour the page starts on is not posted to the app, so the window behind it keeps the colour ' +
            'of the page before');
        assert.strictEqual(page.recorded, 'light', "the device's mode is not recorded for the next load");
        assert.deepStrictEqual(page.requests, [], 'the empty window asked the server for a settings file it does not have');
        assert.strictEqual(page.settings.initialWorkspaceSettings, undefined,
            'the empty window handed the workbench settings of a workspace it does not open');
    }

    // A WebView without message listeners gives the page no object to post to,
    // and the page starts the same.
    {
        const page = load({ splash: darkModern, last: undefined, dark: false, sink: false });
        assert.strictEqual(page.settings.initialColorTheme.themeType, 'dark',
            'a page with nothing to post its colour to is not given its starting theme');
        assert.strictEqual(page.painted, '#1f1f1f', 'a page with nothing to post its colour to is not coloured');
        assert.strictEqual(page.changeHead(lightModern), '#ffffff',
            'a page with nothing to post its colour to stops following the theme');
    }

    // A light theme starts light, and the blank page is the light background.
    {
        const page = load({
            splash: { baseTheme: 'vs', colorInfo: { background: '#ffffff', statusBarBackground: '#f8f8f8' } },
            last: undefined, dark: true,
        });
        assert.deepStrictEqual(page.settings.initialColorTheme,
            { themeType: 'light', colors: { 'statusBar.background': '#f8f8f8' } },
            'a light theme does not start light');
        assert.strictEqual(page.painted, '#ffffff', 'a light theme does not get a light blank page');
    }

    // Both high-contrast types, and a splash without its background colour.
    for (const [baseTheme, themeType, painted] of [['hc-black', 'hcDark', '#1e1e1e'], ['hc-light', 'hcLight', '#ffffff']]) {
        const page = load({ splash: { baseTheme }, last: undefined, dark: false });
        assert.strictEqual(page.settings.initialColorTheme.themeType, themeType, `${baseTheme} does not start as ${themeType}`);
        assert.strictEqual(page.painted, painted, `${baseTheme} without a background colour is not given ${painted}`);
    }

    // A first start has no splash, and this app's default theme is dark. The
    // colours object is there even empty: without one the workbench colours the
    // theme it starts on from "Light 2026", the setting's value at that moment.
    {
        const page = load({ splash: undefined, last: undefined, dark: false });
        assert.deepStrictEqual(page.settings.initialColorTheme, { themeType: 'dark', colors: {} },
            'a first start does not start dark, or starts without a colours object');
        assert.strictEqual(page.painted, '#1e1e1e', 'a first start is not given the dark blank page');
    }

    // A second load before any window has saved a splash or shown a theme, which
    // happens only in the first second or so of a fresh install: nothing names a
    // theme yet, so a folder whose settings name none is still started on the
    // dark default.
    {
        const page = load({ splash: undefined, last: 'dark', dark: true, search: '?folder=/projects/second' });
        assert.deepStrictEqual(page.settings.initialColorTheme, { themeType: 'dark', colors: {} },
            'a load before any window saved a splash does not start on the dark default');
    }

    // A folder's settings file is asked for before anything is painted, of the
    // server that serves the page, synchronously, so the page cannot paint or
    // the workbench read its configuration first; and its text reaches the
    // workbench as it was read. A folder without one hands over null, which
    // tells the workbench the folder has no settings of its own, where the copy
    // its last load cached may still hold some.
    {
        const file = '/projects/a b/.vscode/settings.json';
        const text = '{\n\t"editor.fontSize": 18,\n\t"workbench.colorTheme": "Light Modern"\n}\n';
        const page = load({ splash: darkModern, last: 'dark', dark: true, search: '?folder=%2Fprojects%2Fa%20b%2F', files: { [file]: text } });
        assert.deepStrictEqual(page.requests, [{
            method: 'GET', url: `/vscode-remote-resource?path=${encodeURIComponent(file)}`, async: false,
        }], 'the folder\'s settings file is not read synchronously from the server before the page goes on');
        assert.strictEqual(page.settings.initialWorkspaceSettings, text,
            'the workbench is not handed the folder\'s settings file as the page read it');
        const none = load({ splash: darkModern, last: 'dark', dark: true, search: '?folder=/projects/none' });
        assert.strictEqual(none.settings.initialWorkspaceSettings, null,
            'a folder without a settings file does not tell the workbench it has none');
    }

    // The cases below run successive loads against a model of the workbench the
    // page starts, built from its theme service constructor (workbench.js
    // 1.139.1). It keeps the one theme it stored, the last window's, only when this
    // window is configured for that same theme; else it starts on an unloaded
    // theme of the type and colours it was handed; else of the device's type when
    // window.autoDetectColorScheme is on, and light otherwise; with registry
    // defaults for every colour it was not given. A folder's own settings are
    // known then from the settings file the page handed it (patch 0027), and
    // where the page handed it none, from the copy the folder's last load cached:
    // on a folder's first load, then, it is configured for the user's theme.
    // Once the extensions register, the theme the window is configured for
    // replaces the one it started on and is stored, and so is a splash of it.
    // Each of those steps rewrites a style element in the head. The colours a
    // folder's settings customize go over whatever theme it shows, from the
    // start where its settings are known then and from the extensions
    // registering otherwise; the theme stored is the theme alone.
    const base = { dark: 'vs-dark', light: 'vs' };
    const registry = {
        dark: {
            foreground: '#cccccc', 'editor.background': '#1e1e1e', 'titleBar.activeBackground': '#3c3c3c',
            'activityBar.background': '#333333', 'sideBar.background': '#252526', 'panel.background': '#1e1e1e',
            'statusBar.background': '#007acc', 'statusBar.noFolderBackground': '#68217a',
        },
        light: {
            foreground: '#616161', 'editor.background': '#ffffff', 'titleBar.activeBackground': '#dddddd',
            'activityBar.background': '#2c2c2c', 'sideBar.background': '#f3f3f3', 'panel.background': '#ffffff',
            'statusBar.background': '#007acc', 'statusBar.noFolderBackground': '#68217a',
        },
    };
    // Dark+ and Visual Studio Dark set only the editor background, to the same
    // colour, and take every other colour here from the registry. Monokai Pro is
    // a theme of an installed extension, which the server's own do not include.
    const themes = {
        'Dark Modern': shown('vs-dark vscode-theme-defaults-themes-dark_modern-json', {
            foreground: '#cccccc', 'editor.background': '#1f1f1f', 'titleBar.activeBackground': '#181818',
            'activityBar.background': '#181818', 'sideBar.background': '#181818', 'panel.background': '#181818',
            'statusBar.background': '#181818', 'statusBar.noFolderBackground': '#1f1f1f',
        }),
        'Light Modern': lightModern,
        'Dark+': shown('vs-dark vscode-theme-defaults-themes-dark_plus-json', registry.dark),
        'Visual Studio Dark': shown('vs-dark vscode-theme-defaults-themes-dark_vs-json', registry.dark),
        'Monokai Pro': shown('vs-dark monokai-theme-vscode-themes-monokai-pro-json', {
            ...registry.dark, 'editor.background': '#2d2a2e', 'activityBar.background': '#19181a',
        }),
    };
    /** A theme with the colours a folder's settings customize over it. */
    const over = (theme, colors = {}) => ({ ...theme, vars: { ...theme.vars, ...vars(colors) } });
    const splashOf = (theme) => {
        const color = (id) => theme.vars[`--vscode-${id.replace(/\./g, '-')}`];
        return {
            baseTheme: theme.base,
            colorInfo: {
                foreground: color('foreground'), background: color('editor.background'),
                editorBackground: color('editor.background'), titleBarBackground: color('titleBar.activeBackground'),
                activityBarBackground: color('activityBar.background'), sideBarBackground: color('sideBar.background'),
                panelBackground: color('panel.background'), statusBarBackground: color('statusBar.background'),
                statusBarNoFolderBackground: color('statusBar.noFolderBackground'),
            },
        };
    };

    /**
     * A phone the app runs on, from the last window it showed before this
     * update: `splash` is the theme that window saved and stored. `own` maps a
     * folder or workspace to the theme its own settings name, which the server
     * serves as its settings file; every other window follows `user`, the
     * user's theme. `custom` maps a folder to the colours its own settings
     * customize. `opened` lists the folders opened before the update, whose
     * settings the workbench holds a copy of. `renamed` is the first load after
     * the update, which reads the default under its old name from a cache, so a
     * window following it is configured for an id no theme has.
     */
    const phone = ({
        splash, user = 'Dark Modern', own = {}, custom = {}, opened = [], renamed = false, dark = true, autoDetect = false,
    }) => {
        const items = { 'monaco-parts-splash': JSON.stringify(splashOf(themes[splash])) };
        const state = { stored: splash, user, own, renamed, dark, autoDetect };
        const cached = new Set(opened);
        const files = () => {
            const served = {};
            for (const where of new Set([...Object.keys(own), ...Object.keys(custom)])) {
                const settings = {
                    ...(own[where] ? { 'workbench.colorTheme': own[where] } : {}),
                    ...(custom[where] ? { 'workbench.colorCustomizations': custom[where] } : {}),
                };
                if (where.endsWith('.code-workspace')) served[where] = JSON.stringify({ folders: [], settings }, null, '\t');
                else served[`${where}/.vscode/settings.json`] = JSON.stringify(settings, null, '\t');
            }
            return served;
        };
        let open;
        return {
            items,
            state,
            /**
             * One page load, through to the theme the window is configured for,
             * with the server answering `answer` in place of the settings file
             * when that is given. Answers how the load started.
             */
            visit(search, { answer } = {}) {
                const query = new URLSearchParams(search);
                const where = query.get('folder') || query.get('workspace') || '';
                const name = state.autoDetect ? (state.dark ? 'Dark Modern' : 'Light Modern') : own[where] || state.user;
                const page = load({ items, dark: () => state.dark, search, files: files(), answer });
                const known = page.settings.initialWorkspaceSettings !== undefined || cached.has(where);
                const first = state.autoDetect ? name : (known && own[where]) || state.user;
                const usable = state.stored === first && !(state.renamed && first === state.user);
                const handed = page.settings.initialColorTheme;
                const type = handed ? handed.themeType : state.autoDetect && state.dark ? 'dark' : 'light';
                const started = over(
                    usable ? themes[first] : shown(base[type], { ...registry[type], ...(handed ? handed.colors : {}) }),
                    known ? custom[where] : {});
                page.changeHead(started);
                const configured = over(themes[name], custom[where]);
                page.changeHead(configured);
                cached.add(where);
                Object.assign(state, { stored: name, renamed: false });
                items['monaco-parts-splash'] = JSON.stringify(splashOf(configured));
                open = { page, where };
                return { painted: page.painted, started, handed };
            },
            /**
             * The device switches between light and dark while a window is open;
             * with window.autoDetectColorScheme on, the workbench follows it.
             */
            switchDevice(dark) {
                state.dark = dark;
                if (!state.autoDetect) return;
                const name = dark ? 'Dark Modern' : 'Light Modern';
                const now = over(themes[name], custom[open.where]);
                open.page.changeHead(now);
                state.stored = name;
                items['monaco-parts-splash'] = JSON.stringify(splashOf(now));
            },
            /**
             * The user picks a theme in the window that is open. It goes to the
             * folder's settings when they name one, and to the user's otherwise.
             */
            pick(name) {
                if (own[open.where]) own[open.where] = name; else state.user = name;
                const now = over(themes[name], custom[open.where]);
                open.page.changeHead(now);
                state.stored = name;
                items['monaco-parts-splash'] = JSON.stringify(splashOf(now));
            },
        };
    };

    /** A load has to paint, and the workbench start on, the theme the window then shows. */
    const startsOn = (visit, name, what) => {
        assert.strictEqual(visit.painted, themes[name].vars['--vscode-editor-background'],
            `${what}: the page is painted ${visit.painted} before the workbench, where ${name} is about to show`);
        assert.strictEqual(visit.started.base, themes[name].base,
            `${what}: the workbench starts on a ${visit.started.base} theme before ${name}`);
    };
    const records = (device) => JSON.parse(device.items['vscodroid-folder-themes'] || '{}');

    // The theme changed in one folder, then another opened from Open Recent, and
    // back: the way a theme change usually ends. Every folder here follows the
    // user's theme, so each has to start on the theme picked last, wherever it was
    // picked, and not on the one the folder showed itself the time before.
    {
        const device = phone({ splash: 'Dark Modern', renamed: true });
        startsOn(device.visit('?folder=/p/npmcheck'), 'Dark Modern', 'the first load after this update');
        device.pick('Light Modern');
        startsOn(device.visit('?folder=/p/emptyp36'), 'Light Modern', 'a folder opened after Light Modern was picked in another');
        device.pick('Dark Modern');
        startsOn(device.visit('?folder=/p/npmcheck'), 'Dark Modern', 'a folder opened after Dark Modern was picked in another');
        device.pick('Light Modern');
        startsOn(device.visit('?folder=/p/emptyp36'), 'Light Modern', 'a folder opened after Light Modern was picked again');
    }

    // Folders whose own settings name a theme, opened for the first time ever
    // and for the first time since this update, each from a window on the other
    // type: neither has a record yet, so each has to start on the look the
    // server's own themes give its theme, and the window after it on the
    // user's. The workbench is configured for the folder's theme from the start
    // only because it was handed the settings file: on a folder's first load it
    // has no copy of them.
    for (const [user, theirs, splash] of [['Dark Modern', 'Light Modern', 'Dark Modern'], ['Light Modern', 'Dark Modern', 'Light Modern']]) {
        const device = phone({ splash, user, own: { '/p/seen': theirs, '/p/new': theirs }, opened: ['/p/seen'] });
        device.visit('?folder=/p/a');
        const seen = device.visit('?folder=/p/seen');
        startsOn(seen, theirs, `a folder naming ${theirs}, opened before this update, entered from a window on ${user}`);
        assert.deepStrictEqual(seen.handed.colors['editor.background'], themes[theirs].vars['--vscode-editor-background'],
            `a folder naming ${theirs} is not handed that theme's colours`);
        startsOn(device.visit('?folder=/p/a'), user, `a window on ${user} after a folder naming ${theirs}`);
        startsOn(device.visit('?folder=/p/new'), theirs, `a folder naming ${theirs}, opened for the first time`);
        startsOn(device.visit('?folder=/p/new'), theirs, `a folder naming ${theirs}, opened again`);
        assert.strictEqual(records(device)['/p/new'].name, theirs, 'a folder with a theme of its own is not recorded under its name');
    }

    // The same folder beside one that follows the user's theme while that passes
    // through Light Modern and back.
    {
        const device = phone({ splash: 'Dark Modern', own: { '/p/own-light': 'Light Modern' } });
        device.visit('?folder=/p/own-light');
        device.visit('?folder=/p/follow');
        device.visit('?folder=/p/follow');
        device.pick('Light Modern');
        device.visit('?folder=/p/follow');
        device.pick('Dark Modern');
        for (let round = 0; round < 2; round++) {
            startsOn(device.visit('?folder=/p/own-light'), 'Light Modern', 'a folder with a light theme of its own');
            startsOn(device.visit('?folder=/p/follow'), 'Dark Modern',
                'a folder that follows the dark user theme, after one with a light theme of its own');
        }
    }

    // A theme picked in a folder whose settings name one goes to those settings,
    // so its next load reads the new name. Settings changed while the folder was
    // not open, by a checkout or an edit elsewhere, leave its record under the
    // old name, which is then not the look of the new one.
    {
        const device = phone({ splash: 'Dark Modern', own: { '/p/own': 'Light Modern' } });
        device.visit('?folder=/p/own');
        device.pick('Dark Modern');
        device.visit('?folder=/p/a');
        startsOn(device.visit('?folder=/p/own'), 'Dark Modern', 'a folder whose own theme was picked again in it');
        device.state.own['/p/own'] = 'Light Modern';
        device.visit('?folder=/p/a');
        startsOn(device.visit('?folder=/p/own'), 'Light Modern', 'a folder whose settings named another theme since its last load');
    }

    // A folder whose own settings colour its title, activity and status bars, as
    // Peacock writes them, and name no theme. It follows the user's theme, so a
    // theme picked in it is the one the next folder starts on, and one picked in
    // another folder is the one it starts on.
    {
        const bars = '#42b883';
        const peacock = { 'titleBar.activeBackground': bars, 'activityBar.background': bars, 'statusBar.background': bars };
        const device = phone({ splash: 'Dark Modern', custom: { '/p/peacock': peacock } });
        device.visit('?folder=/p/a');
        device.visit('?folder=/p/peacock');
        device.visit('?folder=/p/a');
        device.visit('?folder=/p/peacock');
        device.pick('Light Modern');
        startsOn(device.visit('?folder=/p/a'), 'Light Modern',
            'a folder opened after Light Modern was picked in one whose settings colour its bars');
        device.pick('Dark Modern');
        startsOn(device.visit('?folder=/p/peacock'), 'Dark Modern',
            'a folder whose settings colour its bars, opened after Dark Modern was picked in another');
        assert.ok(!records(device)['/p/peacock'].own, 'a folder whose settings colour its bars is taken to have a theme of its own');
    }

    // A folder whose own settings name Visual Studio Dark while the user's theme
    // is Dark+, two themes with the same colours in every part a record keeps.
    // The folder opened after it, where the theme stored is unusable, is handed
    // the user's theme rather than starting on the light web default.
    {
        const device = phone({ splash: 'Dark+', user: 'Dark+', own: { '/p/vs': 'Visual Studio Dark' } });
        device.visit('?folder=/p/a');
        device.visit('?folder=/p/vs');
        startsOn(device.visit('?folder=/p/b'), 'Dark+',
            "a folder opened after one whose own theme has the user's colours");
        startsOn(device.visit('?folder=/p/vs'), 'Visual Studio Dark',
            "a folder whose own theme has the user's colours, opened again");
    }

    // A folder with a theme of its own that is the first load this script runs,
    // and the folders after it. The splash the workbench saved is then that
    // folder's, so the first window after it that follows the user's theme has
    // nothing to start on but the dark default this app configures, as a fresh
    // install has, and the next starts on the user's theme as that one showed it.
    // Under a light user theme that first start is dark: nothing the page can
    // read before it paints names the user's theme then.
    {
        const device = phone({ splash: 'Light Modern', own: { '/p/light': 'Light Modern' }, opened: ['/p/light'] });
        startsOn(device.visit('?folder=/p/light'), 'Light Modern', 'a folder with a light theme of its own, the first load');
        const after = device.visit('?folder=/p/a');
        assert.deepStrictEqual([after.painted, after.started.base, after.handed], ['#1e1e1e', 'vs-dark', { themeType: 'dark', colors: {} }],
            'a window that follows the user\'s theme, after only a folder with a light theme of its own, does not start ' +
            'on the dark default but on that folder\'s light splash');
        startsOn(device.visit('?folder=/p/b'), 'Dark Modern', 'a second folder that follows the dark user theme');
    }

    // The empty window has no folder settings, so it shows the user's theme, and
    // gives the next folder that theme to start on.
    {
        const device = phone({ splash: 'Dark Modern', own: { '/p/light': 'Light Modern' } });
        device.visit('?folder=/p/a');
        device.visit('?folder=/p/light');
        startsOn(device.visit('?ew=true'), 'Dark Modern', 'the empty window after a folder with a light theme of its own');
        startsOn(device.visit('?folder=/p/c'), 'Dark Modern', 'a folder opened after the empty window');
    }

    // A theme an installed extension contributes is not among the server's own,
    // so a folder naming one has no look to start on until its own record holds
    // one: its first load takes the user's colour and is handed nothing, so the
    // workbench starts on its own default, as upstream does; its second starts
    // on its record.
    {
        const device = phone({ splash: 'Dark Modern', user: 'Light Modern', own: { '/p/pro': 'Monokai Pro' } });
        device.visit('?folder=/p/a');
        const first = device.visit('?folder=/p/pro');
        assert.strictEqual(first.painted, '#ffffff', 'a folder naming a theme the page has no look for is not given the user\'s colour');
        assert.strictEqual(first.handed, undefined, 'a folder naming a theme the page has no look for is handed a look it does not have');
        device.visit('?folder=/p/a');
        startsOn(device.visit('?folder=/p/pro'), 'Monokai Pro', 'a folder naming a theme of an installed extension, opened again');
    }

    // The page reads settings for the final recognized URL selector.
    for (const [search, file] of [
        [
            "?folder=/p/a&folder=/p/b",
            "/p/b/.vscode/settings.json"
        ],
        [
            "?workspace=/p/a.code-workspace&folder=/p/b",
            "/p/b/.vscode/settings.json"
        ],
        [
            "?folder=/p/a&workspace=/p/b.code-workspace",
            "/p/b.code-workspace"
        ],
        [
            "?folder=/p/a&ew=false",
            null
        ],
        [
            "?ew=false&folder=/p/b",
            "/p/b/.vscode/settings.json"
        ],
        [
            "?folder=/p/a&%77orkspace=/p/b.code-workspace",
            "/p/b.code-workspace"
        ],
        [
            "?folder=/p/a&folder=",
            null
        ],
        [
            "?folder=/p/a&folder=relative",
            null
        ],
        [
            "?folder=/p/a&workspace=/p/missing.code-workspace",
            "/p/missing.code-workspace"
        ],
        [
            "?folder=/p/space+name",
            "/p/space name/.vscode/settings.json"
        ],
        [
            "?folder=/p/plus%2Bname",
            "/p/plus+name/.vscode/settings.json"
        ],
        [
            "?folder=/p/percent%252Fname",
            "/p/percent%2Fname/.vscode/settings.json"
        ],
        [
            "?folder=/p/a&%66older=/p/b",
            "/p/b/.vscode/settings.json"
        ],
        [
            "?folder=/p/a&%65w=false",
            null
        ],
        [
            "?workspace=/p/a.code-workspace&workspace=/p/b.code-workspace",
            "/p/b.code-workspace"
        ],
        [
            "?folder=/p/a&folder=/p/name%26workspace%3Dignored",
            "/p/name&workspace=ignored/.vscode/settings.json"
        ]
    ]) {
        const files = {
            '/p/a/.vscode/settings.json': '{"editor.fontSize":11}',
            '/p/b/.vscode/settings.json': '{"editor.fontSize":22}',
            '/p/b.code-workspace': '{"folders":[],"settings":{"editor.fontSize":33}}',
            '/p/space name/.vscode/settings.json': '{"editor.fontSize":44}',
            '/p/plus+name/.vscode/settings.json': '{"editor.fontSize":55}',
            '/p/percent%2Fname/.vscode/settings.json': '{"editor.fontSize":66}',
        };
        const page = load({ items: {}, dark: true, search, files });
        assert.deepStrictEqual(page.requests.map(request => new URL(request.url, 'http://127.0.0.1').searchParams.get('path')),
            file === null ? [] : [file], 'the settings request disagrees with the final workspace selector: ' + search);
        assert.strictEqual(page.settings.initialWorkspaceSettings, file === null ? undefined : (files[file] ?? null),
            'the settings snapshot belongs to an earlier selector: ' + search);
    }

    // A settings file the way people write them, with a byte order mark,
    // comments and a trailing comma, and a comment marker inside a string, which
    // is not a comment; and a theme under its older name, which the workbench
    // still finds the theme by.
    {
        const items = {};
        const text = '\uFEFF{\n\t// The light one\n\t"workbench.colorTheme": "Light Modern", /* for now */\n' +
            '\t"http.proxy": "http://proxy.invalid//x",\n}\n';
        const page = load({ items, splash: darkModern, last: 'dark', dark: true, search: '?folder=/p/written',
            files: { '/p/written/.vscode/settings.json': text } });
        assert.strictEqual(page.painted, '#ffffff',
            'a settings file with a byte order mark, comments or a trailing comma is not read for its theme');
        assert.strictEqual(page.settings.initialWorkspaceSettings, text, 'the settings file is not handed over as it was read');
        const renamed = load({ items: {}, splash: darkModern, last: 'dark', dark: true, search: '?folder=/p/old',
            files: { '/p/old/.vscode/settings.json': '{ "workbench.colorTheme": "Default Light Modern" }' } });
        assert.deepStrictEqual([renamed.painted, (renamed.settings.initialColorTheme || {}).themeType], ['#ffffff', 'light'],
            'a theme named by its older name is not started on');
        renamed.changeHead(lightModern);
    }

    // A settings file that is not JSON, such as one cut off inside a string or a
    // comment, costs a pass over its text and no theme. The patterns that read it
    // used to fail at an opener they could not close and were tried again at every
    // later quote and comment opener, which is quadratic: 120 KB of comment
    // openers held the page for 1.4 s on a desktop, before anything painted.
    // NEGATIVE CONTROL: with the closing quote and the end of the text left
    // required, the three cases take seconds each.
    for (const [what, text] of [
        ['comment openers', '/* '.repeat(100000)],
        ['an unterminated string of escapes', '"' + '\\"'.repeat(60000)],
        ['a string left open, then comment openers', '{ "a": "' + 'x'.repeat(1000) + '\n' + '/*'.repeat(100000)],
    ]) {
        const started = Date.now();
        const page = load({ items: {}, splash: darkModern, last: 'dark', dark: true, search: '?folder=/p/cut',
            files: { '/p/cut/.vscode/settings.json': text } });
        const took = Date.now() - started;
        assert.ok(took < 2000, `a settings file of ${what}, ${text.length} characters, held the page for ${took} ms`);
        assert.strictEqual(page.settings.initialWorkspaceSettings, text,
            `a settings file of ${what} is not handed to the workbench as it was read`);
        assert.strictEqual(page.painted, '#1f1f1f',
            `a settings file of ${what} that cannot be read changed the colour the page starts on`);
    }

    // A workspace is a window of its own, recorded under its own file, whose
    // theme is the one its settings name.
    {
        const device = phone({ splash: 'Dark Modern', own: { '/p/w.code-workspace': 'Light Modern' } });
        device.visit('?ew=true');
        startsOn(device.visit('?workspace=/p/w.code-workspace'), 'Light Modern', 'a workspace with a light theme of its own');
        startsOn(device.visit('?ew=true'), 'Dark Modern', 'the empty window after a workspace with a light theme of its own');
        assert.ok(Object.keys(records(device)).includes('/p/w.code-workspace'), 'a workspace is not recorded under its own file');
    }

    // A settings file the server would not give, a request that failed, and an
    // address that names its folder by a URI rather than a path: whether the
    // window follows the user's theme is not known, so it starts as one that
    // does, hands the workbench no settings, and is not recorded, since a record
    // of a theme of its own taken for the user's would start the next folder on
    // it.
    for (const [answer, search, what] of [
        [500, '?folder=/p/own', 'a settings file the server refused'],
        ['error', '?folder=/p/own', 'a settings file whose request failed'],
        [undefined, '?folder=vscode-vfs%3A%2F%2Fgithub%2Fo%2Fr', 'a folder named by a URI'],
    ]) {
        const device = phone({ splash: 'Dark Modern', own: { '/p/own': 'Light Modern' } });
        device.visit('?folder=/p/a');
        const visit = device.visit(search, { answer });
        assert.strictEqual(visit.painted, '#1f1f1f', `${what}: the window does not start on the user's colour`);
        assert.ok(!(new URLSearchParams(search).get('folder') in records(device)),
            `${what}: the window is recorded, though whether its theme is its own is not known`);
        assert.strictEqual(visit.handed.themeType, 'dark', `${what}: the window is not handed the user's theme`);
        startsOn(device.visit('?folder=/p/b'), 'Dark Modern', `${what}: the next folder that follows the user's theme`);
    }

    // With window.autoDetectColorScheme on, the device switched to light mode
    // while a folder was open, and the workbench followed it by itself.
    {
        const device = phone({ splash: 'Dark Modern', autoDetect: true });
        device.visit('?folder=/p/a');
        device.visit('?folder=/p/b');
        device.switchDevice(false);
        startsOn(device.visit('?folder=/p/c'), 'Light Modern', 'a folder opened after the device went light in another');
    }

    // With window.autoDetectColorScheme on, the device switched to light mode
    // while the app was closed. That load follows the device by itself, so the
    // folders after it start on the light theme it ended on.
    {
        const device = phone({ splash: 'Dark Modern', autoDetect: true });
        device.visit('?folder=/p/a');
        device.state.dark = false;
        device.visit('?folder=/p/b');
        startsOn(device.visit('?folder=/p/c'), 'Light Modern', 'a folder opened after a load that followed the device to light mode');
        startsOn(device.visit('?folder=/p/a'), 'Light Modern', 'a folder last shown dark, opened after the device went light');
    }

    // A folder that follows the user's theme is handed that theme, which the
    // workbench uses only where its stored theme is not the one this window is
    // configured for. The blank page takes the splash colour.
    {
        const page = load({ splash: darkModern, last: 'light', dark: false, search: '?folder=/projects/new' });
        assert.strictEqual(page.settings.initialColorTheme.themeType, 'dark',
            "a folder that follows the user's theme is not handed it");
        assert.strictEqual(page.painted, '#1f1f1f', 'a folder never shown does not start its blank page on the splash');
    }

    // The device switched to light mode since the last load. With
    // window.autoDetectColorScheme on, the workbench is following the device and
    // its own pick is right, so it is left to make it, even in a folder with a
    // theme of its own.
    {
        const items = { 'vscodroid-device-scheme': 'dark' };
        const files = { '/projects/a/.vscode/settings.json': '{ "workbench.colorTheme": "Dark Modern" }' };
        assert.ok(load({ items: { ...items }, dark: true, search: '?folder=/projects/a', files }).settings.initialColorTheme,
            'a folder with a theme of its own is not handed it');
        const page = load({ items, splash: darkModern, dark: false, search: '?folder=/projects/a', files });
        assert.strictEqual(page.settings.initialColorTheme, undefined,
            'the last theme is imposed on a load after the device changed mode, which the workbench ' +
            'follows by itself when window.autoDetectColorScheme is on');
        assert.strictEqual(page.recorded, 'light', 'the switch is not recorded, so the next load would see it again');
    }

    // A starting theme the page was already given is not replaced.
    {
        const own = { themeType: 'light', colors: { 'editor.background': '#fafafa' } };
        const page = load({ splash: darkModern, last: undefined, dark: true, settings: { initialColorTheme: own } });
        assert.deepStrictEqual(page.settings.initialColorTheme, own, 'a starting theme the page already carried was replaced');
    }

    // The theme changes while the page is open, here Light Modern to Dark Modern.
    // The root fills the space the soft keyboard gives back until the workbench
    // lays itself out again, so it has to follow: without the observer of the
    // head it stays white under the dark theme. Title and metadata updates in
    // the head must skip getComputedStyle altogether, while style additions,
    // style textContent updates, and stylesheet link changes still sync.
    {
        const page = load({ splash: { baseTheme: 'vs', colorInfo: { background: '#ffffff' } }, last: 'light', dark: false });
        assert.strictEqual(page.painted, '#ffffff', 'a light theme does not get a light blank page');
        const dark = shown('vs-dark vscode-theme-defaults-themes-dark_modern-json', { 'editor.background': ' #1f1f1f' });
        assert.strictEqual(page.changeHead(dark), '#1f1f1f',
            'the root keeps the theme the page started on after the theme changed');
        const readsAfterStyleAdd = page.styleReads();
        assert.strictEqual(readsAfterStyleAdd, 1, 'adding a style element did not trigger a style read');
        page.retitle();
        page.notify([{ target: { tagName: 'HEAD' }, addedNodes: [{ tagName: 'TITLE' }], removedNodes: [] }]);
        page.notify([{ target: { tagName: 'HEAD' }, addedNodes: [{ tagName: 'META' }], removedNodes: [] }]);
        assert.strictEqual(
            page.styleReads(), readsAfterStyleAdd,
            'a <title> or <meta> head mutation triggered getComputedStyle unnecessarily',
        );
        assert.strictEqual(page.writes(), 1, 'a change of the head that leaves the theme alone rewrote the record');
        // The window behind the page shows where the page has not painted at a new
        // size, so it takes each colour the root does, and once per change.
        assert.deepStrictEqual(page.posted, ['#ffffff', '#1f1f1f'],
            'the app is not told the colour of each theme the page shows, or is told it again on a title change, ' +
            'so the space the keyboard gives back can show the colour of a theme no longer shown');
        // Rewriting textContent inside an existing <style> element (as VS Code does on
        // dynamic theme updates) must still sync colours.
        assert.strictEqual(
            page.changeHead(lightModern, [{ target: { tagName: 'STYLE' }, addedNodes: [{ nodeType: 3 }], removedNodes: [{ nodeType: 3 }] }]),
            '#ffffff',
            'updating textContent of an existing <style> element did not sync the theme',
        );
        assert.strictEqual(page.styleReads(), readsAfterStyleAdd + 1, 'a <style> textContent update did not read styles');
        assert.strictEqual(page.writes(), 2, 'a <style> textContent update did not persist the new theme');
        assert.deepStrictEqual(page.posted, ['#ffffff', '#1f1f1f', '#ffffff']);
        // Adding or removing a <link> stylesheet element must also sync colours.
        assert.strictEqual(
            page.changeHead(dark, [{ target: { tagName: 'HEAD' }, addedNodes: [{ tagName: 'LINK' }], removedNodes: [] }]),
            '#1f1f1f',
            'adding a <link> element did not sync the theme',
        );
        assert.strictEqual(
            page.changeHead(lightModern, [{ target: { tagName: 'HEAD' }, addedNodes: [], removedNodes: [{ tagName: 'LINK' }] }]),
            '#ffffff',
            'removing a <link> element did not sync the theme',
        );
        // Lowercase tagName and characterData edits inside a <style> text node must also sync,
        // while characterData edits inside <title> remain ignored after initial sync.
        assert.strictEqual(
            page.changeHead(dark, [{ target: { tagName: 'head' }, addedNodes: [{ tagName: 'style' }], removedNodes: [] }]),
            '#1f1f1f',
            'adding a lowercase <style> element did not sync the theme',
        );
        assert.strictEqual(
            page.changeHead(lightModern, [{ type: 'characterData', target: { nodeType: 3, parentNode: { tagName: 'STYLE' } } }]),
            '#ffffff',
            'a characterData mutation inside a <style> text node did not sync the theme',
        );
        const readsBeforeTitleCharData = page.styleReads();
        page.notify([{ type: 'characterData', target: { nodeType: 3, parentNode: { tagName: 'TITLE' } } }]);
        assert.strictEqual(
            page.styleReads(), readsBeforeTitleCharData,
            'a characterData mutation inside <title> triggered getComputedStyle unnecessarily',
        );
    }

    // Boot-order race: if initial <style> tags land in head before .monaco-workbench mounts,
    // the first post-mount head mutation (even a title update) still runs initial sync, and
    // subsequent title mutations skip getComputedStyle.
    {
        const page = load({ splash: { baseTheme: 'vs', colorInfo: { background: '#ffffff' } }, last: 'light', dark: false });
        const dark = shown('vs-dark vscode-theme-defaults-themes-dark_modern-json', { 'editor.background': '#1f1f1f' });
        assert.strictEqual(page.changeHead(undefined), '#ffffff', 'pre-mount style insert changed initial colour');
        assert.strictEqual(
            page.changeHead(dark, [{ target: { tagName: 'TITLE' }, addedNodes: [{ nodeType: 3 }], removedNodes: [{ nodeType: 3 }] }]),
            '#1f1f1f',
            'first post-mount head mutation did not run initial theme sync after pre-mount style insertion',
        );
        const readsAfterFirstSync = page.styleReads();
        page.retitle();
        assert.strictEqual(
            page.styleReads(), readsAfterFirstSync,
            'a <title> mutation after initial sync still triggered getComputedStyle',
        );
    }

    // A head that changes before the workbench is built leaves the colour the page started with.
    {
        const page = load({ splash: darkModern, last: 'light', dark: false });
        assert.strictEqual(page.changeHead(undefined), '#1f1f1f', 'the root lost its colour before the workbench existed');
    }

    // Twenty folders are kept, the most recently shown, so the record cannot grow
    // into the storage the workbench's sealed secrets share. A folder shown again
    // counts as shown last, even with the theme it had.
    {
        const items = {};
        const show = (i) => load({ items, dark: true, search: `?folder=/projects/${i}` }).changeHead(darkModernShown);
        for (let i = 0; i < 20; i++) show(i);
        show(0);
        show(20);
        const kept = Object.keys(JSON.parse(items['vscodroid-folder-themes']));
        assert.strictEqual(kept.length, 20, `${kept.length} folders are kept rather than twenty`);
        assert.ok(kept.includes('/projects/0') && kept.includes('/projects/20') && !kept.includes('/projects/1'),
            `the folder dropped is not the one shown longest ago: ${kept.join(' ')}`);
    }

    // Storage that refuses leaves the page as upstream ships it.
    {
        const page = load({ splash: darkModern, last: 'dark', dark: true, refuse: true });
        assert.deepStrictEqual(page.settings, {}, 'a page whose storage refused was still changed');
        assert.strictEqual(page.painted, undefined, 'a page whose storage refused was still painted');
    }

    // Storage that is full refuses the record. The page still follows the theme,
    // and the refusal stays in the observer rather than reaching the page as an
    // uncaught error on every theme change.
    {
        const page = load({ splash: darkModern, last: 'dark', dark: true, full: true, search: '?folder=/p/full' });
        let root;
        assert.doesNotThrow(() => { root = page.changeHead(lightModern); }, 'a full storage throws out of the theme observer');
        assert.strictEqual(root, '#ffffff', 'the root stops following the theme once storage is full');
    }

    // The server's own themes are written into the page by the id a setting names
    // each with, in the colours the workbench writes, lower case, from the file of
    // each and the files it includes; a theme whose file does not parse is left out.
    {
        const known = JSON.parse(/var themes = (\{.*?\}), renamed = /.exec(body)[1]);
        assert.deepStrictEqual(Object.keys(known).sort(), ['Dark Modern', 'Dark+', 'Light Modern', 'Visual Studio Dark'],
            'the page does not carry the server\'s own themes by their ids, or carries one whose file does not parse');
        assert.deepStrictEqual(known['Dark+'], { baseTheme: 'vs-dark', colorInfo: { background: '#1e1e1e', editorBackground: '#1e1e1e' } },
            'a theme is not given the colours of the file it includes');
        assert.strictEqual(known['Dark Modern'].colorInfo.titleBarBackground, '#181818',
            'a theme\'s own colours are not kept over those of the file it includes, or not in lower case');
    }

    // A start whose page already carries the script reads none of the theme files:
    // they change only with the tree, which every update extracts afresh, and the
    // reads are a hundred or so on the way to every server start.
    {
        const reads = path.join(dir, 'reads.js');
        fs.writeFileSync(reads, [
            "const fs = require('fs');",
            'const readFileSync = fs.readFileSync;',
            'fs.readFileSync = function (file, ...rest) {',
            "    if (/[\\\\/]extensions[\\\\/]/.test(String(file))) process.stderr.write(`read ${file}\\n`);",
            '    return readFileSync.call(this, file, ...rest);',
            '};',
            '',
        ].join('\n'));
        const again = spawnSync(process.execPath, ['--require', reads, path.join(dir, 'server.js'), '--host=127.0.0.1'], {
            encoding: 'utf8',
            timeout: 20_000,
        });
        assert.strictEqual(again.status, 0, `a second start should boot cleanly:\n${again.stdout}${again.stderr}`);
        assert.deepStrictEqual((again.stderr || '').match(/^read .*$/gm), null,
            'a start whose page already carries the script read the theme files again, on the way to the server');
    }
    fs.rmSync(dir, { recursive: true, force: true });
}

// From 1.138 the page's policy trusts inline scripts by a per-request nonce and
// no longer hashes bare ones, so the injected scripts have to carry the page's
// own nonce placeholder, which the server fills in on every request.
//
// NEGATIVE CONTROL: always emit a bare <script> in extendWorkbenchPage and the
// first assertion goes red.
{
    const nonce = '{{WORKBENCH_SCRIPT_NONCE}}';
    const anchor =
        '<meta id="vscode-workbench-web-configuration" data-settings="{{WORKBENCH_WEB_CONFIGURATION}}">';
    const dir = fixture(UPSTREAM);
    const pagePath = path.join(dir, 'vscode-reh', 'out', 'vs', 'code', 'browser', 'workbench', 'workbench.html');
    fs.mkdirSync(path.dirname(pagePath), { recursive: true });
    fs.writeFileSync(pagePath, [
        '<!DOCTYPE html>', '<html>', '\t<head>',
        `\t\t<script nonce="${nonce}">`, '\t\t\tperformance.mark("code/didStartRenderer");', '\t\t</script>',
        `\t\t${anchor}`, '\t</head>', '</html>', '',
    ].join('\n'));

    const run = boot(dir, UNTITLED_WORKSPACES_ENV);
    assert.strictEqual(run.status, 0, `a 1.138-shaped page should boot cleanly:\n${run.output}`);
    const page = fs.readFileSync(pagePath, 'utf8');
    const injected = [...page.matchAll(/<script nonce="\{\{WORKBENCH_SCRIPT_NONCE\}\}">\n(\t\t\t\/\* vscodroid-[\s\S]*?)\n\t\t<\/script>/g)];
    assert.strictEqual(
        injected.length, 7,
        `the injected scripts do not carry the page's nonce, so its policy refuses them:\n${page}`,
    );
    assert.ok(!/\n\t\t<script>\n/.test(page), 'a bare <script> was injected into a page trusted by nonce');
    injected.forEach((m) => new Function(m[1])); // eslint-disable-line no-new-func -- a parse check

    // An extracted page can already carry the other scripts when a newer bootstrap starts.
    const resources = injected.find((m) => m[1].includes('vscodroid-extension-resources'));
    assert.ok(resources, 'the nonce page is missing the gallery script');
    const script = '\n\t\t' + resources[0];
    const carried = page.replace(script, '');
    assert.notStrictEqual(carried, page);
    fs.writeFileSync(pagePath, carried);
    const upgraded = boot(dir, UNTITLED_WORKSPACES_ENV);
    assert.strictEqual(upgraded.status, 0, upgraded.output);
    const updated = fs.readFileSync(pagePath, 'utf8');
    assert.strictEqual(updated.split(script).length, 2, 'the gallery script must be added once with the nonce');
    assert.strictEqual(updated.replace(script, ''), carried, 'the other scripts changed');
    fs.rmSync(dir, { recursive: true, force: true });
}

// A page missing the element costs a log line, not a start. The bootstrap is
// restarted by the watchdog, so a throw here would be a crash loop.
{
    const dir = fixture(UPSTREAM);
    const pagePath = path.join(dir, 'vscode-reh', 'out', 'vs', 'code', 'browser', 'workbench', 'workbench.html');
    fs.mkdirSync(path.dirname(pagePath), { recursive: true });
    fs.writeFileSync(pagePath, '<!DOCTYPE html>\n<html></html>\n');

    const run = boot(dir, UNTITLED_WORKSPACES_ENV);
    assert.strictEqual(run.status, 0, `a page without the element should still boot:\n${run.output}`);
    assert.ok(
        /Could not widen the trusted link domains/.test(run.output),
        `a page this cannot extend should be named:\n${run.output}`,
    );
    assert.ok(
        /Could not add the first-layout defaults/.test(run.output),
        `the first-layout defaults should name a page they cannot extend:\n${run.output}`,
    );
    assert.ok(
        /Could not give the page the untitled workspace directory/.test(run.output),
        `the untitled workspaces directory should name a page it cannot extend:\n${run.output}`,
    );
    fs.rmSync(dir, { recursive: true, force: true });
}

// Without a directory from the app, or with one that is not absolute, the page is
// given nothing and the start goes on: the workbench then keeps untitled
// workspaces where upstream does, and the log says why.
for (const value of ['', 'files/untitled-workspaces']) {
    const anchor =
        '<meta id="vscode-workbench-web-configuration" data-settings="{{WORKBENCH_WEB_CONFIGURATION}}">';
    const dir = fixture(UPSTREAM);
    const pagePath = path.join(dir, 'vscode-reh', 'out', 'vs', 'code', 'browser', 'workbench', 'workbench.html');
    fs.mkdirSync(path.dirname(pagePath), { recursive: true });
    fs.writeFileSync(pagePath, `<!DOCTYPE html>\n<html>\n\t<head>\n\t\t${anchor}\n\t</head>\n</html>\n`);

    const run = boot(dir, { VSCODROID_UNTITLED_WORKSPACES: value });
    assert.strictEqual(run.status, 0, `a start without the directory should still boot:\n${run.output}`);
    assert.ok(!fs.readFileSync(pagePath, 'utf8').includes(UNTITLED_WORKSPACES_MARKER),
        `the page was given an untitled workspaces directory of ${JSON.stringify(value)}`);
    assert.ok(
        /Could not give the page the untitled workspace directory: VSCODROID_UNTITLED_WORKSPACES is missing/.test(run.output),
        `a missing directory should be named:\n${run.output}`,
    );
    fs.rmSync(dir, { recursive: true, force: true });
}

// The sign-in callback page is pinned to this app, and a second start pins it
// again rather than stacking another package into the address. The page line is
// the one patch 0006 writes, copied rather than read from the packaged tree,
// which a checkout without the server does not have.
{
    const dir = fixture(UPSTREAM);
    const pagePath = path.join(dir, 'vscode-reh', 'out', 'vs', 'code', 'browser', 'workbench', 'callback.html');
    fs.mkdirSync(path.dirname(pagePath), { recursive: true });
    fs.writeFileSync(pagePath, [
        '<script>',
        "const payload = encodeURIComponent(JSON.stringify({ id: id, uri: uri }));",
        "window.location.href = 'intent://callback?data=' + payload + '#Intent;scheme=vscodroid;end';",
        '</script>',
        '',
    ].join('\n'));
    const bootAs = (pkg) => {
        const result = spawnSync(process.execPath, [path.join(dir, 'server.js'), '--host=127.0.0.1'], {
            encoding: 'utf8',
            timeout: 20_000,
            env: { ...process.env, VSCODROID_PACKAGE: pkg },
        });
        return { ...result, output: `${result.stdout || ''}${result.stderr || ''}` };
    };

    const once = bootAs('com.vscodroid.debug');
    assert.strictEqual(once.status, 0, `a start with a callback page should boot cleanly:\n${once.output}`);
    const first = fs.readFileSync(pagePath, 'utf8');
    assert.ok(
        first.includes("#Intent;scheme=vscodroid;package=com.vscodroid.debug;end'"),
        `the callback intent is not pinned to the package, so any app declaring the scheme is offered the sign-in:\n${first}`,
    );
    // The per-run secret this page used to carry is gone: /callback is answered
    // before the connection token check, so anything on the device could read it
    // over loopback. What a callback proves now is minted per request by the
    // workbench and arrives in the query, so nothing here writes into the page
    // but the package.
    assert.ok(!/nonce/i.test(first), `the callback page carries a secret again:\n${first}`);

    const twice = bootAs('com.vscodroid.debug');
    assert.strictEqual(twice.status, 0, `a second start should boot cleanly:\n${twice.output}`);
    const second = fs.readFileSync(pagePath, 'utf8');
    assert.strictEqual((second.match(/package=/g) || []).length, 1, `a second start stacked the package:\n${second}`);

    // Something that is not a package name is never written into the address.
    const odd = bootAs("x;end'+alert(1)+'");
    assert.strictEqual(odd.status, 0, `a malformed package should not stop the start:\n${odd.output}`);
    assert.ok(!fs.readFileSync(pagePath, 'utf8').includes('alert'), 'a malformed package reached the page');
    assert.match(odd.output, /Could not pin/, `an unpinned intent should be reported:\n${odd.output}`);
    fs.rmSync(dir, { recursive: true, force: true });
}

// Rewriting product.json and workbench.html replaces each file via rename (new inode),
// and leftover .tmp files from killed boots are swept at bootstrap startup.
{
    const anchor =
        '<meta id="vscode-workbench-web-configuration" data-settings="{{WORKBENCH_WEB_CONFIGURATION}}">';
    const dir = fixture(UPSTREAM);
    const rehDir = path.join(dir, 'vscode-reh');
    const workbenchDir = path.join(rehDir, 'out', 'vs', 'code', 'browser', 'workbench');
    fs.mkdirSync(workbenchDir, { recursive: true });
    const productPath = path.join(rehDir, 'product.json');
    const pagePath = path.join(workbenchDir, 'workbench.html');
    const callbackPath = path.join(workbenchDir, 'callback.html');
    fs.writeFileSync(pagePath, [
        '<!DOCTYPE html>', '<html>', '\t<head>',
        '\t\t<script nonce="{{WORKBENCH_SCRIPT_NONCE}}"></script>',
        `\t\t${anchor}`, '\t</head>', '</html>', '',
    ].join('\n'));
    fs.writeFileSync(callbackPath, [
        '<script>',
        "window.location.href = 'intent://callback?data=1#Intent;scheme=vscodroid;end';",
        '</script>',
        '',
    ].join('\n'));

    const productInodeBefore = fs.statSync(productPath).ino;
    const pageInodeBefore = fs.statSync(pagePath).ino;

    fs.writeFileSync(path.join(rehDir, 'product.json.4242.tmp'), 'stale');
    fs.writeFileSync(path.join(workbenchDir, 'workbench.html.tmp'), 'stale');
    fs.writeFileSync(path.join(workbenchDir, 'callback.html.77.tmp'), 'stale');

    const run = boot(dir, { ...UNTITLED_WORKSPACES_ENV, VSCODROID_PACKAGE: 'com.vscodroid' });
    assert.strictEqual(run.status, 0, `atomic rewrite boot failed:\n${run.output}`);

    const productInodeAfter = fs.statSync(productPath).ino;
    const pageInodeAfter = fs.statSync(pagePath).ino;
    assert.notStrictEqual(productInodeAfter, productInodeBefore, 'product.json was modified in place instead of renamed');
    assert.notStrictEqual(pageInodeAfter, pageInodeBefore, 'workbench.html was modified in place instead of renamed');

    const rehTmps = fs.readdirSync(rehDir).filter((n) => n.endsWith('.tmp'));
    const wbTmps = fs.readdirSync(workbenchDir).filter((n) => n.endsWith('.tmp'));
    assert.deepStrictEqual(rehTmps, [], `stale .tmp files remained in vscode-reh: ${rehTmps.join(', ')}`);
    assert.deepStrictEqual(wbTmps, [], `stale .tmp files remained in workbench dir: ${wbTmps.join(', ')}`);

    // Even when workbench.html and callback.html already match and are not rewritten,
    // leftover .tmp files from a prior killed boot are still swept at startup.
    fs.writeFileSync(path.join(rehDir, 'product.json.8888.tmp'), 'stale');
    fs.writeFileSync(path.join(workbenchDir, 'workbench.html.tmp'), 'stale');
    fs.writeFileSync(path.join(workbenchDir, 'callback.html.tmp'), 'stale');
    const secondRun = boot(dir, { ...UNTITLED_WORKSPACES_ENV, VSCODROID_PACKAGE: 'com.vscodroid' });
    assert.strictEqual(secondRun.status, 0, `second boot failed:\n${secondRun.output}`);
    assert.deepStrictEqual(
        fs.readdirSync(rehDir).filter((n) => n.endsWith('.tmp')), [],
        'stale .tmp files remained in vscode-reh after second boot',
    );
    assert.deepStrictEqual(
        fs.readdirSync(workbenchDir).filter((n) => n.endsWith('.tmp')), [],
        'stale .tmp files remained in workbench dir when pages were not rewritten',
    );

    fs.rmSync(dir, { recursive: true, force: true });
}

// The same three files have to outlast a power cut as well as a kill. The bytes of a file
// renamed into place unflushed can still be in memory when the phone goes off, and it then
// comes back empty or full of NULs: a product.json like that ends every start from then on.
// So each is flushed before its rename, and a start that would write what is there writes
// nothing, which leaves the file out of the way of the next power cut.
{
    const anchor =
        '<meta id="vscode-workbench-web-configuration" data-settings="{{WORKBENCH_WEB_CONFIGURATION}}">';
    const dir = fs.realpathSync(fixture(UPSTREAM));
    const rehDir = path.join(dir, 'vscode-reh');
    const workbenchDir = path.join(rehDir, 'out', 'vs', 'code', 'browser', 'workbench');
    fs.mkdirSync(workbenchDir, { recursive: true });
    const files = [
        path.join(rehDir, 'product.json'),
        path.join(workbenchDir, 'workbench.html'),
        path.join(workbenchDir, 'callback.html'),
    ];
    fs.writeFileSync(files[1], ['<html>', '\t<head>', `\t\t${anchor}`, '\t</head>', '</html>', ''].join('\n'));
    fs.writeFileSync(files[2], "<script>location.href = 'intent://callback?data=1#Intent;scheme=vscodroid;end';</script>\n");
    // Says of each rename whether the file it moves was flushed first.
    const watcher = path.join(dir, 'watch-renames.js');
    fs.writeFileSync(watcher, `
        const fs = require('fs');
        const { openSync, fsyncSync, renameSync } = fs;
        const opened = new Map();
        const flushed = new Set();
        fs.openSync = (file, ...rest) => { const fd = openSync(file, ...rest); opened.set(fd, String(file)); return fd; };
        fs.fsyncSync = (fd) => { fsyncSync(fd); flushed.add(opened.get(fd)); };
        fs.renameSync = (from, to) => {
            process.stdout.write('RENAMED ' + flushed.has(String(from)) + ' ' + to + '\\n');
            renameSync(from, to);
        };
    `);
    const env = { ...UNTITLED_WORKSPACES_ENV, VSCODROID_PACKAGE: 'com.vscodroid', NODE_OPTIONS: `--require=${watcher}` };
    const renames = (run) => run.output.split('\n').filter((line) => line.startsWith('RENAMED ') && files.some((f) => line.endsWith(` ${f}`)));

    const first = boot(dir, env);
    assert.strictEqual(first.status, 0, first.output);
    for (const file of files) {
        assert.ok(renames(first).some((line) => line.endsWith(` ${file}`)), `the first start did not write ${file}:\n${first.output}`);
    }
    assert.deepStrictEqual(
        renames(first).filter((line) => !line.startsWith('RENAMED true ')), [],
        'a file was renamed into place before its bytes were flushed',
    );

    const second = boot(dir, env);
    assert.strictEqual(second.status, 0, second.output);
    assert.deepStrictEqual(renames(second), [], 'a start with nothing to change wrote the files again');
    fs.rmSync(dir, { recursive: true, force: true });
}

// The lists of installed extensions, one for the default profile and one for each named one.
// The editor server writes them in place, so a kill or a power cut leaves one empty, cut short
// or full of NULs. The server takes an empty one for a profile with nothing installed, and as
// it starts it deletes what the gallery installed and no list names off the disk; one it cannot
// parse leaves the editor without extensions. So a damaged list is written again from the
// extensions on disk before the server reads it.
{
    const manifests = {
        'acme.one-1.0.0-universal': { publisher: 'Acme', name: 'One', version: '1.0.0', __metadata: { installedTimestamp: 7 } },
        'vscodroid.two-2.0.0': { publisher: 'vscodroid', name: 'two', version: '2.0.0' },
        // Not extensions the server could list: one entry it refuses costs it the whole list.
        'acme.damaged-1.0.0': '{"publisher": "acme", "na',
        'acme.unversioned-1.0.0': { publisher: 'acme', name: 'unversioned' },
        'acme.numbered-1.0.0': { publisher: 'acme', name: 'numbered', version: 1 },
        'acme.null-1.0.0': 'null',
        '.3f0c-half-unpacked': { publisher: 'acme', name: 'half', version: '1.0.0' },
    };
    const entry = JSON.stringify([{ identifier: { id: 'acme.one' }, version: '1.0.0', relativeLocation: 'acme.one-1.0.0-universal' }]);
    const cases = [
        ['an empty list', '', false],
        ['a list of blanks', '\n \n', false],
        ['a list of NULs', '\0'.repeat(300), false],
        ['a list cut short', entry.slice(0, 40), false],
        ['a list whose end came back as NULs', entry.slice(0, 40) + '\0'.repeat(40), false],
        ['a list of nothing', '[]', true],
        ['a list', entry, true],
        ['a list behind a byte order mark', `\ufeff${entry}\n`, true],
    ];
    for (const [what, text, stays] of cases) {
        // The stand-in for the editor server keeps what it found, before anything could change it.
        const dir = fs.realpathSync(fixture(UPSTREAM, {
            serverMain: "require('fs').cpSync(__dirname + '/../../at', __dirname + '/../../seen', { recursive: true });\n",
        }));
        const at = path.join(dir, 'at');
        const extensionsDir = path.join(at, 'extensions');
        for (const [name, manifest] of Object.entries(manifests)) {
            fs.mkdirSync(path.join(extensionsDir, name), { recursive: true });
            fs.writeFileSync(path.join(extensionsDir, name, 'package.json'), typeof manifest === 'string' ? manifest : JSON.stringify(manifest));
        }
        fs.mkdirSync(path.join(extensionsDir, 'acme.empty-1.0.0'));
        fs.writeFileSync(path.join(extensionsDir, 'a-stray-file'), '');
        for (const profile of ['damaged', 'whole', 'none']) fs.mkdirSync(path.join(at, 'data', 'User', 'profiles', profile), { recursive: true });
        const lists = {
            'extensions/extensions.json': text,
            'data/User/profiles/damaged/extensions.json': text,
            'data/User/profiles/whole/extensions.json': '[]',
        };
        for (const [list, body] of Object.entries(lists)) fs.writeFileSync(path.join(at, list), body);
        const run = spawnSync(process.execPath, [
            path.join(dir, 'server.js'), `--extensions-dir=${extensionsDir}`, `--user-data-dir=${path.join(at, 'data')}`,
        ], { encoding: 'utf8', timeout: 20_000 });
        assert.strictEqual(run.status, 0, `${what} stopped the start:\n${run.stdout}${run.stderr}`);
        for (const [list, body] of Object.entries(lists)) {
            const seen = fs.readFileSync(path.join(dir, 'seen', list), 'utf8');
            if (stays || body === '[]') {
                assert.strictEqual(seen, body, `${what}: ${list} was changed`);
                continue;
            }
            assert.deepStrictEqual(JSON.parse(seen), [
                {
                    identifier: { id: 'acme.one' }, version: '1.0.0', relativeLocation: 'acme.one-1.0.0-universal',
                    location: { $mid: 1, path: path.join(extensionsDir, 'acme.one-1.0.0-universal'), scheme: 'file' },
                    metadata: { installedTimestamp: 7 },
                },
                {
                    identifier: { id: 'vscodroid.two' }, version: '2.0.0', relativeLocation: 'vscodroid.two-2.0.0',
                    location: { $mid: 1, path: path.join(extensionsDir, 'vscodroid.two-2.0.0'), scheme: 'file' },
                    // The app's own: without this the Extensions view offers to uninstall it.
                    metadata: { isBuiltin: true },
                },
            ], `${what}: the server started on ${list} without the extensions on disk`);
        }
        assert.ok(!fs.existsSync(path.join(dir, 'seen/data/User/profiles/none/extensions.json')), 'a profile with no list of its own was given one');
        fs.rmSync(dir, { recursive: true, force: true });
    }
}

preloadRidesAsOneToken()
    .then(processMonitorSurvivesTheBootstrap)
    .then(privateSocketBackend)
    .then(redirectedPrivateSocketParentIsRefused)
    .then(() => require('./test-server-run-proof.js'))
    .then(proxySurvivesTheBootstrap)
    .then(exitingBootstrapPreservesReplacementNote)
    .then(stoppingTakesTheEditorServerWithIt)
    .then(aStopWhileTheBootstrapStartsEndsTheEditorServer)
    .then(aStopRightAfterTheForkEndsTheEditorServer)
    .then(() => {
        console.log(
            'ok -- product.json survives a truncated file and an unwritable directory, a missing ' +
                'server tree is a failed start rather than a healthy one, the workbench page is ' +
                'given the trusted-domain list once and a page without the element it extends is ' +
                'reported rather than thrown, the page starts on the theme its settings name or the user\'s, ' +
                'the sign-in callback intent is pinned once per start, a proxy that does not parse costs only DNS, the ' +
                'preload rides as one token, the DNS proxy outlives the bootstrap, and a stop ' +
                'takes the editor server with it',
        );
    })
    .catch((err) => {
        console.error(err);
        process.exit(1);
    });
