/**
 * Self-check for what a finger does in a text box of the workbench, such as the
 * Explorer's rename box, and in the menu the box opens.
 *
 *   node scripts/test-text-box-touch.js
 *
 * The script is JavaScript inside the Kotlin raw string of
 * `MainActivity.injectTouchContextMenu()`, handed to `evaluateJavascript`, so
 * nothing compiles it and `TouchContextMenuWiringTest` can only match its text.
 * This extracts it, runs it under `vm` against a stub page, and drives three of
 * its parts: which `focus()` it refuses while the soft keyboard is up, which it
 * refuses while the start of a touch on a menu is handed out, and what it does to
 * the selection of a box at the `mousedown` of a tap.
 *
 * What Chromium then does with the tap, and how the workbench lays a menu out,
 * are device facts: row KB-65 of docs/DEVICE_TEST_CHECKLIST.md.
 *
 * NEGATIVE CONTROL, measured, each by editing the script and running this:
 * without `textBox(held)` in the refusal, or with it true only for a box whose
 * selection can be read, the first case fails, and with it true for every input
 * the second; without the refusal during a touch, or with that
 * reaching the menu too, the fourth, and with every event of the touch counting,
 * or a touch anywhere, the fifth; without the line that drops the selection
 * the sixth, and without the test before it for a finger, for focus, for
 * `readOnly` or for the editor's own input the seventh.
 */
'use strict';

const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const SOURCE = path.join(
    __dirname, '..', 'android/app/src/main/kotlin/com/vscodroid/MainActivityPageScripts.kt',
);
const KEYBOARD_STATE = '${extraKeyRow?.imeVisible?.toString() ?: "undefined"}';

function extractScript() {
    const lines = fs.readFileSync(SOURCE, 'utf8').split('\n');
    const fn = lines.findIndex((l) => l.includes('internal fun MainActivity.injectTouchContextMenu()'));
    const open = lines.findIndex((l, i) => i > fn && l.trim() === '"""');
    const close = lines.findIndex((l, i) => i > open && l.trim().startsWith('"""'));
    assert.ok(fn !== -1 && open !== -1 && close > open + 1,
        'could not find the raw string of injectTouchContextMenu(); if it moved, point this at its new home');
    const js = lines.slice(open + 1, close).join('\n');
    assert.ok(js.includes(KEYBOARD_STATE), 'the script no longer takes the keyboard state from Kotlin');
    const filled = js.replace(KEYBOARD_STATE, 'true');
    assert.ok(!/\$[{\w]/.test(filled), 'the script gained a Kotlin interpolation this check cannot fill');
    return filled;
}

const SCRIPT = extractScript();

/** The script running in a page of stubs, on a coarse pointer unless told, with the keyboard up. */
function makePage({ coarse = true } = {}) {
    const listeners = [];
    const document = { activeElement: null, addEventListener() {}, querySelectorAll: () => [] };
    class HTMLElement {
        /** An element that answers to [selectors], as `matches` and as `closest`. */
        constructor(tagName, selectors = [], props = {}) {
            Object.assign(this, { tagName, selectors, type: '', selectionStart: null, selectionEnd: null, readOnly: false }, props);
            this.classList = { contains: (name) => selectors.includes('.' + name) };
        }
        matches(list) { return list.split(',').some((s) => this.selectors.includes(s.trim())); }
        closest(list) { return this.matches(list) ? this : null; }
        getRootNode() { return document; }
        setSelectionRange(start, end) { this.selectionStart = start; this.selectionEnd = end; }
        attachShadow() {}
        focus() { document.activeElement = this; }
    }
    const window = {
        addEventListener: (type, fn, capture) => listeners.push({ type, fn, capture }),
        matchMedia: () => ({ matches: coarse }),
    };
    vm.runInContext(SCRIPT, vm.createContext({
        window, document, HTMLElement, Element: HTMLElement,
    }));
    return {
        window, document,
        element: (...args) => new HTMLElement(...args),
        input: (props) => new HTMLElement('INPUT', [], { type: 'text', selectionStart: 0, selectionEnd: 5, ...props }),
        menu: () => new HTMLElement('UL', ['.context-view', '.monaco-menu-container']),
        fire(type, event) {
            const heard = listeners.filter((l) => l.type === type);
            assert.ok(heard.length > 0 && heard.every((l) => l.capture === true), `${type} is not heard in the capture phase`);
            heard.forEach((l) => l.fn(event));
        },
        /** What has focus once [held] had it and [next] asked for it, while [event] is handed out if one is. */
        focusFrom(held, next, event) {
            document.activeElement = held;
            window.event = event;
            next.focus();
            window.event = undefined;
            return document.activeElement;
        },
    };
}

const cases = [];
const check = (name, fn) => cases.push({ name, fn });
const finger = { firesTouchEvents: true };

check('a menu takes no focus from a text box while the keyboard is up', () => {
    const page = makePage();
    const menu = page.menu();
    // A number box has no selection to read, and the keyboard is up for it all the same.
    const number = page.element('INPUT', [], { type: 'number' });
    for (const held of [page.input(), number, page.element('TEXTAREA'), page.element('DIV', ['.native-edit-context'])]) {
        assert.strictEqual(page.focusFrom(held, menu), held, `${held.tagName} ${held.type} lost focus to the menu`);
    }
});

check('a menu takes focus from anything else, and where no soft keyboard is up or the pointer is a mouse', () => {
    const page = makePage();
    const menu = page.menu();
    for (const held of [page.element('DIV'), page.element('INPUT', [], { type: 'checkbox' }), null]) {
        assert.strictEqual(page.focusFrom(held, menu), menu, 'a menu was refused focus that moves no keyboard');
    }
    page.window.__vscodroidImeVisible = false;
    assert.strictEqual(page.focusFrom(page.input(), menu), menu, 'refused with the keyboard down');
    const mouse = makePage({ coarse: false });
    const other = mouse.menu();
    assert.strictEqual(mouse.focusFrom(mouse.input(), other), other, 'refused on a fine pointer');
});

check('a text box still gives focus to what is no menu', () => {
    const page = makePage();
    const list = page.element('DIV');
    assert.strictEqual(page.focusFrom(page.input(), list), list);
});

check('the start of a touch in a menu moves focus to nothing outside a menu', () => {
    const page = makePage();
    const box = page.input();
    const list = page.element('DIV');
    const menu = page.menu();
    const start = { type: 'touchstart', target: menu };
    assert.strictEqual(page.focusFrom(box, list, start), box, 'the list took focus and ended the edit');
    page.window.__vscodroidImeVisible = false;
    assert.strictEqual(page.focusFrom(box, list, start), box, 'nor with the keyboard down');
    assert.strictEqual(page.focusFrom(box, menu, start), menu, 'the menu itself may take it');
});

check('the item the touch picks gives focus to anything, and so does a touch elsewhere', () => {
    const page = makePage();
    const list = page.element('DIV');
    const box = page.input();
    assert.strictEqual(page.focusFrom(list, box, { type: 'touchend', target: page.menu() }), box,
        'the box that Rename opens got no focus');
    assert.strictEqual(page.focusFrom(box, list, { type: 'touchstart', target: list }), list, 'a touch on the list itself was refused');
});

check('a tap on the selected text of the focused box drops the selection', () => {
    const page = makePage();
    const box = page.input({ selectionStart: 2, selectionEnd: 7 });
    page.document.activeElement = box;
    page.fire('mousedown', { target: box, sourceCapabilities: finger });
    assert.deepStrictEqual([box.selectionStart, box.selectionEnd], [2, 2]);
});

check('a mouse, a box without focus, a read-only one and the editor keep theirs', () => {
    const page = makePage();
    const tap = (box, focused, capabilities) => {
        page.document.activeElement = focused ? box : null;
        page.fire('mousedown', { target: box, sourceCapabilities: capabilities });
        return [box.selectionStart, box.selectionEnd];
    };
    assert.deepStrictEqual(tap(page.input(), true, { firesTouchEvents: false }), [0, 5], 'a mouse');
    assert.deepStrictEqual(tap(page.input(), true, null), [0, 5], 'a press of unknown source');
    assert.deepStrictEqual(tap(page.input(), false, finger), [0, 5], 'a box without focus');
    assert.deepStrictEqual(tap(page.input({ readOnly: true }), true, finger), [0, 5], 'a read-only box');
    const editor = page.element('TEXTAREA', ['.monaco-editor textarea.inputarea'], { selectionStart: 0, selectionEnd: 5 });
    assert.deepStrictEqual(tap(editor, true, finger), [0, 5], 'the editor');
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
