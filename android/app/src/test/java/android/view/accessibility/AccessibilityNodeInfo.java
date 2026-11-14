package android.view.accessibility;

// JVM orchestration tests retain opaque handles; all platform reads go through UiActionAccess.
public final class AccessibilityNodeInfo {

    public final AccessibilityNodeInfo source;

    public AccessibilityNodeInfo() {
        source = this;
    }


    public void recycle() {}
}
