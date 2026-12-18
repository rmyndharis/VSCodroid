#!/usr/bin/env node
'use strict';

const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const root = path.resolve(__dirname, '..');
function source(number) {
  const file = fs.readdirSync(path.join(root, 'patches')).find(name => name.startsWith(number + '-'));
  return fs.readFileSync(path.join(root, 'patches', file), 'utf8').split('\n')
    .filter(line => (line.startsWith('+') && !line.startsWith('+++')) || line.startsWith(' '))
    .map(line => line.slice(1)).join('\n');
}
function body(text, declaration) {
  const start = text.indexOf(declaration);
  assert.ok(start >= 0, `Missing ${declaration}`);
  const open = text.indexOf('{', start);
  let depth = 0;
  for (let i = open; i < text.length; i++) {
    if (text[i] === '{') depth++;
    if (text[i] === '}' && --depth === 0) return text.slice(open, i + 1);
  }
  assert.fail(`Unclosed ${declaration}`);
}
const Parts = Object.fromEntries(['TITLEBAR', 'STATUSBAR', 'PANEL', 'EDITOR', 'SIDEBAR', 'AUXILIARYBAR'].map(name => [name + '_PART', name]));
const LayoutStateKeys = new Proxy({}, { get: (_, name) => name });
const mainWindow = {};
const context = {
  assert, Parts, LayoutStateKeys, mainWindow, isAndroid: true,
  SHORT_WINDOW_HEIGHT: 200, SHORT_WINDOW_RELEASE_HEIGHT: 240,
  shouldShowCustomTitleBar: () => true,
  isHorizontal: position => position === 'bottom' || position === 'top',
  ViewContainerLocation: { Panel: 'panel' }, LayoutClasses: { PANEL_HIDDEN: 'nopanel' },
};
function method(text, name, args = '') {
  const code = body(text, 'private ' + name + '(').replace(/let height: number \| undefined;/g, 'let height;');
  return vm.runInNewContext(`(function(${args}) ${code})`, context);
}
function fixture() {
  const state = { PANEL_HIDDEN: false, STATUSBAR_HIDDEN: false };
  return {
    shortWindow: false, panelYielded: false, position: 'bottom', focused: false, editorVisible: true,
    auxiliaryMaximized: false, state, title: true, status: true, panel: true,
    stateModel: { getRuntimeValue: key => state[key], setRuntimeValue: (key, value) => { state[key] = value; } },
    workbenchGrid: { setViewVisible() {} },
    titleBarPartView: {}, panelPartView: {}, mainContainer: { classList: { toggle() {} } },
    state: { runtime: { menuBar: { toggled: false } } },
    getPanelPosition() { return this.position; },
    isVisible(part) { return part === Parts.EDITOR_PART ? this.editorVisible : !this.panelYielded && !state.PANEL_HIDDEN; },
    isAuxiliaryBarMaximized() { return this.auxiliaryMaximized; },
    hasFocus() { return this.focused; },
    paneCompositeService: { getActivePaneComposite: () => ({}) },
  };
}

function applyPatchToFixture(fixtureText, patchText, anchor, fixtureName = 'fixture', targetFile = undefined) {
  const firstLine = Number(fixtureText.match(/First source line: (\d+)/)[1]);
  const anchorIndex = fixtureText.indexOf(anchor);
  assert.ok(anchorIndex >= 0, `Missing anchor ${anchor} in ${fixtureName}`);
  const original = fixtureText.slice(anchorIndex).trimEnd().split('\n');
  const added = new Map(), removed = new Set();
  const sourceHeader = fixtureText.match(/^\/\/\s+([^\s]+)\s+at\s+/m);
  let targetPath = targetFile ?? (sourceHeader ? sourceHeader[1] : undefined);
  const matchesTarget = filePath => {
    if (!targetPath) return true;
    return targetPath.includes('/')
      ? filePath === targetPath || filePath.endsWith('/' + targetPath)
      : filePath.split('/').pop() === targetPath;
  };
  let line;
  let oldRemaining = 0;
  let newRemaining = 0;
  let inTargetFile = true;
  let hunkApplied = false;
  let appliedHunks = 0;
  for (const entry of patchText.split('\n')) {
    if (entry.startsWith('diff --git ')) {
      const diffMatch = entry.match(/^diff --git a\/(.+?) b\/(.+)$/);
      if (diffMatch) {
        if (targetPath === undefined) targetPath = diffMatch[1];
        inTargetFile = matchesTarget(diffMatch[1]) || matchesTarget(diffMatch[2]);
      } else {
        inTargetFile = false;
      }
      line = undefined;
      oldRemaining = 0;
      newRemaining = 0;
      hunkApplied = false;
      continue;
    }
    const hunk = entry.match(/^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@/);
    if (hunk) {
      if (!inTargetFile) {
        line = undefined;
        oldRemaining = 0;
        newRemaining = 0;
        hunkApplied = false;
        continue;
      }
      const oldStart = Number(hunk[1]);
      const oldCount = hunk[2] === undefined ? 1 : Number(hunk[2]);
      const newCount = hunk[4] === undefined ? 1 : Number(hunk[4]);
      line = oldCount === 0 ? oldStart + 1 : oldStart;
      oldRemaining = oldCount;
      newRemaining = newCount;
      hunkApplied = false;
      continue;
    }
    if (!inTargetFile || line === undefined || (oldRemaining === 0 && newRemaining === 0)) continue;
    if (entry.startsWith('\\ ')) continue;
    const prefix = entry[0];
    if (prefix === ' ') {
      if (oldRemaining <= 0 || newRemaining <= 0) {
        line = undefined;
        oldRemaining = 0;
        newRemaining = 0;
        continue;
      }
      oldRemaining--;
      newRemaining--;
    } else if (prefix === '-') {
      if (oldRemaining <= 0) {
        line = undefined;
        oldRemaining = 0;
        newRemaining = 0;
        continue;
      }
      oldRemaining--;
    } else if (prefix === '+') {
      if (newRemaining <= 0) {
        line = undefined;
        oldRemaining = 0;
        newRemaining = 0;
        continue;
      }
      newRemaining--;
    } else {
      continue;
    }
    const index = line - firstLine;
    if (index >= 0 && index < original.length) {
      if (!hunkApplied) {
        hunkApplied = true;
        appliedHunks++;
      }
      if (prefix === '+') added.set(index, [...(added.get(index) ?? []), entry.slice(1)]);
      else {
        assert.equal(original[index], entry.slice(1), `${fixtureName} context at source line ${line}`);
        if (prefix === '-') removed.add(index);
      }
    } else if (index === original.length && prefix === '+') {
      if (!hunkApplied) {
        hunkApplied = true;
        appliedHunks++;
      }
      added.set(index, [...(added.get(index) ?? []), entry.slice(1)]);
    }
    if (prefix !== '+') line++;
    if (oldRemaining === 0 && newRemaining === 0) line = undefined;
  }
  assert.ok(appliedHunks > 0, `No hunk applied to ${fixtureName}`);
  return [
    ...original.flatMap((entry, index) => [...(added.get(index) ?? []), ...(removed.has(index) ? [] : [entry])]),
    ...(added.get(original.length) ?? []),
  ].join('\n');
}

function patchedFixture(fixtureFile, patchFile, anchor) {
  const fixtureText = fs.readFileSync(path.join(__dirname, 'fixtures', fixtureFile), 'utf8');
  const patchText = fs.readFileSync(path.join(root, 'patches', patchFile), 'utf8');
  return applyPatchToFixture(fixtureText, patchText, anchor, fixtureFile);
}

function activity() {
  const text = patchedFixture('activitybar-part-touch.ts', '0030-activitybar-touch-item-size.patch', 'export class ActivitybarPart extends Part {');
  const code = body(text, 'private get drawnActionHeight()');
  const height = Number(text.match(/TOUCH_ACTION_HEIGHT = (\d+)/)[1]);
  for (const coarse of [false, true]) {
    const drawn = vm.runInNewContext(`(function() ${code})`, {
      mainWindow: { matchMedia: () => ({ matches: coarse }) }, ActivitybarPart: { TOUCH_ACTION_HEIGHT: height },
    });
    for (const actionHeight of [28, 44, 52]) {
      assert.equal(drawn.call({ actionHeight }), coarse ? Math.max(actionHeight, height) : actionHeight,
        `coarse=${coarse}, actionHeight=${actionHeight}`);
    }
  }
}

function activityLifecycle() {
  const text = patchedFixture('activitybar-part-touch.ts', '0030-activitybar-touch-item-size.patch', 'export class ActivitybarPart extends Part {');
  const constants = Object.fromEntries([...text.matchAll(/static readonly (\w+) = (\d+);/g)].map(match => [match[1], Number(match[2])]));
  let coarse = false;
  const listeners = new Set(), disposables = [], created = [];
  const media = {
    get matches() { return coarse; },
    addEventListener(type, listener) { assert.equal(type, 'change'); listeners.add(listener); },
    removeEventListener(type, listener) { assert.equal(type, 'change'); listeners.delete(listener); },
  };
  const scope = {
    ActivitybarPart: constants, ActivityBarCompositeBar: class {},
    mainWindow: { matchMedia: query => { assert.equal(query, '(pointer: coarse)'); return media; } },
    ActionsOrientation: { VERTICAL: 0 }, Parts: { ACTIVITYBAR_PART: 'activitybar' },
    Position: { LEFT: 0 }, HoverPosition: { RIGHT: 1, LEFT: 0 },
    clearNode: content => { content.children.length = 0; },
    addDisposableListener(target, type, listener) {
      target.addEventListener(type, listener);
      return { dispose: () => target.removeEventListener(type, listener) };
    },
  };
  const compile = declaration => vm.runInNewContext(`(function() ${body(text, declaration)
    .replace(/: IColorTheme/g, '').replace(/e\?: MouseEvent \| GestureEvent/g, 'e')})`, scope);
  const part = {
    _isCompact: true, actionHeight: 28, actionGap: 0, location: 'sidebar', paneCompositePart: {},
    content: { children: [] }, dimension: { width: 36, height: 200 },
    layoutService: { getSideBarPosition: () => 0 },
    compositeBar: { value: undefined, clear() { this.value?.dispose(); this.value = undefined; } },
    _register(disposable) { disposables.push(disposable); return disposable; },
    layout(width, height) { this.compositeBar.value?.layout(width, height); },
    instantiationService: { createInstance(_, location, options, kind, pane, globalActivities) {
      const value = { options, globalActivities, disposed: false, dispose() { this.disposed = true; }, create() {}, layout() {} };
      created.push(value);
      return value;
    } },
  };
  Object.defineProperty(part, 'drawnActionHeight', { get: compile('private get drawnActionHeight()').bind(part) });
  Object.defineProperty(part, 'compositeSize', { get: compile('private get compositeSize()').bind(part) });
  part.createCompositeBar = compile('private createCompositeBar(');
  part.recreateCompositeBar = compile('private recreateCompositeBar(');
  part.compositeBar.value = part.createCompositeBar();
  const registration = text.split('\n').find(line => line.includes("addDisposableListener(mainWindow.matchMedia('(pointer: coarse)'), 'change'"));
  if (registration) vm.runInNewContext(`(function() { ${registration} })`, scope).call(part);
  const sizes = () => {
    const value = part.compositeBar.value;
    return [value.options.compositeSize, value.options.overflowActionSize, value.globalActivities.actionHeight];
  };
  assert.deepEqual(sizes(), [28, 28, 28]);
  for (const [next, expected] of [[true, 44], [false, 28]]) {
    const previous = part.compositeBar.value;
    coarse = next;
    for (const listener of listeners) listener({ matches: coarse });
    assert.deepEqual(sizes(), [expected, expected, expected]);
    assert.equal(previous.disposed, true);
    assert.equal(listeners.size, 1, 'recreation must not duplicate the media subscription');
  }
  part.compositeBar.clear();
  coarse = true;
  const count = created.length;
  for (const listener of listeners) listener({ matches: coarse });
  assert.equal(created.length, count, 'a hidden bar stays lazy');
  part.compositeBar.value = part.createCompositeBar();
  assert.deepEqual(sizes(), [44, 44, 44], 'showing it uses the current pointer');
  disposables.forEach(disposable => disposable.dispose());
  assert.equal(listeners.size, 0, 'disposing the owner removes the media subscription');
}

function activityOverflow() {
  const text = patchedFixture('composite-bar-overflow.ts', '0008-activitybar-live-height.patch', '\tprivate updateCompositeSwitcher(');
  const code = body(text, 'private updateCompositeSwitcher(')
    .replace(/ as HTMLElement/g, '').replace(/: number\[\]/g, '').replace(/: number \| undefined/g, '')
    .replace(/([)\]])!(?=[;,.\]])/g, '$1').replace(/\b(\w+)!(?=[),;.\]])/g, '$1');
  function run({ height, item = 44, gap = 8, inset = 3, global = 96, horizontal = false, active, count = 2, hidden = false }) {
    const style = (marginTop, marginBottom, display = 'block') => ({
      marginTop: String(marginTop), marginBottom: String(marginBottom), display,
      getPropertyValue: name => name === '--activity-bar-action-gap' ? String(gap) : '',
    });
    const bar = { style: style(inset, 900) };
    const sibling = { offsetHeight: global, style: style(0, inset, hidden ? 'none' : 'block') };
    bar.parentElement = { clientHeight: height, children: [bar, sibling] };
    const scope = {
      document: { querySelector: () => bar }, getComputedStyle: node => node.style,
      ActionsOrientation: { VERTICAL: 0 }, CompositeOverflowActivityAction: class {},
      CompositeOverflowActivityActionViewItem: class {},
    };
    const items = Array.from({ length: count }, (_, index) => ({ id: String(index), pinned: true, activityAction: { id: String(index) } }));
    const actions = [];
    const model = { visibleItems: items, activeItem: items.find(item => item.id === active), findItem: id => items.find(item => item.id === id) };
    const owner = {
      model, dimension: { width: 2 * (item + gap), height: 2 * (item + gap) },
      options: { orientation: horizontal ? 1 : 0, overflowActionSize: item + gap },
      compositeSizeInBar: new Map(items.map(value => [value.id, item + gap])), visibleComposites: [],
      compositeOverflowAction: {}, compositeOverflowActionViewItem: {},
      compositeSwitcherBar: { push(action, options) { actions.splice(options?.index ?? actions.length, 0, action); }, pull(index) { actions.splice(index, 1); }, length: () => actions.length },
      instantiationService: { createInstance: () => ({}) }, _onDidChange: { fire() {} },
    };
    vm.runInNewContext(`(function(donotTrigger) ${code})`, scope).call(owner, true);
    return { visible: owner.visibleComposites, overflow: !!owner.compositeOverflowAction.value };
  }
  for (const fixture of [
    { height: 198 },
    { height: 166, item: 36, global: 80 },
    { height: 186, gap: 4, inset: 1, global: 92 },
    { height: 154, item: 36, gap: 4, inset: 1, global: 76 },
    { height: 182, gap: 0, global: 88 },
    { height: 192, item: 48, gap: 0, inset: 0, global: 96 },
    { height: 146, global: 44 },
    { height: 99, hidden: true },
  ]) {
    const result = run(fixture);
    assert.deepEqual(result.visible, ['0', '1'], JSON.stringify(fixture));
    assert.equal(result.overflow, false, JSON.stringify(fixture));
  }
  for (const height of [197, 196]) {
    const result = run({ height });
    assert.deepEqual(result.visible, [], `height=${height} cannot fit an item and overflow with their insets`);
    assert.equal(result.overflow, true);
  }
  assert.deepEqual(run({ height: 1, horizontal: true }).visible, ['0', '1'], 'horizontal bars keep the width budget');
  assert.deepEqual(run({ height: 198, count: 3, active: '2' }).visible, ['2'], 'overflow admission still reserves the active item');
}

function modal() {
  const text = source('0032');
  const minBlock = text.slice(text.indexOf('const minWidth ='), text.indexOf('resizableElement.minSize =') + text.slice(text.indexOf('resizableElement.minSize =')).indexOf(';') + 1);
  const clampBlock = text.slice(text.indexOf('width = Math.min(Math.max(width'), text.indexOf('// On first layout'));
  for (const fitsContent of [false, true]) {
    for (const availableHeight of [0, 122, 240, 300, 800]) {
      for (const requestedHeight of [0, 97.6, 300, 1000]) {
        const result = vm.runInNewContext(`
          let width = 328.8, height = ${requestedHeight};
          ${minBlock}
          ${clampBlock}
          const drawnHeight = Math.max(resizableElement.minSize.height, Math.min(availableHeight, height));
          ({ height, drawnHeight });`, {
          availableHeight, effectiveMinWidth: 400, MODAL_MIN_HEIGHT: 300,
          editorPart: { fitsContent }, contentSize: fitsContent ? { width: 200, height: 120 } : undefined,
          containerDimension: { width: 411 }, resizableElement: {},
          Dimension: class { constructor(width, height) { this.width = width; this.height = height; } },
        });
        assert.ok(result.drawnHeight <= availableHeight, `modal ${result.drawnHeight}px exceeds ${availableHeight}px`);
        assert.equal(result.height, result.drawnHeight, 'position must use the height the resizable element draws');
      }
    }
  }
}

function bars() {
  const text = source('0033');
  const update = method(text, 'updateShortWindow', 'height');
  const layout = fixture();
  layout.shouldShowTitleBar = method(text, 'shouldShowTitleBar', 'targetWindow = mainWindow');
  layout.updateStatusBarVisibility = () => {};
  for (const [height, expected] of [[800, false], [200, false], [199, true], [220, true], [239, true], [240, false], [122, true], [800, false]]) {
    update.call(layout, height);
    assert.equal(layout.shortWindow, expected, `height=${height}`);
  }
  context.isAndroid = false;
  update.call(layout, 122);
  assert.equal(layout.shortWindow, false, 'desktop retains its bars');
  context.isAndroid = true;

  layout.shortWindow = true;
  assert.equal(layout.shouldShowTitleBar(), false, 'short main window hides its title');
  assert.equal(layout.shouldShowTitleBar({}), true, 'short main window must not hide an auxiliary title');
  const titleBranch = text.match(/case Parts.TITLEBAR_PART:\s*return ([\s\S]+?);/)[1];
  const title = vm.runInNewContext(`(function(targetWindow = mainWindow) { return ${titleBranch}; })`, context);
  layout.initialized = true;
  layout.workbenchGrid.isViewVisible = () => false;
  assert.equal(title.call(layout), false, 'main title visibility follows the grid');
  assert.equal(title.call(layout, {}), true, 'auxiliary title visibility does not follow the main grid');

  // This is the unchanged 1.139.1 status visibility branch until the patch replaces it.
  const statusExpression = text.match(/case Parts.STATUSBAR_PART:\s*return ([^;]+);/)?.[1]
    ?? '!this.stateModel.getRuntimeValue(LayoutStateKeys.STATUSBAR_HIDDEN)';
  const status = vm.runInNewContext(`(function(targetWindow = mainWindow) { return ${statusExpression}; })`, context);
  for (const short of [false, true]) {
    for (const hidden of [false, true]) {
      layout.shortWindow = short;
      layout.stateModel.getRuntimeValue = () => hidden;
      assert.equal(status.call(layout), !short && !hidden, `short=${short}, status setting hidden=${hidden}`);
      assert.equal(status.call(layout, {}), !hidden, 'main-window compression must not hide auxiliary bars');
    }
  }

  // Rebuilding the workbench grid (e.g. applyPartsLayoutState) in a short window must keep status bar hidden.
  const gridStatusVisible = text.match(/data: \{ type: Parts\.STATUSBAR_PART \},[\s\S]+?visible: ([^\n]+)/)?.[1]?.trim();
  assert.equal(gridStatusVisible, 'this.isVisible(Parts.STATUSBAR_PART, mainWindow)',
    'createGridDescriptor must use isVisible for STATUSBAR_PART so short-window hides survive grid rebuild');
}

function panel() {
  const text = source('0034');
  const update = method(text, 'updatePanelYield');
  for (const short of [false, true]) for (const open of [false, true]) {
    for (const position of ['bottom', 'top', 'left', 'right']) for (const editor of [false, true]) {
      for (const auxiliary of [false, true]) for (const focused of [false, true]) {
        const layout = fixture();
        layout.shortWindow = short; layout.stateModel.getRuntimeValue = () => !open;
        layout.position = position; layout.editorVisible = editor;
        layout.auxiliaryMaximized = auxiliary; layout.focused = focused;
        update.call(layout);
        assert.equal(layout.panelYielded,
          short && open && ['top', 'bottom'].includes(position) && editor && !auxiliary && !focused,
          JSON.stringify({ short, open, position, editor, auxiliary, focused }));
      }
    }
  }

  // A panel shown before moving is squeezed by the short grid. Preserve its earlier height.
  const savedHeight = text.match(/setRuntimeValue\(LayoutStateKeys.PANEL_LAST_NON_MAXIMIZED_HEIGHT, ([^;]+)\);/g)
    ?.map(line => line.match(/HEIGHT, (.*)\);/)[1]).find(expression => expression.includes('size.height')) ?? 'size.height';
  const height = vm.runInNewContext(`(function(size) { return ${savedHeight}; })`, context);
  assert.equal(height.call({ panelHeightBeforeShort: 203 }, { height: 77 }), 203, 'moving a yielded panel must retain its earlier height');

  for (const expression of [
    text.match(/zenModeExitInfo.wasVisible.panel = ([^;]+);/)[1],
    text.match(/panelVisible: ([^,\n]+)/)[1],
  ]) {
    const visible = vm.runInNewContext(`(function() { return ${expression}; })`, context);
    assert.equal(visible.call({ panelYielded: true, isVisible: () => false }), true,
      'zen mode and the maximized secondary sidebar must retain a yielded panel');
    assert.equal(visible.call({ panelYielded: false, isVisible: () => false }), false,
      'a panel the user closed must stay closed');
  }
}

function sash() {
  const text = source('0034');
  const guard = 'if (partId === Parts.PANEL_PART && this.panelYielded && visible)';
  const code = text.includes(guard) ? `${guard} ${body(text, guard)}` : '';
  for (const endYield of [false, true]) {
    const tasks = [], events = [], grid = { visible: true };
    const panelPart = {};
    const listener = vm.runInNewContext(`(function(partId, visible) { ${code}\nevents.push(visible); })`, {
      Parts, events, queueMicrotask: callback => tasks.push(callback),
    });
    const layout = { panelYielded: true, panelPartView: panelPart, workbenchGrid: {
      isViewVisible: () => grid.visible,
      setViewVisible: (_, visible) => { grid.visible = visible; },
    } };
    listener.call(layout, Parts.PANEL_PART, true);
    assert.equal(events.length, 0, 'an incidental snap must not report a visible yielded panel');
    if (endYield) layout.panelYielded = false;
    for (const task of tasks) task();
    assert.equal(grid.visible, endYield, 'rehide only while the panel still yields');
  }
}

function statusToggle() {
  const text = source('0033');
  // The upstream action originally toggles rendered visibility instead of the setting.
  const visibility = (text.match(/const visibility = ([^;]+);/)?.[1]
    ?? 'layoutService.isVisible(Parts.STATUSBAR_PART, mainWindow)').replace(/<boolean>/g, '');
  const action = vm.runInNewContext(`(function(configurationService, layoutService) {
    const visibility = ${visibility}; return !visibility;
  })`, { ...context, ToggleStatusbarVisibilityAction: { statusbarVisibleKey: 'workbench.statusBar.visible' } });
  for (const savedVisibility of [true, false]) {
    assert.equal(action({ getValue: () => savedVisibility }, { isVisible: () => false }), !savedVisibility,
      'the status bar command must toggle the saved setting while the window hides the bar');
  }
}

function panelSave() {
  const expression = source('0034').match(/const panelSize = ([\s\S]+?);/)[1];
  const saved = vm.runInNewContext(`(function() { return ${expression}; })`, context);
  for (const horizontal of [false, true]) for (const closed of [false, true]) for (const yielded of [false, true]) {
    const layout = {
      panelHeightBeforeShort: 203, panelYielded: yielded, panelPartView: {},
      getPanelPosition: () => horizontal ? 'bottom' : 'right',
      stateModel: { getRuntimeValue: key => key === 'PANEL_POSITION' ? horizontal ? 'bottom' : 'right' : closed },
      workbenchGrid: { getViewCachedVisibleSize: () => horizontal ? 77 : 180, getViewSize: () => ({ height: 77, width: 180 }) },
    };
    assert.equal(saved.call(layout), horizontal ? 203 : 180,
      `saved panel size must preserve height without confusing side-panel width: ${JSON.stringify({ horizontal, closed, yielded })}`);
  }
}

function patchedPanelPosition() {
  const patched = patchedFixture('workbench-panel-position.ts', '0034-short-window-yields-the-panel.patch', '\tsetPanelPosition(');
  return vm.runInNewContext(`(function(position) ${body(patched, 'setPanelPosition(')})`, {
    ...context, Position: { TOP: 'top', BOTTOM: 'bottom', LEFT: 'left', RIGHT: 'right' },
    Direction: { Up: 'up', Down: 'down', Left: 'left', Right: 'right' },
    positionToString: position => position, positionFromString: position => position, assertReturnsDefined: value => value,
  });
}

function panelRoundTrip() {
  const text = source('0034');
  const setPanelPosition = patchedPanelPosition();
  function create(focusOrder) {
    const layout = fixture();
    const state = layout.stateModel;
    const values = {
      PANEL_HIDDEN: false, PANEL_POSITION: 'bottom', PANEL_LAST_NON_MAXIMIZED_HEIGHT: 300,
      PANEL_LAST_NON_MAXIMIZED_WIDTH: 292,
    };
    state.getRuntimeValue = key => values[key];
    state.setRuntimeValue = (key, value) => { values[key] = value; };
    Object.assign(layout, {
      _mainContainerDimension: { height: 428 },
      getPanelPosition: () => values.PANEL_POSITION, getPanelAlignment: () => 'center', getSideBarPosition: () => 'left',
      getPart: () => ({ getContainer: () => ({ classList: { add() {}, remove() {} } }), updateStyles() {} }),
      isVisible: part => part === Parts.EDITOR_PART || (part === Parts.PANEL_PART && !layout.panelYielded && !values.PANEL_HIDDEN),
      isPanelMaximized: () => false, setSideBarHidden() {}, setAuxiliaryBarHidden() {}, adjustPartPositions() {},
      clearEditorHiddenByChatNow() {}, updateSashEndpoints() {}, getChatPartOrEditorView() { return this.editorPartView; }, updateChatPartPosition() {},
      updateStatusBarVisibility() {}, shouldShowTitleBar: () => !layout.shortWindow,
      _onDidChangePanelPosition: { fire() {} }, setPanelPosition,
      updateShortWindow: method(text, 'updateShortWindow', 'height, afterGridLayout = false'),
      rememberPanelHeight: method(text, 'rememberPanelHeight'), restorePanelHeight: method(text, 'restorePanelHeight'),
      updatePanelYield: method(text, 'updatePanelYield'),
    });
    layout.mainContainer.classList.add = layout.mainContainer.classList.remove = () => {};
    const grid = {
      visible: true, height: 176, width: 915, cached: 176,
      maxHeight: () => layout._mainContainerDimension.height < 200 ? 113 : 365,
      getViewSize: view => view === layout.panelPartView ? { height: grid.visible ? grid.height : 0, width: grid.width } : { height: 0, width: 0 },
      getViewCachedVisibleSize: () => grid.cached,
      setViewVisible(view, visible) {
        if (view !== layout.panelPartView || visible === grid.visible) return;
        if (visible) grid.height = Math.min(grid.cached, grid.maxHeight());
        else grid.cached = grid.height;
        grid.visible = visible;
      },
      moveView(view, requested) {
        assert.equal(view, layout.panelPartView);
        if (context.isHorizontal(values.PANEL_POSITION)) { grid.height = Math.min(requested, grid.maxHeight()); grid.width = 915; }
        else { grid.width = requested; grid.height = layout._mainContainerDimension.height - 8; }
      },
      resizeView(view, size) { if (view === layout.panelPartView) { grid.height = Math.min(size.height, grid.maxHeight()); grid.width = size.width; } },
    };
    layout.workbenchGrid = grid;
    layout.setPanelHidden = hidden => {
      layout.panelYielded = false;
      values.PANEL_HIDDEN = hidden;
      grid.setViewVisible(layout.panelPartView, !hidden);
      if (!layout.shortWindow && !hidden) layout.restorePanelHeight();
    };
    function resize(height) {
      layout._mainContainerDimension.height = height;
      layout.updateShortWindow(height);
      if (grid.visible) grid.height = context.isHorizontal(values.PANEL_POSITION) ? Math.min(grid.height, grid.maxHeight()) : height - 8;
      layout.updateShortWindow(height, true);
    }
    layout.focusPart = () => { layout.focused = true; if (focusOrder === 'inside') resize(428); };
    function command(position) {
      if (focusOrder === 'inside') layout.focused = true;
      layout.setPanelPosition(position);
      if (context.isHorizontal(position) && layout.shortWindow) {
        assert.equal(grid.height, 113, 'moving into the short grid squeezes the requested height');
        assert.equal(layout.panelHeightBeforeShort, 176, 'retain the target height until the focus resize');
        assert.equal(layout.panelYielded, true, 'an editor-focused horizontal panel yields until focus resizes the window');
      }
      layout.focused = true;
      resize(428);
    }
    return { layout, values, grid, resize, command };
  }
  for (const side of ['right', 'left']) for (const horizontal of ['bottom', 'top']) for (const focusOrder of ['after', 'inside']) {
    const { layout, values, grid, resize, command } = create(focusOrder);
    resize(191);
    assert.equal(layout.panelYielded, true);
    command(side);
    assert.equal(values.PANEL_LAST_NON_MAXIMIZED_HEIGHT, 176, 'moving to a side preserves the previous horizontal height');
    assert.equal(layout.panelHeightBeforeShort, undefined, 'a tall side panel clears the horizontal restoration');
    layout.focused = false;
    resize(191);
    assert.equal(grid.height, 183);
    command(horizontal);
    assert.equal(grid.height, 176, `${side} -> ${horizontal}, focus ${focusOrder}: restore the height after the grid squeezed it to 113`);
    assert.equal(values.PANEL_LAST_NON_MAXIMIZED_WIDTH, 292, 'the side panel retains its own width');
    assert.equal(layout.panelHeightBeforeShort, undefined, 'restoring consumes the saved height');
  }
  const tall = create('after');
  tall.layout.setPanelPosition('right');
  tall.layout.setPanelPosition('bottom');
  assert.equal(tall.layout.panelHeightBeforeShort, undefined, 'a tall move must not create a pending restoration');
  const remembered = create('after');
  remembered.resize(191);
  remembered.values.PANEL_LAST_NON_MAXIMIZED_HEIGHT = 90;
  remembered.layout.setPanelPosition('top');
  assert.equal(remembered.layout.panelHeightBeforeShort, 176, 'a short move must keep an earlier unsqueezed height');
  // A panel closed while the window was short keeps the height it had before, through a second short episode.
  const closed = create('after');
  closed.layout.focused = true;
  closed.resize(191);
  assert.equal(closed.grid.height, 113, 'a focused panel stays in the short window, squeezed');
  closed.layout.setPanelHidden(true);
  closed.resize(428);
  closed.resize(191);
  closed.resize(428);
  closed.layout.setPanelHidden(false);
  assert.equal(closed.grid.height, 176, 'a second short window replaced the remembered height of a closed panel with its squeezed size');
}

function partsLayoutState() {
  const text = source('0034');
  const panelBlock = text.match(/panel: \{\n([\s\S]+?)\n\t\t\t\},/)[1];
  const visibleExpr = panelBlock.match(/visible: ([^,\n]+),/)[1];
  const sizeExpr = panelBlock.match(/size: ([\s\S]+?),\n\t\t\t\tposition:/)[1];
  const getVisible = vm.runInNewContext(`(function(restored) { return ${visibleExpr}; })`, context);
  const getSize = vm.runInNewContext(`(function(panelPosition, panelMaximized) { return ${sizeExpr}; })`, context);

  assert.equal(getVisible.call({ panelYielded: true, isVisible: () => false }, undefined), true,
    'getPartsLayoutState must report a yielded panel as visible');
  assert.equal(getVisible.call({ panelYielded: false, isVisible: () => false }, undefined), false,
    'getPartsLayoutState must report a user-closed panel as hidden');
  assert.equal(getVisible.call({ panelYielded: true, isVisible: () => false }, { panelVisible: false }), false,
    'getPartsLayoutState must honor auxiliary bar restored visibility when maximized');

  for (const panelMaximized of [false, true]) {
    const layout = {
      panelHeightBeforeShort: 203,
      panelPartView: {},
      stateModel: { getRuntimeValue: key => key === 'PANEL_LAST_NON_MAXIMIZED_HEIGHT' ? 77 : 292 },
      getPartSize: (_view, _part, isHeight) => isHeight ? 77 : 292,
    };
    assert.equal(getSize.call(layout, 'bottom', panelMaximized), 203,
      `getPartsLayoutState must report panelHeightBeforeShort for horizontal panel (maximized=${panelMaximized})`);
    assert.equal(getSize.call(layout, 'right', panelMaximized), 292,
      `getPartsLayoutState must not use horizontal panelHeightBeforeShort for vertical panel (maximized=${panelMaximized})`);
  }

  const heightAssign = text.match(/this\.panelHeightBeforeShort = (this\.shortWindow[\s\S]+?);/)[1];
  const computeHeight = vm.runInNewContext(`(function(state) { return ${heightAssign}; })`, context);
  assert.equal(computeHeight.call({ shortWindow: true }, { panel: { position: 'bottom', size: 220 } }), 220,
    'applyPartsLayoutState in a short window remembers applied horizontal panel size');
  assert.equal(computeHeight.call({ shortWindow: true }, { panel: { position: 'right', size: 280 } }), undefined,
    'applyPartsLayoutState for a vertical panel clears horizontal panelHeightBeforeShort');
  assert.equal(computeHeight.call({ shortWindow: false }, { panel: { position: 'bottom', size: 220 } }), undefined,
    'applyPartsLayoutState in a tall window clears stale panelHeightBeforeShort');
  assert.ok(text.includes('this.panelYielded = false;\n\t\tthis.panelHeightBeforeShort ='),
    'applyPartsLayoutState resets panelYielded before rebuilding the grid');
  assert.ok(text.includes('if (focusMoves) {\n\t\t\tthis.focus();\n\t\t}\n\n\t\tthis.updatePanelYield();'),
    'applyPartsLayoutState re-evaluates updatePanelYield after focus settles');
}

function panelMinimumWidth() {
  const text = source('0041');
  for (const android of [false, true]) {
    const minimum = vm.runInNewContext(`(function() ${body(text, 'get minimumWidth()')})`, {
      isAndroid: android, isHorizontal: position => position === 'top' || position === 'bottom',
    });
    for (const position of ['top', 'bottom', 'left', 'right']) {
      for (const [available, expected] of [[800, 300], [300, 300], [299, 149.5], [261, 130.5], [91, 45.5], [0, 0], [-79, 0]]) {
        const adaptive = android && (position === 'top' || position === 'bottom');
        const mainContainer = {};
        const panel = { layoutService: {
          mainContainer, getPanelPosition: () => position,
          getMaximumEditorDimensions(container) {
            assert.ok(adaptive, 'vertical panels must not recurse through their own minimum');
            assert.equal(container, mainContainer);
            return { width: available };
          },
        } };
        assert.equal(minimum.call(panel), adaptive ? expected : 300, `${android}/${position}/${available}`);
      }
    }
  }
}

function terminalRanges() {
  const text = source('0040');
  const highlight = vm.runInNewContext(`(function(range) ${body(text, 'private _highlightBufferRange(')
    .replace('let renderedElement: HTMLElement | undefined;', 'let renderedElement;')})`);
  const cases = [
    ['single line', [4, 2, 12, 2], [[1, 3, 9]]],
    ['single cell', [40, 2, 40, 2], [[1, 39, 1]]],
    ['wrapped link', [36, 2, 17, 3], [[1, 35, 5], [2, 0, 17]]],
    ['wrapped increasing columns', [4, 2, 12, 3], [[1, 3, 37], [2, 0, 12]]],
    ['three rows', [36, 2, 17, 4], [[1, 35, 5], [2, 0, 40], [3, 0, 17]]],
    ['history rows', [1, 2, 40, 4], [[1, 0, 40], [2, 0, 40], [3, 0, 40]]],
    ['trimmed final colon', [36, 2, 0, 3], [[1, 35, 5]]],
  ];
  for (const [name, [startX, startY, endX, endY], expected] of cases) {
    const decorations = [], actual = [];
    let reset = 0;
    const addon = {
      _navigationDecorations: [],
      _resetNavigationDecorations() { reset++; },
      _createMarkerForOffset(line, offset) { return { line: line + offset }; },
      _terminal: { cols: 40, registerDecoration({ marker, x, width }) {
        assert.ok(Number.isInteger(x) && x >= 0, `${name}: invalid start column`);
        assert.ok(Number.isInteger(width) && width > 0 && x + width <= 40, `${name}: invalid width ${width}`);
        actual.push([marker.line, x, width]);
        let dispose;
        const decoration = { onRender() {}, onDispose(callback) { dispose = callback; }, dispose() { dispose(); } };
        decorations.push(decoration);
        return decoration;
      } },
    };
    highlight.call(addon, { start: { x: startX, y: startY }, end: { x: endX, y: endY } });
    assert.deepEqual(actual, expected, name);
    assert.equal(reset, 1, `${name}: clear the previous preview`);
    assert.equal(addon._navigationDecorations.length, expected.length, name);
    for (const decoration of decorations) decoration.dispose();
    assert.equal(addon._navigationDecorations.length, 0, `${name}: forget disposed highlights`);
  }
  highlight.call({ _terminal: undefined, _resetNavigationDecorations() { assert.fail('missing terminal must be a no-op'); } }, {});
}

function gestureTarget() {
  const code = body(source('0044'), 'private onTouchStart(');
  const run = (text, path) => {
    const host = { name: 'shadow host' }, started = [];
    const gesture = {
      handle: null, dispatched: false, activeTouches: {},
      newGestureEvent(type, initialTarget) { return { type, initialTarget }; },
      dispatchEvent(event) { started.push(event); },
    };
    const touch = { identifier: 7, target: host, pageX: 10, pageY: 20 };
    vm.runInNewContext(`(function(e) ${text})`, { EventType: { Start: 'start' } }).call(gesture, {
      targetTouches: { length: 1, item: () => touch }, composedPath: () => path,
      preventDefault() {}, stopPropagation() {},
    });
    assert.equal(started.length, 1, 'one start event per touch');
    assert.equal(started[0].initialTarget, gesture.activeTouches[7].initialTarget, 'the start event and the record name the same target');
    return { target: started[0].initialTarget, host };
  };
  const item = { name: 'menu item in the shadow root' };
  assert.equal(run(code, [item, {}, {}]).target, item, 'a touch in a shadow root starts at the touched element, not its host');
  const outside = run(code, []);
  assert.equal(outside.target, outside.host, 'without a composed path the touch target stands');
  // Control: the unpatched expression hands the gesture the host.
  const unpatched = run(code.replace('e.composedPath()[0] ?? touch.target', 'touch.target'), [item]);
  assert.equal(unpatched.target, unpatched.host);
}

function swatchTap() {
  const text = source('0045');
  const code = body(text, '(e: GestureEvent) =>');
  class Element {
    constructor(swatch) { this.swatch = swatch; }
    closest(selector) { assert.equal(selector, '.colorpicker-color-decoration'); return this.swatch ?? null; }
    getBoundingClientRect() { return { left: 100, top: 40, width: 12, height: 10 }; }
  }
  const run = (initialTarget, hit) => {
    const asked = [], opened = [];
    const scope = {
      dom: { isHTMLElement: value => value instanceof Element },
      _editor: { getTargetAtClientPoint(x, y) { asked.push([x, y]); return hit; } },
    };
    vm.runInNewContext(`(function(e) ${code})`, scope).call({ onMouseDown(event) { opened.push(event.target); } }, { initialTarget });
    return { asked, opened };
  };
  const swatch = new Element();
  swatch.swatch = swatch;
  const target = { type: 'content text' };
  assert.deepEqual(run(swatch, target), { asked: [[106, 45]], opened: [target] }, 'a tap on a swatch opens the picker at its centre');
  assert.deepEqual(run(new Element(), target), { asked: [], opened: [] }, 'a tap on other text is left to the caret');
  assert.deepEqual(run({}, target), { asked: [], opened: [] }, 'a tap whose target is not an element is ignored');
  assert.deepEqual(run(swatch, null), { asked: [[106, 45]], opened: [] }, 'a swatch the editor cannot resolve opens nothing');
  assert.match(text, /getContainerDomNode\(\), TouchEventType\.Tap,[\s\S]+\}, true\)\);/, 'listen on the container, in the capture phase');
}

function patchedFixtureChecks() {
  const fixtureText = [
    '// First source line: 10',
    'alpha()',
    'beta()',
    'unchanged()',
  ].join('\n');
  const multiFilePatch = [
    'diff --git a/first.ts b/first.ts',
    'index 1111111..2222222 100644',
    '--- a/first.ts',
    '+++ b/first.ts',
    '@@ -10,2 +10,2 @@',
    '-alpha()',
    '+alphaUpdated()',
    ' beta()',
    'diff --git a/second.ts b/second.ts',
    'index 3333333..4444444 100644',
    '--- a/second.ts',
    '+++ b/second.ts',
    '@@ -99,1 +99,1 @@',
    '-other()',
    '+replaced()',
  ].join('\n');
  assert.equal(
    applyPatchToFixture(fixtureText, multiFilePatch, 'alpha()'),
    ['alphaUpdated()', 'beta()', 'unchanged()'].join('\n'),
    'diff --git header must reset line tracking before subsequent ---/+++ headers',
  );

  const tailInsertPatch = [
    'diff --git a/first.ts b/first.ts',
    '--- a/first.ts',
    '+++ b/first.ts',
    '@@ -10,3 +10,4 @@',
    ' alpha()',
    ' beta()',
    ' unchanged()',
    '+tail()',
  ].join('\n');
  assert.equal(
    applyPatchToFixture(fixtureText, tailInsertPatch, 'alpha()'),
    ['alpha()', 'beta()', 'unchanged()', 'tail()'].join('\n'),
    'insertions after the final line of a fixture must be appended',
  );

  const overlappingMultiFilePatch = [
    'diff --git a/src/first.ts b/src/first.ts',
    '--- a/src/first.ts',
    '+++ b/src/first.ts',
    '@@ -10,1 +10,1 @@',
    '-alpha()',
    '+alphaFromFirst()',
    'diff --git a/src/second.ts b/src/second.ts',
    '--- a/src/second.ts',
    '+++ b/src/second.ts',
    '@@ -10,2 +10,2 @@',
    ' alpha()',
    '+fromSecond()',
    ' beta()',
  ].join('\n');
  const namedFixtureText = ['// first.ts at abc123.', fixtureText].join('\n');
  assert.equal(
    applyPatchToFixture(namedFixtureText, overlappingMultiFilePatch, 'alpha()', 'namedFixture'),
    ['alphaFromFirst()', 'beta()', 'unchanged()'].join('\n'),
    'hunks from other files with overlapping line numbers must be ignored',
  );
  assert.equal(
    applyPatchToFixture(fixtureText, overlappingMultiFilePatch, 'alpha()', 'fixture', 'second.ts'),
    ['alpha()', 'fromSecond()', 'beta()', 'unchanged()'].join('\n'),
    'explicit targetFile must select only hunks belonging to that file',
  );

  const u0InsertPatch = [
    'diff --git a/first.ts b/first.ts',
    '--- a/first.ts',
    '+++ b/first.ts',
    '@@ -10,0 +11,1 @@',
    '+afterAlpha()',
    '@@ -12,0 +14,1 @@',
    '+afterUnchanged()',
  ].join('\n');
  assert.equal(
    applyPatchToFixture(fixtureText, u0InsertPatch, 'alpha()'),
    ['alpha()', 'afterAlpha()', 'beta()', 'unchanged()', 'afterUnchanged()'].join('\n'),
    '-U0 pure-insertion hunks (@@ -N,0 +M,K @@) must insert after source line N',
  );

  const signedPatch = [
    'diff --git a/first.ts b/first.ts',
    '--- a/first.ts',
    '+++ b/first.ts',
    '@@ -10,2 +10,2 @@',
    '-alpha()',
    '+alphaSigned()',
    ' beta()',
    '-- ',
    '2.43.0',
    '--- a/second.ts',
    '+++ b/second.ts',
  ].join('\n');
  assert.equal(
    applyPatchToFixture(fixtureText, signedPatch, 'alpha()'),
    ['alphaSigned()', 'beta()', 'unchanged()'].join('\n'),
    'hunk counts must terminate intake before trailing signatures or headers',
  );

  const unrelatedPatch = [
    'diff --git a/other.ts b/other.ts',
    '--- a/other.ts',
    '+++ b/other.ts',
    '@@ -50,1 +50,1 @@',
    '-elsewhere()',
    '+changed()',
  ].join('\n');
  assert.throws(
    () => applyPatchToFixture(namedFixtureText, unrelatedPatch, 'alpha()', 'namedFixture'),
    /No hunk applied/,
    'a patch with no hunk touching the fixture must fail',
  );
}

const sections = { activity, 'activity-lifecycle': activityLifecycle, 'activity-overflow': activityOverflow, modal, bars, panel, sash, 'status-toggle': statusToggle, 'panel-save': panelSave, 'panel-round-trip': panelRoundTrip, 'parts-layout-state': partsLayoutState, 'panel-minimum-width': panelMinimumWidth, 'terminal-ranges': terminalRanges, 'gesture-target': gestureTarget, 'swatch-tap': swatchTap, 'patched-fixture': patchedFixtureChecks };
for (const name of process.argv.slice(2).length ? process.argv.slice(2) : Object.keys(sections)) {
  assert.ok(sections[name], `Unknown section ${name}`);
  sections[name]();
  console.log(`${name}: passed`);
}
