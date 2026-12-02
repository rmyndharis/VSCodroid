/**
 * Self-check for the guard that ends a Left or Right at the edge of a text box,
 * and, in the same script, for a latched Ctrl or Alt over a keyboard that
 * composes (the cases at the end say how that one is driven).
 *
 *   node scripts/test-arrow-edge-guard.js
 *
 * The guard is JavaScript inside the Kotlin raw string of
 * `KeyInjector.setupModifierInterceptor()`, handed to `evaluateJavascript`, so
 * nothing compiles it and the Kotlin tests can only read its text. What it
 * decides is arithmetic over the caret, and text matching cannot see that go
 * wrong: swap the two edges and every string it looks for is still there,
 * while the guard cancels an ordinary Left at the end and Right at the start of
 * every text box in the workbench, hardware keyboards included, and leaves the
 * real edges to spatial navigation, which moves focus out of the box. Where it
 * decides is order, which text matching cannot see either: a guard that runs
 * after a container has stopped the key's propagation never runs at all, while
 * the key's default action and spatial navigation still do.
 *
 * This extracts the real script, runs it under `vm` against a small fake DOM,
 * once per user agent, and presses keys in boxes inside it. The fake dispatches
 * the way Chromium has since 89: capture listeners from the window down to the
 * target, at the target its capture listeners and then the rest, then the
 * bubble listeners back up to the window. A node's listeners are read when the
 * event reaches it, so one added to the target on the way down runs, after the
 * target's own, and a `once` listener is removed before it runs. A timer runs
 * once the dispatch is over, as a task after the key's own, and a microtask
 * right after the listener that queued it: the browser runs the microtask
 * queue between the listeners of a key it dispatches itself. Every box sits in a
 * shadow root, so a listener outside it sees the host as the target, and the
 * box is reached only through `composedPath()[0]`.
 *
 * NEGATIVE CONTROL, measured: against the guard as it was before it decided at
 * the target (main at 42ab78ed) 12 of the 47 cases fail, and against the guard
 * as it was before a timer removed its listener (main at 54352514) the two
 * cases about a listener left on a box fail. Each of these changes to the
 * guard fails at least one case: deciding in the window's capture or bubble
 * phase, or in the target's capture phase; `e.target` for the innermost
 * target; no timer, or a microtask or an immediate removal in its place;
 * stopping the key's propagation; no version gate, a gate at 150, Alt never
 * cancelled, or an unreadable user agent taken as 149; Alt only on a collapsed
 * caret, or on any target; no EditContext host, no number box or no email box;
 * the edges swapped; and ignoring `defaultPrevented`, the selection's end or
 * Shift.
 *
 * Extraction is deliberately strict. If the raw string moves or changes shape
 * this fails saying so, rather than quietly checking an empty string.
 */
'use strict';

const assert = require('assert');
const fs = require('fs');
const path = require('path');
const vm = require('vm');

const KEY_INJECTOR = path.join(
    __dirname, '..', 'android/app/src/main/kotlin/com/vscodroid/keyboard/KeyInjector.kt',
);

/**
 * The body of the raw string in `setupModifierInterceptor()`, with the
 * indentation `trimIndent()` removes taken off. `$keyLookup` and
 * `$RELEASE_MODIFIERS_JS` are its interpolations, and the guard reads neither,
 * so an empty table, unless a case needs the chord table, and an empty
 * function stand in; `scripts/test-modifier-release.js` runs the real function.
 */
function extractInterceptor(keyLookup = '{}') {
    const lines = fs.readFileSync(KEY_INJECTOR, 'utf8').split('\n');
    const fn = lines.findIndex((l) => l.includes('fun setupModifierInterceptor()'));
    assert.notStrictEqual(
        fn, -1,
        'setupModifierInterceptor() is gone from KeyInjector.kt, so this check has nothing to ' +
        'run. If the script moved, point this at its new home rather than deleting the check.',
    );

    const open = lines.findIndex((l, i) => i > fn && l.trim() === 'val js = """');
    const close = lines.findIndex((l, i) => i > open && l.trim().startsWith('"""'));
    assert.ok(open !== -1 && close !== -1 && close > open + 1,
        'could not find the raw string in setupModifierInterceptor(); its shape changed');

    const body = lines.slice(open + 1, close);
    const indent = Math.min(
        ...body.filter((l) => l.trim()).map((l) => l.length - l.trimStart().length),
    );
    const js = body.map((l) => (l.trim() ? l.slice(indent) : '')).join('\n');

    const substituted = js.split('$keyLookup').join(keyLookup)
        .split('$RELEASE_MODIFIERS_JS').join('function releaseModifiers() {}');
    assert.ok(!substituted.includes('$'),
        'the interceptor gained a Kotlin interpolation this check does not know how to fill');
    assert.ok(substituted.includes('var EDGE'),
        'the extracted text has no EDGE table, so the wrong block was extracted or the guard ' +
        'is gone');
    return substituted;
}

const INTERCEPTOR = extractInterceptor();

/** Android WebView user agents on either side of Chromium 149, and one well after it. */
const webView = (version) => 'Mozilla/5.0 (Linux; Android 13; Pixel 7 Pro Build/TQ3A.230901.001; wv) ' +
    `AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/${version} Mobile Safari/537.36`;
const BELOW_149 = webView('148.0.7778.288');
const AT_149 = webView('149.0.7827.238');
const LATER = webView('154.0.8037.92');

const captureOf = (options) => options === true || !!(options && options.capture);

/** Anything listeners can be added to, taking a capture flag or `{ capture, once }`. */
class Node {
    constructor(parent, props = {}) {
        Object.assign(this, { parent, listeners: [] }, props);
    }
    addEventListener(type, fn, options) {
        const capture = captureOf(options);
        if (this.listeners.some((l) => l.type === type && l.fn === fn && l.capture === capture)) return;
        this.listeners.push({ type, fn, capture, once: !!(options && options.once) });
    }
    removeEventListener(type, fn, options) {
        const capture = captureOf(options);
        this.listeners = this.listeners.filter((l) => {
            if (l.type !== type || l.fn !== fn || l.capture !== capture) return true;
            l.removed = true;
            return false;
        });
    }
}

/** A handler of the page's own, named so its cancelling is not taken for the guard's. */
const own = (name, fn) => Object.assign(fn, { owner: name });

/** A page with the interceptor installed, and a shadow host to put boxes in. */
function newPage(userAgent = BELOW_149, { keybindings = false, selection } = {}) {
    const window = new Node(null);
    if (selection) window.getSelection = () => selection;
    const document = new Node(window, { activeElement: null });
    const body = new Node(document, { tagName: 'BODY' });
    const page = { window, document, host: new Node(body, { tagName: 'DIV' }), log: [], timers: [], microtasks: [] };
    // The workbench's keybinding service: a bubble listener on the window,
    // registered long before the interceptor is installed.
    if (keybindings) window.addEventListener('keydown', own('keybinding', (e) => page.log.push(`keybinding ${e.key}`)));
    const setTimeout = (fn) => page.timers.push(fn);
    const queueMicrotask = (fn) => page.microtasks.push(fn);
    vm.runInContext(INTERCEPTOR, vm.createContext({ window, document, navigator: { userAgent }, setTimeout, queueMicrotask }));
    return page;
}

/**
 * A keydown at `target`, dispatched through every phase, then the timers it set,
 * which a browser runs in a later task. Returns who cancelled it, in order.
 */
function press(page, target, key, mods = {}) {
    const cancelledBy = dispatch(page, target, key, mods);
    for (const fn of page.timers.splice(0)) fn();
    return cancelledBy;
}

function dispatch(page, target, key, mods) {
    const route = [];
    for (let n = target; n; n = n.parent) route.push(n);
    const cancelledBy = [];
    let running = null;
    let stopped = false;
    const event = {
        type: 'keydown',
        key,
        bubbles: true,
        defaultPrevented: false,
        ctrlKey: !!mods.ctrl,
        altKey: !!mods.alt,
        shiftKey: !!mods.shift,
        metaKey: !!mods.meta,
        target: page.host,
        composedPath: () => route.slice(),
        preventDefault() {
            cancelledBy.push(running);
            this.defaultPrevented = true;
        },
        stopPropagation() { stopped = true; },
    };
    function invoke(node, capture) {
        for (const l of node.listeners.slice()) {
            if (l.removed || l.type !== event.type || l.capture !== capture) continue;
            if (l.once) node.removeEventListener(l.type, l.fn, l.capture);
            running = l.fn.owner || 'guard';
            l.fn.call(node, event);
            for (const fn of page.microtasks.splice(0)) fn();
        }
    }
    for (const node of route.slice().reverse()) {
        invoke(node, true);
        if (stopped) return cancelledBy;
    }
    for (const node of route) {
        invoke(node, false);
        if (stopped) return cancelledBy;
    }
    return cancelledBy;
}

/**
 * Whether the guard itself cancels `key` in a box with `props`, in a container
 * inside the shadow host. `handled` gives the box a handler that uses the key
 * first; `stop` gives the box (`'box'`) or its container (`'container'`) a
 * handler that stops the key's propagation without cancelling it.
 */
function cancels(key, props, opts = {}) {
    const page = newPage(opts.ua);
    const container = new Node(page.host, { tagName: 'DIV' });
    const box = new Node(container, props);
    if (opts.handled) box.addEventListener('keydown', own('box', (e) => e.preventDefault()));
    const stop = own(opts.stop, (e) => e.stopPropagation());
    if (opts.stop === 'box') box.addEventListener('keydown', stop);
    if (opts.stop === 'container') container.addEventListener('keydown', stop);
    return press(page, box, key, opts).includes('guard');
}

const box = (value, start, end = start, tagName = 'INPUT') => ({
    tagName,
    type: tagName === 'INPUT' ? 'text' : 'textarea',
    value,
    selectionStart: start,
    selectionEnd: end,
    setSelectionRange(s, e) {
        this.selectionStart = s;
        this.selectionEnd = e;
    },
});
// An input with no selection API reports null, as Blink does for number,
// email and checkbox alike.
const input = (type, value) => ({ tagName: 'INPUT', type, value, selectionStart: null, selectionEnd: null });
// The editor's focused element: a DIV with an EditContext attached.
const editContextHost = { tagName: 'DIV', editContext: {} };

const cases = [
    ['Left at the start', cancels('ArrowLeft', box('abc', 0)), true],
    ['Right at the end', cancels('ArrowRight', box('abc', 3)), true],
    ['Right in an empty box', cancels('ArrowRight', box('', 0)), true],
    ['Right at the end of a textarea', cancels('ArrowRight', box('a\nb', 3, 3, 'TEXTAREA')), true],
    ['Left at the start, from WebView 149', cancels('ArrowLeft', box('abc', 0), { ua: AT_149 }), true],
    ['Left in the middle moves the caret', cancels('ArrowLeft', box('abc', 1)), false],
    ['Right at the start moves the caret', cancels('ArrowRight', box('abc', 0)), false],
    ['Left at the end moves the caret', cancels('ArrowLeft', box('abc', 3)), false],
    ['Left at the start of a second line moves the caret',
        cancels('ArrowLeft', box('a\nb', 2, 2, 'TEXTAREA')), false],
    ['a selection collapses, which moves', cancels('ArrowLeft', box('abc', 0, 3)), false],
    ['Shift+Left at the start: spatial navigation ignores Shift',
        cancels('ArrowLeft', box('abc', 0), { shift: true }), false],
    ['Ctrl+Left at the start: spatial navigation ignores Ctrl',
        cancels('ArrowLeft', box('abc', 0), { ctrl: true }), false],
    ['Meta+Right at the end: spatial navigation ignores Meta',
        cancels('ArrowRight', box('abc', 3), { meta: true }), false],

    // Below Chromium 149 an Alt+Left or Alt+Right has no command on Android,
    // so it reaches spatial navigation wherever the caret is.
    ['below 149, Alt+Left in the middle', cancels('ArrowLeft', box('abc', 1), { alt: true }), true],
    ['below 149, Alt+Right in the middle of a textarea',
        cancels('ArrowRight', box('abc def', 3, 3, 'TEXTAREA'), { alt: true }), true],
    ['below 149, Alt+Right with a selection, which nothing collapses',
        cancels('ArrowRight', box('abc', 1, 2), { alt: true }), true],
    ['below 149, Alt+Left on the editor\'s EditContext host',
        cancels('ArrowLeft', editContextHost, { alt: true }), true],
    ['below 149, Alt+Right in a number box', cancels('ArrowRight', input('number', '14'), { alt: true }), true],
    ['a user agent with no Chrome version counts as below 149',
        cancels('ArrowLeft', box('abc', 1), { alt: true, ua: 'Mozilla/5.0 (Linux; Android 13; wv)' }), true],
    ['Alt+Left on an input with no caret, such as a checkbox',
        cancels('ArrowLeft', input('checkbox', 'on'), { alt: true }), false],

    // From 149 they move to the start and end of the line, which Blink counts
    // as handled even where the caret already is.
    ['from 149, Alt+Left in the middle is the line move',
        cancels('ArrowLeft', box('abc', 1), { alt: true, ua: AT_149 }), false],
    ['from 149, Alt+Right at the end is the line move',
        cancels('ArrowRight', box('abc', 3), { alt: true, ua: AT_149 }), false],
    ['from 149, Alt+Right with a selection, which the line move collapses',
        cancels('ArrowRight', box('abc', 1, 2), { alt: true, ua: AT_149 }), false],
    ['from 149, Alt+Left on the editor\'s EditContext host',
        cancels('ArrowLeft', editContextHost, { alt: true, ua: AT_149 }), false],
    ['from 149, Alt+Left in a number box', cancels('ArrowLeft', input('number', '14'), { alt: true, ua: AT_149 }), false],
    ['well after 149, Alt+Left in the middle', cancels('ArrowLeft', box('abc', 1), { alt: true, ua: LATER }), false],

    // A number or email box takes text and reports no caret.
    ['Left in a number box', cancels('ArrowLeft', input('number', '14')), true],
    ['Right in a number box', cancels('ArrowRight', input('number', '14')), true],
    ['Left in an email box', cancels('ArrowLeft', input('email', 'a@b.c')), true],
    ['Shift+Right in a number box: spatial navigation ignores Shift',
        cancels('ArrowRight', input('number', '14'), { shift: true }), false],
    ['Left on the editor\'s EditContext host is the editor\'s own key',
        cancels('ArrowLeft', editContextHost), false],

    // Decided on the box, after its own listeners and before its container's.
    ['an arrow a handler already used', cancels('ArrowLeft', box('abc', 0), { handled: true }), false],
    ['Right at the end of a box whose container stops the key, as the Problems filter does',
        cancels('ArrowRight', box('err', 3), { stop: 'container' }), true],
    ['Left at the start of that box', cancels('ArrowLeft', box('err', 0), { stop: 'container' }), true],
    ['Right in the middle of that box moves the caret',
        cancels('ArrowRight', box('err', 1), { stop: 'container' }), false],
    ['Left at the start of a box that stops the key itself, as the chat model picker filter does',
        cancels('ArrowLeft', box('gpt', 0), { stop: 'box' }), true],

    ['Up is never pressed for real', cancels('ArrowUp', box('abc', 0)), false],
    ['Down is never pressed for real', cancels('ArrowDown', box('abc', 3)), false],
    ['Tab is not an arrow', cancels('Tab', box('abc', 3)), false],
    ['Home is not an arrow', cancels('Home', box('abc', 0)), false],
    ['a target that takes no text', cancels('ArrowLeft', { tagName: 'DIV' }), false],
];

// The renderer probes visual movement, including bidi runs and caret affinity:
// when the probe does not move the caret the press is at a visual edge and is
// cancelled; when it moves the caret the selection is restored so the native
// move can advance the caret once and scroll the box to keep it in view.
function runRtlProbe(value, start, key, rtlParagraph = false, tag = 'INPUT') {
    const calls = [];
    const restored = [];
    const step = (key === 'ArrowLeft' ? -1 : 1) * (rtlParagraph ? -1 : 1);
    let field;
    const stepCaret = () => {
        const next = Math.max(0, Math.min(field.value.length, field.selectionStart + step));
        field.selectionStart = next;
        field.selectionEnd = next;
    };
    const selection = {
        modify: (...args) => {
            calls.push(args);
            stepCaret();
        },
    };
    const page = newPage(LATER, { selection, keybindings: true });
    field = new Node(page.host, {
        ...box(value, start, start, tag),
        matches: () => true,
        setSelectionRange(s, e) {
            restored.push([s, e]);
            this.selectionStart = s;
            this.selectionEnd = e;
        },
    });
    const cancelled = press(page, field, key);
    if (!cancelled.includes('guard')) stepCaret();
    return { field, calls, restored, cancelled, log: page.log };
}

for (const tag of ['INPUT', 'TEXTAREA']) {
    for (const [key, direction, offset] of [['ArrowLeft', 'left', 0], ['ArrowRight', 'right', 3]]) {
        const moved = runRtlProbe('\u05d0\u05d1\u05d2', offset, key, true, tag);
        const expectedNext = offset === 0 ? 1 : 2;
        cases.push([`${tag} probes ${direction} at a logical endpoint with the renderer`,
            JSON.stringify(moved.calls) === JSON.stringify([['move', direction, 'character']]), true]);
        cases.push([`${tag} restores the caret after a moving renderer probe`,
            JSON.stringify(moved.restored) === JSON.stringify([[offset, offset]]), true]);
        cases.push([`${tag} leaves a moving press in right-to-left text to the native move`,
            moved.cancelled.includes('guard'), false]);
        cases.push([`${tag} steps once when the native move runs after the probe`,
            moved.field.selectionStart === expectedNext && moved.field.selectionEnd === expectedNext, true]);
        cases.push([`${tag} keeps the workbench binding after the renderer probe`,
            moved.log.includes(`keybinding ${key}`), true]);
    }
    for (const [key, direction, offset] of [['ArrowRight', 'right', 0], ['ArrowLeft', 'left', 3]]) {
        const edge = runRtlProbe('\u05d0\u05d1\u05d2', offset, key, true, tag);
        cases.push([`${tag} cancels ${direction} when the renderer probe stays at the visual edge`,
            edge.cancelled.includes('guard'), true]);
        cases.push([`${tag} puts nothing back when the renderer probe stays at the visual edge`,
            edge.restored.length, 0]);
        cases.push([`${tag} leaves the caret at the visual edge`,
            edge.field.selectionStart === offset && edge.field.selectionEnd === offset, true]);
    }
}

{
    const mixedRight = runRtlProbe('ab\u05d0cd', 1, 'ArrowRight', false);
    cases.push(['interior Right in a mixed value ends one step on', mixedRight.field.selectionStart, 2]);
    cases.push(['interior Right in a mixed value is left to the native move', mixedRight.cancelled.includes('guard'), false]);
    cases.push(['interior Right in a mixed value restores the caret before the native move',
        JSON.stringify(mixedRight.restored), JSON.stringify([[1, 1]])]);

    const mixedLeft = runRtlProbe('ab\u05d0cd', 1, 'ArrowLeft', false);
    cases.push(['interior Left in a mixed value ends one step back', mixedLeft.field.selectionStart, 0]);
    cases.push(['interior Left in a mixed value is left to the native move', mixedLeft.cancelled.includes('guard'), false]);

    const mixedEdge = runRtlProbe('ab\u05d0cd', 0, 'ArrowLeft', false);
    cases.push(['Left at the visual left edge of a mixed value is cancelled', mixedEdge.cancelled.includes('guard'), true]);
    cases.push(['Left at the visual left edge of a mixed value leaves the caret', mixedEdge.field.selectionStart, 0]);
    cases.push(['Left at the visual left edge of a mixed value puts nothing back', mixedEdge.restored.length, 0]);

    // When a box cannot restore its selection after Selection.modify moved the caret,
    // the guard cancels the native move so the caret steps once instead of twice.
    let noRestoreField;
    const noRestorePage = newPage(LATER, {
        selection: {
            modify: () => {
                noRestoreField.selectionStart = 1;
                noRestoreField.selectionEnd = 1;
            },
        },
    });
    noRestoreField = new Node(noRestorePage.host, {
        tagName: 'INPUT',
        type: 'text',
        value: '\u05d0\u05d1\u05d2',
        selectionStart: 0,
        selectionEnd: 0,
        matches: () => true,
    });
    const noRestoreCancelled = press(noRestorePage, noRestoreField, 'ArrowLeft');
    if (!noRestoreCancelled.includes('guard')) {
        noRestoreField.selectionStart += 1;
        noRestoreField.selectionEnd += 1;
    }
    cases.push(['a box without setSelectionRange cancels the native move after Selection.modify moves the caret',
        noRestoreCancelled.includes('guard') && noRestoreField.selectionStart === 1, true]);
}

// Left-to-right text needs no renderer move: its logical and visual edges agree, and
// Selection.modify leaves the box unscrolled, which takes the caret of a long line out of sight.
for (const tag of ['INPUT', 'TEXTAREA']) {
    for (const [where, key, offset, cancelled] of [
        ['in the middle', 'ArrowLeft', 2, false],
        ['at the start', 'ArrowLeft', 0, true],
        ['at the end', 'ArrowRight', 5, true],
    ]) {
        const calls = [];
        const page = newPage(LATER, { selection: { modify: (...args) => calls.push(args) } });
        const field = new Node(page.host, { ...box('abcde', offset, offset, tag), matches: () => true });
        const by = press(page, field, key);
        cases.push([`${tag} ${where} in left-to-right text never reaches the renderer move`, calls.length, 0]);
        cases.push([`${tag} ${where} in left-to-right text ${cancelled ? 'is cancelled' : 'is left to the native move'}`,
            by.includes('guard'), cancelled]);
    }
}

// Cancelling stops no binding: the keybinding service on the window still
// gets the key, after the guard.
{
    const page = newPage(BELOW_149, { keybindings: true });
    const field = new Node(page.host, box('abc', 3));
    const cancelledBy = press(page, field, 'ArrowRight');
    cases.push(['the keybinding service still gets a key the guard cancelled',
        cancelledBy.includes('guard') && page.log.includes('keybinding ArrowRight'), true]);
}

// One listener per press, gone once the press is over.
{
    const page = newPage();
    const field = new Node(page.host, box('abc', 1));
    press(page, field, 'ArrowLeft');
    press(page, field, 'ArrowRight', { alt: true });
    cases.push(['the box keeps no listener after its presses', field.listeners.length === 0, true]);
}

// The terminal's textarea takes every arrow in its own capture listener, which
// cancels it and stops its propagation, so the guard's listener there never
// runs. It has to go when the key is over all the same, or each trackpad step
// in a terminal leaves one more on the textarea.
{
    const page = newPage();
    const textarea = new Node(page.host, box('', 0, 0, 'TEXTAREA'));
    textarea.addEventListener('keydown', own('terminal', (e) => {
        e.preventDefault();
        e.stopPropagation();
    }), true);
    for (const key of ['ArrowRight', 'ArrowRight', 'ArrowLeft', 'ArrowRight', 'ArrowLeft']) press(page, textarea, key);
    cases.push(['a box that stops every arrow in its capture listener, as the terminal does, keeps only its own',
        textarea.listeners.length, 1]);
}

// A press stopped on its way down never reaches the box, so its listener does
// not run then. It is gone once the key is over, and must not act on a later
// key at the box either.
{
    const page = newPage();
    const container = new Node(page.host, { tagName: 'DIV' });
    const field = new Node(container, box('abc', 3));
    const stopOnTheWayDown = own('container', (e) => e.stopPropagation());
    container.addEventListener('keydown', stopOnTheWayDown, true);
    press(page, field, 'ArrowRight');
    container.removeEventListener('keydown', stopOnTheWayDown, true);
    cases.push(['a press stopped on its way down leaves no listener on the box', field.listeners.length, 0]);
    cases.push(['a key typed after a press stopped on its way down is not cancelled',
        press(page, field, 'a').includes('guard'), false]);
    cases.push(['and the next Right at the end is cancelled once',
        press(page, field, 'ArrowRight').filter((by) => by === 'guard').length, 1]);
}


// A latch over a keyboard that composes. Gboard 12.4 types every letter on the
// EditContext path as a composition: the character goes to whichever
// EditContext the host has, with no beforeinput, and the editor's own
// textupdate listener types it. A keyboard that commits instead fires a
// cancelable beforeinput on the host first. The interceptor lends the host an
// empty EditContext while Ctrl or Alt is latched, so the next character becomes
// the chord, and gives the editor's back afterwards, blurring and focusing the
// host while it keeps focus, which restarts input, so that the keyboard reads
// the editor's text again rather than keeping the chord's letter in its copy.
//
// NEGATIVE CONTROL, measured: against the interceptor as it was before the
// swap (main at f66e462f) 9 of these 13 cases fail, each with the letter typed
// into the file, the Backspace sent plain, or no restart after the chord. The
// four that pass hold what main already did: a chord that takes focus
// elsewhere, typing in the box it took focus to, focus leaving the host, and a
// Backspace with nothing latched. With the swap but without the restart
// (1fda5cdf) 10 fail: the 8 that expect a blur and focus after the chord or
// after the latch is cleared, and the two that need focus to have left the
// host before the EditContext is given back, typing in Quick Open and a blur
// and focus in one task. With the restart but the EditContext given back as
// focus leaves (099d0235) those two fail alone, the box left empty as on the
// emulator. With the restart made before the chord instead of after it, the
// 7 cases whose chord comes from the empty EditContext or the Backspace
// listener fail. Without the Backspace listener the Backspace case fails: a
// plain Backspace, the empty EditContext still lent and Ctrl still latched, as
// measured on an API 33 emulator with Gboard 12.4. Without the empty
// EditContext marked as hooked, the blur and focus case fails alone: the focus
// hooks the lent EditContext, its compositionstart spends the latch, and the
// letter composed there goes nowhere, with no chord.
{
    const LATCH_INTERCEPTOR = extractInterceptor('{"/":["Slash",191,0]}');

    function latchPage({ startOnTerminal = false, workbench = false } = {}) {
        const log = [];
        const timers = [];
        const listen = (node) => Object.assign(node, {
            listeners: [],
            addEventListener(type, fn, options) {
                this.listeners.push({ type, fn, capture: captureOf(options) });
            },
            removeEventListener(type, fn, options) {
                const capture = captureOf(options);
                this.listeners = this.listeners.filter((l) => !(l.type === type && l.fn === fn && l.capture === capture));
            },
        });
        const window = listen({});
        const document = listen({});
        let page = null;
        function dispatch(target, event) {
            let stopped = false;
            Object.assign(event, {
                target,
                defaultPrevented: false,
                preventDefault() { if (this.cancelable) this.defaultPrevented = true; },
                stopPropagation() { stopped = true; },
                stopImmediatePropagation() { stopped = true; },
                composedPath: () => [target, document, window],
            });
            const phases = [[window, true], [document, true], [target, true], [target, false]];
            if (event.bubbles) phases.push([document, false], [window, false]);
            const outer = window.event;
            window.event = event;
            try {
                for (const [node, capture] of phases) {
                    for (const l of node.listeners.slice()) {
                        if (l.type !== event.type || l.capture !== capture) continue;
                        l.fn.call(node, event);
                        if (stopped) return !event.defaultPrevented;
                    }
                }
                return !event.defaultPrevented;
            } finally {
                window.event = outer;
            }
        }
        class FakeEditContext {
            constructor(name = 'empty') {
                this.name = name;
                this.text = '';
                this.selectionStart = 0;
                this.selectionEnd = 0;
                listen(this);
            }
            updateText(start, end, text) {
                if (start < 0 || end < 0 || start > end || end > this.text.length) {
                    const err = new Error(`IndexSizeError: updateText(${start}, ${end}) out of range for length ${this.text.length}`);
                    err.name = 'IndexSizeError';
                    throw err;
                }
                this.text = this.text.slice(0, start) + text + this.text.slice(end);
            }
            updateSelection(start, end) {
                if (start < 0 || end < 0 || start > this.text.length || end > this.text.length) {
                    const err = new Error(`IndexSizeError: updateSelection(${start}, ${end}) out of range for length ${this.text.length}`);
                    err.name = 'IndexSizeError';
                    throw err;
                }
                this.selectionStart = start;
                this.selectionEnd = end;
            }
            dispatchEvent(event) {
                for (const l of this.listeners.slice()) if (l.type === event.type) l.fn(event);
                return true;
            }
            fire(type, init = {}) {
                if (type === 'textupdate') {
                    const start = init.updateRangeStart === undefined ? this.selectionStart : init.updateRangeStart;
                    const end = init.updateRangeEnd === undefined ? this.selectionEnd : init.updateRangeEnd;
                    const caret = start + init.text.length;
                    init = { updateRangeStart: start, updateRangeEnd: end, selectionStart: caret, selectionEnd: caret, ...init };
                    this.updateText(start, end, init.text);
                    this.updateSelection(init.selectionStart, init.selectionEnd);
                }
                return this.dispatchEvent({ type, ...init });
            }
        }
        const own = new FakeEditContext('editor');
        own.addEventListener('textupdate', (e) => log.push(`editor typed ${e.text}`));
        // The EditContext the keyboard's input goes to, as Blink keeps it: the
        // focused element's, taken when the element gains focus or is given
        // another while focused, and given up once focus has left the element
        // if the element still has it. One swapped in while focus is leaving
        // is not the one given up, so the one taken out stays active.
        const ime = { active: own };
        let attached = own;
        const host = listen({
            tagName: 'DIV',
            classList: { contains: (name) => name === 'native-edit-context' },
            get editContext() { return attached; },
            set editContext(ec) {
                if (document.activeElement === host && ime.active === attached) ime.active = ec;
                attached = ec;
            },
            blur() {
                log.push('blur host');
                if (document.activeElement !== host) return;
                document.activeElement = null;
                // Blink finishes the composition of the element it takes focus from.
                if (attached.composing) { attached.composing = false; attached.fire('compositionend'); }
                dispatch(host, { type: 'focusout', bubbles: true });
                if (ime.active === attached) ime.active = null;
            },
            focus() {
                log.push('focus host');
                if (document.activeElement === host) return;
                document.activeElement = host;
                ime.active = attached;
                dispatch(host, { type: 'focusin', bubbles: true });
            },
            dispatchEvent(event) { return dispatch(host, event); },
        });
        // The workbench's keybinding service, as far as a chord goes. A chord
        // that opens Quick Open moves focus into its box.
        const quickOpen = listen({ tagName: 'INPUT', value: '', classList: { contains: () => false } });
        quickOpen.dispatchEvent = (event) => dispatch(quickOpen, event);
        host.addEventListener('keydown', (e) => {
            // A key the keyboard hands over as 229 is no key to the editor's keybindings.
            if (e.keyCode === 229) return;
            log.push(`chord ${e.key}${e.ctrlKey ? ' ctrl' : ''}${e.altKey ? ' alt' : ''}${e.shiftKey ? ' shift' : ''} ${e.code} ${e.keyCode}`);
            if (page.chordTakesFocus && e.ctrlKey) { host.blur(); document.activeElement = quickOpen; }
        });
        // The terminal's textarea: focusable, with no EditContext, so nothing is lent to it.
        const terminal = { tagName: 'TEXTAREA', classList: { contains: () => false } };
        document.activeElement = startOnTerminal ? terminal : host;
        window.__vscodroid = {};
        const event = function (type, init) { return { type, ...init }; };
        // The workbench's side of a chord, as far as the editor's focus goes. The
        // first key of a chord switches its IME off, and the editor answers by
        // moving focus from the EditContext host to a read-only textarea; the key
        // that ends the chord, or the five seconds it waits, switches it on and the
        // editor focuses its host again. A key the keyboard hands over as 229 is
        // ignored for keybindings, and so is a modifier alone.
        class FakeElement {
            constructor(name) { this.name = name; this.classList = { contains: (n) => n === name }; this.tagName = 'TEXTAREA'; }
            focus() {
                if (this === host) return focusHost.call(this);
                log.push(`focus ${this.name}`);
                if (document.activeElement === host) host.blur();
                document.activeElement = this;
                ime.active = null;
            }
        }
        // Editor hosts and the IME box use the same focus prototype.
        const focusHost = host.focus;
        host.focus = function () { return FakeElement.prototype.focus.call(this); };
        const readOnlyBox = listen(new FakeElement('ime-text-area'));
        readOnlyBox.dispatchEvent = (event) => dispatch(readOnlyBox, event);
        const chordKey = (e) => (e.ctrlKey && e.key === 'k') || (e.key === 'Escape' && page.zen);
        if (workbench) {
            window.addEventListener('keydown', (e) => {
                if (e.keyCode === 229 || ['Control', 'Shift', 'Alt', 'Meta'].includes(e.key)) return;
                if (page.chordPending) {
                    page.chordPending = false;
                    log.push(`workbench ends the chord at ${e.key}`);
                    host.focus();
                } else if (chordKey(e)) {
                    page.chordPending = true;
                    log.push('workbench waits for the second key');
                    readOnlyBox.focus();
                }
            }, false);
        }
        vm.runInContext(LATCH_INTERCEPTOR, vm.createContext({
            window, document, navigator: { userAgent: AT_149 },
            EditContext: FakeEditContext,
            TextUpdateEvent: event,
            InputEvent: event,
            KeyboardEvent: event,
            ...(workbench ? { HTMLElement: FakeElement } : {}),
            setTimeout: (fn, delay = 0) => { timers.push({ fn, delay }); },
        }));
        page = {
            log, host, own, terminal,
            // The tasks queued so far, not what they queue and not a timer of seconds.
            flush() {
                const due = timers.filter((x) => x.delay < 1000);
                for (const x of due) timers.splice(timers.indexOf(x), 1);
                for (const x of due) x.fn();
            },
            // The timers that fall due within `ms` more.
            advance(ms) {
                const due = timers.filter((x) => x.delay <= ms);
                for (const x of due) timers.splice(timers.indexOf(x), 1);
                for (const x of due) x.fn();
            },
            chordPending: false,
            zen: false,
            readOnlyBox,
            // The user taps a box elsewhere, as Quick Open's, and types into it.
            moveFocusToQuickOpen() { host.blur(); document.activeElement = quickOpen; },
            // A character the page may take or the interceptor may cancel; true when typed.
            input(target, text) {
                return dispatch(target, { type: 'beforeinput', inputType: 'insertText', data: text, bubbles: true, cancelable: true });
            },
            // What ExtraKeyRow pushes, all three flags at once.
            latch(mods = {}) {
                const m = window.__vscodroid;
                m.ctrl = !!mods.ctrl; m.alt = !!mods.alt; m.shift = !!mods.shift;
                page.flush();
            },
            // A composing keyboard: no beforeinput, the text goes to the host's
            // EditContext, the lent one included, opening a composition there.
            compose(text) {
                const ec = host.editContext;
                if (!ec.composing) { ec.composing = true; ec.fire('compositionstart'); }
                ec.fire('textupdate', { text });
            },
            // A committing keyboard: no beforeinput on this path either, and
            // the text goes to the host's EditContext with no composition, as
            // measured on an API 36 emulator with Gboard 18.4.1.
            commit(text) {
                host.editContext.fire('textupdate', { text });
            },
            // What the keyboard types where focus is now: into the active
            // EditContext if one is, otherwise into Quick Open's box.
            typeIme(text) {
                if (ime.active) ime.active.fire('textupdate', { text });
                else if (document.activeElement === quickOpen) quickOpen.value += text;
            },
            quickOpen,
            // A key the keyboard sends as a press, as Gboard sends Backspace
            // when there is nothing before the caret: no code, no modifiers.
            key(key, keyCode) {
                dispatch(host, { type: 'keydown', key, code: '', keyCode, bubbles: true, cancelable: true });
            },
            // The keydown a soft keyboard sends for a key it handles itself, ahead
            // of the text: trusted, key code 229, nothing else to read.
            imeKey() {
                dispatch(document.activeElement || host, {
                    type: 'keydown', key: 'Unidentified', code: '', keyCode: 229, isTrusted: true, bubbles: true, cancelable: true,
                });
            },
            // Focus going into a frame: the window is blurred with the frame's
            // element already the active one. Without a frame, the app losing the
            // window, the active element stays where it was.
            blurWindow(intoFrame) {
                if (intoFrame) document.activeElement = listen({ tagName: 'IFRAME', classList: { contains: () => false } });
                for (const l of window.listeners.slice()) if (l.type === 'blur' && !l.capture) l.fn.call(window, { type: 'blur', target: window });
            },
            // A focus event at the frame's own element, which the top document may or may not be sent.
            frameFocusin() { dispatch(document.activeElement, { type: 'focusin', bubbles: true }); },
            // Focus on nothing in particular, as when a tap lands on a spot that takes none: no focusin comes.
            focusNowhere() { document.activeElement = null; },
            mods: () => window.__vscodroid,
        };
        return page;
    }

    const latchCase = (name, act, want, options) => {
        const page = latchPage(options);
        // A listener that throws reaches the caller of dispatchEvent here, where a browser
        // logs it and goes on, so it is a state to compare and not the end of the run.
        let got;
        try {
            got = act(page);
        } catch (error) {
            got = { threw: `${error.name}: ${error.message}` };
        }
        cases.push([name, JSON.stringify(got), JSON.stringify(want)]);
    };
    const state = (p) => ({ log: p.log, editContext: p.host.editContext.name, ctrl: p.mods().ctrl, alt: p.mods().alt });

    for (const [modifier, text] of [['ctrl', 'hello'], ['alt', 'world'], ['ctrl', '\ud83d\ude00'], ['ctrl', 'e\u0301'], ['alt', 'first\nsecond']]) {
        const p = latchPage();
        const before = 'left OLD right';
        const from = 5;
        const to = 8;
        p.own.updateText(0, 0, before);
        p.own.updateSelection(from, to);
        const received = [];
        p.own.addEventListener('textupdate', (event) => received.push(event));
        p.latch({ [modifier]: true });
        const borrowed = p.host.editContext;
        p.commit(text);
        const expected = before.slice(0, from) + text + before.slice(to);
        const event = received[0];
        const got = { text: p.own.text, count: received.length,
            range: event && [event.updateRangeStart, event.updateRangeEnd, event.selectionStart, event.selectionEnd],
            caret: [p.own.selectionStart, p.own.selectionEnd],
            restored: p.host.editContext === p.own, latched: !!(p.mods().ctrl || p.mods().alt || p.mods().shift),
            chords: p.log.filter((line) => line.startsWith('chord ')).length };
        cases.push([`${modifier} preserves the complete ${JSON.stringify(text)} commit`, JSON.stringify(got),
            JSON.stringify({ text: expected, count: 1, range: [from, to, from + text.length, from + text.length],
                caret: [from + text.length, from + text.length], restored: true, latched: false, chords: 0 })]);
        borrowed.fire('textupdate', { text });
        cases.push([`a returned ${modifier} context cannot insert ${JSON.stringify(text)} again`, received.length, 1]);
    }

    // Backward selection (selectionStart > selectionEnd) must normalize [lo, hi]
    // before updating the editor's EditContext and clamping the resulting caret.
    {
        const p = latchPage();
        p.own.updateText(0, 0, '0123456789');
        p.own.updateSelection(8, 3);
        const received = [];
        p.own.addEventListener('textupdate', (event) => received.push(event));
        p.latch({ ctrl: true });
        let thrown = null;
        try {
            p.host.editContext.fire('textupdate', { text: 'hello', selectionStart: 5, selectionEnd: 5 });
        } catch (err) {
            thrown = err.name || err.message;
        }
        const event = received[0];
        const got = {
            thrown,
            text: p.own.text,
            count: received.length,
            range: event && [event.updateRangeStart, event.updateRangeEnd, event.selectionStart, event.selectionEnd],
            caret: [p.own.selectionStart, p.own.selectionEnd],
            restored: p.host.editContext === p.own,
            latched: !!(p.mods().ctrl || p.mods().alt || p.mods().shift),
            chords: p.log.filter((line) => line.startsWith('chord ')).length,
        };
        cases.push([
            'backward selection with multi-char textupdate replaces [lo, hi] cleanly without IndexSizeError',
            JSON.stringify(got),
            JSON.stringify({
                thrown: null,
                text: '012hello89',
                count: 1,
                range: [3, 8, 8, 8],
                caret: [8, 8],
                restored: true,
                latched: false,
                chords: 0,
            }),
        ]);
    }
    {
        const p = latchPage();
        p.own.updateText(0, 0, '0123456789');
        p.own.updateSelection(8, 3);
        const received = [];
        p.own.addEventListener('textupdate', (event) => received.push(event));
        p.latch({ alt: true });
        let thrown = null;
        try {
            p.host.editContext.fire('textupdate', { text: 'hi', selectionStart: 2, selectionEnd: 2 });
        } catch (err) {
            thrown = err.name || err.message;
        }
        const event = received[0];
        const got = {
            thrown,
            text: p.own.text,
            range: event && [event.updateRangeStart, event.updateRangeEnd, event.selectionStart, event.selectionEnd],
            caret: [p.own.selectionStart, p.own.selectionEnd],
            restored: p.host.editContext === p.own,
            latched: !!(p.mods().ctrl || p.mods().alt || p.mods().shift),
        };
        cases.push([
            'backward selection with shorter replacement places caret at lo + selection',
            JSON.stringify(got),
            JSON.stringify({
                thrown: null,
                text: '012hi89',
                range: [3, 8, 5, 5],
                caret: [5, 5],
                restored: true,
                latched: false,
            }),
        ]);
    }
    {
        const p = latchPage();
        p.own.updateText(0, 0, '0123456789');
        p.own.updateSelection(8, 3);
        const received = [];
        p.own.addEventListener('textupdate', (event) => received.push(event));
        p.latch({ alt: true });
        let thrown = null;
        try {
            p.host.editContext.dispatchEvent({
                type: 'textupdate',
                text: 'hi',
                updateRangeStart: 0,
                updateRangeEnd: 0,
                selectionStart: 99,
                selectionEnd: 99,
            });
        } catch (err) {
            thrown = err.name || err.message;
        }
        const event = received[0];
        const got = {
            thrown,
            text: p.own.text,
            range: event && [event.updateRangeStart, event.updateRangeEnd, event.selectionStart, event.selectionEnd],
            caret: [p.own.selectionStart, p.own.selectionEnd],
            restored: p.host.editContext === p.own,
            latched: !!(p.mods().ctrl || p.mods().alt || p.mods().shift),
        };
        cases.push([
            'backward selection with out-of-range selection clamps caret to new text length',
            JSON.stringify(got),
            JSON.stringify({
                thrown: null,
                text: '012hi89',
                range: [3, 8, 7, 7],
                caret: [7, 7],
                restored: true,
                latched: false,
            }),
        ]);
    }

    latchCase('Ctrl latched, a composing keyboard\'s p is Ctrl+P and reaches no text',
        (p) => { p.latch({ ctrl: true }); p.compose('p'); return state(p); },
        { log: ['chord p ctrl KeyP 80', 'blur host', 'focus host'], editContext: 'editor', ctrl: false, alt: false });
    latchCase('Ctrl latched over a word still composing: the word ends first, then p is the chord',
        (p) => { p.compose('al'); p.latch({ ctrl: true }); p.compose('p'); return state(p); },
        { log: ['editor typed al', 'blur host', 'focus host', 'chord p ctrl KeyP 80', 'blur host', 'focus host'], editContext: 'editor', ctrl: false, alt: false });
    latchCase('Ctrl+/ resolves through the chord table',
        (p) => { p.latch({ ctrl: true }); p.compose('/'); return state(p); },
        { log: ['chord / ctrl Slash 191', 'blur host', 'focus host'], editContext: 'editor', ctrl: false, alt: false });
    latchCase('Alt latched, a composing keyboard\'s x is Alt+X',
        (p) => { p.latch({ alt: true }); p.compose('x'); return state(p); },
        { log: ['chord x alt KeyX 88', 'blur host', 'focus host'], editContext: 'editor', ctrl: false, alt: false });
    // The keyboard committed the chord's letter into the empty EditContext and
    // keeps it in its own copy of the text: Gboard 12.4 then built the next
    // word from that copy, `ab`, Ctrl, `s` and `c` leaving `ababsc`. So input
    // is restarted, after the chord has run, which the order of the log shows.
    latchCase('a committing keyboard\'s letter is the chord too, once, then input restarts',
        (p) => { p.latch({ ctrl: true }); p.commit('s'); return state(p); },
        { log: ['chord s ctrl KeyS 83', 'blur host', 'focus host'], editContext: 'editor', ctrl: false, alt: false });
    latchCase('a chord that takes focus elsewhere, as Ctrl+P does, restarts nothing',
        (p) => { p.chordTakesFocus = true; p.latch({ ctrl: true }); p.commit('p'); return state(p); },
        { log: ['chord p ctrl KeyP 80', 'blur host'], editContext: 'editor', ctrl: false, alt: false });
    // Given back while focus was still leaving, the editor's EditContext was
    // the one Blink took from the keyboard, and the empty one went on taking
    // what was typed in Quick Open: on an API 33 emulator with Gboard 12.4,
    // `sugg` typed after Ctrl then `p` left the box empty.
    latchCase('what is typed in the box a chord moved focus to reaches that box',
        (p) => { p.chordTakesFocus = true; p.latch({ ctrl: true }); p.commit('p'); p.flush(); p.typeIme('sugg'); return { log: p.log, box: p.quickOpen.value, editContext: p.host.editContext.name }; },
        { log: ['chord p ctrl KeyP 80', 'blur host'], box: 'sugg', editContext: 'editor' });
    latchCase('a blur and focus in one task, as the keyboard guard makes, keeps the EditContext lent',
        (p) => { p.latch({ ctrl: true }); p.host.blur(); p.host.focus(); p.flush(); p.compose('p'); return state(p); },
        { log: ['blur host', 'focus host', 'chord p ctrl KeyP 80', 'blur host', 'focus host'], editContext: 'editor', ctrl: false, alt: false });
    latchCase('clearing the latch gives the editor its EditContext back, restarts input, and the next letter is typed',
        (p) => { p.latch({ ctrl: true }); p.latch({}); p.compose('p'); return state(p); },
        { log: ['blur host', 'focus host', 'editor typed p'], editContext: 'editor', ctrl: false, alt: false });
    latchCase('focus leaving the host gives the editor its EditContext back, and restarts nothing',
        (p) => { p.latch({ ctrl: true }); p.host.blur(); p.flush(); return { log: p.log, editContext: p.host.editContext.name }; },
        { log: ['blur host'], editContext: 'editor' });
    // A latch is spent by the character it was meant for even where nothing is
    // cancelled. Left standing, a forgotten Shift turns a later tap on the row's
    // `/` into `?`, and a Ctrl makes the next letter a chord nobody asked for.
    latchCase('a lone Shift is spent by the character the keyboard types, which is typed as it came',
        (p) => { p.latch({ shift: true }); const typed = p.input(p.host, 'a'); return { typed, shift: p.mods().shift }; },
        { typed: true, shift: false });
    latchCase('Ctrl latched, a word the keyboard inserts in one beforeinput is typed, not a chord, and spends the latch',
        (p) => {
            p.latch({ ctrl: true });
            const typed = p.input(p.host, 'hello');
            return { typed, ctrl: p.mods().ctrl, alt: p.mods().alt, shift: p.mods().shift, chords: p.log.filter((line) => line.startsWith('chord ')) };
        },
        { typed: true, ctrl: false, alt: false, shift: false, chords: [] });
    latchCase('focus going into a frame spends the latch, since no chord can follow it there',
        (p) => { p.latch({ ctrl: true, shift: true }); p.blurWindow(true); return { ctrl: p.mods().ctrl, alt: p.mods().alt, shift: p.mods().shift }; },
        { ctrl: false, alt: false, shift: false });
    latchCase('the window losing focus with the editor still active keeps the latch',
        (p) => { p.latch({ ctrl: true }); p.blurWindow(false); return { ctrl: p.mods().ctrl }; },
        { ctrl: true });
    // The blur above is the only signal this document gets of a frame taking focus, so a
    // latch the row sets while the frame already has it meets none, and what is typed there
    // is out of reach: it stood until the editor had focus again and was the first letter's.
    //
    // NEGATIVE CONTROL, measured: against the interceptor as it was (main at 819cb3dd) the
    // first case fails with the letter a chord, Ctrl+A, and the second with Shift still
    // latched; the four after them pass, since they hold what main already did. Each of
    // these single edits to the fix fails at least one of them: spending at every focusin
    // and not only for a latch set in a frame, setting the mark for a latch wherever focus
    // is, never clearing it with the latch, Shift left a plain property, and a focusin at
    // the frame's own element taken for focus coming back.
    latchCase('a latch set while a frame has focus is spent when focus comes back, so the next letter is typed and no chord',
        (p) => { p.blurWindow(true); p.latch({ ctrl: true }); p.host.focus(); p.flush(); p.commit('a'); return state(p); },
        { log: ['focus host', 'editor typed a'], editContext: 'editor', ctrl: false, alt: false });
    latchCase('a Shift set while a frame has focus is spent when focus comes back',
        (p) => { p.blurWindow(true); p.latch({ shift: true }); p.host.focus(); p.flush(); return { shift: p.mods().shift }; },
        { shift: false });
    latchCase('a latch set after focus came back from a frame is kept, and the next letter is the chord',
        (p) => { p.blurWindow(true); p.host.focus(); p.flush(); p.latch({ ctrl: true }); p.compose('p'); return state(p); },
        { log: ['focus host', 'chord p ctrl KeyP 80', 'blur host', 'focus host'], editContext: 'editor', ctrl: false, alt: false });
    // Focus can leave a frame for a spot that takes none, and no focusin says so. A latch set
    // there is not a frame's, and the tap into the editor that follows is meant to carry it.
    latchCase('a latch set after focus left a frame for nowhere is kept: the tap into the editor carries it',
        (p) => { p.blurWindow(true); p.focusNowhere(); p.latch({ ctrl: true }); p.host.focus(); p.flush(); p.compose('p'); return state(p); },
        { log: ['focus host', 'chord p ctrl KeyP 80', 'blur host', 'focus host'], editContext: 'editor', ctrl: false, alt: false });
    // A focus event at the frame's own element is focus still in the frame, not coming back.
    latchCase('a focusin at the frame\'s own element keeps the latch it carries',
        (p) => { p.blurWindow(true); p.latch({ ctrl: true }); p.frameFocusin(); return { ctrl: p.mods().ctrl }; },
        { ctrl: true });
    // The mark goes with the latch: one cleared in the frame leaves nothing to spend later.
    latchCase('a latch cleared in the frame leaves no mark: one set later outside it is carried into the editor',
        (p) => {
            p.blurWindow(true);
            p.latch({ ctrl: true });
            p.latch({});
            p.focusNowhere();
            p.latch({ ctrl: true });
            p.host.focus();
            p.flush();
            p.compose('p');
            return state(p);
        },
        { log: ['focus host', 'chord p ctrl KeyP 80', 'blur host', 'focus host'], editContext: 'editor', ctrl: false, alt: false });
    // A keyboard that commits on the EditContext path sends a textupdate and no beforeinput
    // (measured on an API 36 emulator with Gboard 18.4.1, see the KDoc), and nothing lends
    // an EditContext for a lone Shift, so only the textupdate can spend it.
    //
    // NEGATIVE CONTROL, measured: against main at 819cb3dd the first case fails with Shift
    // still latched after the letter; the second passes. Without the hook the first fails
    // too, and a hook that spends on an update with no text fails the second.
    latchCase('a lone Shift is spent by a letter a committing keyboard types into the editor',
        (p) => { p.latch({ shift: true }); p.imeKey(); p.commit('a'); return { log: p.log, shift: p.mods().shift }; },
        { log: ['editor typed a'], shift: false });
    latchCase('a text update with no text, a selection the keyboard sets, leaves a lone Shift lit',
        (p) => { p.latch({ shift: true }); p.commit(''); return { shift: p.mods().shift }; },
        { shift: true });
    latchCase('a selection-only update waits for the character',
        (p) => { p.latch({ ctrl: true }); p.compose(''); p.compose('p'); return state(p); },
        { log: ['chord p ctrl KeyP 80', 'blur host', 'focus host'], editContext: 'editor', ctrl: false, alt: false });
    // The empty EditContext has nothing before the caret to delete, so the
    // keyboard's Backspace comes as a key press, which the editor would take
    // as a plain Backspace with the latch still on.
    latchCase('Ctrl latched, the keyboard\'s Backspace sent as a key press is Ctrl+Backspace',
        (p) => { p.latch({ ctrl: true }); p.key('Backspace', 8); return state(p); },
        { log: ['chord Backspace ctrl Backspace 8', 'blur host', 'focus host'], editContext: 'editor', ctrl: false, alt: false });
    latchCase('with nothing latched that Backspace reaches the editor as it came',
        (p) => { p.key('Backspace', 8); return state(p); },
        { log: ['chord Backspace  8'], editContext: 'editor', ctrl: false, alt: false });
    // A latch set while focus is somewhere else, and focus moving into the editor
    // afterwards. The swap is made for the host that has focus when the latch is
    // set, so a host that takes focus later had nothing lent: a composing keyboard
    // typed the letter and spent the latch with no chord.
    latchCase('Ctrl latched elsewhere, then focus moves to the editor: the next letter is the chord',
        (p) => { p.latch({ ctrl: true }); p.host.focus(); p.flush(); p.compose('p'); return state(p); },
        { log: ['focus host', 'chord p ctrl KeyP 80', 'blur host', 'focus host'], editContext: 'editor', ctrl: false, alt: false },
        { startOnTerminal: true });
    // The restart that ends a composing word is itself a focus change into the
    // host. Taken for a focus move it schedules another swap, whose give-back
    // restarts again, and so on for as long as the latch is held.
    //
    // NEGATIVE CONTROL, measured: against main at 9e58d711 the first case fails,
    // the letter typed into the editor and the latch spent with no chord, and the
    // second passes. A focus listener that schedules the swap without the early
    // return in takeNextCharacter fails the second with five restarts in the log.
    latchCase('Ctrl latched over a word still composing restarts input once, however long it idles',
        (p) => { p.compose('al'); p.latch({ ctrl: true }); p.flush(); p.flush(); p.flush(); p.flush(); return { log: p.log, editContext: p.host.editContext.name }; },
        { log: ['editor typed al', 'blur host', 'focus host'], editContext: 'empty' });
    // Chromium ends a composition on an empty commit and sends no compositionend,
    // so the mark kept for it stands, the blur has nothing left to end, and every
    // later latch restarted input again until a word happened to end normally.
    latchCase('a composition that ended without an event is restarted for once, not at every latch',
        (p) => {
            p.compose('al');
            p.host.editContext.composing = false;
            p.latch({ ctrl: true });
            p.latch({});
            p.latch({ ctrl: true });
            return { log: p.log, editContext: p.host.editContext.name };
        },
        { log: ['editor typed al', 'blur host', 'focus host', 'blur host', 'focus host'], editContext: 'empty' });

    // A chord the row started waits for its second key, and the soft keyboard
    // types that key as a plain letter, which the workbench cannot read as a
    // key: the keyboard reports it as key code 229 whatever has focus, and with
    // the row's first key no longer moving focus to the read-only box the letter
    // went into the file while the chord waited. While such a chord waits the
    // interceptor lends the empty EditContext as it does for a latch, so the
    // next character is the chord's second key. The wait begins where the
    // workbench is seen to switch its IME off and ends at a key that is not a
    // modifier, at five seconds, or when focus is not on the editor.
    const chordCase = (name, act, want, options) => latchCase(name, act, want, { workbench: true, ...options });
    const chordState = (p) => ({
        chords: p.log.filter((line) => line.startsWith('chord ')),
        typed: p.log.filter((line) => line.startsWith('editor typed ')),
        editContext: p.host.editContext.name,
    });
    // The row's Ctrl, then k on the soft keyboard, typed as a keyboard that commits types it or one that composes.
    const startFromRow = (p, how = 'commit') => { p.latch({ ctrl: true }); p[how]('k'); p.flush(); p.flush(); };
    const hardwareKey = (key, code, keyCode, mods = {}) => ({
        type: 'keydown', key, code, keyCode, isTrusted: true, bubbles: true, cancelable: true, ...mods,
    });

    chordCase('Ctrl+K from the row, then a plain z from a committing keyboard, is Ctrl+K Z and types nothing',
        (p) => { startFromRow(p); p.commit('z'); p.flush(); return chordState(p); },
        { chords: ['chord k ctrl KeyK 75', 'chord z KeyZ 90'], typed: [], editContext: 'editor' });
    chordCase('the same with a keyboard that composes, as Gboard 12.4 does',
        (p) => { startFromRow(p, 'compose'); p.compose('z'); p.flush(); return chordState(p); },
        { chords: ['chord k ctrl KeyK 75', 'chord z KeyZ 90'], typed: [], editContext: 'editor' });
    // The keyboard sends a keydown with key code 229 for the key before its text
    // arrives, and a task that keydown queued runs before the text: the keydown
    // is not the key that ends the chord.
    chordCase('a z announced by a keydown with key code 229 before its text is still the second key',
        (p) => { startFromRow(p); p.imeKey(); p.flush(); p.commit('z'); p.flush(); return chordState(p); },
        { chords: ['chord k ctrl KeyK 75', 'chord z KeyZ 90'], typed: [], editContext: 'editor' });
    chordCase('the same with a keyboard that composes the z',
        (p) => { startFromRow(p, 'compose'); p.imeKey(); p.flush(); p.compose('z'); p.flush(); return chordState(p); },
        { chords: ['chord k ctrl KeyK 75', 'chord z KeyZ 90'], typed: [], editContext: 'editor' });
    chordCase('a letter after the chord has ended at its second key is typed as ever',
        (p) => { startFromRow(p); p.commit('z'); p.flush(); p.commit('q'); return chordState(p); },
        { chords: ['chord k ctrl KeyK 75', 'chord z KeyZ 90'], typed: ['editor typed q'], editContext: 'editor' });
    chordCase('a chord left unanswered keeps the EditContext lent until the workbench\'s five seconds are over, then the letter is typed',
        (p) => {
            startFromRow(p);
            p.advance(4999);
            const early = p.host.editContext.name;
            p.advance(5000);
            p.commit('q');
            return { early, ...chordState(p) };
        },
        { early: 'empty', chords: ['chord k ctrl KeyK 75'], typed: ['editor typed q'], editContext: 'editor' });
    // The row sends Escape as a key, with no latch and no character, so the wait has
    // to begin where the workbench switches its IME off and not at a latch.
    chordCase('Esc Esc in Zen Mode: the first Esc from the row lends the EditContext, the second ends the chord and gives it back',
        (p) => {
            p.zen = true;
            p.key('Escape', 27);
            p.flush();
            const lent = p.host.editContext.name;
            p.key('Escape', 27);
            p.flush();
            return { lent, ...chordState(p) };
        },
        { lent: 'empty', chords: ['chord Escape  27', 'chord Escape  27'], typed: [], editContext: 'editor' });
    chordCase('Ctrl+K Ctrl+S from the row: the second Ctrl is latched with the EditContext already lent, and Ctrl+S is the chord',
        (p) => { startFromRow(p); p.latch({ ctrl: true }); p.commit('s'); p.flush(); return chordState(p); },
        { chords: ['chord k ctrl KeyK 75', 'chord s ctrl KeyS 83'], typed: [], editContext: 'editor' });
    // A hardware keyboard's keys are trusted: the editor still moves focus to the
    // read-only box, so nothing is lent and the letter comes as a key.
    chordCase('a hardware chord is untouched: focus moves to the read-only box, nothing is lent, the letter is a key event',
        (p) => {
            p.host.dispatchEvent(hardwareKey('k', 'KeyK', 75, { ctrlKey: true }));
            p.flush();
            const lent = p.host.editContext.name;
            p.readOnlyBox.dispatchEvent(hardwareKey('z', 'KeyZ', 90));
            p.flush();
            return { lent, log: p.log, editContext: p.host.editContext.name };
        },
        { lent: 'editor',
            log: ['chord k ctrl KeyK 75', 'workbench waits for the second key', 'focus ime-text-area', 'blur host',
                'workbench ends the chord at z', 'focus host'],
            editContext: 'editor' });
    chordCase('a chord another key ends, such as Enter from a hardware keyboard, is over: the next letter is typed, not taken',
        (p) => { startFromRow(p); p.host.dispatchEvent(hardwareKey('Enter', 'Enter', 13)); p.flush(); p.commit('q'); return chordState(p); },
        { chords: ['chord k ctrl KeyK 75', 'chord Enter Enter 13'], typed: ['editor typed q'], editContext: 'editor' });
    chordCase('a word still composing when the row starts the chord is typed once, and z is still the second key',
        (p) => { p.compose('al'); startFromRow(p); p.commit('z'); p.flush(); return chordState(p); },
        { chords: ['chord k ctrl KeyK 75', 'chord z KeyZ 90'], typed: ['editor typed al'], editContext: 'editor' });
    // A whole word in one commit, as a next-word prediction chip makes it, is text and
    // not a key; the chord is still waiting for its second key afterwards.
    chordCase('a word a prediction chip commits in one piece is inserted, and the chord still waits for its second key',
        (p) => {
            startFromRow(p);
            p.commit('hello');
            p.flush();
            p.flush();
            const word = p.own.text;
            p.commit('z');
            p.flush();
            return { word, ...chordState(p) };
        },
        { word: 'hello', chords: ['chord k ctrl KeyK 75', 'chord z KeyZ 90'], typed: ['editor typed hello'], editContext: 'editor' });
    chordCase('a chord the workbench has left no longer takes the next letter',
        (p) => {
            startFromRow(p);
            // Ending chord mode restores the editor's IME and focuses its host.
            p.chordPending = false;
            p.host.focus();
            p.flush();
            p.commit('z');
            p.flush();
            return chordState(p);
        },
        { chords: ['chord k ctrl KeyK 75'], typed: ['editor typed z'], editContext: 'editor' });
    chordCase('focus leaving the editor during the chord: what is typed in the box it went to is typed there',
        (p) => {
            startFromRow(p);
            p.moveFocusToQuickOpen();
            p.flush();
            const s = chordState(p); return { typed: p.input(p.quickOpen, 'x'), chords: s.chords, editContext: s.editContext };
        },
        { typed: true, chords: ['chord k ctrl KeyK 75'], editContext: 'editor' });

    // The soft keyboard's Backspace as a key press while a chord waits, with no Ctrl or Alt
    // latched. The empty EditContext is lent for the chord's second key, so the Backspace
    // is relayed as the edit that stands for it, and with a chord waiting the listener
    // turns that edit into a keydown at the same host: a Backspace with no modifier, which
    // the relay took for the keyboard's own again, to the end of the stack. The workbench
    // never saw the key and the chord stayed pending.
    //
    // NEGATIVE CONTROL, measured: against the interceptor as it was (main at 819cb3dd) the
    // first four cases fail with RangeError: Maximum call stack size exceeded, and the
    // Alt and Ctrl cases pass, since they hold the relay's own job, which main already did.
    // Without the flag the first three fail, and a flag never lowered fails the fourth.
    const endedAt = (p) => p.log.filter((line) => line.startsWith('workbench ends'));
    chordCase('Ctrl+K from the row, then the keyboard\'s Backspace as a key press: the workbench gets it once, as the second key',
        (p) => { startFromRow(p); p.key('Backspace', 8); p.flush(); return { ...chordState(p), ended: endedAt(p) }; },
        { chords: ['chord k ctrl KeyK 75', 'chord Backspace Backspace 8'], typed: [], editContext: 'editor',
            ended: ['workbench ends the chord at Backspace'] });
    chordCase('the same with Shift latched after the chord began: the relay does not test Shift, so it recursed too',
        (p) => { startFromRow(p); p.latch({ shift: true }); p.key('Backspace', 8); p.flush(); return { ...chordState(p), shift: p.mods().shift }; },
        { chords: ['chord k ctrl KeyK 75', 'chord Backspace shift Backspace 8'], typed: [], editContext: 'editor', shift: false });
    chordCase('and the chord is over after it: the next letter is typed',
        (p) => { startFromRow(p); p.key('Backspace', 8); p.flush(); p.commit('q'); return chordState(p); },
        { chords: ['chord k ctrl KeyK 75', 'chord Backspace Backspace 8'], typed: ['editor typed q'], editContext: 'editor' });
    // The relay is on again once it has done its job: a flag left up would turn the next one off.
    chordCase('a Backspace relayed for a latch after the one a chord took is relayed too',
        (p) => { startFromRow(p); p.key('Backspace', 8); p.flush(); p.latch({ ctrl: true }); p.key('Backspace', 8); p.flush(); return chordState(p); },
        { chords: ['chord k ctrl KeyK 75', 'chord Backspace Backspace 8', 'chord Backspace ctrl Backspace 8'], typed: [], editContext: 'editor' });
    chordCase('Alt latched while a chord waits: the Backspace is Alt+Backspace, as the relay made it before',
        (p) => { startFromRow(p); p.latch({ alt: true }); p.key('Backspace', 8); p.flush(); return chordState(p); },
        { chords: ['chord k ctrl KeyK 75', 'chord Backspace alt Backspace 8'], typed: [], editContext: 'editor' });
    chordCase('Ctrl latched while a chord waits: the Backspace is Ctrl+Backspace, as the relay made it before',
        (p) => { startFromRow(p); p.latch({ ctrl: true }); p.key('Backspace', 8); p.flush(); return chordState(p); },
        { chords: ['chord k ctrl KeyK 75', 'chord Backspace ctrl Backspace 8'], typed: [], editContext: 'editor' });
}

let failed = 0;
for (const [name, got, want] of cases) {
    if (got === want) {
        console.log(`ok   ${name}`);
    } else {
        failed += 1;
        console.error(`FAIL ${name}: got ${JSON.stringify(got)}, want ${JSON.stringify(want)}`);
    }
}
console.log(`\n${cases.length - failed}/${cases.length} passed`);
process.exit(failed ? 1 : 0);
