package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.network.stt.EngineException
import io.github.stopthinkingman.kirok.report.Report
import io.github.stopthinkingman.kirok.report.ReportBuilder
import io.github.stopthinkingman.kirok.report.ReportScrub
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.io.File

/** The examples the relay is tested with too: both must take, refuse and tell apart the same reports. */
class ReportVectorsTest {
    private val doc = Json.parseToJsonElement(File("../../testdata/report-vectors.json").readText()).jsonObject
    private val order = listOf("schema", "reportId", "kind", "app", "device", "domain", "code", "httpStatus", "engineModel", "stage", "exit", "exceptions", "frames", "count", "day")

    private fun joined(e: JsonElement): JsonElement = when {
        e is JsonObject && e.keys == setOf("join") -> JsonPrimitive(e.getValue("join").jsonArray.joinToString("") { it.jsonPrimitive.content })
        e is JsonObject -> JsonObject(e.mapValues { joined(it.value) })
        e is JsonArray -> JsonArray(e.map(::joined))
        else -> e
    }

    private fun put(o: JsonObject, path: List<String>, v: JsonElement): JsonObject {
        val next = if (path.size == 1) v else put(o.getValue(path[0]).jsonObject, path.drop(1), v)
        return JsonObject(if (next is JsonNull) o - path[0] else o + (path[0] to next))
    }

    private fun text(case: JsonObject): String {
        var r = doc.getValue("base").jsonObject
        for ((k, v) in case.getValue("set").jsonObject) r = put(r, k.split('.'), joined(v))
        return JsonObject((order.filter { it in r } + (r.keys - order.toSet())).associateWith { r.getValue(it) }).toString()
    }

    private fun cases(kind: String) = doc.getValue(kind).jsonArray.map { it.jsonObject }.associateBy { it.getValue("name").jsonPrimitive.content }

    @Test fun accepted() {
        val all = cases("accept")
        assertTrue(all.size >= 10)
        for ((name, c) in all) {
            val r = ReportScrub.check(text(c))
            assertNotNull(name, r)
            assertEquals(name, c.getValue("fingerprint").jsonPrimitive.content, ReportBuilder.fingerprint(r!!))
            assertEquals(name, text(c), Report.encode(r))
        }
    }

    /** An exception in its wrapping, as the app meets it, makes the report the relay is tested with. */
    @Test fun aWrappedExceptionMakesTheSharedCase() {
        val case = cases("accept").getValue("error: a cause in its wrapping")
        val want = Report.decode(text(case))
        val cause = EOFException("x").apply { stackTrace = want.frames.map { StackTraceElement(it.c.value, it.m.value, null, it.l) }.toTypedArray() }
        val made = ReportSamples.builder().error(want.domain, want.code, want.httpStatus, EngineException("m", cause = IllegalStateException("m", cause)), want.engineModel)
        assertEquals(want.exceptions, made.exceptions); assertEquals(want.frames, made.frames)
        assertEquals(case.getValue("fingerprint").jsonPrimitive.content, ReportBuilder.fingerprint(made))
    }

    @Test fun refused() {
        val all = cases("reject")
        assertTrue(all.size >= 50)
        for ((name, c) in all) assertNull(name, ReportScrub.check(text(c)))
    }
}
