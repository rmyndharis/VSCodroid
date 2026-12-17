/**
 * Self-check for the loopback DNS proxy: what it lets through, and the bounds it
 * puts on a leg once it has.
 *
 * Runs anywhere Node runs -- dns-proxy.js is plain Node with no Android
 * dependency -- so the auth logic is provable before anything is pushed to a
 * device. Device testing still matters, but for the other half of the claim:
 * that real clients (the Claude Code CLI, Copilot) read the credentials out of
 * the proxy URL and send them. This file proves the proxy's side of that
 * contract.
 *
 *   node scripts/test-dns-proxy.js
 */

const assert = require('assert');
const dns = require('dns');
const fs = require('fs');
const http = require('http');
const net = require('net');
const os = require('os');
const path = require('path');
const { URL } = require('url');

const listenHosts = [];
const realListen = net.Server.prototype.listen;
let recordingListen = false;
net.Server.prototype.listen = function (...args) {
    if (recordingListen) {
        const host = typeof args[0] === 'object' && args[0] !== null ? args[0].host : args[1];
        listenHosts.push(host);
    }
    return realListen.apply(this, args);
};

const PROXY = require.resolve('../android/app/src/main/assets/dns-proxy.js');
const { start } = require(PROXY);

const logLines = [];
const log = (level, message) => logLines.push(`${level}: ${message}`);

/**
 * The server name a ClientHello carries, or null when it carries none.
 *
 * Read off the wire rather than asked of Node, because what has to hold is what
 * the origin is told: the value decides which certificate is presented and which
 * name the handshake validates against. Walks the fixed-width prologue (record
 * and handshake headers, version, random), then the three variable-length fields
 * before the extension list, then the list itself for extension type 0. Returns
 * null rather than throwing on anything unexpected, so a malformed capture reads
 * as "no name" at the assertion instead of as a crash in the harness.
 */
function serverNameIn(buf) {
    try {
        let p = 5 + 4 + 2 + 32;
        p += 1 + buf[p];
        p += 2 + buf.readUInt16BE(p);
        p += 1 + buf[p];
        const end = p + 2 + buf.readUInt16BE(p);
        p += 2;
        while (p < end) {
            const type = buf.readUInt16BE(p);
            const length = buf.readUInt16BE(p + 2);
            // 0 is server_name; skip its list header and the one entry's own
            // type and length to reach the host itself.
            if (type === 0) return buf.subarray(p + 9, p + 4 + length).toString('latin1');
            p += 4 + length;
        }
        return null;
    } catch {
        return null;
    }
}

/** Listens and resolves with the bound port. */
function listen(server) {
    return new Promise((resolve) => server.listen(0, '127.0.0.1', () => resolve(server.address().port)));
}

/**
 * An origin that reports which headers reached it, and on /big streams a body
 * far larger than any socket buffer so a client can abort mid-response.
 */
function originServer() {
    return http.createServer((req, res) => {
        if (req.url === '/big') {
            res.writeHead(200, { 'content-type': 'application/octet-stream' });
            const chunk = Buffer.alloc(1 << 16, 0x61);
            let sent = 0;
            const pump = () => {
                while (sent < 64) {
                    sent++;
                    if (!res.write(chunk)) {
                        res.once('drain', pump);
                        return;
                    }
                }
                res.end();
            };
            res.on('error', () => {});
            pump();
            return;
        }
        res.writeHead(200, { 'content-type': 'application/json' });
        res.end(JSON.stringify(req.headers));
    });
}

/** Speaks the proxy protocol over a raw socket and returns everything it said. */
function rawExchange(port, request) {
    return new Promise((resolve, reject) => {
        const socket = net.connect(port, '127.0.0.1', () => socket.write(request));
        let received = '';
        socket.on('data', (chunk) => {
            received += chunk;
            // A tunnel stays open after its 200; the response head is all we
            // need, so stop as soon as the headers are terminated.
            if (received.includes('\r\n\r\n')) {
                socket.destroy();
                resolve(received);
            }
        });
        socket.on('error', reject);
        socket.on('close', () => resolve(received));
    });
}

/**
 * Like rawExchange, but lets the server close the connection instead of
 * destroying it at the first CRLFCRLF. That distinction is the whole point of
 * the Connection: close test below -- reading the header text only proves the
 * proxy claimed it would close, not that it did.
 */
function rawExchangeUntilClose(port, request) {
    return new Promise((resolve, reject) => {
        const socket = net.connect(port, '127.0.0.1', () => socket.write(request));
        let received = '';
        let sawFin = false;
        socket.on('data', (chunk) => (received += chunk));
        socket.on('end', () => (sawFin = true));
        socket.on('error', reject);
        socket.on('close', () => resolve({ received, sawFin }));
        // A tunnel that stays open would hang this forever; fail loudly instead.
        socket.setTimeout(3000, () => {
            socket.destroy();
            resolve({ received, sawFin });
        });
    });
}

/**
 * The shipped proxy, loaded from a copy with the named top-level constants
 * rewritten to the given values.
 *
 * Every bound in dns-proxy.js is sized for a phone on a mobile network, so
 * exercising one against its shipped value costs that value in wall clock: half
 * a minute for the upstream timeout, ten seconds for the header sweep to give a
 * flooded cap back. A copy with the literals rewritten runs the same lines in a
 * couple of seconds. The same trick scripts/test-process-monitor.js uses to move
 * the monitor's tree: copy the shipped file, change the one thing under
 * examination, require the copy.
 *
 * Each substitution is asserted rather than assumed. A name that stopped
 * matching would leave the cases below running against the shipped value, where
 * they would either take that long to go green or pass without ever reaching the
 * bound they exist to hold.
 */
function proxyWithConstants(overrides) {
    let patched = fs.readFileSync(PROXY, 'utf8');
    for (const [name, value] of Object.entries(overrides)) {
        const before = patched;
        patched = patched.replace(
            new RegExp(`^const ${name} = [\\d_]+;$`, 'm'),
            `const ${name} = ${value};`,
        );
        assert.notStrictEqual(
            patched, before,
            `${name} is no longer a top-level literal in dns-proxy.js, so the cases below would ` +
                'run against whatever it is now and prove nothing about the bound it names',
        );
    }
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'dns-proxy-'));
    const copy = path.join(dir, 'dns-proxy.js');
    fs.writeFileSync(copy, patched);
    const loaded = require(copy);
    // Gone the moment it has been evaluated: the module reads nothing from disk
    // after load, and a temp directory per run adds up on a workstation.
    fs.rmSync(dir, { recursive: true, force: true });
    return loaded;
}

/** Issues a proxied GET with the Proxy-Authorization header set verbatim. */
function proxiedGetRaw(proxyPort, targetUrl, headerValue) {
    return new Promise((resolve, reject) => {
        const headers = headerValue === '' ? {} : { 'proxy-authorization': headerValue };
        const req = http.request({ host: '127.0.0.1', port: proxyPort, path: targetUrl, headers, agent: false }, (res) => {
            res.resume();
            res.on('end', () => resolve({ status: res.statusCode }));
        });
        req.on('error', reject);
        req.end();
    });
}

/** Issues a proxied plain-HTTP GET, optionally authenticated. */
function proxiedGet(proxyPort, targetUrl, credentials, extraHeaders = {}) {
    return new Promise((resolve, reject) => {
        const headers = { ...extraHeaders };
        if (credentials) {
            headers['proxy-authorization'] = `Basic ${Buffer.from(credentials).toString('base64')}`;
        }
        const req = http.request({ host: '127.0.0.1', port: proxyPort, path: targetUrl, headers, agent: false }, (res) => {
            let body = '';
            res.on('data', (chunk) => (body += chunk));
            res.on('end', () => resolve({ status: res.statusCode, headers: res.headers, body }));
        });
        req.on('error', reject);
        req.end();
    });
}

async function main() {
    recordingListen = true;
    const env = await start(log).finally(() => {
        recordingListen = false;
        net.Server.prototype.listen = realListen;
    });
    assert.deepStrictEqual(
        listenHosts, ['127.0.0.1'],
        `dns-proxy must listen only on 127.0.0.1, got ${JSON.stringify(listenHosts)}`,
    );
    assert.ok(env.HTTPS_PROXY, 'proxy failed to bind; nothing else here is meaningful');

    const proxy = new URL(env.HTTPS_PROXY);
    const proxyPort = Number(proxy.port);
    const goodCredentials = `${proxy.username}:${decodeURIComponent(proxy.password)}`;

    const origin = originServer();
    const originPort = await listen(origin);
    // The echo sockets need their own error handler: these tests deliberately
    // RST the client, and a bare socket.pipe(socket) would die of the
    // ECONNRESET that arrives here -- a crash in the harness, mistakable for a
    // crash in the proxy.
    // Tracked so teardown can close them: the abort tests deliberately leave the
    // proxy's upstream leg open, and server.close() waits on live connections,
    // which would hang this script after every assertion had already passed.
    const echoSockets = new Set();
    const echoHandler = (socket) => {
        echoSockets.add(socket);
        socket.on('close', () => echoSockets.delete(socket));
        socket.on('error', () => {});
        socket.pipe(socket);
    };
    const echo = net.createServer(echoHandler);
    const echoPort = await listen(echo);

    // The four env vars must agree; a client that reads http_proxy and one that
    // reads HTTPS_PROXY have to end up at the same credentials.
    for (const key of ['HTTP_PROXY', 'HTTPS_PROXY', 'http_proxy', 'https_proxy']) {
        assert.strictEqual(env[key], env.HTTPS_PROXY, `${key} disagrees with HTTPS_PROXY`);
    }
    assert.ok(proxy.username && proxy.password, 'proxy URL carries no credentials');

    // --- plain HTTP -------------------------------------------------------
    const anonymous = await proxiedGet(proxyPort, `http://127.0.0.1:${originPort}/`);
    assert.strictEqual(anonymous.status, 407, 'unauthenticated HTTP was not rejected');
    assert.match(anonymous.headers['proxy-authenticate'] || '', /^Basic /, 'no Basic challenge on 407');

    const wrongToken = await proxiedGet(proxyPort, `http://127.0.0.1:${originPort}/`, 'vscodroid:not-the-token');
    assert.strictEqual(wrongToken.status, 407, 'a wrong token was accepted');

    // The plain 407 has to close the connection, and for a different reason
    // than the CONNECT one below: the request body is never read, so the socket
    // stays in Node's request phase, where the header sweep no longer reaches it
    // and only requestTimeout's 300 s default is left. Complete headers, a
    // declared body and one byte every couple of seconds then hold a slot for as
    // long as the peer likes, out of a cap of 128 shared with git, npm and the
    // gallery. Sending nothing after the headers is not the case that matters:
    // keepAliveTimeout collects that one at 6 s either way.
    const heldOpen = await new Promise((resolve, reject) => {
        const t0 = process.hrtime.bigint();
        const socket = net.connect(proxyPort, '127.0.0.1', () => {
            socket.write(
                `POST http://127.0.0.1:${originPort}/ HTTP/1.1\r\nHost: 127.0.0.1:${originPort}\r\n` +
                    'Content-Length: 1000000\r\n\r\n',
            );
            // Inside the 5 s keep-alive window, so each byte resets the only
            // timer that would otherwise reclaim the socket.
            const dribble = setInterval(() => !socket.destroyed && socket.write('x'), 500);
            socket.on('close', () => clearInterval(dribble));
        });
        let received = '';
        socket.on('data', (chunk) => (received += chunk));
        socket.on('error', reject);
        socket.on('close', () =>
            resolve({ received, ms: Number(process.hrtime.bigint() - t0) / 1e6 }));
        // A wall-clock timer, not socket.setTimeout: that one measures
        // inactivity, and the dribble above is activity, so it would never fire
        // in exactly the case this is here to catch.
        setTimeout(() => {
            socket.destroy();
            resolve({ received, ms: Infinity });
        }, 4000).unref();
    });
    assert.match(heldOpen.received, /^HTTP\/1\.1 407 /, `the dribbling peer was not challenged: ${heldOpen.received}`);
    assert.match(
        heldOpen.received,
        /Connection: close/i,
        `the plain 407 omits "Connection: close": ${heldOpen.received}`,
    );
    assert.ok(
        heldOpen.ms < 1000,
        `an unauthenticated peer still held its connection ${heldOpen.ms} ms after the 407, so ` +
            'it can hold one of 128 slots indefinitely by dribbling a body nothing reads',
    );

    const authenticated = await proxiedGet(proxyPort, `http://127.0.0.1:${originPort}/`, goodCredentials);
    assert.strictEqual(authenticated.status, 200, 'a correct token was rejected');

    // RFC 7235 makes the scheme case-insensitive. A client that sends "basic"
    // is conforming, and the one binary here that cannot be inspected -- the
    // Claude Code CLI -- is exactly where that would surface as a mystery 407.
    const lowercased = await rawExchange(
        proxyPort,
        `GET http://127.0.0.1:${originPort}/ HTTP/1.1\r\nHost: 127.0.0.1:${originPort}\r\n` +
            `proxy-authorization: basic ${Buffer.from(goodCredentials).toString('base64')}\r\n\r\n`,
    );
    assert.match(lowercased, /^HTTP\/1\.1 200 /, `a lowercase "basic" scheme was rejected: ${lowercased}`);

    // Node keeps the first proxy-authorization header and discards the rest, so
    // a junk header cannot be used to shadow a valid one appended after it.
    const duplicated = await rawExchange(
        proxyPort,
        `GET http://127.0.0.1:${originPort}/ HTTP/1.1\r\nHost: 127.0.0.1:${originPort}\r\n` +
            `Proxy-Authorization: Basic ${Buffer.from('vscodroid:wrong').toString('base64')}\r\n` +
            `Proxy-Authorization: Basic ${Buffer.from(goodCredentials).toString('base64')}\r\n\r\n`,
    );
    assert.match(duplicated, /^HTTP\/1\.1 407 /, `a duplicated header slipped a bad credential through: ${duplicated}`);

    // A header that is not Basic at all must not reach timingSafeEqual.
    for (const malformed of ['', 'Basic', 'Bearer abc', 'Basic !!!!', 'Basic']) {
        const rejected = await proxiedGetRaw(proxyPort, `http://127.0.0.1:${originPort}/`, malformed);
        assert.strictEqual(rejected.status, 407, `malformed credential "${malformed}" was not rejected`);
    }

    // The credential authenticates the client to the proxy and must not travel
    // any further; forwarding it would hand the device's token to every origin.
    const seenByOrigin = JSON.parse(authenticated.body);
    assert.ok(
        !('proxy-authorization' in seenByOrigin),
        'the proxy leaked Proxy-Authorization upstream: ' + JSON.stringify(seenByOrigin),
    );

    // Proxy-Connection stops here too, by the same argument. It is the
    // non-standard hop-by-hop cousin of Connection that older clients still send,
    // and it was forwarded to the origin while the reasoning beside the line that
    // dropped the credential explained why such a header must not be. Sent
    // explicitly rather than hoped for: no client in the suite sends it by
    // itself, so without this the header never reaches the proxy at all and the
    // assertion would hold over nothing.
    const hopByHop = await proxiedGet(
        proxyPort, `http://127.0.0.1:${originPort}/`, goodCredentials,
        { 'proxy-connection': 'Keep-Alive' },
    );
    assert.strictEqual(hopByHop.status, 200, 'a request carrying Proxy-Connection was rejected');
    const hopSeen = JSON.parse(hopByHop.body);
    assert.ok(
        !('proxy-connection' in hopSeen),
        'the proxy forwarded Proxy-Connection upstream: ' + JSON.stringify(hopSeen),
    );

    // --- the forwarding leg has to honour the scheme it was given ---------
    //
    // Asserted at the wire rather than against a TLS origin, which would need a
    // certificate this harness has no way to mint. What the origin sees is
    // enough to tell the two apart with no ambiguity: a TLS client opens with a
    // handshake record, 0x16 then the 0x03 of its version, and a plain client
    // opens with the method. So a recorder that keeps the first bytes and then
    // hangs up answers the only question that matters, which is what the proxy
    // decided to speak.
    //
    // The bug this pins: the leg called http.request for every absolute URI and
    // defaulted the port to 80, so an https:// request went out in cleartext
    // carrying any Authorization header the client had set. It answered 200
    // through a plaintext origin, which is why nothing caught it; against a real
    // origin it surfaced only as GitHub's 301 back to TLS.
    const firstBytes = [];
    const recorder = net.createServer((socket) => {
        socket.once('data', (chunk) => {
            firstBytes.push(chunk);
            socket.destroy();
        });
        socket.on('error', () => {});
    });
    const recorderPort = await listen(recorder);

    const overTls = await proxiedGet(proxyPort, `https://127.0.0.1:${recorderPort}/`, goodCredentials);
    assert.strictEqual(firstBytes.length, 1, 'an https:// request never reached the origin');
    assert.ok(
        firstBytes[0][0] === 0x16 && firstBytes[0][1] === 0x03,
        'an https:// request was forwarded in cleartext: the origin\'s first bytes were ' +
            JSON.stringify(firstBytes[0].subarray(0, 16).toString('latin1')),
    );
    // The recorder cannot complete a handshake, so the leg must fail closed
    // through the existing upstream error path rather than throwing, which in
    // this process would take the editor server with it.
    assert.strictEqual(overTls.status, 502, `a failed TLS handshake did not become a 502: ${overTls.status}`);

    // The other half of the same decision: http:// must still be plain, or the
    // fix for the above would have broken every ordinary forward.
    firstBytes.length = 0;
    await proxiedGet(proxyPort, `http://127.0.0.1:${recorderPort}/`, goodCredentials);
    assert.strictEqual(firstBytes.length, 1, 'an http:// request never reached the origin');
    assert.ok(
        firstBytes[0].subarray(0, 4).toString('latin1') === 'GET ',
        'an http:// request was not forwarded as plain HTTP: ' +
            JSON.stringify(firstBytes[0].subarray(0, 16).toString('latin1')),
    );

    // A scheme this proxy cannot speak is refused rather than guessed at.
    // Forwarding it as HTTP is how https came to be downgraded in the first
    // place, so the branch fails instead of picking a default.
    firstBytes.length = 0;
    const unknownScheme = await proxiedGet(proxyPort, `ftp://127.0.0.1:${recorderPort}/`, goodCredentials);
    assert.strictEqual(unknownScheme.status, 400, 'an unsupported scheme was not refused');
    assert.strictEqual(firstBytes.length, 0, 'an unsupported scheme was dialled anyway');

    // And the name the origin is checked against comes from the URI, not from
    // the client. Node takes SNI off the OUTGOING Host header, so forwarding the
    // client's verbatim let it name the certificate the origin would be
    // validated for: measured before this was fixed, a Host of `evil.example`
    // put that name in the ClientHello for a socket dialled at 127.0.0.1, and
    // the `IP:port` Host that http.request generates for an absolute URI sent no
    // server name at all, which an SNI-keyed origin answers with the wrong
    // certificate or with nothing.
    firstBytes.length = 0;
    await rawExchange(
        proxyPort,
        `GET https://localhost:${recorderPort}/ HTTP/1.1\r\nHost: evil.example\r\n` +
            `Proxy-Authorization: Basic ${Buffer.from(goodCredentials).toString('base64')}\r\n\r\n`,
    );
    assert.strictEqual(firstBytes.length, 1, 'the named https origin was never dialled');
    assert.strictEqual(
        serverNameIn(firstBytes[0]), 'localhost',
        'the client\'s Host header decided which certificate the origin is checked against',
    );

    // --- CONNECT ----------------------------------------------------------
    const connectHead = `CONNECT 127.0.0.1:${echoPort} HTTP/1.1\r\nHost: 127.0.0.1:${echoPort}\r\n`;

    const anonymousTunnel = await rawExchange(proxyPort, `${connectHead}\r\n`);
    assert.match(anonymousTunnel, /^HTTP\/1\.1 407 /, `unauthenticated CONNECT was not rejected: ${anonymousTunnel}`);
    assert.match(anonymousTunnel, /Proxy-Authenticate: Basic /, 'no Basic challenge on the CONNECT 407');

    // git does not send Basic preemptively: http.proxyAuthMethod defaults to
    // anyauth, so it expects the 407 and retries the CONNECT. Because the
    // challenge is written with end(), the socket is already closing, and
    // without this header the client retries onto a dead socket and reports
    // "Proxy CONNECT aborted" -- an error that names neither the proxy nor the
    // token. Every client that authenticates preemptively passes the tests
    // above whether or not this header is present, so this assertion is the
    // only thing standing between git-over-HTTPS and a silent regression.
    assert.match(
        anonymousTunnel,
        /Connection: close/i,
        `the CONNECT 407 omits "Connection: close"; challenge-response clients such as git will abort: ${anonymousTunnel}`,
    );

    const badTunnel = await rawExchange(
        proxyPort,
        `${connectHead}Proxy-Authorization: Basic ${Buffer.from('vscodroid:wrong').toString('base64')}\r\n\r\n`,
    );
    assert.match(badTunnel, /^HTTP\/1\.1 407 /, 'a wrong token opened a tunnel');

    const goodTunnel = await rawExchange(
        proxyPort,
        `${connectHead}Proxy-Authorization: Basic ${Buffer.from(goodCredentials).toString('base64')}\r\n\r\n`,
    );
    assert.match(goodTunnel, /^HTTP\/1\.1 200 /, `a correct token was refused a tunnel: ${goodTunnel}`);

    // The header text above only proves the proxy said it would close. This
    // proves it did: a challenge-response client retries on this connection, and
    // if the FIN never arrives it waits on a socket that is already gone.
    const closed = await rawExchangeUntilClose(proxyPort, `${connectHead}\r\n`);
    assert.match(closed.received, /^HTTP\/1\.1 407 /, 'unauthenticated CONNECT was not rejected');
    assert.ok(closed.sawFin, 'the proxy announced Connection: close but never closed the connection');

    // --- IPv6 literals ----------------------------------------------------
    // Both legs, because they had different bugs. The parser reports an IPv6
    // hostname with its brackets, and every socket call here wants it without:
    // the plain-HTTP leg passed the bracketed form to DNS and came back 502
    // with ENOTFOUND naming an address, while the CONNECT leg had already
    // learned to strip. Skipped where the loopback has no IPv6.
    const origin6 = originServer();
    const origin6Port = await new Promise((resolve) => {
        origin6.once('error', () => resolve(null));
        origin6.listen(0, '::1', () => resolve(origin6.address().port));
    });
    if (origin6Port) {
        const viaLiteral = await proxiedGet(proxyPort, `http://[::1]:${origin6Port}/`, goodCredentials);
        assert.strictEqual(viaLiteral.status, 200, 'a plain-HTTP request to an IPv6 literal was not forwarded');
        origin6.close();
    } else {
        console.log('note -- no IPv6 loopback here, skipped the plain-HTTP IPv6 case');
    }

    // "[::1]:443".split(':') yields ["[", "", "1]", "443"], so the pre-parser
    // form dialled a host named "[". Skipped where the loopback has no IPv6.
    const echo6 = net.createServer(echoHandler);
    const echo6Port = await new Promise((resolve) => {
        echo6.once('error', () => resolve(null));
        echo6.listen(0, '::1', () => resolve(echo6.address().port));
    });
    if (echo6Port) {
        const tunnel6 = await rawExchange(
            proxyPort,
            `CONNECT [::1]:${echo6Port} HTTP/1.1\r\nHost: [::1]:${echo6Port}\r\n` +
                `Proxy-Authorization: Basic ${Buffer.from(goodCredentials).toString('base64')}\r\n\r\n`,
        );
        assert.match(tunnel6, /^HTTP\/1\.1 200 /, `an IPv6 CONNECT target was refused: ${tunnel6}`);
        echo6.close();
    } else {
        console.log('note -- no IPv6 loopback here, skipped the IPv6 CONNECT case');
    }

    // A URL parser normalises away a port that matches the scheme default, so
    // reading the port back from it turns "host:80" into an empty string and
    // then, via `|| 443`, into a dial to the wrong port entirely. The port must
    // come from the raw target text. Only 80 can trigger this, so the check
    // needs port 80 to be closed here to be meaningful.
    const port80Closed = await new Promise((resolve) => {
        const probe = net.connect(80, '127.0.0.1');
        probe.on('connect', () => {
            probe.destroy();
            resolve(false);
        });
        probe.on('error', () => resolve(true));
    });
    if (port80Closed) {
        const before = logLines.length;
        await rawExchange(
            proxyPort,
            `CONNECT 127.0.0.1:80 HTTP/1.1\r\nHost: 127.0.0.1:80\r\n` +
                `Proxy-Authorization: Basic ${Buffer.from(goodCredentials).toString('base64')}\r\n\r\n`,
        );
        const logged = logLines.slice(before).join('\n');
        assert.match(
            logged,
            /CONNECT 127\.0\.0\.1:80 failed/,
            `a CONNECT to port 80 was not dialled on port 80: ${logged || '(nothing logged)'}`,
        );
    } else {
        console.log('note -- something is listening on port 80 here, skipped the default-port case');
    }

    // A port outside the valid range used to reach net.connect and throw
    // ERR_SOCKET_BAD_PORT synchronously, taking down whichever process holds the
    // listener. That is now the editor server, not the bootstrap that forks it.
    const badPort = await rawExchange(
        proxyPort,
        `CONNECT example.com:99999999 HTTP/1.1\r\nHost: example.com\r\n` +
            `Proxy-Authorization: Basic ${Buffer.from(goodCredentials).toString('base64')}\r\n\r\n`,
    );
    assert.match(badPort, /^HTTP\/1\.1 400 /, `a malformed CONNECT target was not rejected: ${badPort}`);

    // --- an origin that dies after the tunnel is up -----------------------
    // The upstream error handler is registered once and lives for the whole
    // tunnel, so a failure AFTER the 200 used to be answered with a 502 written
    // into the tunnelled byte stream. For a TLS session those 47 bytes are read
    // as a record with content type 0x48 ('H'), so the client reports a
    // protocol failure rather than the reset that actually happened, turning
    // a retryable error into one that is not.
    //
    // A clean close does not reproduce it: the proxy sees 'end', not 'error'.
    // It takes an RST, which is the routine case on a mobile network.
    const rude = net.createServer((socket) => {
        socket.on('error', () => {});
        socket.write('HELLO');
        setTimeout(() => socket.resetAndDestroy(), 50);
    });
    const rudePort = await listen(rude);
    const beforeRude = logLines.length;
    const afterEstablished = await new Promise((resolve) => {
        const socket = net.connect(proxyPort, '127.0.0.1', () => {
            socket.write(
                `CONNECT 127.0.0.1:${rudePort} HTTP/1.1\r\nHost: 127.0.0.1:${rudePort}\r\n` +
                    `Proxy-Authorization: Basic ${Buffer.from(goodCredentials).toString('base64')}\r\n\r\n`,
            );
        });
        let received = '';
        socket.on('data', (chunk) => (received += chunk));
        socket.on('error', () => resolve(received));
        socket.on('close', () => resolve(received));
        socket.setTimeout(3000, () => {
            socket.destroy();
            resolve(received);
        });
    });
    assert.match(afterEstablished, /^HTTP\/1\.1 200 /, `the tunnel was never established: ${afterEstablished}`);
    assert.ok(
        afterEstablished.includes('HELLO'),
        `the origin's bytes never reached the client, so this proves nothing: ${afterEstablished}`,
    );
    assert.ok(
        !/HTTP\/1\.1 5\d\d/.test(afterEstablished.slice('HTTP/1.1 200 Connection Established\r\n\r\n'.length)),
        `a status line was written into an established tunnel: ${JSON.stringify(afterEstablished)}`,
    );
    // The failure still has to be diagnosable; silencing it would satisfy the
    // assertion above just as well.
    assert.match(
        logLines.slice(beforeRude).join('\n'),
        /CONNECT 127\.0\.0\.1:\d+ tunnel broke/,
        `a tunnel that broke mid-session said nothing: ${logLines.slice(beforeRude).join('\n') || '(nothing logged)'}`,
    );
    rude.close();

    // --- a client that walks away mid-flight ------------------------------
    // The error listeners in both handlers exist so an aborted client cannot
    // raise an unhandled 'error' and take the editor server down with it: the
    // listener is preloaded into that process, not into the bootstrap.
    //
    // Aborting has to be done carefully to exercise them at all. A destroy()
    // issued after the write has drained closes the connection cleanly, and a
    // clean close reaches the proxy as 'end', never 'error' -- an earlier
    // version of this test did exactly that and passed with every listener
    // deleted. Leaving unread data in the receive buffer at close turns the
    // FIN into an RST, which is what the proxy sees as an error on a socket it
    // is still writing to.
    const abortMidTunnel = () =>
        new Promise((resolve) => {
            const socket = net.connect(proxyPort, '127.0.0.1', () => {
                socket.write(
                    `${connectHead}Proxy-Authorization: Basic ${Buffer.from(goodCredentials).toString('base64')}\r\n\r\n`,
                );
            });
            let armed = false;
            socket.on('data', () => {
                if (armed) return;
                armed = true;
                // Flood the echo server, then vanish without reading a byte of
                // what comes back.
                socket.write('x'.repeat(1 << 20));
                setImmediate(() => {
                    socket.resume = () => {};
                    socket.destroy();
                    resolve();
                });
            });
            socket.on('error', resolve);
            socket.setTimeout(3000, () => {
                socket.destroy();
                resolve();
            });
        });

    const abortMidResponse = () =>
        new Promise((resolve) => {
            const socket = net.connect(proxyPort, '127.0.0.1', () => {
                socket.write(
                    `GET http://127.0.0.1:${originPort}/big HTTP/1.1\r\nHost: x\r\n` +
                        `Proxy-Authorization: Basic ${Buffer.from(goodCredentials).toString('base64')}\r\n\r\n`,
                );
            });
            socket.on('data', () => socket.destroy());
            socket.on('error', resolve);
            socket.on('close', resolve);
            socket.setTimeout(3000, () => {
                socket.destroy();
                resolve();
            });
        });

    await abortMidTunnel();
    await abortMidResponse();

    // If either abort had killed the proxy, this would not answer.
    const stillAlive = await proxiedGet(proxyPort, `http://127.0.0.1:${originPort}/`, goodCredentials);
    assert.strictEqual(stillAlive.status, 200, 'the proxy died after a client aborted mid-transfer');

    // --- an origin that dies mid-body ------------------------------------
    // The other half of the same abort: the client behaves and the origin goes
    // away, which on a mobile network is the ordinary case. Node raises that on
    // the response object, not on the request the plain leg's error handler
    // watches, so it has to be caught there and it has to tear the client leg
    // down rather than finish it. Both wrong answers are quiet: with no handler
    // the pipe never reaches 'end' and the client waits forever, and with end()
    // the terminating chunk goes out and a half-downloaded tarball reads as a
    // complete 200.
    const dyingOrigin = net.createServer((sock) =>
        sock.once('data', () => {
            sock.write('HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nSHORT\r\n');
            setTimeout(() => sock.destroy(), 50);
        }));
    const dyingPort = await listen(dyingOrigin);
    const truncated = await new Promise((resolve) => {
        const req = http.request({
            host: '127.0.0.1', port: proxyPort, path: `http://127.0.0.1:${dyingPort}/x`, agent: false,
            headers: { 'proxy-authorization': `Basic ${Buffer.from(goodCredentials).toString('base64')}` },
        }, (res) => {
            let body = '';
            res.on('data', (chunk) => (body += chunk));
            res.on('end', () => resolve({ outcome: 'end', body, complete: res.complete }));
            res.on('error', (err) => resolve({ outcome: `error:${err.code || err.message}` }));
        });
        req.on('error', (err) => resolve({ outcome: `error:${err.code || err.message}` }));
        req.end();
        setTimeout(() => {
            req.destroy();
            resolve({ outcome: 'hung' });
        }, 4000).unref();
    });
    dyingOrigin.close();
    assert.ok(
        truncated.outcome.startsWith('error:'),
        truncated.outcome === 'hung'
            ? 'an origin that died mid-body left the client waiting with no error and no end, ' +
                'holding both legs for as long as the client is willing to wait'
            : `a truncated body was framed as a complete response (complete=${truncated.complete}, ` +
                `body=${JSON.stringify(truncated.body)}), so a half-downloaded file reads as whole`,
    );

    // --- an origin that answers a status the proxy cannot relay -----------
    // Node's client accepts `HTTP/1.1 099` and its server refuses to write it
    // (ERR_HTTP_INVALID_STATUS_CODE for anything under 100). The throw leaves the
    // origin's response handler, which nothing catches, and this process is the
    // editor server: one hostile origin ended the whole editor. A 502 is what the
    // client is owed, and the proxy has to keep answering afterwards.
    const oddStatusOrigin = net.createServer((sock) => {
        sock.on('error', () => {});
        sock.once('data', () =>
            sock.end('HTTP/1.1 099 Odd\r\nContent-Length: 0\r\nConnection: close\r\n\r\n'));
    });
    const oddStatusPort = await listen(oddStatusOrigin);
    const beforeOdd = logLines.length;
    const odd = await Promise.race([
        proxiedGet(proxyPort, `http://127.0.0.1:${oddStatusPort}/`, goodCredentials),
        new Promise((resolve) => {
            setTimeout(() => resolve({ status: 'nothing at all within 2000 ms' }), 2000).unref();
        }),
    ]);
    oddStatusOrigin.close();
    assert.strictEqual(
        odd.status, 502,
        `an origin answering HTTP/1.1 099 got the client ${odd.status}, not the 502 that names a bad upstream`,
    );
    assert.match(
        logLines.slice(beforeOdd).join('\n'),
        /cannot relay/,
        'a status the proxy could not relay was not logged',
    );
    const afterOdd = await proxiedGet(proxyPort, `http://127.0.0.1:${originPort}/`, goodCredentials);
    assert.strictEqual(afterOdd.status, 200, 'the proxy stopped answering after an origin sent a status it cannot relay');

    // --- an origin that switches protocols nobody asked for ---------------
    // A 101 does not reach the response callback at all. Node routes an upgrade
    // response to the request's own 'upgrade' event, and when nothing listens
    // for that it destroys the socket without raising anything: measured on node
    // v22.23.2 against an origin that answers an ordinary GET with a 101, the
    // request object gets 'close' and no 'error', so the leg's error handler
    // never runs either. Both wrong answers are silent, and the one that was
    // shipped is the quieter: `res` is neither written nor ended, so the client
    // waits with no status and no error while a socket stays held at each end,
    // and the setup bound cannot collect them because destroying a socket takes
    // its timer with it.
    //
    // A plain GET on purpose. A client that asks to upgrade is served by the
    // upgrade leg further down; this is the origin volunteering a switch the
    // client never requested, which is the case no handler was watching.
    const switchingOrigin = net.createServer((sock) => {
        sock.on('error', () => {});
        sock.once('data', () =>
            sock.write('HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n'));
    });
    const switchingPort = await listen(switchingOrigin);
    const beforeSwitch = logLines.length;
    const switched = await Promise.race([
        proxiedGet(proxyPort, `http://127.0.0.1:${switchingPort}/`, goodCredentials),
        // The unanswered leg has no bound left on it, so an assertion that
        // simply waits for the status is a hang for whoever runs this rather
        // than a failure with a name. Unref'd, so it cannot hold the process
        // open once the real answer wins the race.
        new Promise((resolve) => {
            setTimeout(() => resolve({ status: 'nothing at all within 2000 ms' }), 2000).unref();
        }),
    ]);
    switchingOrigin.close();
    assert.strictEqual(
        switched.status, 502,
        `an origin that answered a plain GET with 101 got the client ${switched.status}; ` +
            'Node destroys that socket without an error, so the leg answers nothing at all and ' +
            'both descriptors stay held for as long as the client is willing to wait',
    );
    // Silencing it would satisfy the assertion above just as well, and a 502
    // with nothing behind it is indistinguishable from a refused dial.
    assert.match(
        logLines.slice(beforeSwitch).join('\n'),
        /switched protocols/,
        `an origin that switched protocols uninvited said nothing: ` +
            `${logLines.slice(beforeSwitch).join('\n') || '(nothing logged)'}`,
    );

    // --- a rejected CONNECT must not pin a descriptor ---------------------
    // The response text is identical whether or not the socket is released, so
    // this is the one case in the file that has to be asserted by counting.
    // http.Server builds its sockets with allowHalfOpen, so end() sends our FIN
    // and waits for a peer FIN that a client with no interest in replying never
    // sends; and no HTTP timeout governs a socket once 'connect' has fired. A
    // co-installed app could otherwise hold descriptors in this process for
    // free, without a token and without a single line in the log.
    //
    // _getActiveHandles is private, and used deliberately: both ends live in
    // this process, so it is the only vantage point that sees the server side
    // at all.
    const liveSockets = () =>
        process._getActiveHandles().filter((h) => h.constructor && h.constructor.name === 'Socket' && !h.destroyed)
            .length;

    const PROBES = 40;
    const baseline = liveSockets();
    const probes = [];
    for (let i = 0; i < PROBES; i++) {
        await new Promise((resolve) => {
            const socket = net.connect(proxyPort, '127.0.0.1', () => {
                socket.write(`${connectHead}\r\n`);
                probes.push(socket);
                resolve();
            });
            socket.on('error', resolve);
        });
    }
    await new Promise((resolve) => setTimeout(resolve, 500));

    // Every probe still holds its own client socket on purpose -- a peer that
    // hangs up is exactly the case that already worked. What must not survive
    // is the server's half.
    const held = liveSockets() - baseline - probes.length;
    assert.ok(
        held <= 0,
        `${held} of ${PROBES} rejected CONNECTs left a server-side socket pinned; ` +
            'end() without a release leaves them half-open and nothing reaps them',
    );
    probes.forEach((socket) => socket.destroy());

    // --- ws:// through the proxy -------------------------------------------
    // An upgrade request reaches the server on its own event, and Node closes
    // the connection outright when nothing is listening for it: a client dialling
    // ws:// was dropped with no status at all, while wss:// worked because it
    // goes through CONNECT. HTTP_PROXY reaches the whole editor server and every
    // terminal, so that was ordinary tools rather than only the CLI this proxy
    // exists for.
    const wsOrigin = http.createServer((req, res) => {
        res.writeHead(426).end();
    });
    // Recorded so the hop-by-hop rule can be asked of this leg too: it builds the
    // forwarded request head by hand, out of rawHeaders, rather than handing an
    // object to http.request, so the two legs strip headers in two different
    // places and drifted apart once already.
    let wsSeen = null;
    wsOrigin.on('upgrade', (req, socket) => {
        wsSeen = req.headers;
        if (req.headers.host !== `127.0.0.1:${wsPort}`) {
            socket.end('HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n');
            return;
        }
        socket.write(
            'HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n',
        );
        socket.on('error', () => {});
        socket.pipe(socket);
    });
    const wsPort = await listen(wsOrigin);
    const upgraded = await new Promise((resolve) => {
        const socket = net.connect(proxyPort, '127.0.0.1', () => {
            // Sent as latin1, which is the encoding a header block is bytes in.
            // The cookie below carries 0xE9, and with the default encoding this
            // client would put two bytes on the wire for it, so the byte
            // assertion after the handshake would be measuring the harness
            // rather than the proxy.
            socket.write(Buffer.from(
                `GET http://127.0.0.1:${wsPort}/socket HTTP/1.1\r\nHost: 127.0.0.1:${proxyPort}\r\n` +
                    `Upgrade: websocket\r\nConnection: Upgrade\r\n` +
                    `Cookie: session=\xe9\r\n` +
                    `Proxy-Connection: Keep-Alive\r\n` +
                    `Proxy-Authorization: Basic ${Buffer.from(goodCredentials).toString('base64')}\r\n\r\n`,
                'latin1',
            ));
        });
        let received = '';
        socket.on('data', (chunk) => {
            received += chunk;
            // The 101 first, then a byte of our own back through the tunnel, so
            // this cannot pass on a handshake that is relayed and then spliced to
            // nothing.
            if (received.includes('\r\n\r\n') && !received.endsWith('\r\n\r\n')) {
                socket.destroy();
                resolve(received);
            } else if (received.includes('\r\n\r\n')) {
                socket.write('ping');
            }
        });
        socket.on('error', () => resolve(received));
        socket.on('close', () => resolve(received));
        socket.setTimeout(3000, () => {
            socket.destroy();
            resolve(received);
        });
    });
    assert.match(
        upgraded,
        /^HTTP\/1\.1 101 /,
        `a ws:// upgrade through the proxy was not relayed: ${JSON.stringify(upgraded)}`,
    );
    assert.ok(
        upgraded.includes('ping'),
        `the upgrade was answered but the sockets were never spliced: ${JSON.stringify(upgraded)}`,
    );
    assert.ok(wsSeen, 'the upgrade never reached the origin, so its headers were never compared');
    assert.strictEqual(wsSeen.host, `127.0.0.1:${wsPort}`);
    for (const header of ['proxy-authorization', 'proxy-connection']) {
        assert.ok(
            !(header in wsSeen),
            `the upgrade leg forwarded ${header} to the origin: ${JSON.stringify(wsSeen)}`,
        );
    }

    // And the head has to reach the origin as the bytes the client sent. This
    // leg rebuilds it out of rawHeaders, which Node hands back as latin1: one
    // char per byte, so 0xE9 is U+00E9. Written back with the default encoding
    // that char becomes the two bytes 0xC3 0xA9, and a cookie, a
    // Sec-WebSocket-Protocol or any signed value carrying a byte above 0x7F
    // arrives altered. The handshake is then rejected by the origin with
    // nothing anywhere naming a proxy. Asserted at the byte because both
    // spellings print identically, and read back through latin1 for the same
    // reason it is written that way.
    assert.strictEqual(
        Buffer.from(wsSeen.cookie || '', 'latin1').toString('hex'),
        Buffer.from('session=\xe9', 'latin1').toString('hex'),
        `the upgrade leg re-encoded the request head: the origin read Cookie as ` +
            `${JSON.stringify(Buffer.from(wsSeen.cookie || '', 'latin1').toString('hex'))}`,
    );

    // And the credential still stops at the proxy on this leg too.
    const anonymousUpgrade = await rawExchange(
        proxyPort,
        `GET http://127.0.0.1:${wsPort}/socket HTTP/1.1\r\nHost: 127.0.0.1:${wsPort}\r\n` +
            `Upgrade: websocket\r\nConnection: Upgrade\r\n\r\n`,
    );
    assert.match(
        anonymousUpgrade,
        /^HTTP\/1\.1 407 /,
        `an unauthenticated ws:// upgrade was tunnelled: ${anonymousUpgrade}`,
    );

    // The scheme rule reaches this leg too, and it was the one left out of it.
    // An https:// upgrade used to be dialled on 443 and then written in the
    // clear, taking any Authorization header in the request head with it, and
    // wss:// fell to port 80 for the same reason. Asserted at the recorder,
    // where a byte reaching the origin at all is the failure.
    for (const scheme of ['https', 'wss']) {
        firstBytes.length = 0;
        const refused = await rawExchange(
            proxyPort,
            `GET ${scheme}://127.0.0.1:${recorderPort}/socket HTTP/1.1\r\n` +
                `Host: 127.0.0.1:${recorderPort}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n` +
                `Authorization: Bearer not-for-the-wire\r\n` +
                `Proxy-Authorization: Basic ${Buffer.from(goodCredentials).toString('base64')}\r\n\r\n`,
        );
        assert.match(
            refused, /^HTTP\/1\.1 400 /,
            `a ${scheme}:// upgrade was not refused: ${refused}`,
        );
        assert.strictEqual(
            firstBytes.length, 0,
            `a ${scheme}:// upgrade reached the origin in the clear: ` +
                JSON.stringify(firstBytes.map((b) => b.subarray(0, 40).toString('latin1'))),
        );
    }
    wsOrigin.close();

    // --- self-loop requests targeting this proxy are refused --------------
    // Pointing the proxy back at its own listener through loopback would
    // consume two sockets per hop until the connection cap is exhausted.
    for (const host of ['127.0.0.1', 'localhost', 'sub.localhost', 'sub.localhost.']) {
        const selfHttp = await proxiedGet(proxyPort, `http://${host}:${proxyPort}/`, goodCredentials);
        assert.strictEqual(
            selfHttp.status, 403,
            `a plain-HTTP self-loop to ${host}:${proxyPort} was not refused: ${selfHttp.status}`,
        );
    }
    for (const authority of [
        `127.0.0.1:${proxyPort}`,
        `localhost:${proxyPort}`,
        `sub.localhost:${proxyPort}`,
        `sub.localhost.:${proxyPort}`,
        `[::1]:${proxyPort}`,
        `[::ffff:127.0.0.1]:${proxyPort}`,
    ]) {
        const selfConnect = await rawExchangeUntilClose(
            proxyPort,
            `CONNECT ${authority} HTTP/1.1\r\nHost: ${authority}\r\n` +
                `Proxy-Authorization: Basic ${Buffer.from(goodCredentials).toString('base64')}\r\n\r\n`,
        );
        assert.match(
            selfConnect.received, /^HTTP\/1\.1 403 /,
            `a CONNECT self-loop to ${authority} was not refused: ${JSON.stringify(selfConnect.received)}`,
        );
        assert.ok(selfConnect.sawFin, `a refused self-loop CONNECT to ${authority} did not close`);
    }
    for (const host of ['127.0.0.1', 'sub.localhost', 'sub.localhost.']) {
        const selfUpgrade = await rawExchangeUntilClose(
            proxyPort,
            `GET http://${host}:${proxyPort}/socket HTTP/1.1\r\nHost: ${host}:${proxyPort}\r\n` +
                `Upgrade: websocket\r\nConnection: Upgrade\r\n` +
                `Proxy-Authorization: Basic ${Buffer.from(goodCredentials).toString('base64')}\r\n\r\n`,
        );
        assert.match(
            selfUpgrade.received, /^HTTP\/1\.1 403 /,
            `an upgrade self-loop to ${host}:${proxyPort} was not refused: ${JSON.stringify(selfUpgrade.received)}`,
        );
        assert.ok(selfUpgrade.sawFin, `a refused self-loop upgrade to ${host}:${proxyPort} did not close`);
    }

    // A non-loopback hostname that resolves via DNS to 127.0.0.1 on the proxy
    // port must also be rejected before connect(2) across all three legs, while
    // resolving the same name to another port remains allowed.
    {
        const origLookup = dns.lookup;
        dns.lookup = function (hostname, options, callback) {
            const opts = typeof options === 'function' ? {} : (options || {});
            const cb = typeof options === 'function' ? options : callback;
            if (hostname === 'loopback.test') {
                if (opts && opts.all) {
                    process.nextTick(() => cb(null, [{ address: '127.0.0.1', family: 4 }]));
                } else {
                    process.nextTick(() => cb(null, '127.0.0.1', 4));
                }
                return;
            }
            return origLookup.apply(this, arguments);
        };
        try {
            const dnsHttp = await proxiedGet(proxyPort, `http://loopback.test:${proxyPort}/`, goodCredentials);
            assert.strictEqual(
                dnsHttp.status, 403,
                `a DNS-resolved loopback plain-HTTP self-loop was not refused: ${dnsHttp.status}`,
            );
            const dnsConnect = await rawExchangeUntilClose(
                proxyPort,
                `CONNECT loopback.test:${proxyPort} HTTP/1.1\r\nHost: loopback.test:${proxyPort}\r\n` +
                    `Proxy-Authorization: Basic ${Buffer.from(goodCredentials).toString('base64')}\r\n\r\n`,
            );
            assert.match(
                dnsConnect.received, /^HTTP\/1\.1 403 /,
                `a DNS-resolved loopback CONNECT self-loop was not refused: ${JSON.stringify(dnsConnect.received)}`,
            );
            assert.ok(dnsConnect.sawFin, 'a refused DNS-resolved CONNECT self-loop did not close');
            const dnsUpgrade = await rawExchangeUntilClose(
                proxyPort,
                `GET http://loopback.test:${proxyPort}/socket HTTP/1.1\r\nHost: loopback.test:${proxyPort}\r\n` +
                    `Upgrade: websocket\r\nConnection: Upgrade\r\n` +
                    `Proxy-Authorization: Basic ${Buffer.from(goodCredentials).toString('base64')}\r\n\r\n`,
            );
            assert.match(
                dnsUpgrade.received, /^HTTP\/1\.1 403 /,
                `a DNS-resolved loopback upgrade self-loop was not refused: ${JSON.stringify(dnsUpgrade.received)}`,
            );
            assert.ok(dnsUpgrade.sawFin, 'a refused DNS-resolved upgrade self-loop did not close');
            const otherPort = await proxiedGet(proxyPort, `http://loopback.test:${originPort}/`, goodCredentials);
            assert.strictEqual(
                otherPort.status, 200,
                `a DNS-resolved loopback host on a non-proxy port was wrongly rejected: ${otherPort.status}`,
            );
        } finally {
            dns.lookup = origLookup;
        }
    }

    // --- 0-byte clean EOF on upgrade returns 502 --------------------------
    // An upstream that accepts TCP and closes cleanly without writing a
    // response status must surface as 502 Bad Gateway rather than an empty
    // EOF on the client socket.
    const emptyUpgradeOrigin = net.createServer((socket) => {
        socket.on('error', () => {});
        socket.once('data', () => socket.end());
    });
    const emptyUpgradePort = await listen(emptyUpgradeOrigin);
    const emptyUpgrade = await rawExchangeUntilClose(
        proxyPort,
        `GET http://127.0.0.1:${emptyUpgradePort}/socket HTTP/1.1\r\nHost: 127.0.0.1:${emptyUpgradePort}\r\n` +
            `Upgrade: websocket\r\nConnection: Upgrade\r\n` +
            `Proxy-Authorization: Basic ${Buffer.from(goodCredentials).toString('base64')}\r\n\r\n`,
    );
    emptyUpgradeOrigin.close();
    assert.match(
        emptyUpgrade.received, /^HTTP\/1\.1 502 /,
        `an upgrade upstream that closed cleanly with 0 bytes gave ${JSON.stringify(emptyUpgrade.received)} instead of 502`,
    );
    assert.ok(emptyUpgrade.sawFin, 'a 502 after 0-byte upgrade EOF did not close');

    // --- TCP keepalive is enabled on established tunnels and upgrades -----
    // Idle timeouts are cleared once a tunnel or upgrade is established, so
    // TCP keepalive is what detects a silently vanished peer on mobile links.
    {
        const origKeepAlive = net.Socket.prototype.setKeepAlive;
        const keepAliveCalls = [];
        net.Socket.prototype.setKeepAlive = function (enable, initialDelay) {
            keepAliveCalls.push({ enable, initialDelay });
            return origKeepAlive.call(this, enable, initialDelay);
        };
        try {
            keepAliveCalls.length = 0;
            const kaConnect = await rawExchange(
                proxyPort,
                `${connectHead}Proxy-Authorization: Basic ${Buffer.from(goodCredentials).toString('base64')}\r\n\r\n`,
            );
            assert.match(kaConnect, /^HTTP\/1\.1 200 /, 'keepalive probe CONNECT failed');
            assert.ok(
                keepAliveCalls.filter((c) => c.enable === true && c.initialDelay === 30000).length >= 2,
                `CONNECT did not enable 30s TCP keepalive on both sockets: ${JSON.stringify(keepAliveCalls)}`,
            );

            keepAliveCalls.length = 0;
            const kaUpgradeOrigin = http.createServer((_req, res) => res.writeHead(426).end());
            kaUpgradeOrigin.on('upgrade', (_req, socket) => {
                socket.on('error', () => {});
                socket.end('HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n');
            });
            const kaUpgradePort = await listen(kaUpgradeOrigin);
            const kaUpgrade = await rawExchange(
                proxyPort,
                `GET http://127.0.0.1:${kaUpgradePort}/socket HTTP/1.1\r\nHost: 127.0.0.1:${kaUpgradePort}\r\n` +
                    `Upgrade: websocket\r\nConnection: Upgrade\r\n` +
                    `Proxy-Authorization: Basic ${Buffer.from(goodCredentials).toString('base64')}\r\n\r\n`,
            );
            kaUpgradeOrigin.close();
            assert.match(kaUpgrade, /^HTTP\/1\.1 101 /, 'keepalive probe upgrade failed');
            assert.ok(
                keepAliveCalls.filter((c) => c.enable === true && c.initialDelay === 30000).length >= 2,
                `upgrade did not enable 30s TCP keepalive on both sockets: ${JSON.stringify(keepAliveCalls)}`,
            );
        } finally {
            net.Socket.prototype.setKeepAlive = origKeepAlive;
        }
    }

    // --- a flood of unauthenticated sockets is bounded --------------------
    // The token defends what the proxy will do and nothing about the socket
    // itself, and every app on the device can reach this port. Each half-open
    // connection is a descriptor in the process that also serves the workbench,
    // held until Node's header sweep collects it; what the proxy bounds, and
    // what this measures, is how many of them one peer can hold at once.
    const FLOOD = 160;
    const flood = [];
    let closedByServer = 0;
    for (let i = 0; i < FLOOD; i++) {
        flood.push(
            await new Promise((resolve) => {
                const socket = net.connect(proxyPort, '127.0.0.1', () => resolve(socket));
                socket.on('close', () => { closedByServer++; });
                socket.on('error', () => resolve(socket));
            }),
        );
    }
    await new Promise((resolve) => setTimeout(resolve, 300));
    assert.ok(
        closedByServer > 0,
        `${FLOOD} sockets that sent nothing were all accepted and held; an unauthenticated peer ` +
            'can take as many descriptors as it likes in the process that serves the editor',
    );
    flood.forEach((socket) => socket.destroy());

    // --- the setup timer, and the release that has to follow it -----------
    // An origin that accepts a connection and then says nothing is routine on a
    // mobile network. Untimed, its leg pinned a descriptor at each end until TCP
    // keepalive gave up, in the process that also serves the workbench. Timed
    // but never released, a response that streams with quiet stretches -- a
    // large clone over http, a slow gallery page -- is cut in the middle by a
    // timer meant for one that never started. The two are one constant and one
    // line apart and neither had a case here.
    const SHORT_MS = 500;
    const GAP_MS = 3 * SHORT_MS;
    // The header sweep, shortened on the same copy. Longer than SHORT_MS so the
    // flood below can be built and probed inside one sweep interval; a reclaim
    // it observes therefore has to be the sweep and cannot be a race.
    const SWEEP_MS = 1500;
    const HALF_CLOSE_MS = 200;
    const shortProxy = proxyWithConstants({
        UPSTREAM_TIMEOUT_MS: SHORT_MS,
        HEADER_PHASE_MS: SWEEP_MS,
        HALF_CLOSE_GRACE_MS: HALF_CLOSE_MS,
    });
    const shortEnv = await shortProxy.start(log);
    assert.ok(shortEnv.HTTPS_PROXY, 'the copy with the shortened timeout never bound');
    const shortProxyUrl = new URL(shortEnv.HTTPS_PROXY);
    const shortPort = Number(shortProxyUrl.port);
    const shortCredentials =
        `${shortProxyUrl.username}:${decodeURIComponent(shortProxyUrl.password)}`;

    // Accepts and then says nothing at all. Its sockets join the teardown set,
    // because the proxy is expected to abandon this leg with the far half still
    // open and server.close() waits on a live connection.
    const mute = net.createServer((socket) => {
        echoSockets.add(socket);
        socket.on('close', () => echoSockets.delete(socket));
        socket.on('error', () => {});
    });
    const mutePort = await listen(mute);
    const beforeMute = logLines.length;
    const unanswered = await Promise.race([
        proxiedGet(shortPort, `http://127.0.0.1:${mutePort}/`, shortCredentials),
        // A leg with no timer on it never answers at all, and an assertion that
        // waits on that forever is a hang for whoever runs this rather than a
        // failure with a name. Unref'd, so it cannot hold the process open once
        // the real answer wins the race.
        new Promise((resolve) => {
            setTimeout(
                () => resolve({ status: `nothing at all within ${12 * SHORT_MS} ms` }),
                12 * SHORT_MS,
            ).unref();
        }),
    ]);
    assert.strictEqual(
        unanswered.status, 502,
        `an origin that accepted and then said nothing was answered ${unanswered.status}; ` +
            'without the setup timer this leg is held until TCP keepalive gives up',
    );
    // Which timer produced it: a 502 is also what a refused dial gives, and this
    // origin accepted. The message names the bound, so nothing else can satisfy
    // this.
    assert.match(
        logLines.slice(beforeMute).join('\n'),
        new RegExp(`no response within ${SHORT_MS} ms`),
        `the 502 did not come from the upstream timeout: ` +
            `${logLines.slice(beforeMute).join('\n') || '(nothing logged)'}`,
    );

    // The same mute origin, dialled as a ws:// upgrade. The upgrade leg is the
    // one that has to wait for the origin's 101 before it has promised the
    // client anything, so its bound has to survive TCP connect; CONNECT's does
    // not, because CONNECT answers 200 at connect. Releasing it at connect on
    // this leg left the socket open with no status and nothing logged, holding
    // a descriptor at each end and one of the maxConnections slots for the life
    // of the process.
    const beforeMuteUpgrade = logLines.length;
    const muteUpgrade = await Promise.race([
        rawExchange(
            shortPort,
            `GET http://127.0.0.1:${mutePort}/socket HTTP/1.1\r\nHost: 127.0.0.1:${mutePort}\r\n` +
                `Upgrade: websocket\r\nConnection: Upgrade\r\n` +
                `Proxy-Authorization: Basic ${Buffer.from(shortCredentials).toString('base64')}\r\n\r\n`,
        ),
        new Promise((resolve) => {
            setTimeout(() => resolve(`nothing at all within ${12 * SHORT_MS} ms`), 12 * SHORT_MS).unref();
        }),
    ]);
    assert.match(
        muteUpgrade,
        /^HTTP\/1\.1 502 /,
        `a ws:// upgrade to an origin that accepted and then said nothing got ${JSON.stringify(muteUpgrade)}; ` +
            'the setup bound is released at TCP connect on this leg, so nothing ever fails it',
    );
    assert.match(
        logLines.slice(beforeMuteUpgrade).join('\n'),
        new RegExp(`no answer within ${SHORT_MS} ms`),
        `the upgrade 502 did not come from the upstream timeout: ` +
            `${logLines.slice(beforeMuteUpgrade).join('\n') || '(nothing logged)'}`,
    );

    // And the release. The gap is longer than the timeout, so a timer left
    // running kills this leg in the middle of a body the origin is still
    // writing; the client then sees the first half and a clean end, which is
    // indistinguishable from a short response.
    const gapped = http.createServer((req, res) => {
        res.writeHead(200, { 'content-type': 'text/plain' });
        res.write('first');
        setTimeout(() => res.end(' last'), GAP_MS);
    });
    const gappedPort = await listen(gapped);
    const streamed = await proxiedGet(shortPort, `http://127.0.0.1:${gappedPort}/`, shortCredentials);
    assert.strictEqual(streamed.status, 200, `a slow-streaming origin was answered ${streamed.status}`);
    assert.strictEqual(
        streamed.body, 'first last',
        `a body with a ${GAP_MS} ms silence in it arrived as ${JSON.stringify(streamed.body)}: ` +
            'the setup timer is still running once the response has started, so any stream ' +
            'quieter than the timeout is truncated with no error anywhere',
    );

    // The same release on the tunnel leg, which is the one every https request
    // through this proxy takes. A tunnel is expected to sit idle for minutes at
    // a time -- an interactive CLI session is mostly silence -- so a dial timer
    // left running there tears down the connection this file exists for, in the
    // middle of using it.
    const idleTunnel = await new Promise((resolve) => {
        const socket = net.connect(shortPort, '127.0.0.1', () => {
            socket.write(
                `CONNECT 127.0.0.1:${echoPort} HTTP/1.1\r\nHost: 127.0.0.1:${echoPort}\r\n` +
                    `Proxy-Authorization: Basic ${Buffer.from(shortCredentials).toString('base64')}\r\n\r\n`,
            );
        });
        let received = '';
        socket.on('data', (chunk) => {
            received += chunk;
            // The 200 first. Then nothing from either half for longer than the
            // bound -- the echo server speaks only when spoken to, so the gap is
            // real silence -- and only then a byte, which has to come back.
            if (received.endsWith('\r\n\r\n')) {
                setTimeout(() => socket.write('ping'), GAP_MS);
                return;
            }
            socket.destroy();
            resolve(received);
        });
        socket.on('error', () => resolve(received));
        socket.on('close', () => resolve(received));
        socket.setTimeout(4 * GAP_MS, () => {
            socket.destroy();
            resolve(received);
        });
    });
    assert.match(idleTunnel, /^HTTP\/1\.1 200 /, `the tunnel was never established: ${idleTunnel}`);
    assert.ok(
        idleTunnel.includes('ping'),
        `a tunnel idle for ${GAP_MS} ms carried nothing afterwards: ${JSON.stringify(idleTunnel)}. ` +
            'The dial timer is still running once the tunnel is up, so every session quieter than ' +
            'it is torn down while both ends still believe they have one.',
    );

    // --- and the cap has to be given back ---------------------------------
    // The flood case above proves the cap holds. This one proves it recovers:
    // the cap alone turns a descriptor leak into a lockout, since a local app
    // that opens maxConnections sockets and then walks away leaves git, npm,
    // the gallery and the CLI refused at accept time with nothing to reap them.
    // Held sockets that never finish their request headers are swept, so the
    // peer has to keep re-dialling to keep the proxy denied.
    const HOLD = 160;
    const holders = [];
    for (let i = 0; i < HOLD; i++) {
        holders.push(
            await new Promise((resolve) => {
                const socket = net.connect(shortPort, '127.0.0.1', () => resolve(socket));
                socket.on('error', () => resolve(socket));
            }),
        );
    }
    // Still inside the first sweep interval, so the cap is full: the proxy is
    // unreachable and a request through it cannot even get a status back.
    const whileHeld = await proxiedGet(shortPort, `http://127.0.0.1:${originPort}/`, shortCredentials)
        .then((res) => `answered ${res.status}`, (err) => err.code || err.message);
    assert.ok(
        !whileHeld.startsWith('answered'),
        `${HOLD} sockets holding the cap did not deny a legitimate request (${whileHeld}); ` +
            'the case below cannot then tell recovery from a cap that was never reached',
    );
    // Past two sweeps, so anything still in the header phase has been collected
    // whichever tick caught it.
    await new Promise((resolve) => setTimeout(resolve, 2 * SWEEP_MS + SHORT_MS));
    const afterSweep = await proxiedGet(shortPort, `http://127.0.0.1:${originPort}/`, shortCredentials)
        .then((res) => `answered ${res.status}`, (err) => err.code || err.message);
    assert.strictEqual(
        afterSweep, 'answered 200',
        `the proxy was still denied ${2 * SWEEP_MS + SHORT_MS} ms after the flood stopped ` +
            `(${afterSweep}); without a header-phase bound the sockets hold the cap until Node's ` +
            'own default collects them, so one app can lock every other client out at will',
    );
    holders.forEach((socket) => socket.destroy());

    // --- clean upstream FIN must not leak half-open server sockets --------
    // http.Server constructs client sockets with allowHalfOpen. When an
    // upstream closes cleanly (FIN), pipe() ends the client socket's writable
    // side, but a client that never sends its own FIN leaves the server-side
    // socket open forever unless the proxy bounds the half-close window.
    {
        const connectFinOrigin = net.createServer((socket) => {
            socket.on('error', () => {});
            socket.end('BYE-CONNECT');
        });
        const connectFinPort = await listen(connectFinOrigin);

        const upgradeFinOrigin = net.createServer((socket) => {
            socket.on('error', () => {});
            socket.once('data', () => {
                socket.end(
                    'HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\nBYE-UPGRADE',
                );
            });
        });
        const upgradeFinPort = await listen(upgradeFinOrigin);

        const authHeader = `Proxy-Authorization: Basic ${Buffer.from(shortCredentials).toString('base64')}`;
        const HALF_OPEN_COUNT = 12;
        const halfOpenBaseline = liveSockets();
        const halfOpenClients = [];

        const openHalfClosed = (request, marker) =>
            new Promise((resolve, reject) => {
                // allowHalfOpen keeps the client socket from auto-sending FIN when
                // the proxy finishes its write half, reproducing a peer that stalls
                // in CLOSE_WAIT/FIN_WAIT_2.
                const socket = new net.Socket({ allowHalfOpen: true });
                let received = '';
                let done = false;
                const finish = () => {
                    if (!done) {
                        done = true;
                        resolve(received);
                    }
                };
                socket.on('data', (chunk) => { received += chunk; });
                socket.on('end', finish);
                socket.on('error', (err) => {
                    if (!done) {
                        done = true;
                        reject(err);
                    }
                });
                socket.connect(shortPort, '127.0.0.1', () => {
                    halfOpenClients.push(socket);
                    socket.write(request);
                });
                setTimeout(() => finish(), 2000).unref();
            }).then((received) => {
                assert.ok(
                    received.includes(marker),
                    `buffered upstream bytes were lost on clean FIN: ${JSON.stringify(received)}`,
                );
            });

        for (let i = 0; i < HALF_OPEN_COUNT; i++) {
            await openHalfClosed(
                `CONNECT 127.0.0.1:${connectFinPort} HTTP/1.1\r\nHost: 127.0.0.1:${connectFinPort}\r\n${authHeader}\r\n\r\n`,
                'BYE-CONNECT',
            );
            await openHalfClosed(
                `GET http://127.0.0.1:${upgradeFinPort}/socket HTTP/1.1\r\nHost: 127.0.0.1:${upgradeFinPort}\r\n` +
                    `Upgrade: websocket\r\nConnection: Upgrade\r\n${authHeader}\r\n\r\n`,
                'BYE-UPGRADE',
            );
        }

        await new Promise((resolve) => setTimeout(resolve, 3 * HALF_CLOSE_MS));
        const leakedHalfOpen = liveSockets() - halfOpenBaseline - halfOpenClients.length;
        halfOpenClients.forEach((socket) => socket.destroy());
        connectFinOrigin.close();
        upgradeFinOrigin.close();
        assert.ok(
            leakedHalfOpen <= 0,
            `${leakedHalfOpen} server-side sockets remained open ${3 * HALF_CLOSE_MS} ms after clean upstream FIN`,
        );
    }

    // --- the token must not escape into any log ---------------------------
    // Both instances log through the same collector, so both credentials are
    // asked of every line.
    const secrets = [proxy, shortProxyUrl].map((url) => decodeURIComponent(url.password));
    for (const line of logLines) {
        for (const secret of secrets) {
            assert.ok(!line.includes(secret), `the token reached the log: ${line}`);
        }
    }

    echoSockets.forEach((socket) => socket.destroy());
    origin.close();
    echo.close();
    mute.close();
    gapped.close();
    recorder.close();
    console.log(
        `ok -- https:// forwarded as TLS and http:// as plain on the same leg, an unsupported ` +
            `scheme refused before the dial, ws:// relayed, ${FLOOD} unauthenticated sockets ` +
            `bounded and the cap given back within ${2 * SWEEP_MS + SHORT_MS} ms, a silent origin ` +
            `dropped at ${SHORT_MS} ms on the plain and the upgrade leg alike, a ${GAP_MS} ms gap ` +
            `survived in a body and in a tunnel, ${logLines.length} log line(s), none carrying a token`,
    );
}

main()
    .then(() => {
        // The abort cases above leave nothing behind only if the proxy tears
        // down the far half of each connection. When it does not, every
        // assertion still passes and the process simply never exits -- which is
        // how that leak hid in the first place. This turns the hang into a named
        // failure instead of a timeout someone has to interpret.
        const bail = setTimeout(() => {
            console.error(
                'FAIL: assertions passed but the event loop is still busy.\n' +
                    'Something the proxy opened was never closed -- most likely an upstream\n' +
                    'leg left draining after a client went away.',
            );
            process.exit(1);
        }, 2000);
        bail.unref();
    })
    .catch((err) => {
        console.error(err);
        process.exit(1);
    });
