package com.quietledger.app.feature.capture.accessibility

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** 仅记录流程节点、汇总计数、耗时及状态。任意新增业务字段默认丢弃。 */
internal class SyncTrace(private val source: String, private val sink: SyncJournal? = journal) {
    val enabled get() = sink != null
    val id = if (enabled) UUID.randomUUID().toString() else ""
    private val start = System.nanoTime()

    fun event(action: String, vararg fields: Pair<String, Any?>) {
        sink?.enqueue(id, source, action, (System.nanoTime() - start) / 1_000_000, fields)
    }

    suspend fun <T> attempt(count: Int, block: suspend () -> T): T {
        event("attempt", "count" to count)
        return try {
            block().also { event("committed") }
        } catch (error: Throwable) {
            event("aborted", "exception" to error.javaClass.name)
            throw error
        }
    }

    companion object {
        @Volatile private var journal: SyncJournal? = null

        // 仅由系统转发的指定服务诊断命令使用，常规 dumpsys 和错误报告不带账单。
        fun dump(args: Array<out String>?, writer: java.io.PrintWriter): Boolean {
            if (args?.firstOrNull() != "pebble-sync-log" || args.size > 2) return false
            val limit = (args.getOrNull(1)?.toIntOrNull() ?: 200).coerceIn(1, 2000)
            try {
                journal?.tail(limit)?.forEach(writer::println)
            } catch (error: java.io.IOException) {
                writer.println("sync-trace read failed: " + error.javaClass.simpleName)
            }
            return true
        }

        fun attach(context: Context) {
            try {
                journal = SyncJournal(File(context.noBackupFilesDir, "sync-summary"))
                SyncTrace("app").event("start")
            } catch (error: Exception) {
                Log.w("SyncTrace", "init: " + error.javaClass.simpleName)
            }
        }
    }
}

/** 单消费者按入队顺序落盘。磁盘故障或积压不阻塞 Room，下一条成功记录包含遗漏数。 */
internal class SyncJournal(private val dir: File, private val bytes: Long = 8L * 1024 * 1024) {
    private val lost = AtomicLong()
    private val worker = ThreadPoolExecutor(0, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(8192),
        java.util.concurrent.ThreadFactory { r -> Thread(r, "sync-trace").apply { isDaemon = true } })
    private var active: File? = null

    fun enqueue(id: String, source: String, action: String, elapsed: Long, fields: Array<out Pair<String, Any?>>) {
        try {
            worker.execute {
                val missed = lost.getAndSet(0)
                try {
                    val json = JSONObject().put("v", 2).put("elapsedMs", elapsed)
                        .put("id", id).put("source", source).put("action", action).put("lost", missed)
                    for ((key, value) in fields) {
                        if ((key in COUNTS && (value is Int || value is Long)) ||
                            (key in FLAGS && value is Boolean)
                        ) json.put(key, value)
                    }
                    val line = (json.toString() + "\n").toByteArray(Charsets.UTF_8)
                    if (!dir.isDirectory && !dir.mkdirs()) throw java.io.IOException("directory unavailable")
                    val file = active ?: dir.listFiles()?.filter { it.name.matches(FILE) }?.maxByOrNull { it.lastModified() }
                        ?: File(dir, "0.jsonl")
                    if (file.length() + line.size > bytes) {
                        val next = File(dir, "${(file.nameWithoutExtension.toInt() + 1) % 8}.jsonl")
                        next.writeBytes(line)
                        active = next
                    } else {
                        file.appendBytes(line)
                        active = file
                    }
                } catch (error: Exception) {
                    lost.addAndGet(missed + 1)
                    Log.w("SyncTrace", "write: " + error.javaClass.simpleName)
                }
            }
        } catch (error: RuntimeException) {
            if (lost.incrementAndGet() == 1L) Log.w("SyncTrace", "queue: " + error.javaClass.simpleName)
        }
    }

    // 文件名固定，参数只决定条数。只读完整的 JSON 行，避免读取写入中的半行。
    fun tail(limit: Int): List<String> {
        val recent = ArrayDeque<String>()
        val files = dir.listFiles()?.filter { it.name.matches(FILE) }?.sortedByDescending { it.lastModified() }.orEmpty()
        for (file in files) {
            val needed = limit - recent.size
            if (needed <= 0) break
            val part = ArrayDeque<String>()
            file.useLines { lines ->
                lines.filter { it.startsWith("{") && it.endsWith("}") }.forEach {
                    if (part.size == needed) part.removeFirst()
                    part.addLast(it)
                }
            }
            while (part.isNotEmpty()) recent.addFirst(part.removeLast())
        }
        return recent
    }

    internal fun closeAndWait(): Boolean {
        worker.shutdown()
        return worker.awaitTermination(10, TimeUnit.SECONDS)
    }

    private companion object {
        val FILE = Regex("[0-7][.]jsonl")
        val COUNTS = setOf("seq", "count", "rows", "fresh", "inserted", "merged", "updated",
            "linked", "held", "read", "failed", "deferred", "swipes", "details", "waitMs")
        val FLAGS = setOf("incremental", "partial", "deep", "boundary", "created", "verified")
    }
}
