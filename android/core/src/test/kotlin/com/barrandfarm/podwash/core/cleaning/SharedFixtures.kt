package com.barrandfarm.podwash.core.cleaning

import com.barrandfarm.podwash.core.TimedWord
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * Reads the shared contracts (`contracts/`) and the iOS unit-test fixtures
 * (`PodWash/PodWashTests/Fixtures/`) from the repository, so Kotlin and Swift check the
 * same files.
 */
object SharedFixtures {
    val contracts: File = File(requireNotNull(System.getProperty("podwash.contracts")) { "podwash.contracts not set" })
    val repoRoot: File = contracts.absoluteFile.parentFile
    val iosFixtures: File = File(repoRoot, "PodWash/PodWashTests/Fixtures")

    fun contract(path: String): JSONObject = JSONObject(File(contracts, path).readText())

    fun iosFixture(path: String): String = File(iosFixtures, path).readText()

    fun repoFile(path: String): String = File(repoRoot, path).readText()

    fun rule(document: JSONObject, id: String): JSONObject {
        val rules = document.getJSONArray("rules")
        return (0 until rules.length()).map(rules::getJSONObject).single { it.getString("id") == id }
    }

    fun objects(array: JSONArray): List<JSONObject> = (0 until array.length()).map(array::getJSONObject)

    fun strings(array: JSONArray): List<String> = (0 until array.length()).map(array::getString)

    fun ints(array: JSONArray): List<Int> = (0 until array.length()).map(array::getInt)

    /** `null` times stand for missing or non-finite values. */
    fun words(array: JSONArray): List<TimedWord> = objects(array).map {
        TimedWord(it.getString("word"), it.optDouble("start", Double.NaN), it.optDouble("end", Double.NaN))
    }

    /** A word array, or a `{ "generate": "evenly-spaced", ... }` description of one. */
    fun transcript(value: Any): List<TimedWord> = when (value) {
        is JSONArray -> words(value)
        is JSONObject -> {
            require(value.getString("generate") == "evenly-spaced")
            val step = value.getDouble("secondsPerWord")
            val prefix = value.getString("wordPrefix")
            (0 until value.getInt("count")).map { TimedWord("$prefix$it", it * step, it * step + step) }
        }
        else -> error("Unsupported transcript $value")
    }

    fun interval(json: JSONObject): CensorInterval = CensorInterval(
        start = json.getDouble("start"),
        end = json.getDouble("end"),
        action = CensorAction.fromRaw(json.optString("action", "mute"))!!,
        source = IntervalSource.fromRaw(json.optString("source", "profanity"))!!,
    )

    fun intervals(array: JSONArray): List<CensorInterval> = objects(array).map(::interval)
}
