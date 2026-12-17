/*---------------------------------------------------------------------------------------------
 *  Copyright (c) Microsoft Corporation. All rights reserved.
 *  Licensed under the MIT License. See License.txt in the project root for license information.
 *--------------------------------------------------------------------------------------------*/

// activitybarPart.ts at c1c08d4bc39acf595a956a93846b9cd257d466af.
// First source line: 46
export class ActivitybarPart extends Part {

	static readonly ACTION_HEIGHT = 48;
	static readonly COMPACT_ACTION_HEIGHT = 28;

	static readonly ACTIVITYBAR_WIDTH = 48;
	static readonly COMPACT_ACTIVITYBAR_WIDTH = 36;

	/** Narrower dimensions used when the floating panels (Modern UI) experiment is enabled. */
	static readonly FLOATING_ACTION_HEIGHT = 36;
	static readonly FLOATING_ACTIVITYBAR_WIDTH = 36;
	static readonly FLOATING_COMPACT_ACTIVITYBAR_WIDTH = 28;

	/**
	 * Vertical gap between activity bar items at the default size under the floating
	 * panels experiment. Published to CSS as `--activity-bar-action-gap` so that the
	 * stylesheet and the overflow computation cannot drift apart.
	 */
	static readonly FLOATING_ACTION_GAP = 8;

	/**
	 * The compact Modern UI density tightens that gap to match its denser rhythm.
	 */
	static readonly FLOATING_COMPACT_ACTION_GAP = 4;

	static readonly ICON_SIZE = 24;
	static readonly COMPACT_ICON_SIZE = 16;

	/**
	 * Base gutter reserved around the activity bar under the floating panels
	 * experiment. Must match the margins applied in `floatingPanels.css`.
	 */
	static readonly FLOATING_MARGIN = FLOATING_PANEL_MARGIN;

	/**
	 * The rail's own horizontal padding, doubled: the space inside the card beside the icon
	 * column. Independent of the cluster perimeter so the icons keep their inset whatever the
	 * gutter is. Must match `--modern-ui-activitybar-lane` in `floatingPanels.css`.
	 */
	static readonly FLOATING_LANE = 8;
	static readonly FLOATING_COMPACT_LANE = 4;

	/**
	 * The card border the activity bar draws on each edge under the floating panels
	 * experiment. Must match the border width applied in `floatingPanels.css`.
	 */
	static readonly FLOATING_BORDER = 1;

	static readonly pinnedViewContainersKey = 'workbench.activity.pinnedViewlets2';
	static readonly placeholderViewContainersKey = 'workbench.activity.placeholderViewlets';
	static readonly viewContainersWorkspaceStateKey = 'workbench.activity.viewletsWorkspaceState';

	//#region IView

	get minimumWidth(): number { return this.baseWidth + this.floatingHorizontalGutter; }
	get maximumWidth(): number { return this.baseWidth + this.floatingHorizontalGutter; }
	readonly minimumHeight: number = 0;
	readonly maximumHeight: number = Number.POSITIVE_INFINITY;

	//#endregion

	/** The intrinsic activity bar width (excludes any floating gutter). */
	private get baseWidth(): number {
		if (this.layoutService.isFloatingPanelsEnabled()) {
			if (this._isCompact) {
				return ActivitybarPart.FLOATING_COMPACT_ACTIVITYBAR_WIDTH;
			}
			return ActivitybarPart.FLOATING_ACTIVITYBAR_WIDTH;
		}
		return this._isCompact ? ActivitybarPart.COMPACT_ACTIVITYBAR_WIDTH : ActivitybarPart.ACTIVITYBAR_WIDTH;
	}

	/** The action (item) height that drives visible item sizing. */
	private get actionHeight(): number {
		if (this._isCompact) {
			return ActivitybarPart.COMPACT_ACTION_HEIGHT;
		}
		if (this.layoutService.isFloatingPanelsEnabled()) {
			return ActivitybarPart.FLOATING_ACTION_HEIGHT;
		}
		return ActivitybarPart.ACTION_HEIGHT;
	}

	/**
	 * Vertical gap rendered between two adjacent items. Only the floating panels
	 * experiment separates items, and only at the default activity bar size; the compact
	 * Modern UI density tightens it to match its denser rhythm.
	 */
	private get actionGap(): number {
		if (!this.layoutService.isFloatingPanelsEnabled() || this._isCompact) {
			return 0;
		}

		return this.layoutService.isModernUICompact() ? ActivitybarPart.FLOATING_COMPACT_ACTION_GAP : ActivitybarPart.FLOATING_ACTION_GAP;
	}

	/**
	 * The vertical space a single item occupies in the bar (its height plus the gap that
	 * separates it from the next one). This drives the overflow computation, so it has to
	 * track the current activity bar size, otherwise items collapse into the overflow menu
	 * prematurely.
	 */
	private get compositeSize(): number {
		return this.actionHeight + this.actionGap;
	}

	private get floatingHorizontalGutter(): number {
		if (!this.layoutService.isFloatingPanelsEnabled()) {
			return 0;
		}

		// The cluster perimeter on the window side, plus the rail's own lane beside the icon
		// column, where the primary side bar meets it flush.
		const lane = this.layoutService.isModernUICompact() ? ActivitybarPart.FLOATING_COMPACT_LANE : ActivitybarPart.FLOATING_LANE;
		return getFloatingPanelOuterMargin(this.layoutService) + lane
			+ (this.needsFloatingLeadingGap ? getFloatingPanelMargin(this.layoutService) : 0);
	}

	/**
	 * Whether the rail has to supply the gap to the card before it. Under this system's
	 * leading-margin convention each card owns the gap on its leading edge, so a rail that
	 * follows the editor, on the right, with no side bar to connect to, reserves one more
	 * margin than it does when it leads. Compact density keeps its cards joined, so it never
	 * needs the gap. Mirrors `.nosidebar .part.activitybar.right` in `floatingPanels.css`.
	 */
	private get needsFloatingLeadingGap(): boolean {
		return !this.layoutService.isModernUICompact()
			&& this.layoutService.getSideBarPosition() === Position.RIGHT
			&& !this.layoutService.isVisible(Parts.SIDEBAR_PART);
	}

	private readonly compositeBar = this._register(new MutableDisposable<PaneCompositeBar>());
	private content: HTMLElement | undefined;
	private _isCompact: boolean;
	private activeWindowId: number | undefined;

	constructor(
		private readonly location: ViewContainerLocation,
		private readonly paneCompositePart: IPaneCompositePart,
		@IInstantiationService private readonly instantiationService: IInstantiationService,
		@IWorkbenchLayoutService layoutService: IWorkbenchLayoutService,
		@IThemeService themeService: IThemeService,
		@IStorageService storageService: IStorageService,
		@IConfigurationService private readonly configurationService: IConfigurationService,
		@IHostService private readonly hostService: IHostService,
	) {
		super(Parts.ACTIVITYBAR_PART, { hasTitle: false }, themeService, storageService, layoutService);

		this._isCompact = this.configurationService.getValue<boolean>(LayoutSettings.ACTIVITY_BAR_COMPACT) ?? false;

		this._register(this.configurationService.onDidChangeConfiguration(e => {
			if (e.affectsConfiguration(LayoutSettings.ACTIVITY_BAR_COMPACT)) {
				this._isCompact = this.configurationService.getValue<boolean>(LayoutSettings.ACTIVITY_BAR_COMPACT) ?? false;
				this.updateCompactStyle();
				this.recreateCompositeBar();
				this._onDidChange.fire(undefined); // Signal grid that size constraints changed
			}

			// Floating panels changes the reserved left/bottom gutter (and therefore
			// the fixed part width): signal the grid that the size constraint changed.
			if (e.affectsConfiguration(LayoutSettings.MODERN_UI) || e.affectsConfiguration(LayoutSettings.MODERN_UI_DENSITY)) {
				this.updateCompactStyle();
				this.recreateCompositeBar();
				this._onDidChange.fire(undefined);
				if (this.element) {
					this.updateStyles();
				}
			}
		}));

		const updateStyles = () => {
			if (this.element) {
				this.updateStyles();
			}
		};
		this._register(this.hostService.onDidChangeFocus(updateStyles));
		this._register(this.hostService.onDidChangeActiveWindow(windowId => {
			this.activeWindowId = windowId;
			updateStyles();
		}));

		// Showing or hiding the primary side bar decides whether the rail connects to it or
		// stands alone, which can change the gutter it reserves (see `needsFloatingLeadingGap`).
		this._register(this.layoutService.onDidChangePartVisibility(e => {
			if (e.partId === Parts.SIDEBAR_PART && this.layoutService.isFloatingPanelsEnabled()) {
				this._onDidChange.fire(undefined);
			}
		}));
	}

	private updateCompactStyle(): void {
		if (this.element) {
			this.element.classList.toggle('compact', this._isCompact);
			// Mirrored on the workbench root for floatingPanels.css
			this.layoutService.mainContainer.classList.toggle('activitybar-compact', this._isCompact);
			this.element.style.setProperty('--activity-bar-width', `${this.baseWidth}px`);
			this.element.style.setProperty('--activity-bar-action-height', `${this.actionHeight}px`);
			this.element.style.setProperty('--activity-bar-action-gap', `${this.actionGap}px`);
			this.element.style.setProperty('--activity-bar-icon-size', `${this._isCompact ? ActivitybarPart.COMPACT_ICON_SIZE : ActivitybarPart.ICON_SIZE}px`);
		}
	}

	private recreateCompositeBar(): void {
		if (!this.content || !this.compositeBar.value) {
			return;
		}

		this.compositeBar.clear();
		clearNode(this.content);
		this.compositeBar.value = this.createCompositeBar();
		this.compositeBar.value.create(this.content);

		if (this.dimension) {
			this.layout(this.dimension.width, this.dimension.height);
		}
	}

	private createCompositeBar(): PaneCompositeBar {
		const compositeSize = this.compositeSize;
		const iconSize = this._isCompact ? ActivitybarPart.COMPACT_ICON_SIZE : ActivitybarPart.ICON_SIZE;

		return this.instantiationService.createInstance(ActivityBarCompositeBar, this.location, {
			partContainerClass: 'activitybar',
			pinnedViewContainersKey: ActivitybarPart.pinnedViewContainersKey,
			placeholderViewContainersKey: ActivitybarPart.placeholderViewContainersKey,
			viewContainersWorkspaceStateKey: ActivitybarPart.viewContainersWorkspaceStateKey,
			orientation: ActionsOrientation.VERTICAL,
			icon: true,
			iconSize,
			activityHoverOptions: {
				position: () => this.layoutService.getSideBarPosition() === Position.LEFT ? HoverPosition.RIGHT : HoverPosition.LEFT,
			},
			preventLoopNavigation: true,
			recomputeSizes: false,
			fillExtraContextMenuActions: (actions, e?: MouseEvent | GestureEvent) => { },
			compositeSize,
			colors: (theme: IColorTheme) => ({
				activeForegroundColor: theme.getColor(ACTIVITY_BAR_FOREGROUND),
				inactiveForegroundColor: theme.getColor(ACTIVITY_BAR_INACTIVE_FOREGROUND),
				activeBorderColor: theme.getColor(ACTIVITY_BAR_ACTIVE_BORDER),
				activeBackground: theme.getColor(ACTIVITY_BAR_ACTIVE_BACKGROUND),
				badgeBackground: theme.getColor(ACTIVITY_BAR_BADGE_BACKGROUND),
				badgeForeground: theme.getColor(ACTIVITY_BAR_BADGE_FOREGROUND),
				dragAndDropBorder: theme.getColor(ACTIVITY_BAR_DRAG_AND_DROP_BORDER),
				activeBackgroundColor: undefined, inactiveBackgroundColor: undefined, activeBorderBottomColor: undefined,
			}),
			overflowActionSize: compositeSize,
		}, Parts.ACTIVITYBAR_PART, this.paneCompositePart, { actionHeight: this.actionHeight, actionGap: this.actionGap });
	}
