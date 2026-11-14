package com.rainng.androidctl

internal fun Sessions.openForTest(
    owner: SessionOwner,
    idleMs: Long = Sessions.DEFAULT_IDLE_MS,
    target: DisplayTarget = DisplayTarget.MAIN,
): Lease {
    val change = prepareChange(owner, idleMs, target = target)
    return try {
        publish(change)
    } finally {
        finished(change.resource)
    }
}
