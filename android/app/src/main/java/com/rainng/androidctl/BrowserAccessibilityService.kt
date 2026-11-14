package com.rainng.androidctl

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

class BrowserAccessibilityService : AccessibilityService() {
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit
}
