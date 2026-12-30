package ai.tatawur.rafiq.ui.components

import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

/**
 * What one streamed delta costs to parse, as a reply grows from 2,000 to 128,000 characters: the whole text parsed
 * again, as a finished message is, against [GrowingMarkdown] parsing only its tail. It reports the times and the
 * characters parsed and asserts none. It runs only when asked:
 *
 * `RAFIQ_BENCH=1 timeout 900 ./gradlew :android:testDebugUnitTest --tests '*StreamingMarkdownBench*' --rerun`
 *
 * The numbers are in the test's standard output, in `android/build/test-results/testDebugUnitTest/`.
 */
@EnabledIfEnvironmentVariable(named = "RAFIQ_BENCH", matches = "1")
class StreamingMarkdownBench {
    @Test
    fun one_delta_parsed_whole_and_block_by_block() {
        val parser = MarkdownParser(GFMFlavourDescriptor())
        println("chars    whole µs  growing µs  whole chars  tail chars")
        for (size in SIZES) {
            val reply = reply(size)
            val prefix = reply.substring(0, size - DELTAS * DELTA)
            val deltas = (0 until DELTAS).map { prefix.length + (it + 1) * DELTA }.map { reply.substring(0, it) }

            repeat(WARM_UP) { parser.buildMarkdownTreeFromString(deltas[it % DELTAS]) }
            val wholeNs = deltas.map { text -> timed { parser.buildMarkdownTreeFromString(text) } }

            repeat(WARM_UP_RUNS) { GrowingMarkdown().also { warm -> (listOf(prefix) + deltas).forEach(warm::feed) } }
            val growing = GrowingMarkdown().also { it.feed(prefix) }
            var tail = 0
            val growingNs =
                deltas.map { text ->
                    timed { growing.feed(text) }.also { tail = maxOf(tail, growing.tailLength()) }
                }
            println(
                "%7d  %8.0f  %10.1f  %11d  %10d".format(
                    size,
                    median(wholeNs) / NS_PER_US,
                    median(growingNs) / NS_PER_US,
                    size,
                    tail,
                ),
            )
        }
    }

    private inline fun timed(block: () -> Unit): Long {
        val start = System.nanoTime()
        block()
        return System.nanoTime() - start
    }

    private fun GrowingMarkdown.tailLength(): Int =
        snapshot.value.unstableAstTail.sumOf { it.endOffset - it.startOffset }

    private fun median(ns: List<Long>): Double = ns.sorted()[ns.size / 2].toDouble()

    /** A reply of [size] characters of what agents write: headings, paragraphs, lists, a code fence and a table. */
    private fun reply(size: Int): String =
        buildString {
            var n = 0
            while (length < size) {
                append("### Step ${n++}\n\nThe forecast client in the weather-app reads the key in **two** places, ")
                append("see [the guide](https://example.com/guide) and `forecast/Client.kt`.\n\n")
                append("- `Client.kt` holds the value\n- `Cache.kt` duplicates it\n\n")
                append("```kotlin\nval forecast = client.fetch(city = \"Lisbon\")\nprintln(forecast)\n```\n\n")
                append("| City | High |\n|---|--:|\n| Lisbon | 21 |\n| Porto | 18 |\n\n")
            }
        }.substring(0, size)

    private companion object {
        val SIZES = listOf(2_000, 8_000, 32_000, 128_000)
        const val DELTAS = 200
        const val DELTA = 8
        const val WARM_UP = 200
        const val WARM_UP_RUNS = 5
        const val NS_PER_US = 1_000.0
    }
}
