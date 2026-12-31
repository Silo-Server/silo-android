package org.siloserver.silo.common.diagnostics

import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.siloserver.silo.model.diagnostics.DiagnosticsArchive
import org.siloserver.silo.model.diagnostics.DiagnosticsConsent
import org.siloserver.silo.model.diagnostics.DiagnosticsConsentMode
import org.siloserver.silo.model.diagnostics.DiagnosticsCrashInfo
import org.siloserver.silo.model.diagnostics.DiagnosticsCrashProvenance
import org.siloserver.silo.model.diagnostics.DiagnosticsCrashSource
import org.siloserver.silo.model.diagnostics.DiagnosticsDestination
import org.siloserver.silo.model.diagnostics.DiagnosticsDeviceSummary
import org.siloserver.silo.model.diagnostics.DiagnosticsLogCategory
import org.siloserver.silo.model.diagnostics.DiagnosticsLogSummary
import org.siloserver.silo.model.diagnostics.DiagnosticsManifest
import org.siloserver.silo.model.diagnostics.DiagnosticsPlatform
import org.siloserver.silo.model.diagnostics.DiagnosticsReport
import org.siloserver.silo.model.diagnostics.DiagnosticsReportType
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticsBundleBuilderTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val builder = FileDiagnosticsBundleBuilder()

    @Test
    fun bundleUsesCanonicalOrderAndExternalHash() {
        val report = report(
            artifacts = linkedMapOf(
                "breadcrumbs.jsonl" to "{\"event\":\"focus\"}\n".encodeToByteArray(),
                "crash/stack.txt" to "safe stack".encodeToByteArray(),
                "logs.jsonl" to "{\"msg\":\"safe\"}\n".encodeToByteArray(),
                "device.json" to "{\"captured_at\":\"2026-07-22T00:00:00Z\"}".encodeToByteArray(),
                "rogue.txt" to "must not ship".encodeToByteArray(),
            ),
        )

        val bundle = builder.build(report, redactionTokens = emptyList())
        val tarBytes = gunzip(bundle.bytes)
        val entries = untar(tarBytes)

        assertEquals(
            listOf("manifest.json", "device.json", "logs.jsonl", "crash/stack.txt", "breadcrumbs.jsonl"),
            entries.map(TarEntry::name),
        )
        assertEquals(entries.map(TarEntry::name), bundle.manifest.archive.entries)
        assertEquals(bundle.bytes.size.toLong(), bundle.manifest.archive.bytes)
        assertEquals(tarBytes.size.toLong(), bundle.manifest.archive.uncompressedBytes)
        assertEquals(sha256Hex(bundle.bytes), bundle.manifest.archive.sha256)
        assertEquals(0xff.toByte(), bundle.bytes[9], "self-hosted gzip origin stays runtime-native")
        assertFalse(Json.parseToJsonElement(entries.first().bytes.decodeToString()).jsonObject.containsKey("archive"))
        assertTrue(Json.parseToJsonElement(bundle.manifestBytes.decodeToString()).jsonObject.containsKey("archive"))
    }

    @Test
    fun hostedBundleUsesCollectorCanonicalGzipOriginBeforeHashing() {
        val bundle = builder.build(
            report(
                artifacts = mapOf("device.json" to "{}".encodeToByteArray()),
                destinationKind = DiagnosticsDestinationKind.HOSTED,
            ),
            redactionTokens = emptyList(),
        )

        assertContentEquals(byteArrayOf(0x1f, 0x8b.toByte()), bundle.bytes.copyOfRange(0, 2))
        assertEquals(0, bundle.bytes[9].toInt())
        assertEquals(sha256Hex(bundle.bytes), bundle.manifest.archive.sha256)
    }

    @Test
    fun bundleIsDeterministicAndRedactsTextWithoutTouchingBinary() {
        val secret = "secret-token"
        val binary = byteArrayOf(0, 1, 2, 3, 0x7f, 0xff.toByte()) + secret.encodeToByteArray()
        val report = report(
            artifacts = mapOf(
                "device.json" to "{\"token\":\"$secret\"}".encodeToByteArray(),
                "logs.jsonl" to "{\"msg\":\"Authorization: Bearer $secret\"}\n".encodeToByteArray(),
                "crash/tombstone.pb" to binary,
            ),
        )

        val first = builder.build(report, redactionTokens = listOf(secret))
        val second = builder.build(report, redactionTokens = listOf(secret))
        val entries = untar(gunzip(first.bytes)).associateBy(TarEntry::name)

        assertContentEquals(first.bytes, second.bytes)
        assertContentEquals(first.manifestBytes, second.manifestBytes)
        assertFalse(entries.getValue("device.json").bytes.decodeToString().contains(secret))
        Json.parseToJsonElement(entries.getValue("device.json").bytes.decodeToString())
        assertFalse(entries.getValue("logs.jsonl").bytes.decodeToString().contains(secret))
        assertTrue(entries.getValue("logs.jsonl").bytes.decodeToString().contains("[REDACTED]"))
        entries.getValue("logs.jsonl").bytes.decodeToString().lineSequence().filter(String::isNotBlank).forEach {
            Json.parseToJsonElement(it)
        }
        assertContentEquals(binary, entries.getValue("crash/tombstone.pb").bytes)
    }

    @Test
    fun hostedBundleWithholdsPrivatePlaybackAndAttemptAttributesFromCollector() {
        // Pins the hosted allowlist in both directions so it cannot silently drift
        // from the Apple client's hostedAttributeRegistry. The playback keys that
        // describe one user's viewing session (session_id, play_method, reason,
        // position_ms) and the network retry counter (attempt) are withheld; the
        // rest of the newly registered keys are safe and must survive. lifecycle
        // "reason" is a client-side classification, not the playback operator free
        // text, so it stays.
        val playbackLine = """{"ts":"2026-08-14T00:00:00Z","run":"run-1","lvl":"I","cat":"playback","tag":"Player","msg":"stats","attrs":{"sink":"hdmi","fmt":"hevc","width":3840,"height":2160,"hdr_mode":"hdr10","bitrate_kbps":18000,"dropped_frames":3,"audio_underruns":1,"session_id":"private-server-playback-session","play_method":"transcode","reason":"operator-free-text-stop-reason","position_ms":42500}}"""
        val networkLine = """{"ts":"2026-08-14T00:00:01Z","run":"run-1","lvl":"I","cat":"network","tag":"Http","msg":"request","attrs":{"method":"GET","path":"/health","status":503,"duration_ms":120,"outcome":"retried","error_code":"timeout","attempt":4}}"""
        val lifecycleLine = """{"ts":"2026-08-14T00:00:02Z","run":"run-1","lvl":"I","cat":"lifecycle","tag":"Lifecycle","msg":"startup","attrs":{"state":"foreground","phase":"first_frame","duration_ms":400,"outcome":"succeeded","reason":"cold_start_classification","launch_type":"cold"}}"""
        val artifacts = mapOf(
            "device.json" to "{}".encodeToByteArray(),
            "logs.jsonl" to "$playbackLine\n$networkLine\n$lifecycleLine\n".encodeToByteArray(),
        )

        val hostedLogs = untar(gunzip(builder.build(
            report(artifacts, DiagnosticsDestinationKind.HOSTED),
            redactionTokens = emptyList(),
        ).bytes)).associateBy(TarEntry::name)
            .getValue("logs.jsonl").bytes.decodeToString()
        val hostedLines = hostedLogs.lineSequence().filter(String::isNotBlank)
            .map { Json.parseToJsonElement(it).jsonObject }.toList()

        assertEquals(
            setOf(
                "sink",
                "fmt",
                "width",
                "height",
                "hdr_mode",
                "bitrate_kbps",
                "dropped_frames",
                "audio_underruns",
            ),
            hostedLines[0].getValue("attrs").jsonObject.keys,
        )
        assertEquals(
            setOf("method", "path", "status", "duration_ms", "outcome", "error_code"),
            hostedLines[1].getValue("attrs").jsonObject.keys,
        )
        assertEquals(
            setOf("state", "phase", "duration_ms", "outcome", "reason", "launch_type"),
            hostedLines[2].getValue("attrs").jsonObject.keys,
        )
        assertEquals(
            "cold_start_classification",
            hostedLines[2].getValue("attrs").jsonObject.getValue("reason").jsonPrimitive.content,
        )
        for (withheld in listOf(
            "session_id",
            "play_method",
            "position_ms",
            "attempt",
            "private-server-playback-session",
            "operator-free-text-stop-reason",
        )) {
            assertFalse(hostedLogs.contains(withheld), "hosted logs must not carry $withheld: $hostedLogs")
        }

        val selfHostedLogs = untar(gunzip(builder.build(
            report(artifacts, DiagnosticsDestinationKind.SELF_HOSTED),
            redactionTokens = emptyList(),
        ).bytes)).associateBy(TarEntry::name)
            .getValue("logs.jsonl").bytes.decodeToString()
        for (retained in listOf(
            "session_id",
            "play_method",
            "position_ms",
            "attempt",
            "private-server-playback-session",
            "operator-free-text-stop-reason",
            "cold_start_classification",
        )) {
            assertTrue(
                selfHostedLogs.contains(retained),
                "self-hosted logs must still carry $retained: $selfHostedLogs",
            )
        }
    }

    @Test
    fun hostedBundleCanonicalizesPrivateHostsPathsAndIdentifierAssignmentsInEveryTextField() {
        val privateHost = "saved-private-silo.example"
        val networkLine = """{"ts":"2026-08-11T00:00:00Z","run":"run-1","lvl":"I","cat":"network","tag":"wss://$privateHost/items/42 planAttemptKey=attempt-private","msg":"host_0123456789abcdef selectedFileId=991 playbackSessionId=session-private \"trackId\":\"quoted-private\"","attrs":{"method":"GET","path":"/users/42/items/0123456789abcdef","status":200,"duration_ms":5}}"""
        val device = """{"server":"$privateHost","socket":"ws://$privateHost/items/42?token=private","note":"sessionId=session-private trackId=track-private","host_token":"host_fedcba9876543210"}"""
        val bundle = builder.build(
            report(
                artifacts = mapOf(
                    "device.json" to device.encodeToByteArray(),
                    "logs.jsonl" to "$networkLine\n".encodeToByteArray(),
                ),
                destinationKind = DiagnosticsDestinationKind.HOSTED,
            ),
            redactionTokens = listOf(privateHost),
        )
        val entries = untar(gunzip(bundle.bytes)).associateBy(TarEntry::name)
        val shippedDevice = entries.getValue("device.json").bytes.decodeToString()
        val shippedLog = entries.getValue("logs.jsonl").bytes.decodeToString()
        val shipped = entries.values.joinToString("\n") { it.bytes.decodeToString() }

        listOf(
            privateHost,
            "host_0123456789abcdef",
            "host_fedcba9876543210",
            "attempt-private",
            "session-private",
            "track-private",
            "quoted-private",
            "/items/42",
            "/users/42",
        ).forEach { leaked -> assertFalse(shipped.contains(leaked), "leaked $leaked in $shipped") }
        assertTrue(shipped.contains("wss://redacted.invalid/items/{id}"), shipped)
        assertTrue(shipped.contains("ws://redacted.invalid/items/{id}"), shipped)
        assertTrue(shipped.contains("[redacted_private_id]"), shipped)
        Json.parseToJsonElement(shippedDevice)
        shippedLog.lineSequence().filter(String::isNotBlank).forEach { line -> Json.parseToJsonElement(line) }
    }

    @Test
    fun hostedBundleRedactsUnsafeCrashStackLinesWithoutDiscardingSafeFrames() {
        val rawStack = (
            "java.lang.IllegalStateException: content://private.authority/item/42\n" +
                "    at a.b.c(SourceFile:42)\n" +
                "    at java.base/java.lang.Thread.run(Thread.java:840)\n" +
                "    at app//com.example.Foo.bar(Foo.java:12)\n" +
                "    at app/my.module@1.0/com.example.Foo.baz(Foo.java:13)\n" +
                "    at org.siloserver.silo.Player.<init>(Player.kt:3)\n" +
                "    at org.siloserver.silo.Player.play(Player.kt:9)\n" +
                "caused by java.lang.IllegalArgumentException: nested failure\n" +
                "diagnostic source content://private.authority/item/42\n"
            )
        val artifacts = mapOf(
            "device.json" to "{}".encodeToByteArray(),
            "crash/summary.json" to """{"kind":"jvm_crash"}""".encodeToByteArray(),
            "crash/stack.txt" to rawStack.encodeToByteArray(),
        )
        fun crashReport(destinationKind: DiagnosticsDestinationKind) = report(artifacts, destinationKind).let { value ->
            value.copy(
                manifest = value.manifest.copy(
                    report = value.manifest.report.copy(type = DiagnosticsReportType.CRASH),
                    crash = DiagnosticsCrashInfo(
                        summary = "java.lang.IllegalStateException",
                        stackExcerpt = rawStack,
                        thread = "main",
                        foreground = true,
                        source = DiagnosticsCrashSource.UEH,
                        provenance = DiagnosticsCrashProvenance.PRE_FAILURE,
                        occurredAt = "2026-08-11T00:00:00Z",
                    ),
                ),
            )
        }

        val hosted = builder.build(
            crashReport(DiagnosticsDestinationKind.HOSTED),
            redactionTokens = emptyList(),
        )
        val hostedStack = hosted.sanitizedEntries.getValue("crash/stack.txt").decodeToString()
        val hostedExcerpt = Json.parseToJsonElement(hosted.manifestBytes.decodeToString()).jsonObject
            .getValue("crash").jsonObject
            .getValue("stack_excerpt").jsonPrimitive.content

        listOf(hostedStack, hostedExcerpt).forEach { text ->
            assertTrue(text.lineSequence().any { it == "java.lang.IllegalStateException" }, text)
            assertTrue(text.contains("at android-obfuscated-frame(SourceFile:42)"), text)
            assertTrue(text.contains("at java.lang.Thread.run(Thread.java:840)"), text)
            assertTrue(text.contains("at com.example.Foo.bar(Foo.java:12)"), text)
            assertTrue(text.contains("at com.example.Foo.baz(Foo.java:13)"), text)
            assertTrue(text.contains("at org.siloserver.silo.Player.<init>(Player.kt:3)"), text)
            assertTrue(text.contains("at org.siloserver.silo.Player.play(Player.kt:9)"), text)
            assertTrue(text.lineSequence().any { it == "caused by java.lang.IllegalArgumentException" }, text)
            assertTrue(text.contains("[redacted_private_id]"), text)
            assertFalse(text.contains("named failure"), text)
            assertFalse(text.contains("nested failure"), text)
            assertFalse(text.contains("content://"), text)
            assertFalse(text.contains("private.authority"), text)
        }

        val selfHosted = builder.build(
            crashReport(DiagnosticsDestinationKind.SELF_HOSTED),
            redactionTokens = emptyList(),
        )
        assertEquals(rawStack, selfHosted.sanitizedEntries.getValue("crash/stack.txt").decodeToString())
    }

    @Test
    fun hostedBundleRedactsBareAndPrefixedPrivateIdsButPreservesCanonicalCaptureAndRunFields() {
        val captureId = "run_0123456789abcdef0123456789abcdef"
        val structuredRunId = "run_99999999999999999999999999999999"
        val structuredBreadcrumbRunId = "0198a8f8-5678-4abc-8def-0123456789ab"
        val freeUuid = "0198a8f8-9999-4abc-8def-0123456789ab"
        val privateTokens = listOf(
            "ps-1",
            "playback_2",
            "session-3",
            "file_4",
            "item-5",
            "media_6",
            "plan-7",
            "attempt_8",
            "profile-9",
            "account_10",
            "user-11",
            "device_12",
            "content-13",
            "library_14",
            "request-15",
            "req_16",
            "correlation-abcdefgh",
            "server-17",
            "subtitle-18",
            "track_19",
            "run-20",
        )
        val semanticTokens = listOf(
            "request_cancelled",
            "request_completed",
            "session_unavailable",
            "playback_unavailable",
            "file_not_found",
            "plan_invalidated",
            "item_count",
        )
        val freeText = (listOf("Request", freeUuid) + privateTokens + semanticTokens).joinToString(" ")
        val logs =
            """{"ts":"2026-08-11T00:00:00Z","run":"$structuredRunId","lvl":"E","cat":"crash","tag":"request-15","msg":"$freeText","attrs":{"fingerprint":"correlation-abcdefgh","source":"file_4"}}""" +
                "\n"
        val breadcrumbs =
            """{"ts":"2026-08-11T00:00:01Z","run":"$structuredBreadcrumbRunId","lvl":"I","cat":"focus","tag":"req_16","msg":"$freeText","attrs":{"target":"user-11","action":"request_cancelled"}}""" +
                "\n"
        val device =
            """{"note":"$freeText","nested":{"request":"request_abcdefgh","url_note":"http://redacted.invalid/items/request-15"}}"""
        val crashSummary = """{"summary":"$freeText","stack_excerpt":"Request $freeUuid failed"}"""
        val crashStack = "IllegalStateException: $freeText\n    at Safe.Frame.method(Source.kt:1)\n"
        val artifacts = mapOf(
            "device.json" to device.encodeToByteArray(),
            "logs.jsonl" to logs.encodeToByteArray(),
            "breadcrumbs.jsonl" to breadcrumbs.encodeToByteArray(),
            "crash/summary.json" to crashSummary.encodeToByteArray(),
            "crash/stack.txt" to crashStack.encodeToByteArray(),
        )
        fun withPrivateManifest(report: PendingReport): PendingReport = report.copy(
            manifest = report.manifest.copy(
                report = report.manifest.report.copy(
                    captureSessionId = captureId,
                    appVersion = "request_abcdefgh",
                    appBuild = "request_cancelled",
                    osVersion = "Request $freeUuid failed",
                ),
                deviceSummary = report.manifest.deviceSummary.copy(
                    manufacturer = "device_12",
                    model = "request_completed",
                ),
            ),
        )

        val hosted = builder.build(
            withPrivateManifest(report(artifacts, DiagnosticsDestinationKind.HOSTED)),
            redactionTokens = emptyList(),
        )
        val hostedSurfaces = linkedMapOf(
            "outer manifest" to hosted.manifestBytes.decodeToString(),
            "embedded manifest" to hosted.sanitizedEntries.getValue("manifest.json").decodeToString(),
            "device" to hosted.sanitizedEntries.getValue("device.json").decodeToString(),
            "logs" to hosted.sanitizedEntries.getValue("logs.jsonl").decodeToString(),
            "breadcrumbs" to hosted.sanitizedEntries.getValue("breadcrumbs.jsonl").decodeToString(),
            "crash summary" to hosted.sanitizedEntries.getValue("crash/summary.json").decodeToString(),
            "crash stack" to hosted.sanitizedEntries.getValue("crash/stack.txt").decodeToString(),
        )
        hostedSurfaces.forEach { (name, text) ->
            assertFalse(text.contains(freeUuid), "$name leaked $freeUuid: $text")
            privateTokens.forEach { token ->
                assertFalse(text.contains(token), "$name leaked $token: $text")
            }
            assertTrue(text.contains("[redacted_private_id]"), "$name: $text")
        }
        val outerManifest = Json.parseToJsonElement(hostedSurfaces.getValue("outer manifest")).jsonObject
        val embeddedManifest = Json.parseToJsonElement(hostedSurfaces.getValue("embedded manifest")).jsonObject
        listOf(outerManifest, embeddedManifest).forEach { manifest ->
            val hostedCaptureId =
                manifest.getValue("report").jsonObject.getValue("capture_session_id").jsonPrimitive.content
            assertTrue(CANONICAL_UUID.matches(hostedCaptureId), hostedCaptureId)
            assertFalse(hostedCaptureId.contains(captureId), hostedCaptureId)
        }
        val hostedLog = Json.parseToJsonElement(hostedSurfaces.getValue("logs").trim()).jsonObject
        val hostedBreadcrumb = Json.parseToJsonElement(hostedSurfaces.getValue("breadcrumbs").trim()).jsonObject
        assertTrue(CANONICAL_UUID.matches(hostedLog.getValue("run").jsonPrimitive.content))
        assertEquals(structuredBreadcrumbRunId, hostedBreadcrumb.getValue("run").jsonPrimitive.content)
        assertTrue(hostedSurfaces.getValue("device").contains("[redacted_private_id]"))
        semanticTokens.forEach { token ->
            assertTrue(hostedSurfaces.values.any { it.contains(token) }, "missing semantic token $token")
        }

        val selfHosted = builder.build(
            withPrivateManifest(report(artifacts, DiagnosticsDestinationKind.SELF_HOSTED)),
            redactionTokens = emptyList(),
        )
        artifacts.forEach { (path, bytes) ->
            assertContentEquals(bytes, selfHosted.sanitizedEntries.getValue(path), path)
        }
        assertTrue(selfHosted.manifestBytes.decodeToString().contains(freeUuid))
        assertTrue(selfHosted.manifestBytes.decodeToString().contains("request_abcdefgh"))
    }

    @Test
    fun hostedBundleNormalizesBareNetworkAndAndroidPathProseAcrossEveryTextSurface() {
        val privateIp = "192.168.1.44"
        val privateDns = "silo.home.ArpaServer"
        val privatePath = "/data/user/0/org.siloserver.silo/files/diagnostics.log"
        val compactId = "0123456789abcdef0123456789abcdef"
        val transportError =
            "java.net.ConnectException: Failed to connect to /$privateIp:8096; " +
                "java.net.UnknownHostException: Unable to resolve host \"$privateDns\"; file=$privatePath; " +
                "user_id=alice password=hunter2 request_id=req_abcdefgh peer=0x7f000001; " +
                "targets 2130706433 017700000001 127.1 127.0x000001; " +
                "unicode https://silo。home/users/42; routes /api/v1/items/42 and " +
                "/api?token=secretvalue; request $compactId"
        val jsonTransportError = transportError.replace("\\", "\\\\").replace("\"", "\\\"")
        val logs =
            """{"ts":"2026-08-11T00:00:00.123Z","run":"run_0123456789abcdef0123456789abcdef","lvl":"E","cat":"network","tag":"$privateDns","msg":"$jsonTransportError","attrs":{"method":"GET","path":"/items/42","status":503,"duration_ms":5}}"""
                .plus('\n').encodeToByteArray()
        val crashSummary =
            """{"kind":"jvm_crash","summary":"$jsonTransportError","stack_excerpt":"$jsonTransportError"}"""
                .encodeToByteArray()
        val crashStack = (transportError + "\n    at java.net.Socket.connect(Socket.java:42)\n").encodeToByteArray()
        val device =
            """{"captured_at":"2026-08-11T00:00:00.987654321Z","note":"$jsonTransportError","user_id":"alice","nested":{"password":"hunter2"}}"""
                .encodeToByteArray()
        val artifacts = mapOf(
            "device.json" to device,
            "logs.jsonl" to logs,
            "crash/summary.json" to crashSummary,
            "crash/stack.txt" to crashStack,
        )
        fun withNetworkManifest(report: PendingReport) = report.copy(
            manifest = report.manifest.copy(
                report = report.manifest.report.copy(
                    capturedAt = "2026-08-11T00:00:00.456Z",
                    captureSessionId = "run_0123456789abcdef0123456789abcdef",
                    appVersion = privateDns,
                ),
                deviceSummary = report.manifest.deviceSummary.copy(model = "peer=$privateIp"),
            ),
        )

        val hosted = builder.build(
            withNetworkManifest(report(artifacts, DiagnosticsDestinationKind.HOSTED)),
            redactionTokens = emptyList(),
        )
        val hostedSurfaces = hosted.sanitizedEntries.values.map(ByteArray::decodeToString) +
            hosted.manifestBytes.decodeToString()
        hostedSurfaces.forEach { text ->
            assertFalse(text.contains(privateIp), text)
            assertFalse(text.contains(privateDns), text)
            assertFalse(text.contains(privatePath), text)
            assertFalse(text.contains("user_id"), text)
            assertFalse(text.contains("password"), text)
            assertFalse(text.contains("request_id"), text)
            assertFalse(text.contains("peer="), text)
            listOf("2130706433", "017700000001", "127.1", "127.0x000001", "silo。home")
                .forEach { value -> assertFalse(text.contains(value), text) }
            assertFalse(text.contains("/api"), text)
            assertFalse(text.contains(compactId), text)
        }
        val hostedText = hostedSurfaces.joinToString("\n")
        assertTrue(hostedText.contains("[redacted_private_id]"), hostedText)
        listOf(
            "2026-08-11T00:00:00.123Z",
            "2026-08-11T00:00:00.456Z",
            "2026-08-11T00:00:00.987654321Z",
        ).forEach { timestamp -> assertTrue(hostedText.contains(timestamp), hostedText) }

        val selfHosted = builder.build(
            withNetworkManifest(report(artifacts, DiagnosticsDestinationKind.SELF_HOSTED)),
            redactionTokens = emptyList(),
        )
        artifacts.forEach { (path, bytes) ->
            assertContentEquals(bytes, selfHosted.sanitizedEntries.getValue(path), path)
        }
        assertTrue(selfHosted.manifestBytes.decodeToString().contains(privateDns))
        assertTrue(selfHosted.manifestBytes.decodeToString().contains("peer=$privateIp"))
    }

    @Test
    fun hostedDeviceSnapshotOmitsDeterministicRouteDeviceAndBuildIdentifiersOnlyForHosted() {
        val device = """{"identity":{"manufacturer":"NVIDIA","build_fingerprint_hash":"${"a".repeat(32)}"},"audio":{"route_hashes":["${"b".repeat(32)}"],"outputs":[{"type":"hdmi","id":"${"c".repeat(32)}","address":"${"d".repeat(32)}"}]}}"""
        val artifacts = mapOf("device.json" to device.encodeToByteArray())

        val hostedDevice = builder.build(
            report(artifacts, DiagnosticsDestinationKind.HOSTED),
            redactionTokens = emptyList(),
        ).sanitizedEntries.getValue("device.json").decodeToString()
        val selfHostedDevice = builder.build(
            report(artifacts, DiagnosticsDestinationKind.SELF_HOSTED),
            redactionTokens = emptyList(),
        ).sanitizedEntries.getValue("device.json").decodeToString()

        listOf(
            "build_fingerprint_hash",
            "route_hashes",
            "\"id\"",
            "\"address\"",
            "a".repeat(32),
            "b".repeat(32),
            "c".repeat(32),
            "d".repeat(32),
        )
            .forEach { value -> assertFalse(hostedDevice.contains(value), hostedDevice) }
        assertTrue(selfHostedDevice.contains("build_fingerprint_hash"), selfHostedDevice)
        assertTrue(selfHostedDevice.contains("route_hashes"), selfHostedDevice)
        assertTrue(selfHostedDevice.contains("\"id\""), selfHostedDevice)
        assertTrue(selfHostedDevice.contains("\"address\""), selfHostedDevice)
    }

    @Test
    fun invalidUtf8TextIsReplacedByRedactionFailureSentinel() {
        val report = report(
            artifacts = mapOf(
                "device.json" to "{}".encodeToByteArray(),
                "logs.jsonl" to byteArrayOf(0xc3.toByte(), 0x28),
            ),
        )

        val entries = untar(gunzip(builder.build(report, emptyList()).bytes)).associateBy(TarEntry::name)

        assertContentEquals(
            "{\"redaction_failure\":true}\n".encodeToByteArray(),
            entries.getValue("logs.jsonl").bytes,
        )
    }

    @Test
    fun hostedBundleKeepsPlaybackErrorCodesInTheMessage() {
        val messages = listOf(
            "player error (ERROR_CODE_IO_BAD_HTTP_STATUS, http 410, InvalidResponseCodeException, IOException)",
            "player error (ERROR_CODE_DECODER_INIT_FAILED, MediaCodecVideoRenderer, " +
                "DecoderInitializationException, IllegalStateException)",
            "media load error (media video, ERROR_CODE_IO_BAD_HTTP_STATUS, http 410, InvalidResponseCodeException, IOException)",
            "media load error (manifest unknown, ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT, HttpDataSourceException, SocketTimeoutException, canceled)",
            "progressive direct-play retry (StreamResetException CANCEL, try 1, retry_delay_ms=1000)",
            "progressive direct-play retry exhausted (ProtocolException, try 12)",
            "session ended remotely (http 410)",
            "PUT playback.subtitle_fallback_language failed (timeout); kept queued for retry",
            "media load error (progressive_live unknown, ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, " +
                "HttpDataSourceException, SSLHandshakeException, CertificateException)",
        )
        val logs = messages.joinToString(separator = "\n", postfix = "\n") { message ->
            """{"ts":"2026-08-11T00:00:00Z","run":"run-1","lvl":"E","cat":"playback","tag":"Media3Analytics",""" +
                """"msg":"$message","attrs":{"error_code":2004,"http_status":410,"bytes_loaded":1048576,""" +
                """"fmt":"video/hevc"}}"""
        }

        val hosted = builder.build(
            report(
                mapOf("device.json" to "{}".encodeToByteArray(), "logs.jsonl" to logs.encodeToByteArray()),
                DiagnosticsDestinationKind.HOSTED,
            ),
            redactionTokens = emptyList(),
        )
        val shipped = untar(gunzip(hosted.bytes)).associateBy(TarEntry::name).getValue("logs.jsonl").bytes
            .decodeToString().lineSequence().filter(String::isNotBlank)
            .map { Json.parseToJsonElement(it).jsonObject }.toList()

        assertEquals(messages, shipped.map { it.getValue("msg").jsonPrimitive.content })
        shipped.forEach { line ->
            assertEquals(setOf("fmt"), line.getValue("attrs").jsonObject.keys)
        }
    }

    private fun report(
        artifacts: Map<String, ByteArray>,
        destinationKind: DiagnosticsDestinationKind = DiagnosticsDestinationKind.SELF_HOSTED,
    ): PendingReport {
        val directory = temporaryFolder.newFolder()
        artifacts.forEach { (path, bytes) ->
            directory.resolve(path).also { file ->
                check(file.parentFile?.mkdirs() != false || file.parentFile?.isDirectory == true)
                file.writeBytes(bytes)
            }
        }
        val reportManifest = manifest().let { value ->
            if (destinationKind == DiagnosticsDestinationKind.HOSTED) {
                value.copy(
                    report = value.report.copy(profileId = null),
                    destination = DiagnosticsDestination(HOSTED_DIAGNOSTICS_COLLECTOR_ID),
                    playbackSessionIds = emptyList(),
                )
            } else {
                value
            }
        }
        return PendingReport(
            id = "a".repeat(32),
            directory = directory,
            binding = PendingReportBinding(
                "server-1",
                "user-1",
                "profile-1",
                7,
                destinationKind,
            ),
            manifest = reportManifest,
            state = PendingReportState(
                capturedAtEpochMs = 1,
                fingerprint = "fingerprint",
                updatedAtEpochMs = 1,
            ),
        )
    }

    private fun manifest() = DiagnosticsManifest(
        schemaVersion = 1,
        report = DiagnosticsReport(
            type = DiagnosticsReportType.MANUAL,
            capturedAt = "2026-07-22T00:00:00Z",
            captureSessionId = "capture-1",
            appVersion = "1.0",
            appBuild = "1",
            platform = DiagnosticsPlatform.ANDROID,
            osVersion = "36",
            profileId = "profile-1",
        ),
        destination = DiagnosticsDestination("server-1"),
        consent = DiagnosticsConsent(DiagnosticsConsentMode.MANUAL, 1),
        deviceSummary = DiagnosticsDeviceSummary("Google", "Shield", "Android 36", "tv"),
        playbackSessionIds = emptyList(),
        logSummary = DiagnosticsLogSummary(1, 0, 0, listOf(DiagnosticsLogCategory.OTHER), false),
        archive = DiagnosticsArchive(listOf("manifest.json"), 0, 0, "0".repeat(64)),
    )

    private fun gunzip(bytes: ByteArray): ByteArray =
        GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes() }

    private fun untar(bytes: ByteArray): List<TarEntry> {
        val entries = mutableListOf<TarEntry>()
        var offset = 0
        while (offset + TAR_BLOCK_SIZE <= bytes.size) {
            val header = bytes.copyOfRange(offset, offset + TAR_BLOCK_SIZE)
            if (header.all { it == 0.toByte() }) break
            val name = header.copyOfRange(0, 100).cstring()
            val size = header.copyOfRange(124, 136).cstring().trim().toLong(8)
            val checksum = header.copyOfRange(148, 156).cstring().trim().toLong(8)
            val checksumHeader = header.copyOf().also { copy ->
                repeat(8) { copy[148 + it] = ' '.code.toByte() }
            }
            assertEquals(checksum, checksumHeader.sumOf { it.toUByte().toLong() }, "USTAR checksum for $name")
            assertEquals("ustar", header.copyOfRange(257, 263).cstring())
            val contentStart = offset + TAR_BLOCK_SIZE
            val contentEnd = contentStart + size.toInt()
            entries += TarEntry(name, bytes.copyOfRange(contentStart, contentEnd))
            offset = contentStart + ((size + TAR_BLOCK_SIZE - 1) / TAR_BLOCK_SIZE * TAR_BLOCK_SIZE).toInt()
        }
        assertTrue(bytes.takeLast(TAR_BLOCK_SIZE * 2).all { it == 0.toByte() }, "tar must end with two zero blocks")
        return entries
    }

    private fun ByteArray.cstring(): String =
        copyOfRange(0, indexOf(0).takeIf { it >= 0 } ?: size).decodeToString()

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private data class TarEntry(val name: String, val bytes: ByteArray)

    private companion object {
        const val TAR_BLOCK_SIZE = 512
        val CANONICAL_UUID = Regex(
            """(?i)^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$""",
        )
    }
}
