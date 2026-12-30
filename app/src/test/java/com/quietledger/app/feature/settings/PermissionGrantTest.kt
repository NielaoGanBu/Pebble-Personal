package com.quietledger.app.feature.settings

import com.quietledger.app.BuildConfig
import com.quietledger.app.feature.settings.GrantItem.LISTENER
import com.quietledger.app.feature.settings.GrantItem.POST
import com.quietledger.app.feature.settings.GrantItem.SMS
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

class PermissionGrantTest {
    private class Session(
        val open: suspend () -> GrantResult? = { null },
        val send: suspend (GrantItem) -> GrantResult = { GrantResult.GRANTED },
    ) : GrantSession {
        var connections = 0
        var closes = 0
        val sent = mutableListOf<GrantItem>()
        override suspend fun connect(): GrantResult? { connections++; return open() }
        override suspend fun grant(item: GrantItem): GrantResult { sent += item; return send(item) }
        override fun close() { closes++ }
    }

    @Test fun onlyFixedOperationsForThisPackageAndUid() {
        val pkg = BuildConfig.APPLICATION_ID
        fun resolve(code: Int, sdk: Int) = GrantProtocol.operation(code, sdk, 10123, 10123, pkg)
        for (sdk in 25..36) {
            assertEquals(SMS.takeIf { sdk >= 26 }, resolve(1, sdk))
            assertEquals(POST.takeIf { sdk >= 33 }, resolve(2, sdk))
            assertEquals(LISTENER.takeIf { sdk in 30..32 }, resolve(3, sdk))
        }
        for (code in listOf(-1, 0, 4, GrantProtocol.DESTROY, Int.MAX_VALUE)) assertNull(resolve(code, 34))
        assertNull(GrantProtocol.operation(1, 34, 110123, 10123, pkg))
        assertNull(GrantProtocol.operation(1, 34, 10123, 10123, "$pkg.other"))
    }

    @Test fun fixedOrRestrictedPermissionsAreNeverGranted() {
        assertTrue(GrantProtocol.runtimeAllowed(SMS, 28, 0))
        assertFalse(GrantProtocol.runtimeAllowed(SMS, 29, 0))
        assertTrue(GrantProtocol.runtimeAllowed(POST, 33, 0))
        assertFalse(GrantProtocol.runtimeAllowed(POST, 32, 0))
        assertFalse(GrantProtocol.runtimeAllowed(LISTENER, 31, 0))
        for (exemption in listOf(0x800, 0x1000, 0x2000)) {
            assertTrue(GrantProtocol.runtimeAllowed(SMS, 34, exemption))
            for (fixed in listOf(0x2, 0x4, 0x10, 0x4000)) {
                assertFalse(GrantProtocol.runtimeAllowed(SMS, 34, fixed or exemption))
                assertFalse(GrantProtocol.runtimeAllowed(POST, 34, fixed))
            }
        }
    }

    @Test fun emptyUnsupportedOrGrantedNeverRequestPermission() = runBlocking {
        val empty = Session()
        assertTrue(grantSelected(emptySet(), 34, { false }, empty).isEmpty())
        assertEquals(0, empty.connections)
        val session = Session()
        val results = grantSelected(setOf(SMS, POST, LISTENER), 26, { it == SMS }, session)
        assertEquals(mapOf(SMS to GrantResult.ALREADY, POST to GrantResult.MANUAL,
            LISTENER to GrantResult.MANUAL), results)
        assertEquals(0, session.connections)
        assertEquals(1, session.closes)
    }

    @Test fun selectionIsFrozenAndRecheckedWhenReturningFromManager() = runBlocking {
        val selected = mutableSetOf(LISTENER)
        val session = Session(open = { selected.add(SMS); null })
        var returned = false
        val result = grantSelected(selected, 31, { returned }, session, beforeGrant = { returned = true })
        assertEquals(mapOf(LISTENER to GrantResult.ALREADY), result)
        assertTrue(session.sent.isEmpty())
        assertEquals(1, session.closes)
    }

    @Test fun missingStoppedOldDeniedOrDeadNeverProceed() = runBlocking {
        for (reason in listOf(GrantResult.MISSING, GrantResult.STOPPED, GrantResult.OLD,
            GrantResult.DENIED, GrantResult.DISCONNECTED)) {
            val session = Session(open = { reason })
            val results = grantSelected(setOf(SMS, POST), 34, { false }, session)
            assertEquals(mapOf(SMS to reason, POST to reason), results)
            assertEquals(1, session.connections)
            assertTrue(session.sent.isEmpty())
            assertEquals(1, session.closes)
        }
    }

    @Test fun partialFailureDoesNotHideOtherResultsAndSuccessRequiresReadback() = runBlocking {
        val actual = mutableSetOf<GrantItem>()
        val session = Session { item ->
            if (item == SMS) GrantResult.RESTRICTED else { actual.add(item); GrantResult.GRANTED }
        }
        val results = grantSelected(setOf(SMS, POST), 34, actual::contains, session)
        assertEquals(mapOf(SMS to GrantResult.RESTRICTED, POST to GrantResult.GRANTED), results)
        assertEquals(listOf(SMS, POST), session.sent)
        assertEquals(1, session.connections)
        assertEquals(1, session.closes)
        val stale = Session()
        assertEquals(mapOf(LISTENER to GrantResult.UNCHANGED),
            grantSelected(setOf(LISTENER), 32, { false }, stale))
        assertEquals(listOf(LISTENER), stale.sent)
    }

    @Test fun failedReadAndVendorExceptionsFailClosed() = runBlocking {
        val session = Session { throw SecurityException() }
        val results = grantSelected(setOf(SMS, POST), 34, { if (it == SMS) error("read") else false }, session)
        assertEquals(mapOf(SMS to GrantResult.FAILED, POST to GrantResult.FAILED), results)
        assertEquals(listOf(POST), session.sent)
        assertEquals(1, session.closes)
        val failedConnect = Session(open = { error("manager") })
        assertEquals(results, grantSelected(setOf(SMS, POST), 34, { false }, failedConnect))
        assertEquals(1, failedConnect.connections)
        assertTrue(failedConnect.sent.isEmpty())
        assertEquals(1, failedConnect.closes)
    }

    @Test fun disconnectAndTimeoutStopAllFollowingOperations() = runBlocking {
        val connecting = Session(open = { awaitCancellation() })
        val stalled = Session { awaitCancellation() }
        val dead = Session { GrantResult.DISCONNECTED }
        for (session in listOf(connecting, stalled, dead)) {
            val expected = if (session == dead) GrantResult.DISCONNECTED else GrantResult.TIMEOUT
            val results = grantSelected(setOf(SMS, POST), 34, { false }, session, 60, 60)
            assertEquals(mapOf(SMS to expected, POST to expected), results)
            assertEquals(if (session == connecting) emptyList() else listOf(SMS), session.sent)
            assertEquals(1, session.closes)
        }
    }

    @Test fun cancelWhileWaitingForPermissionOrForegroundAlwaysCloses() = runBlocking {
        for (open in listOf(false, true)) {
            val session = Session(open = { if (open) null else awaitCancellation() })
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                grantSelected(setOf(SMS, POST), 34, { false }, session, beforeGrant = { awaitCancellation() })
            }
            job.cancelAndJoin()
            assertTrue(session.sent.isEmpty())
            assertEquals(1, session.closes)
        }
    }
}
