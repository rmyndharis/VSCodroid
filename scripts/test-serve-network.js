/**
 * Self-check for the Serve on Network port scan and its reachable/local split.
 *
 * The command answers one question, can another device on this Wi-Fi open
 * this?, and both ways of getting it wrong cost the user something. Calling a
 * loopback-only server reachable hands them an address that refuses the
 * connection, and calling a reachable one local-only sends them to restart a
 * server that was already fine.
 *
 * That classification used to come from /proc/net/tcp, where the bound address
 * is printed and there is nothing to infer. It now comes from two probes,
 * because an Android app process cannot read that file: the SELinux policy gives
 * untrusted_app no access at all to proc_net_tcp_udp, so both reads threw and
 * the catch written for missing IPv6 swallowed them, leaving the command
 * reporting "no dev server" on every device. Two probes recover the same
 * distinction, loopback finds it, the device's own LAN address decides whether
 * anyone else can, and inference is exactly the kind of thing that needs a
 * test, which reading /proc did not.
 *
 * scanPorts takes its connector, so nothing here opens a socket: the fake
 * records what was dialled, as a set, since the probes go out together and
 * their order is the scheduler's. Runs anywhere Node runs.
 *
 *   node scripts/test-serve-network.js
 */

const assert = require('assert');
const fs = require('fs');
const net = require('net');
const os = require('os');
const path = require('path');
const Module = require('module');

// The extension requires 'vscode' at load time, which only exists inside the
// extension host. Same stub approach as test-bridge-relay.js, with l10n.t
// reading the extension's real l10n bundles when a non-English locale is active.
let activeLocale = 'en';
const registeredCommands = new Map();
const uiEvents = { info: [], warning: [], picks: [], progress: [], clipboard: [], executed: [] };
let nextPick = () => undefined;
let nextInput = () => undefined;
let executeResult;
function translate(message, ...args) {
    let text = message;
    if (activeLocale !== 'en') {
        const bundle = path.join(path.dirname(extensionPath()), 'l10n', `bundle.l10n.${activeLocale}.json`);
        if (fs.existsSync(bundle)) {
            const entries = JSON.parse(fs.readFileSync(bundle, 'utf8'));
            if (Object.prototype.hasOwnProperty.call(entries, message)) text = entries[message];
        }
    }
    return text.replace(/\{(\d+)\}/g, (all, n) => (args[n] === undefined ? all : String(args[n])));
}
const vscodeStub = {
    l10n: { t: translate },
    ProgressLocation: { Window: 10 },
    commands: {
        registerCommand: (id, fn) => {
            registeredCommands.set(id, fn);
            return { dispose() {} };
        },
        executeCommand: async (id, ...args) => {
            uiEvents.executed.push([id, ...args]);
            return typeof executeResult === 'function' ? executeResult(id, ...args) : executeResult;
        },
    },
    window: {
        showInformationMessage: async (message) => { uiEvents.info.push(message); },
        showWarningMessage: async (message) => { uiEvents.warning.push(message); },
        withProgress: async (options, task) => {
            uiEvents.progress.push(options);
            return task();
        },
        showQuickPick: async (items, options) => {
            uiEvents.picks.push({ items, options });
            return nextPick(items, options);
        },
        showInputBox: async (options) => nextInput(options),
    },
    env: {
        clipboard: {
            writeText: async (text) => { uiEvents.clipboard.push(text); },
        },
    },
};
const realLoad = Module._load;
Module._load = function (request, ...rest) {
    if (request === 'vscode') return vscodeStub;
    return realLoad.call(this, request, ...rest);
};

/**
 * Resolved by globbing rather than by naming a version, so that bumping the
 * extension does not silently leave this checking a directory that no longer
 * ships. A miss is an error rather than a skip.
 */
function extensionPath() {
    const dir = path.join(__dirname, '..', 'android/app/src/main/assets/extensions');
    const matches = fs
        .readdirSync(dir)
        .filter((name) => name.startsWith('vscodroid.vscodroid-serve-network-'));
    assert.strictEqual(
        matches.length,
        1,
        `expected exactly one serve-network extension directory, found ${matches.length}: ${matches}`,
    );
    return path.join(dir, matches[0], 'extension.js');
}

const ext = require(extensionPath());

/** A connector that answers from a table and records every dial, in order. */
function fakeConnector(open) {
    const dialled = [];
    const connect = async (host, port) => {
        dialled.push(`${host}:${port}`);
        return open.has(`${host}:${port}`);
    };
    return { connect, dialled };
}

const LAN = '192.168.1.50';
// The second address a phone routinely has: a VPN's tun0, or mobile data's
// rmnet, up at the same time as Wi-Fi.
const VPN = '10.8.0.2';

async function reachableWhenBothAnswer() {
    const { connect } = fakeConnector(new Set(['127.0.0.1:3000', `${LAN}:3000`]));
    const found = await ext.scanPorts([3000], [LAN], connect);
    assert.deepStrictEqual([...found], [[3000, [LAN]]], 'a port both probes reach is reachable');
}

async function localOnlyWhenLanRefuses() {
    const { connect } = fakeConnector(new Set(['127.0.0.1:3000']));
    const found = await ext.scanPorts([3000], [LAN], connect);
    assert.deepStrictEqual(
        [...found],
        [[3000, []]],
        'a port only loopback reaches is local-only, not reachable',
    );
}

/**
 * A server bound to ONE interface answers on that address and nowhere else, and
 * the verdict has to be per address.
 *
 * This is where probing a single address cost something. One probe was run
 * against whichever address os.networkInterfaces() enumerated first, and its
 * answer was then attached to every address in the list: with the VPN first, a
 * server started as `vite --host 192.168.1.50` failed the tun0 probe and the
 * port was filed under "this device only", advising the user to rebind a server
 * they had already bound correctly. With Wi-Fi first, the tun0 address was
 * offered as reachable on the strength of a probe of a different interface.
 */
async function eachAddressGetsItsOwnVerdict() {
    const { connect, dialled } = fakeConnector(new Set(['127.0.0.1:3000', `${LAN}:3000`]));
    const found = await ext.scanPorts([3000], [VPN, LAN], connect);
    assert.deepStrictEqual(
        [...found],
        [[3000, [LAN]]],
        'the address that answered is the only one reported, whatever the enumeration order',
    );
    assert.ok(
        dialled.includes(`${VPN}:3000`) && dialled.includes(`${LAN}:3000`),
        `both addresses have to be probed, only these were: ${dialled.join(', ')}`,
    );
}

async function closedPortIsAbsent() {
    const { connect } = fakeConnector(new Set());
    const found = await ext.scanPorts([3000, 5173], [LAN], connect);
    assert.strictEqual(found.size, 0, 'ports nothing answers are not reported at all');
}

/**
 * The case the loopback gate lost outright: a server bound to one LAN address
 * and nothing else.
 *
 * `vite --host 192.168.1.50` binds that address alone, so loopback refuses. The
 * scan used to end the port there and the command reported no dev server, both
 * in the list and for a port typed in by hand, about a server that was up and
 * already answering the other device.
 */
async function boundToTheLanAddressAloneIsFound() {
    const { connect } = fakeConnector(new Set([`${LAN}:5173`]));
    const found = await ext.scanPorts([5173], [LAN], connect);
    assert.deepStrictEqual(
        [...found],
        [[5173, [LAN]]],
        'a server bound to the LAN address alone is reported as reachable',
    );
}

/**
 * Every probe goes out for every port, loopback included, and the port is
 * dropped only when all of them refuse. Dialling is asserted as a set: they are
 * issued together now, so the order is the scheduler's and pinning it would fail
 * for a reason that is not a defect.
 */
async function everyAddressIsProbedEvenWhenLoopbackRefuses() {
    const { connect, dialled } = fakeConnector(new Set());
    await ext.scanPorts([3000], [VPN, LAN], connect);
    assert.deepStrictEqual(
        [...dialled].sort(),
        ['10.8.0.2:3000', '127.0.0.1:3000', '192.168.1.50:3000'],
        `a loopback refusal still ends the port before its addresses are tried: ${dialled.join(', ')}`,
    );
}

async function noLanAddressMeansLocalOnly() {
    const { connect, dialled } = fakeConnector(new Set(['127.0.0.1:8080']));
    const found = await ext.scanPorts([8080], null, connect);
    assert.deepStrictEqual([...found], [[8080, []]], 'without a LAN address nothing is reachable');
    assert.deepStrictEqual(dialled, ['127.0.0.1:8080'], 'and no second probe is attempted');
}

function candidatesMergeAndSort() {
    const merged = ext.candidatePorts(new Set([3000, 42, 9999]));
    assert.ok(merged.includes(42) && merged.includes(9999), 'remembered ports are probed');
    assert.strictEqual(
        merged.filter((p) => p === 3000).length,
        1,
        'a remembered port already in the default list is not probed twice',
    );
    assert.deepStrictEqual(merged, [...merged].sort((a, b) => a - b), 'candidates are sorted');
}

function defaultsAreSane() {
    assert.ok(ext.COMMON_DEV_PORTS.length >= 10, 'the default list is not empty or truncated');
    assert.strictEqual(
        new Set(ext.COMMON_DEV_PORTS).size,
        ext.COMMON_DEV_PORTS.length,
        'the default list has no duplicates',
    );
    for (const port of ext.COMMON_DEV_PORTS) {
        assert.ok(
            Number.isInteger(port) && port > 0 && port < 65536,
            `${port} is not a usable TCP port`,
        );
    }
    assert.ok(
        ext.COMMON_DEV_PORTS.includes(5500) && ext.COMMON_DEV_PORTS.includes(5501),
        'Live Server default ports 5500 and 5501 must be in COMMON_DEV_PORTS',
    );
}

function parseLocalhostUrlChecks() {
    assert.deepStrictEqual(
        ext.parseLocalhostUrl('http://localhost:5500'),
        { url: 'http://localhost:5500', port: 5500, isRoot: true },
    );
    assert.deepStrictEqual(
        ext.parseLocalhostUrl('http://localhost:5500/'),
        { url: 'http://localhost:5500/', port: 5500, isRoot: true },
    );
    assert.deepStrictEqual(
        ext.parseLocalhostUrl('http://127.0.0.1:3000'),
        { url: 'http://127.0.0.1:3000', port: 3000, isRoot: false },
    );
    assert.deepStrictEqual(
        ext.parseLocalhostUrl('http://[::1]:5173'),
        { url: 'http://[::1]:5173', port: 5173, isRoot: false },
    );
    assert.deepStrictEqual(
        ext.parseLocalhostUrl('http://user:pass@localhost:5173'),
        { url: 'http://user:pass@localhost:5173', port: 5173, isRoot: false },
    );
    assert.deepStrictEqual(
        ext.parseLocalhostUrl('http://localhost:5500/app/index.html?x=1'),
        { url: 'http://localhost:5500/app/index.html?x=1', port: 5500, isRoot: false },
    );
    assert.deepStrictEqual(
        ext.parseLocalhostUrl('https://localhost:8443'),
        { url: 'https://localhost:8443', port: 8443, isRoot: false },
    );
    assert.deepStrictEqual(
        ext.parseLocalhostUrl('http://localhost'),
        { url: 'http://localhost', port: 80, isRoot: false },
    );
    for (const rejected of [
        null,
        undefined,
        '',
        'not a url',
        'http://192.168.1.5:3000',
        'https://example.com',
        'file:///tmp/index.html',
    ]) {
        assert.strictEqual(
            ext.parseLocalhostUrl(rejected),
            null,
            `expected null for ${JSON.stringify(rejected)}`,
        );
    }
}

async function scanLocalPortsChecks() {
    const { connect, dialled } = fakeConnector(new Set(['127.0.0.1:5500', '::1:5173']));
    const found = await ext.scanLocalPorts([8080, 5500, 5173], connect);
    assert.deepStrictEqual(found, [5173, 5500], 'scanLocalPorts should find IPv4 and IPv6 loopback servers sorted');
    assert.ok(
        dialled.includes('127.0.0.1:5173') && dialled.includes('::1:5173'),
        'scanLocalPorts should probe both 127.0.0.1 and ::1',
    );
}

function buildLocalServerItemsChecks() {
    // Active port matching a root lastUrl is promoted first without duplicating the port.
    const rootPromoted = ext.buildLocalServerItems({
        activePorts: [3000, 5500],
        lastUrl: 'http://localhost:5500/',
        probedCount: 18,
    });
    assert.deepStrictEqual(
        rootPromoted.map((i) => i.url),
        ['http://localhost:5500', 'http://localhost:3000', null],
        'active root lastUrl should be promoted first without duplicating port 5500',
    );
    assert.strictEqual(rootPromoted[2].manual, true);

    // Active port matching a specific path keeps the exact path first, then active ports.
    const pathPromoted = ext.buildLocalServerItems({
        activePorts: [3000, 5500],
        lastUrl: 'http://localhost:5500/app.html',
        probedCount: 18,
    });
    assert.deepStrictEqual(
        pathPromoted.map((i) => i.url),
        ['http://localhost:5500/app.html', 'http://localhost:3000', 'http://localhost:5500', null],
        'non-root lastUrl on an active port should appear first ahead of active port roots',
    );

    // Inactive or external lastUrl appears after active ports and before manual entry.
    const externalLast = ext.buildLocalServerItems({
        activePorts: [5500],
        lastUrl: 'https://example.com/docs',
        probedCount: 18,
    });
    assert.deepStrictEqual(
        externalLast.map((i) => i.url),
        ['http://localhost:5500', 'https://example.com/docs', null],
    );

    // Distinct loopback origins (127.0.0.1, [::1]), credentials, and implicit port 80
    // are kept verbatim at the top rather than silently rewritten to http://localhost:<port>.
    for (const [label, lastUrl, activePort] of [
        ['127.0.0.1 origin', 'http://127.0.0.1:5500', 5500],
        ['IPv6 loopback', 'http://[::1]:5173', 5173],
        ['credentials', 'http://user:pass@localhost:5500', 5500],
        ['implicit port 80', 'http://localhost', 80],
    ]) {
        const preserved = ext.buildLocalServerItems({
            activePorts: [activePort],
            lastUrl,
            probedCount: 18,
        });
        assert.strictEqual(
            preserved[0].url,
            lastUrl,
            `${label} was rewritten instead of preserved verbatim`,
        );
    }

    // No active ports and no lastUrl shows only the manual entry naming probedCount.
    const empty = ext.buildLocalServerItems({
        activePorts: [],
        lastUrl: '',
        probedCount: 18,
    });
    assert.strictEqual(empty.length, 1);
    assert.strictEqual(empty[0].manual, true);
    assert.ok(empty[0].detail.includes('18'));
}

async function openLocalServerEndToEndChecks() {
    const startServer = () => new Promise((resolve, reject) => {
        const server = net.createServer();
        server.once('error', reject);
        server.listen(0, '127.0.0.1', () => resolve({ server, port: server.address().port }));
    });
    const dev = await startServer();
    const editor = await startServer();
    const prevEditorPort = process.env.VSCODROID_PORT;
    const realIfaces = os.networkInterfaces;
    const globalStore = new Map();
    try {
        process.env.VSCODROID_PORT = String(editor.port);
        // Works completely offline (loopback only, no Wi-Fi required).
        os.networkInterfaces = () => ({ lo: [{ family: 'IPv4', internal: true, address: '127.0.0.1' }] });
        for (const list of Object.values(uiEvents)) list.length = 0;
        registeredCommands.clear();
        ext.activate({
            subscriptions: [],
            globalState: {
                get: (k, d) => (globalStore.has(k) ? globalStore.get(k) : d),
                update: async (k, v) => { globalStore.set(k, v); },
            },
        });
        const openLocal = registeredCommands.get('vscodroid.openLocalServer');
        assert.ok(openLocal, 'openLocalServer command was not registered');

        // 1. Live dev server port passed via hintUrl is detected; VSCODROID_PORT is excluded.
        executeResult = true;
        nextPick = (items) => items.find((i) => i.url === `http://localhost:${dev.port}`);
        await openLocal(`http://localhost:${dev.port}`);
        const firstPickItems = uiEvents.picks[0].items;
        assert.ok(
            firstPickItems.some((i) => i.url === `http://localhost:${dev.port}`),
            'listening dev server port was not listed in Quick Pick',
        );
        assert.ok(
            !firstPickItems.some((i) => i.url === `http://localhost:${editor.port}`),
            'VSCODROID_PORT leaked into the local server Quick Pick',
        );
        assert.deepStrictEqual(
            uiEvents.executed,
            [['vscodroid.openInBrowser', `http://localhost:${dev.port}`]],
            'picking an active local server did not invoke vscodroid.openInBrowser with its URL',
        );
        assert.strictEqual(
            globalStore.get('openLocalServer.lastUrl'),
            `http://localhost:${dev.port}`,
            'openLocalServer did not persist the opened URL',
        );

        // 2. If openInBrowser returns false or undefined, globalState is not overwritten.
        for (const failedReturn of [false, undefined]) {
            uiEvents.executed.length = 0;
            executeResult = failedReturn;
            nextPick = (items) => items.find((i) => i.url === 'https://declined.example');
            await openLocal('https://declined.example');
            assert.strictEqual(
                globalStore.get('openLocalServer.lastUrl'),
                `http://localhost:${dev.port}`,
                `non-true return (${String(failedReturn)}) overwrote stored openLocalServer.lastUrl`,
            );
        }

        // 3. Command Palette invocation (no hintUrl) queries saf-bridge for the latest URL
        // and picking manual entry records the returned URL and custom port.
        uiEvents.executed.length = 0;
        const customDev = await startServer();
        try {
            executeResult = (id, arg) => {
                if (id === 'vscodroid.openInBrowser' && arg && arg.queryLastUrl) {
                    return `http://127.0.0.1:${customDev.port}`;
                }
                if (id === 'vscodroid.openInBrowser' && arg && arg.returnUrl) {
                    return `http://localhost:${customDev.port}/manual`;
                }
                return true;
            };
            nextPick = (items) => items.find((i) => i.manual);
            await openLocal();
            assert.deepStrictEqual(
                uiEvents.executed,
                [
                    ['vscodroid.openInBrowser', { queryLastUrl: true }],
                    ['vscodroid.openInBrowser', { returnUrl: true }],
                ],
                'openLocalServer without hintUrl should query saf-bridge and pass returnUrl on manual entry',
            );
            assert.strictEqual(
                globalStore.get('openLocalServer.lastUrl'),
                `http://localhost:${customDev.port}/manual`,
                'manual entry did not sync openLocalServer.lastUrl with the opened URL',
            );
            // The custom port entered manually is now remembered and scanned on subsequent opens.
            uiEvents.picks.length = 0;
            executeResult = (id, arg) => (arg && arg.queryLastUrl ? '' : false);
            nextPick = () => undefined;
            await openLocal();
            assert.ok(
                uiEvents.picks[0].items.some((i) => i.url === `http://localhost:${customDev.port}`),
                'custom port entered via manual prompt was not added to remembered ports',
            );
        } finally {
            await new Promise((r) => customDev.server.close(r));
        }
    } finally {
        executeResult = undefined;
        nextPick = () => undefined;
        os.networkInterfaces = realIfaces;
        if (prevEditorPort === undefined) delete process.env.VSCODROID_PORT;
        else process.env.VSCODROID_PORT = prevEditorPort;
        await new Promise((r) => dev.server.close(r));
        await new Promise((r) => editor.server.close(r));
    }
}

function bindGuidancePrefersSpecificLanAddress() {
    assert.strictEqual(typeof ext.preferredBindAddress, 'function', 'preferredBindAddress helper must be exported');
    assert.strictEqual(typeof ext.localOnlyDetail, 'function', 'localOnlyDetail helper must be exported');
    assert.strictEqual(typeof ext.localOnlyMessage, 'function', 'localOnlyMessage helper must be exported');

    const withWifi = [
        { name: 'tun0', address: VPN },
        { name: 'wlan0', address: LAN },
    ];
    assert.strictEqual(ext.preferredBindAddress(withWifi), LAN, 'wlan* address should be preferred over VPN');
    assert.strictEqual(
        ext.preferredBindAddress([{ name: 'eth0', address: '192.168.10.4' }]),
        '192.168.10.4',
        'non-wlan LAN IPv4 address should be used when no wlan* interface exists',
    );
    assert.strictEqual(ext.preferredBindAddress([]), null, 'empty address list yields null');

    const lanDetail = ext.localOnlyDetail(withWifi);
    assert.ok(lanDetail.includes(LAN), `localOnlyDetail should recommend ${LAN}: ${lanDetail}`);
    assert.ok(!lanDetail.includes('0.0.0.0'), `localOnlyDetail should not advise 0.0.0.0 when LAN IP is known: ${lanDetail}`);

    const lanPickedMsg = ext.localOnlyMessage(withWifi);
    assert.ok(lanPickedMsg.includes(LAN) && !lanPickedMsg.includes('0.0.0.0'),
        `localOnlyMessage should recommend ${LAN}: ${lanPickedMsg}`);

    const lanTypedMsg = ext.localOnlyMessage(withWifi, 5173);
    assert.ok(lanTypedMsg.includes('5173') && lanTypedMsg.includes(LAN) && !lanTypedMsg.includes('0.0.0.0'),
        `localOnlyMessage for typed port should recommend ${LAN}: ${lanTypedMsg}`);

    const fallbackDetail = ext.localOnlyDetail([]);
    assert.ok(fallbackDetail.includes('0.0.0.0') && /every active network interface/i.test(fallbackDetail),
        `fallback localOnlyDetail must mention 0.0.0.0 and exposure scope: ${fallbackDetail}`);

    const fallbackMsg = ext.localOnlyMessage([], 3000);
    assert.ok(fallbackMsg.includes('0.0.0.0') && /every active network interface/i.test(fallbackMsg),
        `fallback localOnlyMessage must mention 0.0.0.0 and exposure scope: ${fallbackMsg}`);

    // networkAddresses() puts wlan* first and activate() routes all localhost-only guidance through the helpers.
    const realIfaces = os.networkInterfaces;
    try {
        os.networkInterfaces = () => ({
            lo: [{ family: 'IPv4', internal: true, address: '127.0.0.1' }],
            tun0: [{ family: 'IPv4', internal: false, address: VPN }],
            wlan0: [{ family: 'IPv4', internal: false, address: LAN }],
        });
        const resolved = ext.networkAddresses();
        assert.deepStrictEqual(
            resolved.map((e) => `${e.name}:${e.address}`),
            [`wlan0:${LAN}`, `tun0:${VPN}`],
            'networkAddresses() should place wlan* before non-wifi interfaces',
        );
        assert.strictEqual(ext.preferredBindAddress(resolved), LAN);
    } finally {
        os.networkInterfaces = realIfaces;
    }

    const src = fs.readFileSync(extensionPath(), 'utf8');
    const activateBody = src.slice(src.indexOf('function activate('), src.indexOf('function deactivate('));
    assert.ok(activateBody.includes('localOnlyDetail(addresses)'), 'activate() must use localOnlyDetail(addresses)');
    assert.ok(activateBody.includes('localOnlyMessage(addresses, port)'), 'activate() must use localOnlyMessage(addresses, port)');
    assert.ok(activateBody.includes('localOnlyMessage(addresses)'), 'activate() must use localOnlyMessage(addresses)');
    assert.ok(!activateBody.includes('0.0.0.0'), 'activate() should not hardcode 0.0.0.0 outside the fallback helpers');
}

async function localizedRenderingChecks() {
    const deBundle = JSON.parse(
        fs.readFileSync(path.join(path.dirname(extensionPath()), 'l10n', 'bundle.l10n.de.json'), 'utf8'),
    );
    const jaBundle = JSON.parse(
        fs.readFileSync(path.join(path.dirname(extensionPath()), 'l10n', 'bundle.l10n.ja.json'), 'utf8'),
    );
    const withWifi = [{ name: 'wlan0', address: LAN }];
    const realIfaces = os.networkInterfaces;
    try {
        activeLocale = 'de';
        const deDetail = ext.localOnlyDetail(withWifi);
        assert.strictEqual(
            deDetail,
            deBundle['Answers on localhost alone, so other devices cannot reach it. If this is your server, restart it bound to {0} (this network only): Vite `--host {0}`, Next.js `-H {0}`, Node `server.listen(port, "{0}")`, Python `--bind {0}`.'].replace(/\{0\}/g, LAN),
            'localOnlyDetail did not localize cleanly in German',
        );
        const deMsg = ext.localOnlyMessage(withWifi, 5173);
        assert.strictEqual(
            deMsg,
            deBundle['Port {0} answers this device only. Restart the server bound to {1} and run this again.']
                .replace('{0}', '5173')
                .replace('{1}', LAN),
            'localOnlyMessage did not localize cleanly in German',
        );

        activeLocale = 'ja';
        const jaDetail = ext.localOnlyDetail([]);
        assert.strictEqual(
            jaDetail,
            jaBundle['Answers on localhost alone, so other devices cannot reach it. If this is your server, restart it bound to 0.0.0.0 (exposes the server on every active network interface): Vite `--host 0.0.0.0`, Next.js `-H 0.0.0.0`, Node `server.listen(port, "0.0.0.0")`, Python `--bind 0.0.0.0`.'],
            'fallback localOnlyDetail did not localize cleanly in Japanese',
        );

        // Drive the registered command in German with no network interfaces -> localized warning.
        activeLocale = 'de';
        for (const list of Object.values(uiEvents)) list.length = 0;
        registeredCommands.clear();
        ext.activate({ subscriptions: [] });
        const cmd = registeredCommands.get('vscodroid.serveOnNetwork');
        assert.ok(cmd, 'serveOnNetwork command was not registered');

        os.networkInterfaces = () => ({ lo: [{ family: 'IPv4', internal: true, address: '127.0.0.1' }] });
        await cmd();
        assert.deepStrictEqual(
            uiEvents.warning,
            [deBundle['This device is not on a network right now. Connect to Wi-Fi, then run this again.']],
            'offline warning was not localized in German',
        );

        // Localized Open Local Server Quick Pick items in German.
        const deItems = ext.buildLocalServerItems({
            activePorts: [5500],
            lastUrl: 'http://localhost:5500/app',
            probedCount: ext.COMMON_DEV_PORTS.length,
        });
        assert.strictEqual(deItems[0].detail, deBundle['Last opened URL, select to open in browser']);
        assert.strictEqual(deItems[1].detail, deBundle['Listening on this device, select to open in browser']);
        assert.strictEqual(deItems[2].label, `$(edit) ${deBundle['Enter a URL…']}`);
        assert.strictEqual(deItems[2].detail, deBundle['Open another address in your device browser']);
    } finally {
        activeLocale = 'en';
        os.networkInterfaces = realIfaces;
    }
}

async function main() {
    await reachableWhenBothAnswer();
    await localOnlyWhenLanRefuses();
    await eachAddressGetsItsOwnVerdict();
    await closedPortIsAbsent();
    await boundToTheLanAddressAloneIsFound();
    await everyAddressIsProbedEvenWhenLoopbackRefuses();
    await noLanAddressMeansLocalOnly();
    candidatesMergeAndSort();
    defaultsAreSane();
    parseLocalhostUrlChecks();
    await scanLocalPortsChecks();
    buildLocalServerItemsChecks();
    await openLocalServerEndToEndChecks();
    bindGuidancePrefersSpecificLanAddress();
    await localizedRenderingChecks();

    say(
        `  ok     reachable/local-only split holds over ${ext.COMMON_DEV_PORTS.length} default ports, ` +
            'each address is judged on its own probe, a server bound only to the LAN ' +
            'address is found, a port is dropped only once every probe has refused, and ' +
            'local-only bind guidance prefers the resolved LAN address over 0.0.0.0\n',
    );
}

/**
 * Writes synchronously: process.exit leaves pending stdout writes unflushed when
 * stdout is a pipe, which is what it is under CI. A check that exits 0 having
 * printed nothing reads as a check that never ran.
 */
function say(text) {
    fs.writeSync(1, text);
}

main().then(
    () => process.exit(0),
    (e) => {
        fs.writeSync(2, `${e.message}\n`);
        process.exit(1);
    },
);
