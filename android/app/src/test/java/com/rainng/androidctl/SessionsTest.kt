package com.rainng.androidctl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SessionsTest {
    private val first = SessionOwner("pair-a", "checkout", "workstation")
    private val second = first.copy(name = "research")
    private val virtual = DisplayTarget(DisplayKind.VIRTUAL, 7)

    private fun code(action: () -> Unit): String = assertThrows(Rejected::class.java, action).code

    @Test fun pendingReturnsAfterExpiryBlockEveryNewTargetIncludingDefaultMainAndTakeover() {
        var instant = 0L
        var pending = false
        val sessions =
            Sessions(
                now = { instant },
                cleanupFailure = { if (pending) "Tasks remain pending return" else null },
                rejectPendingTaskReturns = {
                    if (pending) throw Rejected("taskReturnPending", "Fixture still has task returns")
                },
                clearLeaseUi = { pending = true },
            )
        sessions.openForTest(first, idleMs = 1000, target = virtual)
        instant = 1000
        sessions.expire()
        for (target in listOf(null, DisplayTarget.MAIN, virtual)) {
            for (mode in listOf(SessionChangeMode.OPEN, SessionChangeMode.TAKEOVER)) {
                var preflight = false
                val refusal =
                    code {
                        sessions.prepareChange(first, target = target, mode = mode) { _, _ ->
                            preflight = true
                        }
                    }
                assertEquals("taskReturnPending", refusal)
                assertFalse(preflight)
                assertTrue(sessions.localStatus().isNull("leaseId"))
                assertEquals(0, sessions.localStatus().getInt("ui"))
            }
        }
    }

    @Test fun omittedTargetChoosesMainForANewSessionAndFollowsAnExistingVirtualLease() {
        val sessions = Sessions({ 0L }) {}
        val created = sessions.prepareChange(first)
        assertEquals(DisplayKind.MAIN, sessions.publish(created).target.kind)
        sessions.finished(created.resource)
        val replacement = sessions.prepareChange(first, target = virtual, mode = SessionChangeMode.REPLACE)
        val held = sessions.publish(replacement)
        sessions.finished(replacement.resource)
        val reused = sessions.prepareChange(first) { _, _ -> error("Existing target must skip preflight") }
        assertTrue(reused.reused)
        assertSame(held, sessions.publish(reused))
        sessions.finished(reused.resource)
        assertSame(virtual, held.target)
        assertEquals("busy", code { sessions.prepareChange(second) })
    }

    @Test fun statusReportsRemainingIdleWithoutRenewingAndUiAcquisitionRenews() {
        var now = 0L
        val sessions = Sessions({ now }) {}
        val held = sessions.openForTest(first, idleMs = 10000)
        now = 7001L
        assertEquals(3L, sessions.callerStatus(first).getLong("idleRemainingSeconds"))
        now = 8001L
        assertEquals(2L, sessions.callerStatus(first).getLong("idleRemainingSeconds"))
        val (_, ui) = sessions.acquireUi(first, false)
        assertEquals(10L, sessions.callerStatus(first).getLong("idleRemainingSeconds"))
        sessions.finished(ui)
        now = 17002L
        assertEquals(1L, sessions.idleRemainingSeconds(held))
        now = 18001L
        assertTrue(sessions.callerStatus(first).isNull("idleRemainingSeconds"))
        assertEquals("sessionRequired", code { sessions.acquire(first) })
    }

    @Test fun invalidSessionNamesOfferAUsableSessionOption() {
        val sessions = Sessions({ 0L }) { }
        val error = assertThrows(Rejected::class.java) { sessions.openForTest(first.copy(name = "x".repeat(65))) }
        assertEquals("arguments", error.code)
        assertEquals("sessionName", error.argument)
        assertTrue(error.message.contains("--session task"))
        assertEquals("task", sessions.openForTest(first.copy(name = "task")).owner.name)
    }

    @Test fun allOrdinaryAcquisitionRequiresAnExplicitCurrentLease() {
        val sessions = Sessions({ 0L }) { }
        assertEquals("sessionRequired", code { sessions.acquire(first) })
        assertEquals("sessionRequired", code { sessions.acquireUi(first, false) })
        val idle = sessions.localStatus()
        assertTrue(idle.isNull("name") && idle.isNull("target") && idle.isNull("leaseId"))
        assertEquals("none", sessions.callerStatus(first).getString("callerState"))
        assertFalse(sessions.callerStatus(first).has("leaseId"))
        val held = sessions.openForTest(first)
        assertEquals(held.id, sessions.localStatus().getLong("leaseId"))
        assertEquals("active", sessions.callerStatus(first).getString("callerState"))
    }

    @Test fun defaultIdleExpiresAtThirtyMinutesWithoutChangingTheIdlePolicy() {
        var now = 0L
        val sessions = Sessions({ now }) { }
        val lease = sessions.openForTest(first)
        now = 1799999L
        sessions.expire()
        assertTrue(sessions.isCurrent(lease))
        now = 1800000L
        sessions.expire()
        assertFalse(sessions.isCurrent(lease))
        assertEquals("sessionRequired", code { sessions.acquire(first) })
    }

    @Test fun missingLeaseAndCallerStateReportOnlyTheActualCallersExpiry() {
        var now = 0L
        val sessions = Sessions({ now }) { }
        val unopened = assertThrows(Rejected::class.java) { sessions.acquire(first) }
        assertEquals("sessionRequired", unopened.code)
        assertTrue(unopened.message.contains("No current session"))
        sessions.openForTest(first, idleMs = 10)
        now = 10L
        for (read in listOf<() -> Unit>(
            { sessions.acquire(first) },
            { sessions.acquireUi(first, false) },
        )) {
            val error = assertThrows(Rejected::class.java, read)
            assertEquals("sessionRequired", error.code)
            assertTrue(error.message.contains("Session expired after its idle timeout"))
            assertTrue(error.message.contains("session open --display main|virtual"))
        }
        assertEquals("expired", sessions.callerStatus(first).getString("callerState"))
        assertEquals("none", sessions.callerStatus(second).getString("callerState"))
        assertFalse(assertThrows(Rejected::class.java) { sessions.acquire(second) }.message.contains("expired"))
        val restarted = Sessions({ now }) { }
        assertFalse(assertThrows(Rejected::class.java) { restarted.acquire(first) }.message.contains("expired"))
        assertEquals("none", restarted.callerStatus(first).getString("callerState"))
    }

    @Test fun expiryDiagnosisSurvivesUnpublishedOpenButExplicitCloseClearsIt() {
        var now = 0L
        val sessions = Sessions({ now }) { }
        sessions.openForTest(first, idleMs = 10)
        now = 10L
        sessions.expire()
        val unpublished = sessions.prepareChange(first)
        sessions.finished(unpublished.resource)
        assertTrue(assertThrows(Rejected::class.java) { sessions.acquire(first) }.message.contains("expired"))
        val close = sessions.prepareClose(first)
        sessions.finished(close.resource)
        val error = assertThrows(Rejected::class.java) { sessions.acquire(first) }
        assertEquals("sessionRequired", error.code)
        assertFalse(error.message.contains("expired"))
    }

    @Test fun closeAndUnpublishedReplacementDoNotInventAnIdleExpiry() {
        for (replace in listOf(false, true)) {
            val sessions = Sessions({ 0L }) { }
            sessions.openForTest(first)
            val resource =
                if (replace) {
                    sessions.prepareChange(first, target = virtual, mode = SessionChangeMode.REPLACE).resource
                } else {
                    sessions.prepareClose(first).resource
                }
            sessions.finished(resource)
            val error = assertThrows(Rejected::class.java) { sessions.acquire(first) }
            assertEquals("sessionRequired", error.code)
            assertFalse(error.message.contains("expired"))
        }
    }

    @Test fun expiryHistoryDoesNotOverrideBusyOrTheDeviceReleaseRule() {
        var now = 0L
        val sessions = Sessions({ now }) { }
        sessions.openForTest(first, idleMs = 10)
        now = 10L
        sessions.openForTest(second)
        assertEquals("busy", code { sessions.acquire(first) })
        val close = sessions.prepareClose(second)
        sessions.finished(close.resource)
        val wake = sessions.acquireDeviceUi(second)
        assertEquals("busy", code { sessions.acquire(first) })
        assertEquals("busy", code { sessions.acquireUi(first, false) })
        sessions.finished(wake)
        assertTrue(assertThrows(Rejected::class.java) { sessions.acquire(first) }.message.contains("expired"))
        val next = sessions.openForTest(first)
        assertEquals("active", sessions.callerStatus(first).getString("callerState"))
        sessions.releaseLocal(next.id)
        val acquisition = assertThrows(Rejected::class.java) { sessions.acquire(first) }
        val takeover =
            assertThrows(Rejected::class.java) {
                sessions.prepareChange(first, target = virtual, mode = SessionChangeMode.TAKEOVER)
            }
        for (released in listOf(acquisition, takeover)) {
            assertEquals("sessionReleased", released.code)
            assertTrue(released.message.contains("the user has since asked to continue"))
            assertFalse(released.message.contains("session open"))
            assertFalse(released.message.contains("expired"))
        }
        assertEquals("released", sessions.callerStatus(first).getString("callerState"))
    }

    @Test fun sameKindOpenReusesTheActualLeaseAndIdleWithoutClearingOrPreflight() {
        var now = 0L
        val cleared = mutableListOf<Lease>()
        val sessions = Sessions({ now }) { cleared.add(it) }
        val original = sessions.openForTest(first, idleMs = 1000, target = virtual)
        now = 10
        val reuse =
            sessions.prepareChange(
                first.copy(pairingName = "renamed"),
                idleMs = 2000,
                target = DisplayTarget(DisplayKind.VIRTUAL, 9),
            ) { _, _ ->
                error("Reusing a lease must not run target preflight")
            }
        assertTrue(reuse.reused)
        assertSame(original, sessions.publish(reuse))
        sessions.finished(reuse.resource)
        val replaceSame = sessions.prepareChange(first, target = virtual, mode = SessionChangeMode.REPLACE)
        assertTrue(replaceSame.reused)
        assertSame(original, sessions.publish(replaceSame))
        sessions.finished(replaceSame.resource)
        assertSame(original, sessions.acquire(first))
        assertSame(virtual, original.target)
        assertEquals(1000L, original.idleMs)
        assertEquals(first.pairingName, original.owner.pairingName)
        assertEquals(now, original.touched)
        assertTrue(cleared.isEmpty())
    }

    @Test fun differentKindRequiresReplaceAndStaticFailureKeepsTheOldLease() {
        val cleared = mutableListOf<Lease>()
        val sessions = Sessions({ 0L }) { cleared.add(it) }
        val old = sessions.openForTest(first)
        assertEquals("displayMismatch", code { sessions.prepareChange(first, target = virtual) })
        assertEquals(
            "displayUnsupported",
            code {
                sessions.prepareChange(first, target = virtual, mode = SessionChangeMode.REPLACE) { _, _ ->
                    throw Rejected("displayUnsupported", "missing permission")
                }
            },
        )
        assertSame(old, sessions.acquire(first))
        assertTrue(cleared.isEmpty())
        val change = sessions.prepareChange(first, target = virtual, mode = SessionChangeMode.REPLACE)
        assertTrue(sessions.localStatus().isNull("leaseId"))
        assertEquals("busy", code { sessions.acquire(first) })
        val next = sessions.publish(change)
        sessions.finished(change.resource)
        assertNotSame(old, next)
        assertSame(virtual, sessions.acquire(first).target)
        assertEquals(listOf(old), cleared)
    }

    @Test fun managementPreflightReservesUiBeforeConcurrentManagementCanReplaceTheLease() {
        val cleared = mutableListOf<Lease>()
        val sessions = Sessions({ 0L }) { cleared.add(it) }
        val original = sessions.openForTest(first)
        val change =
            sessions.prepareChange(first, target = virtual, mode = SessionChangeMode.REPLACE) { held, pending ->
                assertSame(original, held)
                assertSame(virtual, pending.target)
                assertTrue(sessions.isCurrent(original))
                assertEquals(1, sessions.localStatus().getInt("ui"))
                assertEquals("busy", code { sessions.prepareClose(first) })
                assertEquals("busy", code { sessions.openForTest(first) })
                assertEquals(
                    "busy",
                    code { sessions.prepareChange(second, target = DisplayTarget.MAIN, mode = SessionChangeMode.TAKEOVER) },
                )
            }
        assertEquals(listOf(original), cleared)
        val next = sessions.publish(change)
        sessions.finished(change.resource)
        assertSame(next, sessions.acquire(first))
        assertEquals(0, sessions.localStatus().getInt("ui"))
    }

    @Test fun unlockedPreflightBlocksConcurrentUiAndIdleExpiryUntilItFinishes() {
        var now = 0L
        val sessions = Sessions({ now }) { }
        val original = sessions.openForTest(first, idleMs = 10)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val pending =
                executor.submit<SessionChange> {
                    sessions.prepareChange(first, target = virtual, mode = SessionChangeMode.REPLACE) { _, _ ->
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            now = 100
            sessions.expire()
            assertTrue(sessions.isCurrent(original))
            assertEquals(1, sessions.localStatus().getInt("ui"))
            assertFalse(sessions.ownsIdleUi(first))
            assertEquals("busy", code { sessions.acquireUi(first, false) })
            assertEquals("busy", code { sessions.reserve(original, ResourceKind.FILE, true) })
            release.countDown()
            val change = pending.get(5, TimeUnit.SECONDS)
            sessions.publish(change)
            sessions.finished(change.resource)
            assertEquals(0, sessions.localStatus().getInt("ui"))
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun localReleaseAndRevocationDuringPreflightKeepTheirAuthority() {
        for (revoke in listOf(false, true)) {
            val cleared = mutableListOf<Lease>()
            val sessions = Sessions({ 0L }) { cleared.add(it) }
            val original = sessions.openForTest(first)
            val error =
                code {
                    sessions.prepareChange(first, target = virtual, mode = SessionChangeMode.REPLACE) { _, _ ->
                        if (revoke) sessions.revoke(first.pairing) else sessions.releaseLocal(original.id)
                    }
                }
            assertEquals(if (revoke) "revoked" else "sessionChanged", error)
            assertFalse(sessions.isCurrent(original))
            assertEquals(listOf(original), cleared)
            assertEquals(0, sessions.localStatus().getInt("ui"))
            assertEquals(if (revoke) "revoked" else "sessionReleased", code { sessions.acquire(first) })
        }
    }

    @Test fun ownerAndRealResourcesPrecedeReplacementAndPlatformChecks() {
        val sessions = Sessions({ 0L }) { }
        val held = sessions.openForTest(first)
        assertEquals("busy", code { sessions.prepareChange(second, target = virtual) { _, _ -> error("must not preflight") } })
        assertEquals("busy", code { sessions.prepareClose(second) { error("must not preflight") } })
        for (kind in ResourceKind.entries) {
            val active = sessions.reserve(held, kind, false)
            assertEquals("busy", code { sessions.prepareChange(first, target = virtual) { _, _ -> error("must not preflight") } })
            assertEquals("busy", code { sessions.prepareClose(first) { error("must not preflight") } })
            assertEquals("busy", code { sessions.stop() })
            sessions.finished(active)
        }
    }

    @Test fun takeoverChangesTheNameEvenForTheSameKindAndKeepsPairingAuthority() {
        val cleared = mutableListOf<Lease>()
        val sessions = Sessions({ 0L }) { cleared.add(it) }
        val old = sessions.openForTest(first)
        assertEquals(
            "busy",
            code {
                sessions.prepareChange(second.copy(pairing = "other"), target = DisplayTarget.MAIN, mode = SessionChangeMode.TAKEOVER)
            },
        )
        val change = sessions.prepareChange(second, target = DisplayTarget.MAIN, mode = SessionChangeMode.TAKEOVER)
        assertFalse(change.reused)
        assertEquals(first.name, change.previous)
        val taken = sessions.publish(change)
        sessions.finished(change.resource)
        assertNotSame(old, taken)
        assertSame(taken, sessions.acquire(second))
        assertEquals("busy", code { sessions.acquire(first) })
        assertEquals(listOf(old), cleared)
    }

    @Test fun failedCleanupNeedsExplicitMainOpenBeforeShellFilesAndStillBlocksUiOrReplacement() {
        var now = 0L
        var failedCleanup = false
        val sessions = Sessions({ now }, { if (failedCleanup) "Display cleanup failed" else null }) { failedCleanup = true }
        sessions.openForTest(first, idleMs = 10, target = virtual)
        now = 10
        sessions.expire()
        assertTrue(failedCleanup)
        assertEquals(0, sessions.localStatus().getInt("ui"))
        assertEquals("sessionRequired", code { sessions.acquire(first) })
        assertEquals("sessionRequired", code { sessions.acquireUi(first, false) })
        assertEquals("uiCleanup", code { sessions.prepareChange(first, target = virtual) })
        val main = sessions.openForTest(first)
        assertEquals(DisplayKind.MAIN, main.target.kind)
        for (kind in listOf(ResourceKind.SHELL, ResourceKind.FILE)) {
            sessions.finished(sessions.reserve(sessions.acquire(first), kind, true))
        }
        assertSame(main, sessions.openForTest(first))
        assertEquals("uiCleanup", code { sessions.acquireUi(first, false) })
        assertEquals("uiCleanup", code { sessions.prepareChange(first, target = virtual, mode = SessionChangeMode.REPLACE) })
        now += Sessions.DEFAULT_IDLE_MS
        sessions.expire()
        assertTrue(sessions.localStatus().isNull("leaseId"))
        sessions.stop()
        assertTrue(sessions.stopped)
    }

    @Test fun unconfirmedRegistrationCannotBypassAnExplicitLeaseOrUiAdmission() {
        val sessions = Sessions({ 0L }, { "Unconfirmed registration" }) { }
        assertEquals("sessionRequired", code { sessions.acquireUi(first, false) })
        sessions.openForTest(first)
        assertEquals("uiCleanup", code { sessions.acquireUi(first, false) })
        assertEquals("uiCleanup", code { sessions.requireCleanUi() })
        assertEquals(0, sessions.localStatus().getInt("ui"))
        sessions.stop()
    }

    @Test fun captureReadsTouchTheExistingLeaseWithoutAddingResourceBusy() {
        var now = 0L
        val sessions = Sessions({ now }) { }
        val lease = sessions.openForTest(first)
        for (kind in ResourceKind.entries) {
            val active = sessions.reserve(lease, kind, false)
            now += 10
            assertSame(lease, sessions.acquire(first))
            assertEquals(now, lease.touched)
            assertEquals("busy", code { sessions.acquire(second) })
            sessions.finished(active)
        }
    }

    @Test fun releasedRevokedAndLateResourcesRetainTheirOriginalBoundaries() {
        val sessions = Sessions({ 0L }) { }
        val old = sessions.openForTest(first)
        val file = sessions.reserve(old, ResourceKind.FILE, true)
        sessions.releaseLocal(old.id)
        assertEquals("released", sessions.callerStatus(first).getString("callerState"))
        assertEquals("sessionReleased", code { sessions.acquire(first) })
        val changed = assertThrows(Rejected::class.java) { sessions.requireCurrent(old) }
        assertEquals("sessionChanged", changed.code)
        assertTrue(changed.message.contains("inspect status first"))
        assertEquals("busy", code { sessions.openForTest(second) })
        assertEquals("sessionChanged", code { sessions.withCurrentLease(old) { error("cannot publish") } })
        sessions.finished(file)
        val next = sessions.openForTest(second)
        assertEquals("sessionChanged", code { sessions.releaseLocal(old.id) })
        sessions.revoke(first.pairing)
        assertEquals("revoked", code { sessions.acquire(second) })
        assertEquals("revoked", code { sessions.publish(sessions.prepareChange(second)) })
        assertFalse(sessions.isCurrent(next))
    }

    @Test fun expiryStartsAfterTheLastActualResourceAndStopRejectsLateWork() {
        var now = 0L
        var cleared = 0
        val sessions = Sessions({ now }) { cleared++ }
        val lease = sessions.openForTest(first, idleMs = 1000)
        val file = sessions.reserve(lease, ResourceKind.FILE, true)
        now = 9000
        sessions.expire()
        assertEquals(0, cleared)
        sessions.finished(file)
        now = 9999
        sessions.expire()
        assertEquals(0, cleared)
        now = 10000
        sessions.expire()
        assertEquals(1, cleared)
        sessions.stop()
        assertEquals("stopping", code { sessions.acquire(first) })
        assertEquals("stopping", code { sessions.reserve(lease, ResourceKind.SHELL, true) })
    }

    @Test fun wakeAndCleanupRetryRemainLeaselessButOccupyRealUiResources() {
        val sessions = Sessions({ 0L }) { }
        val wake = sessions.acquireDeviceUi(first)
        assertTrue(sessions.localStatus().isNull("leaseId"))
        assertEquals("busy", code { sessions.acquire(second) })
        assertEquals("busy", code { sessions.prepareClose(second) })
        sessions.finished(wake)
        val retry = sessions.prepareClose(first)
        assertTrue(sessions.localStatus().isNull("leaseId"))
        assertEquals("busy", code { sessions.stop() })
        sessions.finished(retry.resource)
        val lease = sessions.openForTest(first, target = virtual)
        assertEquals("busy", code { sessions.acquireDeviceUi(second) })
        val active = sessions.acquireDeviceUi(first)
        assertSame(lease, sessions.acquire(first))
        sessions.finished(active)
        sessions.releaseLocal(lease.id)
        sessions.finished(sessions.acquireDeviceUi(first))
        assertEquals("released", sessions.callerStatus(first).getString("callerState"))
        sessions.revoke(first.pairing)
        assertEquals("revoked", code { sessions.acquireDeviceUi(first) })
    }

    @Test fun shellFrontBlocksMutationButAllowsSameLeaseReadOnlyUi() {
        val sessions = Sessions({ 0L }) { }
        val lease = sessions.openForTest(first)
        val shell = sessions.reserve(lease, ResourceKind.SHELL, changing = true)
        assertEquals("busy", assertThrows(Rejected::class.java) { sessions.reserve(lease, ResourceKind.UI, changing = true) }.code)
        val snapshot = sessions.reserve(lease, ResourceKind.UI, changing = false)
        sessions.finished(snapshot)
        sessions.revoke(first.pairing)
        assertEquals("revoked", assertThrows(Rejected::class.java) { sessions.requireCurrent(lease) }.code)
        assertEquals("revoked", assertThrows(Rejected::class.java) { sessions.requireAuthorized(first) }.code)
        sessions.finished(shell)
        sessions.requireIdle()
    }

    @Test fun uiOwnershipQueryExpiresEvenWithoutCallerAndTracksAllUiResources() {
        var now = 0L
        var cleared = 0
        val sessions = Sessions({ now }) { cleared++ }
        sessions.openForTest(first, idleMs = 10)
        assertTrue(sessions.ownsIdleUi(first.copy(pairingName = "other display name")))
        assertFalse(sessions.ownsIdleUi(second))
        now = 10
        assertFalse(sessions.ownsIdleUi(null))
        assertEquals(1, cleared)
        val lease = sessions.openForTest(first)
        for (kind in listOf(ResourceKind.SHELL, ResourceKind.FILE)) {
            val resource = sessions.reserve(lease, kind, changing = true)
            assertTrue(sessions.ownsIdleUi(first))
            sessions.finished(resource)
        }
        val ui = sessions.reserve(lease, ResourceKind.UI, changing = false)
        assertFalse(sessions.ownsIdleUi(first))
        sessions.finished(ui)
        val closing = sessions.reserve(lease, ResourceKind.UI, changing = false)
        sessions.releaseLocal(lease.id)
        assertEquals("busy", assertThrows(Rejected::class.java) { sessions.acquire(second) }.code)
        assertFalse(sessions.ownsIdleUi(second))
        sessions.finished(closing)
        sessions.openForTest(second)
        assertTrue(sessions.ownsIdleUi(second))
    }

    @Test fun explicitOpenRestoresAReleasedCallerWithoutDroppingItsOldJobOwnership() {
        val sessions = Sessions({ 0L }) { }
        val old = sessions.openForTest(first)
        val resource = sessions.reserve(old, ResourceKind.FILE, true)
        sessions.releaseLocal(old.id)
        assertEquals(setOf(first.pairing), sessions.retainedPairings())
        assertEquals("busy", code { sessions.openForTest(first) })
        sessions.finished(resource)
        val reopened = sessions.openForTest(first)
        assertNotSame(old, reopened)
        assertEquals("active", sessions.callerStatus(first).getString("callerState"))
        val close = sessions.prepareClose(first)
        sessions.finished(close.resource)
        assertEquals("sessionRequired", code { sessions.acquire(first) })
    }

    @Test fun revokedPendingCreationCannotPublishAndItsResourceLivesUntilExecutionEnds() {
        val sessions = Sessions({ 0L }) { }
        val change = sessions.prepareChange(first, target = virtual)
        sessions.revoke(first.pairing)
        assertEquals("revoked", code { sessions.publish(change) })
        assertEquals(1, sessions.localStatus().getInt("ui"))
        assertEquals("busy", code { sessions.openForTest(second.copy(pairing = "other")) })
        sessions.finished(change.resource)
        assertTrue(sessions.localStatus().isNull("leaseId"))
    }

    @Test fun failedCleanupStillBlocksWakeAndCloseReservesTheRealUiResource() {
        val sessions = Sessions({ 0L }, { "Display cleanup failed" }) { }
        assertEquals("uiCleanup", code { sessions.acquireDeviceUi(first) })
        val retry = sessions.prepareClose(first)
        assertTrue(sessions.localStatus().isNull("leaseId"))
        assertEquals("busy", code { sessions.openForTest(first) })
        sessions.finished(retry.resource)
        val held = sessions.openForTest(first)
        assertEquals("busy", code { sessions.prepareClose(second) })
        assertSame(held, sessions.acquire(first))
    }
}
