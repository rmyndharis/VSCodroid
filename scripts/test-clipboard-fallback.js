/**
 * Self-check for the script that answers WebView clipboard read and write
 * rejections out of Android's clipboard.
 *
 *   node scripts/test-clipboard-fallback.js
 *
 * Extracts the real raw string from `MainActivity.injectClipboardReadFallback()`
 * in `MainActivityPageScripts.kt` and runs it under `vm` against controlled
 * `Clipboard.prototype`, `navigator.clipboard`, and `AndroidBridge` stubs.
 */
'use strict';

const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const PAGE_SCRIPTS = path.join(
    __dirname, '..', 'android/app/src/main/kotlin/com/vscodroid/MainActivityPageScripts.kt',
);

function extractScript() {
    const lines = fs.readFileSync(PAGE_SCRIPTS, 'utf8').split('\n');
    const fn = lines.findIndex((l) => l.includes('internal fun MainActivity.injectClipboardReadFallback()'));
    assert.notStrictEqual(
        fn, -1,
        'injectClipboardReadFallback() is gone from MainActivityPageScripts.kt',
    );
    const open = lines.findIndex((l, i) => i > fn && l.trim() === '"""');
    const close = lines.findIndex((l, i) => i > open && l.trim().startsWith('"""'));
    assert.ok(
        open !== -1 && close !== -1 && close > open + 1,
        'could not find the raw string in injectClipboardReadFallback()',
    );
    const body = lines.slice(open + 1, close);
    const indent = Math.min(
        ...body.filter((l) => l.trim()).map((l) => l.length - l.trimStart().length),
    );
    const js = body.map((l) => (l.trim() ? l.slice(indent) : '')).join('\n');
    assert.ok(!js.includes('$'), 'unexpected Kotlin interpolation in injectClipboardReadFallback()');
    assert.ok(js.includes('__vscodroidClipboardPatched'), 'extracted block is missing patch guard');
    return js;
}

const SCRIPT = extractScript();

function setupPage(opts = {}) {
    const {
        token = 'session-tok',
        bridge = true,
        copyResult = true,
        hasProto = true,
        protoHasRead = true,
        protoHasWrite = true,
        hasInstance = true,
        instanceHasRead = true,
        instanceHasWrite = true,
        origRead = () => Promise.reject(new Error('NotAllowedError: read denied')),
        origWrite = () => Promise.reject(new Error('NotAllowedError: write denied')),
        times = 1,
    } = opts;
    const readResult = Object.prototype.hasOwnProperty.call(opts, 'readResult')
        ? opts.readResult
        : 'from-android';
    const calls = [];
    const origThis = [];

    class Clipboard {}
    if (hasProto) {
        if (protoHasRead) {
            Clipboard.prototype.readText = function () {
                origThis.push(['proto.readText', this]);
                return origRead.apply(this, arguments);
            };
        }
        if (protoHasWrite) {
            Clipboard.prototype.writeText = function () {
                origThis.push(['proto.writeText', this]);
                return origWrite.apply(this, arguments);
            };
        }
    }

    let clipInstance = undefined;
    if (hasInstance) {
        clipInstance = hasProto ? Object.create(Clipboard.prototype) : {};
        if (!hasProto || !protoHasRead) {
            if (instanceHasRead) {
                clipInstance.readText = function () {
                    origThis.push(['instance.readText', this]);
                    return origRead.apply(this, arguments);
                };
            }
        }
        if (!hasProto || !protoHasWrite) {
            if (instanceHasWrite) {
                clipInstance.writeText = function () {
                    origThis.push(['instance.writeText', this]);
                    return origWrite.apply(this, arguments);
                };
            }
        }
    }

    const windowObj = {
        __vscodroid: token === null ? {} : { authToken: token },
    };
    if (hasProto) {
        windowObj.Clipboard = Clipboard;
    }

    const AndroidBridge = {
        readFromClipboard(t) {
            calls.push(['readFromClipboard', t]);
            return readResult;
        },
        copyToClipboard(t, text) {
            calls.push(['copyToClipboard', t, text]);
            return copyResult;
        },
    };

    const context = vm.createContext({
        window: windowObj,
        navigator: clipInstance === undefined ? {} : { clipboard: clipInstance },
        Promise,
        Error,
        TypeError,
        String,
        ...(bridge ? { AndroidBridge } : {}),
    });

    for (let i = 0; i < times; i += 1) {
        vm.runInContext(SCRIPT, context);
    }

    return {
        window: windowObj,
        clipboard: context.navigator.clipboard,
        Clipboard: hasProto ? Clipboard : null,
        calls,
        origThis,
    };
}

async function main() {
    // 1. writeText async rejection falls back to AndroidBridge.copyToClipboard and resolves undefined.
    {
        const p = setupPage();
        const res = await p.clipboard.writeText('ls -la');
        assert.strictEqual(res, undefined);
        assert.deepStrictEqual(p.calls, [['copyToClipboard', 'session-tok', 'ls -la']]);
        assert.strictEqual(p.origThis[0][0], 'proto.writeText');
        assert.strictEqual(p.origThis[0][1], p.clipboard);
    }

    // 2. writeText synchronous throw falls back to AndroidBridge.copyToClipboard and resolves undefined.
    {
        const p = setupPage({
            origWrite: () => {
                throw new Error('sync write failure');
            },
        });
        const res = await p.clipboard.writeText('echo hi');
        assert.strictEqual(res, undefined);
        assert.deepStrictEqual(p.calls, [['copyToClipboard', 'session-tok', 'echo hi']]);
    }

    // 3. writeText resolving normally does NOT call AndroidBridge.copyToClipboard.
    {
        const p = setupPage({
            origWrite: () => Promise.resolve(undefined),
        });
        const res = await p.clipboard.writeText('native-ok');
        assert.strictEqual(res, undefined);
        assert.deepStrictEqual(p.calls, []);
    }

    // 4. writeText rejects when token is missing, bridge is absent, copyToClipboard returns false, or 0 args.
    {
        const noToken = setupPage({ token: null });
        await assert.rejects(() => noToken.clipboard.writeText('secret'), /NotAllowedError/);
        assert.deepStrictEqual(noToken.calls, []);

        const emptyToken = setupPage({ token: '' });
        await assert.rejects(() => emptyToken.clipboard.writeText('secret'), /NotAllowedError/);
        assert.deepStrictEqual(emptyToken.calls, []);

        const noBridge = setupPage({ bridge: false });
        await assert.rejects(() => noBridge.clipboard.writeText('secret'), /NotAllowedError/);

        // Partial AndroidBridge object lacking the expected method must rethrow original reason.
        const partialCtx = vm.createContext({
            window: { __vscodroid: { authToken: 'session-tok' } },
            navigator: {
                clipboard: {
                    readText: () => Promise.reject(new Error('NotAllowedError: orig-read')),
                    writeText: () => Promise.reject(new Error('NotAllowedError: orig-write')),
                },
            },
            AndroidBridge: {},
            Promise,
            Error,
            TypeError,
            String,
        });
        vm.runInContext(SCRIPT, partialCtx);
        await assert.rejects(() => partialCtx.navigator.clipboard.readText(), /orig-read/);
        await assert.rejects(() => partialCtx.navigator.clipboard.writeText('x'), /orig-write/);

        const copyFalse = setupPage({ copyResult: false });
        await assert.rejects(() => copyFalse.clipboard.writeText('denied'), /NotAllowedError/);
        assert.deepStrictEqual(copyFalse.calls, [['copyToClipboard', 'session-tok', 'denied']]);

        const zeroArgs = setupPage();
        await assert.rejects(() => zeroArgs.clipboard.writeText(), /NotAllowedError/);
        assert.deepStrictEqual(zeroArgs.calls, []);
    }

    // 5. writeText coerces non-string arguments via String(arg0) and allows empty string.
    {
        const p = setupPage();
        await p.clipboard.writeText(42);
        await p.clipboard.writeText(null);
        await p.clipboard.writeText('');
        await p.clipboard.writeText(undefined);
        assert.deepStrictEqual(p.calls, [
            ['copyToClipboard', 'session-tok', '42'],
            ['copyToClipboard', 'session-tok', 'null'],
            ['copyToClipboard', 'session-tok', ''],
            ['copyToClipboard', 'session-tok', 'undefined'],
        ]);
    }

    // 6. readText fallback is preserved: async rejection, sync throw, null/undefined -> '', native resolve.
    {
        const p = setupPage({ readResult: 'pasted' });
        assert.strictEqual(await p.clipboard.readText(), 'pasted');
        assert.deepStrictEqual(p.calls, [['readFromClipboard', 'session-tok']]);
        assert.strictEqual(p.origThis[0][0], 'proto.readText');
        assert.strictEqual(p.origThis[0][1], p.clipboard);

        const syncRead = setupPage({
            readResult: 'sync-pasted',
            origRead: () => {
                throw new Error('sync read fail');
            },
        });
        assert.strictEqual(await syncRead.clipboard.readText(), 'sync-pasted');

        const nullRead = setupPage({ readResult: null });
        assert.strictEqual(await nullRead.clipboard.readText(), '');

        const undefRead = setupPage({ readResult: undefined });
        assert.strictEqual(await undefRead.clipboard.readText(), '');

        const nativeRead = setupPage({ origRead: () => Promise.resolve('native-text') });
        assert.strictEqual(await nativeRead.clipboard.readText(), 'native-text');
        assert.deepStrictEqual(nativeRead.calls, []);

        const noTokenRead = setupPage({ token: null });
        await assert.rejects(() => noTokenRead.clipboard.readText(), /NotAllowedError/);
        assert.deepStrictEqual(noTokenRead.calls, []);

        const noBridgeRead = setupPage({ bridge: false });
        await assert.rejects(() => noBridgeRead.clipboard.readText(), /NotAllowedError/);
    }

    // 7. navigator.clipboard fallback when Clipboard.prototype is absent or lacks the method.
    {
        const noProto = setupPage({ hasProto: false, readResult: 'inst-read' });
        assert.strictEqual(noProto.window.__vscodroidClipboardPatched, true);
        assert.strictEqual(await noProto.clipboard.readText(), 'inst-read');
        assert.strictEqual(await noProto.clipboard.writeText('inst-write'), undefined);
        assert.deepStrictEqual(noProto.calls, [
            ['readFromClipboard', 'session-tok'],
            ['copyToClipboard', 'session-tok', 'inst-write'],
        ]);
        assert.strictEqual(noProto.origThis[0][1], noProto.clipboard);
        assert.strictEqual(noProto.origThis[1][1], noProto.clipboard);

        // Partial prototype: prototype has readText only, navigator.clipboard has writeText.
        const partial = setupPage({
            hasProto: true,
            protoHasRead: true,
            protoHasWrite: false,
            instanceHasWrite: true,
        });
        assert.strictEqual(partial.window.__vscodroidClipboardPatched, true);
        assert.strictEqual(await partial.clipboard.readText(), 'from-android');
        assert.strictEqual(await partial.clipboard.writeText('mixed'), undefined);
        assert.deepStrictEqual(partial.calls, [
            ['readFromClipboard', 'session-tok'],
            ['copyToClipboard', 'session-tok', 'mixed'],
        ]);
    }

    // 8. Neither readText nor writeText available -> __vscodroidClipboardPatched stays unset.
    {
        const empty = setupPage({
            hasProto: false,
            hasInstance: false,
        });
        assert.strictEqual(empty.window.__vscodroidClipboardPatched, undefined);
    }

    // 9. Idempotency: injecting twice does not wrap wrappers twice.
    {
        let readCount = 0;
        let writeCount = 0;
        const p = setupPage({
            times: 2,
            origRead: () => {
                readCount += 1;
                return Promise.reject(new Error('denied'));
            },
            origWrite: () => {
                writeCount += 1;
                return Promise.reject(new Error('denied'));
            },
        });
        assert.strictEqual(p.window.__vscodroidClipboardPatched, true);
        assert.strictEqual(await p.clipboard.readText(), 'from-android');
        assert.strictEqual(await p.clipboard.writeText('once'), undefined);
        assert.strictEqual(readCount, 1);
        assert.strictEqual(writeCount, 1);
        assert.deepStrictEqual(p.calls, [
            ['readFromClipboard', 'session-tok'],
            ['copyToClipboard', 'session-tok', 'once'],
        ]);
    }

    console.log('clipboard fallback: all cases passed');
}

main().catch((e) => {
    console.error(e);
    process.exit(1);
});
