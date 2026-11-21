package android.view.accessibility;

// JVM boundary tests supply display facts and observe ownership without a UI service.
public final class AccessibilityWindowInfo {
    private final int displayId;
    private int recycleCalls;

    public AccessibilityWindowInfo(int displayId) {
        this.displayId = displayId;
    }

    public int getDisplayId() {
        return displayId;
    }

    public int getRecycleCalls() {
        return recycleCalls;
    }

    public void recycle() {
        recycleCalls++;
    }
}
