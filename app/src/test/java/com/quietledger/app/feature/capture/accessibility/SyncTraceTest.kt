package com.quietledger.app.feature.capture.accessibility

import com.quietledger.app.feature.capture.review.SyncJournal

import com.quietledger.app.feature.capture.review.SyncTrace

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SyncTraceTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun abortedAttemptNeverClaimsCommitAndHidesMessage() {
        val dir = tmp.newFolder()
        val journal = SyncJournal(dir)
        val audit = SyncTrace("wechat", journal)
        val failure = IllegalStateException("sensitive")
        val error = runCatching { runBlocking { audit.attempt(1) { throw failure } } }.exceptionOrNull()
        assertSame(failure, error)
        val retry = SyncTrace("wechat", journal)
        runBlocking { retry.attempt(1) { retry.event("decision", "tx" to 42L) } }
        assertTrue(journal.closeAndWait())
        val lines = dir.listFiles()!!.single().readLines()
        assertFalse(lines.any { it.contains("sensitive") })
        val events = lines.map { JSONObject(it) }
        assertEquals(listOf("attempt", "aborted"), events.filter { it.getString("id") == audit.id }.map { it.getString("action") })
        assertEquals(listOf("attempt", "decision", "committed"), events.filter { it.getString("id") == retry.id }.map { it.getString("action") })
    }

    @Test fun releaseLogCanBeReadOnlyByExplicitServiceCommand() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        context.applicationInfo.flags = context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE.inv()
        SyncTrace.attach(context)
        val trace = SyncTrace("manual")
        assertTrue(trace.enabled)
        trace.event("delete", "tx" to 42, "cents" to 12345L, "occurredAt" to 123456789L,
            "balanceDelta" to -12345L, "merchant" to "虚构商店", "account" to 11L,
            "fingerprint" to "opaque", "exception" to "private", "unexpected" to "secret",
            "rows" to "raw content", "count" to 3, "partial" to false)
        val output = java.io.StringWriter()
        val writer = java.io.PrintWriter(output)
        assertFalse(SyncTrace.dump(emptyArray(), writer))
        assertFalse(SyncTrace.dump(arrayOf("-a"), writer))
        assertTrue(output.toString().isEmpty())
        for (i in 1..100) {
            output.buffer.setLength(0)
            assertTrue(SyncTrace.dump(arrayOf("pebble-sync-log", "1"), writer))
            if (output.toString().contains(trace.id)) break
            Thread.sleep(10)
        }
        val last = JSONObject(output.toString())
        assertEquals(trace.id, last.getString("id"))
        assertEquals(3, last.getInt("count"))
        assertFalse(last.getBoolean("partial"))
        assertEquals(setOf("id", "v", "source", "action", "elapsedMs", "lost", "count", "partial"),
            last.keys().asSequence().toSet())
    }

    @Test fun rotationKeepsNewestAndLeavesOtherFilesAlone() {
        val dir = tmp.newFolder()
        dir.resolve("other.txt").writeText("unchanged")
        val journal = SyncJournal(dir, 200)
        val trace = SyncTrace("test", journal)
        repeat(50) { trace.event("row", "seq" to it) }
        assertTrue(journal.closeAndWait())
        val files = dir.listFiles()!!.filter { it.extension == "jsonl" }
        assertEquals(8, files.size)
        assertEquals((42..49).toList(), files.flatMap { it.readLines() }.map { JSONObject(it).getInt("seq") }.sorted())
        assertEquals("unchanged", dir.resolve("other.txt").readText())
    }
}
