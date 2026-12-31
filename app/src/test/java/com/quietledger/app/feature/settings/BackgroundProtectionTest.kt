package com.quietledger.app.feature.settings

import com.quietledger.app.BuildConfig
import com.quietledger.app.feature.settings.BatteryAction.ENABLE
import com.quietledger.app.feature.settings.BatteryAction.UNDO
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundProtectionTest {
    private class Session(
        val open: suspend () -> GrantResult? = { null },
        val apply: suspend (BatteryAction) -> GrantResult = { GrantResult.GRANTED },
    ) : BackgroundSession {
        var opens = 0
        var closes = 0
        val changes = mutableListOf<BatteryAction>()
        override suspend fun connect(): GrantResult? { opens++; return open() }
        override suspend fun change(action: BatteryAction): GrantResult { changes += action; return apply(action) }
        override fun close() { closes++ }
    }

    private val initial = BackgroundSnapshot(false, true, true)
    private val pkg = BuildConfig.APPLICATION_ID

    @Test fun fixedCodesAreSeparateFromPermissionsAndRejectForeignCallers() {
        for (action in BatteryAction.entries) {
            for (sdk in 26..36) {
                assertEquals(action.takeIf { sdk >= 31 }, BatteryAction.resolve(action.code, sdk, 10234, 10234, pkg))
                assertNull(GrantProtocol.operation(action.code, sdk, 10234, 10234, pkg))
            }
            assertNull(BatteryAction.resolve(action.code, 34, 110234, 10234, pkg))
            assertNull(BatteryAction.resolve(action.code, 34, 10234, 10234, "$pkg.other"))
        }
        for (code in listOf(-1, 0, 1, 2, 3, 4, GrantProtocol.DESTROY, Int.MAX_VALUE)) {
            assertNull(BatteryAction.resolve(code, 34, 10234, 10234, pkg))
        }
    }

    @Test fun privilegedConnectionRejectsPayloadReplayAndMixedTransactions() {
        val power = GrantTransactions()
        assertFalse(power.accept(null, null, 0, 0))
        assertFalse(power.accept(null, ENABLE, 4, 0))
        assertFalse(power.accept(null, ENABLE, 0, android.os.IBinder.FLAG_ONEWAY))
        assertFalse(power.accept(GrantItem.SMS, ENABLE, 0, 0))
        assertTrue(power.accept(null, ENABLE, 0, 0))
        assertFalse(power.accept(null, ENABLE, 0, 0))
        assertFalse(power.accept(null, UNDO, 0, 0))
        assertFalse(power.accept(GrantItem.SMS, null, 0, 0))
        val grants = GrantTransactions()
        assertTrue(grants.accept(GrantItem.POST, null, 0, 0))
        assertFalse(grants.accept(null, UNDO, 0, 0))
        assertFalse(grants.accept(GrantItem.POST, null, 0, 0))
        assertTrue(grants.accept(GrantItem.SMS, null, 0, 0))
    }

    @Test fun privilegedSideRequiresOneUserExclusiveUidAndActualChange() {
        for (action in BatteryAction.entries) {
            for (count in listOf(null, 0, 2, 3)) {
                assertEquals(GrantResult.RESTRICTED, changeOwnExemption(action, count, arrayOf(pkg),
                    { error("blocked before accessing power") }, { error("no change") }))
            }
            for (packages in listOf(null, emptyArray(), arrayOf("other"), arrayOf(pkg, "other"))) {
                assertEquals(GrantResult.RESTRICTED, changeOwnExemption(action, 1, packages,
                    { error("shared UID") }, { error("no change") }))
            }
            var state = !action.target
            var changes = 0
            fun apply() = changeOwnExemption(action, 1, arrayOf(pkg), { state }, { state = action.target; changes++ })
            assertEquals(GrantResult.UNCHANGED, changeOwnExemption(action, 1, arrayOf(pkg), { state }, {}))
            assertEquals(GrantResult.GRANTED, apply())
            assertEquals(GrantResult.ALREADY, apply())
            assertEquals(1, changes)
        }
    }

    @Test fun preexistingExemptionUnknownStatusOrLostOwnershipNeverWrite() = runBlocking {
        val existing = initial.copy(exempt = true)
        for ((state, action, response) in listOf(
            Triple(existing, ENABLE, GrantResult.ALREADY),
            Triple(existing, UNDO, GrantResult.MANUAL),
            Triple(initial, UNDO, GrantResult.ALREADY),
            Triple(initial.copy(exempt = null), ENABLE, GrantResult.MANUAL),
            Triple(initial.copy(eligible = false), ENABLE, GrantResult.RESTRICTED),
        )) {
            val session = Session()
            assertEquals(response, changeBackground(action, session, { state }, { false }))
            assertEquals(0, session.opens)
            assertEquals(1, session.closes)
        }
        var state = initial
        val duringPermission = Session()
        assertEquals(GrantResult.ALREADY, changeBackground(ENABLE, duringPermission, { state }, { false },
            beforeChange = { state = existing }))
        assertTrue(duringPermission.changes.isEmpty())
        var owned = true
        val afterPause = Session()
        assertEquals(GrantResult.MANUAL, changeBackground(UNDO, afterPause, { state }, { owned },
            beforeChange = { owned = false }))
        assertTrue(afterPause.changes.isEmpty())
    }

    @Test fun successfulBinderReplyRequiresSystemReadbackInBothDirections() = runBlocking {
        for (action in BatteryAction.entries) {
            var state = initial.copy(exempt = !action.target)
            for (applied in listOf(false, true)) {
                val session = Session { if (applied) state = state.copy(exempt = it.target); GrantResult.GRANTED }
                assertEquals(if (applied) GrantResult.GRANTED else GrantResult.UNCHANGED,
                    changeBackground(action, session, { state }, { true }))
                assertEquals(listOf(action), session.changes)
                assertEquals(1, session.closes)
            }
        }
    }

    @Test fun disconnectedDeniedAndLateResultsDoNotClaimOwnership() = runBlocking {
        for (reason in listOf(GrantResult.MISSING, GrantResult.STOPPED, GrantResult.OLD, GrantResult.DENIED,
            GrantResult.DISCONNECTED, GrantResult.FAILED)) {
            val session = Session(open = { reason })
            assertEquals(reason, changeBackground(ENABLE, session, { initial }, { false }))
            assertTrue(session.changes.isEmpty())
            assertEquals(1, session.closes)
        }
        var state = initial
        val disconnected = Session { state = initial.copy(exempt = true); GrantResult.DISCONNECTED }
        assertEquals(GrantResult.DISCONNECTED, changeBackground(ENABLE, disconnected, { state }, { false }))
        val unavailable = Session { throw SecurityException() }
        assertEquals(GrantResult.FAILED, changeBackground(ENABLE, unavailable, { initial }, { false }))
        assertEquals(1, unavailable.closes)
    }

    @Test fun timeoutAndCancellationReleaseEvenWhenWaitingForForeground() = runBlocking {
        for (session in listOf(Session(open = { awaitCancellation() }), Session { awaitCancellation() })) {
            assertEquals(GrantResult.TIMEOUT, changeBackground(ENABLE, session, { initial }, { false },
                connectTimeout = 60, changeTimeout = 60))
            assertEquals(1, session.closes)
        }
        val session = Session()
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            changeBackground(ENABLE, session, { initial }, { false }, beforeChange = { awaitCancellation() })
        }
        job.cancelAndJoin()
        assertTrue(session.changes.isEmpty())
        assertEquals(1, session.closes)
    }
}
