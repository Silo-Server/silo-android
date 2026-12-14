package org.siloserver.silo.common.sync

import java.util.zip.GZIPInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.int

/** Exact gzip copy of silo-sync/vectors/v1/list-merge.json, SHA-256 of the uncompressed file
 * 4ae9dbb124f91c546331c6b8f3f72821fbb12f5efb4aa55ac06df70a2cfceb52. */
class SyncMergeVectorsTest {
    private fun read(text: String) = readListBytes(text.encodeToByteArray()).validateList()
    private fun JsonObject.input(field: String) = read(str(field))
    private fun JsonObject.checkResult(field: String, actual: JsonObject) {
        val expected = str(field).encodeToByteArray().json()
        if (expected == actual) return
        fun difference(path: String, a: JsonElement?, b: JsonElement?): String {
            if (a is JsonObject && b is JsonObject) {
                val key = (a.keys + b.keys).first { a[it] != b[it] }
                return difference("$path.$key", a[key], b[key])
            }
            if (a is JsonArray && b is JsonArray) {
                val index = (0 until maxOf(a.size, b.size)).first { a.getOrNull(it) != b.getOrNull(it) }
                return difference("$path[$index]", a.getOrNull(index), b.getOrNull(index))
            }
            return "$path expected ${a.toString().take(100)} got ${b.toString().take(100)}"
        }
        error(difference(field, expected, actual))
    }

    @Test
    fun sharedListMergeCases() {
        val stream = checkNotNull(javaClass.getResourceAsStream("/silo-sync/list-merge.json.gz"))
        val vectors = GZIPInputStream(stream).use { it.readBytes().json().objects("cases") }
        assertEquals(604, vectors.size)
        val failures = mutableListOf<String>()
        for ((i, v) in vectors.withIndex()) {
            try {
                when (v.str("type")) {
                    "list-merge" -> {
                        fun merge() = mergeOffline(v.input("mine"), v.input("theirs"))
                        if (v["valid"] == JsonPrimitive(true)) v.checkResult("merged", merge())
                        else {
                            val error = assertFails { merge() }
                            when (v.str("error")) {
                                "tls_pin_mismatch" -> assertTrue(error is SyncPinMismatch)
                                "read_only" -> assertTrue(error is UnsupportedListFormat)
                                "wrap_secret_differs" -> assertTrue(error is DifferentListSecret)
                                "invalid" -> assertTrue(error is IllegalArgumentException || error is java.nio.charset.CharacterCodingException)
                                else -> error("Unknown refusal")
                            }
                        }
                    }
                    "list-merge-three", "list-merge-converge" -> {
                        val a = v.input("a")
                        val b = v.input("b")
                        val c = v.input("c")
                        val first = mergeOffline(mergeOffline(a, b), c)
                        val second = mergeOffline(a, mergeOffline(b, c))
                        val third = mergeOffline(mergeOffline(a, c), b)
                        v.checkResult("ab_c", first)
                        v.checkResult("a_bc", second)
                        v.checkResult("ac_b", third)
                        if ("converged" in v) v.checkResult("converged", mergeOffline(mergeOffline(first, second), third))
                    }
                    "list-merge-groupings" -> {
                        val inputs = v.stringList("lists").map(::read)
                        fun group(shape: JsonElement): JsonObject = if (shape is JsonPrimitive) inputs[shape.int]
                            else mergeOffline(group(shape.jsonArray[0]), group(shape.jsonArray[1]))
                        var result: JsonObject? = null
                        for (item in v.objects("groupings")) {
                            val actual = group(item.getValue("shape"))
                            item.checkResult("merged", actual)
                            result = mergeOffline(result ?: actual, actual)
                        }
                        v.checkResult("converged", checkNotNull(result))
                    }
                    "list-merge-space" -> space(v)
                    else -> error("Unknown vector")
                }
            } catch (error: Throwable) {
                if (error !is Exception && error !is AssertionError) throw error
                failures += "$i ${v.str("name")}: ${error.message} ${error.stackTrace.firstOrNull { "silo.common.sync" in it.className }}"
            }
        }
        assertTrue(failures.isEmpty(), "${failures.size} failures\n" + failures.joinToString("\n"))
    }

    private fun space(vector: JsonObject) {
        val space = vector.value("space")
        val base = space.input("base")
        val server = base.objects("servers").single()
        val uid = space.str("account_id")
        val times = space.getValue("values").jsonArray
        val joins = space.stringList("added_at")
        val options = listOf(noItems) + joins.flatMap { join ->
            times.map { time ->
                val account = emptyBody.set("account_id", uid).set("added_at", join)
                JsonArray(listOf(if (time === JsonNull) account else account.with("account_created_at" to time)))
            }
        }
        // Memoize repeated pairs including version numbers across all 4,960 triples.
        val cache = mutableMapOf<Pair<JsonObject, JsonObject>, JsonObject>()
        fun merge(a: JsonObject, b: JsonObject) = cache.getOrPut(a to b) { mergeOffline(a,b) }
        val inputs = space.getValue("removals").jsonArray.flatMap { removal ->
            options.map { accounts ->
                val row = server.with("accounts" to accounts)
                var list = base.with("servers" to JsonArray(listOf(row)))
                if (removal !== JsonNull) {
                    val record = emptyBody.set("id", space.str("server_id") + "/" + uid).with("at" to removal)
                    list = list.with("removed" to list.value("removed").with("accounts" to JsonArray(listOf(record))))
                }
                merge(list, list)
            }
        }
        val expected = vector.stringList("outcomes")
        assertEquals(4960, expected.size)
        var n = 0
        for (i in inputs.indices) for (j in i until inputs.size) for (k in j until inputs.size) {
            val a = inputs[i]
            val b = inputs[j]
            val c = inputs[k]
            val outputs = listOf(merge(merge(a,b),c), merge(merge(a,c),b), merge(merge(b,c),a), merge(c,merge(b,a)))
            for (result in outputs) {
                val held = result.objects("servers").single().account(uid)
                val outcome = if (held == null) "absent" else
                    "${joins.indexOf(held.str("added_at"))}/${times.indexOf(held["account_created_at"] ?: JsonNull)}"
                assertEquals(expected[n], outcome, "triple $i/$j/$k")
            }
            n++
        }
        assertEquals(expected.size, n)
    }
}
