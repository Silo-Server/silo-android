package org.siloserver.silo.common.diagnostics

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowLog
import org.siloserver.silo.model.diagnostics.DiagnosticsLogCategory
import org.siloserver.silo.model.diagnostics.DiagnosticsLogLevel
import org.siloserver.silo.model.diagnostics.decodeDiagnosticsLogLine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class SiloLogTest {
    private val redactor = DiagnosticsRedactor(knownServerHosts = setOf("secret.example"))

    @After
    fun tearDown() {
        SiloLog.installSink(null)
        SiloLog.resetRendererForTests()
        ShadowLog.clear()
    }

    @Test
    fun rendererProducesCanonicalSanitizedJsonLine() {
        val renderer = DiagnosticsLogRenderer(
            redactor = redactor,
            strictAttributeRegistry = true,
            runId = "run-test-1",
            nowEpochMillis = { 1_774_113_749_412L },
        )

        val rendered = renderer.render(
            level = DiagnosticsLogLevel.INFO,
            category = DiagnosticsLogCategory.NETWORK,
            tag = "HTTPClient",
            message = "request completed for https://secret.example/a?token=raw",
            attributes = mapOf(
                "method" to SiloLogAttribute.Text("GET"),
                "path" to SiloLogAttribute.Url("https://secret.example/api/v1/items?q=secret"),
                "status" to SiloLogAttribute.Integer(200),
                "duration_ms" to SiloLogAttribute.Integer(84),
            ),
        )

        val decoded = decodeDiagnosticsLogLine(assertNotNull(rendered))
        assertEquals("2026-03-21T17:22:29.412Z", decoded.timestamp)
        assertEquals("run-test-1", decoded.run)
        assertEquals(DiagnosticsLogLevel.INFO, decoded.level)
        assertEquals(DiagnosticsLogCategory.NETWORK, decoded.category)
        assertFalse(rendered.contains("secret.example"), rendered)
        assertFalse(rendered.contains("token=raw"), rendered)
        assertFalse(rendered.contains("q=secret"), rendered)
        assertEquals(200L, decoded.attributes?.get("status")?.jsonPrimitive?.content?.toLong())
    }

    @Test
    fun productionRendererDropsInvalidAttributes() {
        val renderer = DiagnosticsLogRenderer(redactor, strictAttributeRegistry = false)

        val rendered = assertNotNull(
            renderer.render(
                DiagnosticsLogLevel.INFO,
                DiagnosticsLogCategory.NETWORK,
                "HTTPClient",
                "completed",
                mapOf(
                    "body" to SiloLogAttribute.Text("secret"),
                    "status" to SiloLogAttribute.Text("wrong type"),
                    "method" to SiloLogAttribute.Text("GET"),
                ),
            ),
        )
        val attrs = Json.parseToJsonElement(rendered).jsonObject["attrs"]?.jsonObject
        assertEquals(setOf("method"), attrs?.keys)
        assertFalse(rendered.contains("secret"), rendered)
        assertFalse(rendered.contains("wrong type"), rendered)
    }

    @Test
    fun throwableMessagesAreSanitizedBeforeTheyReachTheSink() {
        val lines = mutableListOf<String>()
        SiloLog.setRendererForTests(DiagnosticsLogRenderer(redactor = redactor, strictAttributeRegistry = true))
        SiloLog.installSink { lines += it }

        SiloLog.e(
            DiagnosticsLogCategory.CRASH,
            "Test",
            "failed",
            attributes = mapOf("source" to SiloLogAttribute.Text("ueh")),
            throwable = IllegalStateException("Authorization: Bearer secret-token user@example.com"),
        )

        val line = lines.single()
        assertFalse(line.contains("secret-token"), line)
        assertFalse(line.contains("user@example.com"), line)
        assertTrue(line.contains("IllegalStateException"), line)
    }
}
