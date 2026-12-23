package com.harness.subtitlelite

import java.time.Instant

fun main() {
    val journal = DebugJournal(2) { Instant.EPOCH }
    check("Retained: 0" in journal.snapshot())
    journal.record("INFO", "first")
    journal.record("WARN", "second", "前\n后\t半")
    journal.record("INFO", "third", "x".repeat(500))
    val snapshot = journal.snapshot()
    check("Retained: 2, discarded by buffer limit: 1" in snapshot)
    check("first" !in snapshot)
    val entries = snapshot.lineSequence().filter { it.startsWith("1970-") }.toList()
    check(entries.size == 2 && "second 前 后 半" in entries[0] && "third" in entries[1])
    check(entries[1].substringAfter("Z ").length == 240)

    val concurrent = DebugJournal(1000) { Instant.EPOCH }
    val threads = (1..4).map { n -> Thread { repeat(300) { concurrent.record("INFO", "thread.$n", "$it") } } }
    threads.forEach { it.start() }
    threads.forEach { it.join() }
    check("Retained: 1000, discarded by buffer limit: 200" in concurrent.snapshot())
    println("DebugJournal: ordering, capacity, UTF-8 content, control filtering, length and concurrency passed")
}
