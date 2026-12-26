package com.harness.subtitlelite

import java.time.Instant
import java.util.ArrayDeque

/** Metadata only; callers must never supply media, credentials, URIs, or exception messages. */
internal class DebugJournal(private val capacity: Int, private val clock: () -> Instant = Instant::now) {
    private val lines = ArrayDeque<String>()
    private var dropped = 0L

    init { require(capacity > 0) }

    @Synchronized
    fun record(level: String, event: String, detail: String = "") {
        val record = "$level $event $detail".trimEnd().take(240).map { ch ->
            if (ch.isISOControl()) ' ' else ch
        }.joinToString("")
        if (lines.size == capacity) {
            lines.removeFirst()
            dropped++
        }
        lines.addLast("${clock()} $record")
    }

    @Synchronized
    fun snapshot(): String = buildString {
        appendLine("SubtitleLite | Debug | UTF-8 | timestamps UTC")
        appendLine("Exported: ${clock()}")
        appendLine("Retained: ${lines.size}, discarded by buffer limit: $dropped")
        appendLine("Only operational metadata. No audio, transcript, keys or URLs.")
        lines.forEach { appendLine(it) }
    }
}

internal object DebugLog {
    private val journal = DebugJournal(1000)

    fun event(name: String, detail: String = "") {
        RunLog.record("INFO", name, detail)
        if (BuildConfig.DEBUG) journal.record("INFO", name, detail)
    }

    fun warn(name: String, detail: String = "") {
        RunLog.record("WARN", name, detail)
        if (BuildConfig.DEBUG) journal.record("WARN", name, detail)
    }

    fun snapshot(): String = journal.snapshot()
}
