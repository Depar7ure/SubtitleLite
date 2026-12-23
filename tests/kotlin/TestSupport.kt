package com.harness.subtitlelite

import java.io.File

internal var passed = 0
internal val failures = mutableListOf<String>()
internal val reportLines = mutableListOf<String>()

private fun record(line: String) {
    reportLines += line
    val target = System.getProperty("subtitlelite.report") ?: return
    File(target).writeText(reportLines.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
}

internal fun test(name: String, body: () -> Unit) {
    try {
        body()
        passed++
        println("PASS $name")
        record("PASS $name")
    } catch (failure: Throwable) {
        val detail = "$name: ${failure.message ?: failure.javaClass.simpleName}"
        failures += detail
        println("FAIL $detail")
        record("FAIL $detail")
    }
}

internal fun check(value: Boolean, message: String) {
    if (!value) throw AssertionError(message)
}

internal fun <T> expect(expected: T, actual: T, label: String) {
    if (expected != actual) throw AssertionError("$label: expected <$expected> actual <$actual>")
}

internal fun near(expected: Double, actual: Double, tolerance: Double, label: String) {
    if (kotlin.math.abs(expected - actual) > tolerance) {
        throw AssertionError("$label: expected $expected ± $tolerance actual $actual")
    }
}

internal fun near(expected: Float, actual: Float, tolerance: Float, label: String) =
    near(expected.toDouble(), actual.toDouble(), tolerance.toDouble(), label)

internal data class WireVector(val name: String, val kind: String, val payload: String, val wire: String)

internal fun unescape(value: String): String {
    val output = StringBuilder()
    var i = 0
    while (i < value.length) {
        val ch = value[i]
        if (ch != '\\' || i + 1 >= value.length) {
            output.append(ch)
            i++
            continue
        }
        when (val next = value[i + 1]) {
            't' -> output.append('\t')
            'n' -> output.append('\n')
            '\\' -> output.append('\\')
            else -> {
                output.append('\\')
                output.append(next)
            }
        }
        i += 2
    }
    return output.toString()
}

internal fun wireVectors(): List<WireVector> {
    val root = System.getProperty("subtitlelite.repo") ?: "."
    val file = File(root, "tests/fixtures/native_events.tsv")
    return file.readLines(Charsets.UTF_8)
        .filter { it.isNotBlank() && !it.startsWith("#") }
        .map { line ->
            val fields = line.split('\t', limit = 4)
            check(fields.size == 4, "fixture columns: $line")
            WireVector(fields[0], fields[1], unescape(fields[2]), fields[3])
        }
}

internal fun fixtureWire(name: String): String = wireVectors().first { it.name == name }.wire

internal fun CaptionTimeline.wire(wire: String, now: Long): CaptionEffect {
    val event = CaptionProtocol.decode(wire) ?: error("undecodable vector: $wire")
    return apply(event, now)
}

internal fun finishTests(title: String) {
    println("$title: $passed passed, ${failures.size} failed")
    record("$title: $passed passed, ${failures.size} failed")
    if (failures.isNotEmpty()) {
        failures.forEach { println("FAILURE $it") }
        kotlin.system.exitProcess(1)
    }
}
