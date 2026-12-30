/**
 * Self-check for the script that takes a text file dragged in from another app
 * for the file it is.
 *
 *   node scripts/test-file-drop.js
 *
 * Until the drop such a drag says `text/plain`, as Chromium on Android tells it,
 * and only the drop says `Files`; the workbench goes by what a drag says as it
 * comes in. The script in `MainActivity.injectFileDrop()` tells such a drop again
 * from the start. This extracts it, runs it under `vm` against a stub page whose
 * drags say what the emulator's said, and records what reaches the elements.
 *
 * Whether the workbench then opens the file is a device fact: row SF-33 of
 * docs/DEVICE_TEST_CHECKLIST.md.
 *
 * NEGATIVE CONTROL, measured, each by editing the script and running this: told
 * with a copy of the data the first case fails, and with one element looked up for
 * all the second; accepting nothing, or a text control's drag too, fails the third;
 * without the test for what the drag said, for files in the drop, or for a drag of
 * the page's own the fourth fails, and without `pointerdown` the fifth.
 */
'use strict';

const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const SOURCE = path.join(
    __dirname, '..', 'android/app/src/main/kotlin/com/vscodroid/MainActivityPageScripts.kt',
);

function extractScript() {
    const lines = fs.readFileSync(SOURCE, 'utf8').split('\n');
    const fn = lines.findIndex((l) => l.includes('internal fun MainActivity.injectFileDrop()'));
    const open = lines.findIndex((l, i) => i > fn && l.trim() === '"""');
    const close = lines.findIndex((l, i) => i > open && l.trim().startsWith('"""'));
    assert.ok(fn !== -1 && open !== -1 && close > open + 1,
        'could not find the raw string of injectFileDrop(); if it moved, point this at its new home');
    const js = lines.slice(open + 1, close).join('\n');
    assert.ok(!js.includes('$'), 'the script gained a Kotlin interpolation this check cannot fill');
    return js;
}

const SCRIPT = extractScript();

/** The script in a page of stubs. `told` is what the elements were told, as [type, element, data]. */
function makePage() {
    const listeners = [];
    const told = [];
    const element = (name, control = false) => ({
        name,
        closest: (selector) => (control && selector.includes('input') ? {} : null),
        dispatchEvent(e) {
            told.push([e.type, name, e.dataTransfer]);
            // The workbench's editor puts an overlay under the finger as files come in.
            if (e.type === 'dragenter' && name === 'editor') page.under = element('overlay');
        },
    });
    const page = {
        told, element, under: null,
        /** A real event of a drag that says [types] and holds [files], over [target]; answers whether it was cancelled. */
        fire(type, target, types = ['text/plain'], files = []) {
            page.under = page.under || target;
            const e = {
                type, target, isTrusted: true, clientX: 5, clientY: 9, screenX: 5, screenY: 9, cancelled: false, stopped: false,
                dataTransfer: { types, files },
                preventDefault() { e.cancelled = true; },
                stopImmediatePropagation() { e.stopped = true; },
            };
            for (const l of listeners.filter((x) => x.type === type)) {
                assert.strictEqual(l.capture, true, `${type} is not heard in the capture phase`);
                l.fn(e);
            }
            return e;
        },
    };
    class DragEvent { constructor(type, init) { Object.assign(this, init, { type }); } }
    vm.runInContext(SCRIPT, vm.createContext({
        window: { addEventListener: (type, fn, capture) => listeners.push({ type, fn, capture }) },
        document: { elementFromPoint: () => page.under },
        DragEvent,
    }));
    return page;
}

const cases = [];
const check = (name, fn) => cases.push({ name, fn });
const file = { name: 'a.txt' };

check('a file that said it was text is told again from the start, with its own data', () => {
    const page = makePage();
    const row = page.element('row');
    page.fire('dragover', row);
    const drop = page.fire('drop', row, ['Files'], [file]);
    assert.ok(drop.cancelled && drop.stopped, 'the drop also went to the workbench as text');
    assert.deepStrictEqual(page.told.map(([type]) => type), ['dragleave', 'dragenter', 'dragover', 'drop']);
    assert.ok(page.told.every(([, , data]) => data === drop.dataTransfer), 'a copy of the data has no handle of the file');
});

check('what is under the finger is looked up as the files come in', () => {
    const page = makePage();
    const editor = page.element('editor');
    page.fire('dragover', editor);
    page.fire('drop', editor, ['Files'], [file]);
    assert.deepStrictEqual(page.told.map(([type, name]) => `${type} ${name}`),
        ['dragleave editor', 'dragenter editor', 'dragover overlay', 'drop overlay']);
});

check('a drag that says it is text is accepted on its way, but not over a text control', () => {
    const page = makePage();
    assert.strictEqual(page.fire('dragover', page.element('empty editor area')).cancelled, true);
    assert.strictEqual(page.fire('dragover', page.element('box', true)).cancelled, false);
    assert.strictEqual(page.fire('dragover', page.element('row'), ['Files']).cancelled, false, 'files are the workbench\'s to accept');
});

check('files that said so, text, and a drag of the page are left alone', () => {
    const page = makePage();
    const row = page.element('row');
    page.fire('dragover', row, ['Files']);
    assert.strictEqual(page.fire('drop', row, ['Files'], [file]).stopped, false, 'an image is handled already');
    page.fire('dragover', row);
    assert.strictEqual(page.fire('drop', row, ['text/plain']).stopped, false, 'a piece of text');
    page.fire('dragstart', row);
    assert.strictEqual(page.fire('dragover', row).cancelled, false, 'a drag of the page was accepted');
    assert.strictEqual(page.fire('drop', row, ['Files'], [file]).stopped, false, 'a drag of the page');
    assert.deepStrictEqual(page.told, []);
});

check('a drag of the page is over at its dragend, or at the next touch', () => {
    for (const end of ['dragend', 'pointerdown']) {
        const page = makePage();
        const row = page.element('row');
        page.fire('dragstart', row);
        page.fire(end, row);
        page.fire('dragover', row);
        assert.strictEqual(page.fire('drop', row, ['Files'], [file]).stopped, true, `still the page's own after ${end}`);
    }
});

let failed = 0;
for (const { name, fn } of cases) {
    try {
        fn();
        console.log(`ok   ${name}`);
    } catch (e) {
        failed++;
        console.error(`FAIL ${name}\n     ${e.message}`);
    }
}
if (failed) {
    console.error(`${failed} of ${cases.length} failed`);
    process.exit(1);
}
console.log(`${cases.length} cases passed`);
