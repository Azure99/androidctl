package android.view.accessibility;

// JVM orchestration tests retain opaque handles; all platform reads go through UiActionAccess.
public final class AccessibilityNodeInfo {
    public static final int ACTION_FOCUS = 1;
    public static final int ACTION_CLEAR_FOCUS = 2;
    public static final int ACTION_CLICK = 16;
    public static final int ACTION_LONG_CLICK = 32;
    public static final int ACTION_ACCESSIBILITY_FOCUS = 64;
    public static final int ACTION_CLEAR_ACCESSIBILITY_FOCUS = 128;
    public static final int ACTION_SCROLL_FORWARD = 4096;
    public static final int ACTION_SCROLL_BACKWARD = 8192;
    public static final int ACTION_SET_TEXT = 2097152;
    public static final int ACTION_EXPAND = 262144;
    public static final int ACTION_COLLAPSE = 524288;
    public static final int ACTION_DISMISS = 1048576;

    public final AccessibilityNodeInfo source;

    public AccessibilityNodeInfo() {
        source = this;
    }

    private AccessibilityNodeInfo(AccessibilityNodeInfo source) {
        this.source = source.source;
    }

    public static AccessibilityNodeInfo obtain(AccessibilityNodeInfo source) {
        return new AccessibilityNodeInfo(source);
    }

    public void recycle() {}
}
