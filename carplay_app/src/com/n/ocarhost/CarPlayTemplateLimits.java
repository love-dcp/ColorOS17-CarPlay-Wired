package com.n.ocarhost;

/**
 * CarPlay template limits observed in CarPlay.framework:
 * CPGridTemplate.maximumItems, CPListTemplate.maximumItemCount /
 * maximumSectionCount, CPAlertTemplate.maximumActionCount,
 * CPTabBarTemplate.maximumTabCount.
 */
public final class CarPlayTemplateLimits {
    public static final int GRID_MAX_ITEMS = 8;
    public static final int LIST_MAX_ITEMS = 50;
    public static final int LIST_MAX_SECTIONS = 20;
    public static final int ALERT_MAX_ACTIONS = 3;
    public static final int TAB_BAR_MAX_TABS = 5;
    public static final int NOW_PLAYING_MAX_BUTTONS = 4;

    private CarPlayTemplateLimits() {
    }

    public static int clampGridItems(int n) {
        return Math.max(0, Math.min(GRID_MAX_ITEMS, n));
    }

    public static int clampListItems(int n) {
        return Math.max(0, Math.min(LIST_MAX_ITEMS, n));
    }

    public static int clampSections(int n) {
        return Math.max(0, Math.min(LIST_MAX_SECTIONS, n));
    }

    public static int clampActions(int n) {
        return Math.max(0, Math.min(ALERT_MAX_ACTIONS, n));
    }

    public static int clampTabs(int n) {
        return Math.max(0, Math.min(TAB_BAR_MAX_TABS, n));
    }
}
