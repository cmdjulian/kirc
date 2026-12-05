package de.cmdjulian.kirc

import io.kotest.common.ExperimentalKotest
import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.RandomSource
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.arbitrary.int
import kotlinx.coroutines.runBlocking

/**
 * Runs the kotest property checks of [block] in a regular (not `suspend`) JUnit test: JUnit calls `suspend` test
 * methods through kotlin-reflect, which neither the native test image nor `agentTest` has.
 */
fun propertyTest(block: suspend () -> Unit): Unit = runBlocking { block() }

/**
 * The configuration of the parser property tests: [iterations] samples from a fixed seed, so a failure is reproducible
 * in CI and locally. `-Dkirc.property.seed=<n>` (JVM) runs them with another seed to explore further.
 */
@OptIn(ExperimentalKotest::class)
fun propertyConfig(iterations: Int = 1000): PropTestConfig =
    PropTestConfig(seed = System.getProperty("kirc.property.seed")?.toLongOrNull() ?: 0x6b697263, iterations = iterations)

/** Strings of [length] characters drawn from [alphabet]. */
fun stringOf(alphabet: String, length: IntRange): Arb<String> = arbitrary { random ->
    val size = Arb.int(length).bind()
    buildString(size) { repeat(size) { append(alphabet[random.random.nextInt(alphabet.length)]) } }
}

/** Picks one element of [values] with the random source of an [arbitrary] builder. */
fun <T> RandomSource.pick(values: List<T>): T = values[random.nextInt(values.size)]

/** Returns `true` with probability [probability]. */
fun RandomSource.chance(probability: Double): Boolean = random.nextDouble() < probability

/** Picks one character of [chars]. */
fun RandomSource.pick(chars: String): Char = chars[random.nextInt(chars.length)]

/**
 * [text] with one to three random edits (insert, delete or replace a character of [alphabet]): inputs close to valid
 * ones, where parsers have their corner cases.
 */
fun RandomSource.mutate(text: String, alphabet: String): String {
    var result = text
    repeat(random.nextInt(1, 4)) {
        val index = random.nextInt(result.length + 1)
        result = when {
            index == result.length || random.nextInt(3) == 0 -> result.substring(0, index) + pick(alphabet) + result.substring(index)
            random.nextBoolean() -> result.removeRange(index, index + 1)
            else -> result.replaceRange(index, index + 1, pick(alphabet).toString())
        }
    }
    return result
}
