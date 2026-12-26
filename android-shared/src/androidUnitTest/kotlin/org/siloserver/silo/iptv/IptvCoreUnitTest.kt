package org.siloserver.silo.iptv

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.siloserver.silo.iptv.db.IptvDatabase
import org.siloserver.silo.iptv.db.IptvProgramEntity
import org.siloserver.silo.iptv.epg.XmltvStreamParser
import org.siloserver.silo.iptv.repository.IptvRepository
import org.siloserver.silo.iptv.store.IptvSettingsStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class IptvCoreUnitTest {
    private lateinit var context: Context
    private lateinit var db: IptvDatabase
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        db = IptvDatabase.createInMemory(context)
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        db.close()
        server.shutdown()
    }

    @Test
    fun xmltvParserHandlesGzipAndFiltersChannelsAndWindow() = runTest {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tv>
              <programme start="20261226060000 +0000" stop="20261226091500 +0000" channel="bbc1.uk">
                <title>Breakfast</title>
                <desc>Live news from Salford.</desc>
              </programme>
              <programme start="20261226060000 +0000" stop="20261226091500 +0000" channel="ignored.ch">
                <title>Ignored Channel Show</title>
              </programme>
              <programme start="20200101000000 +0000" stop="20200101010000 +0000" channel="bbc1.uk">
                <title>Ancient Show Outside Window</title>
              </programme>
            </tv>
        """.trimIndent()

        val gzBytes = ByteArrayOutputStream().use { bos ->
            GZIPOutputStream(bos).use { it.write(xml.toByteArray(Charsets.UTF_8)) }
            bos.toByteArray()
        }

        val winStart = IptvGuideTimeline.parseXmltvTimestamp("20261226000000 +0000")!!
        val winEnd = IptvGuideTimeline.parseXmltvTimestamp("20261227000000 +0000")!!
        val kept = mutableListOf<IptvProgramEntity>()

        val summary = XmltvStreamParser.parse(
            inputStream = ByteArrayInputStream(gzBytes),
            accountId = "acc1",
            allowedChannelIds = setOf("bbc1.uk"),
            windowStartMs = winStart,
            windowEndMs = winEnd,
        ) { batch -> kept.addAll(batch) }

        assertEquals(3, summary.parsedCount)
        assertEquals(1, summary.keptCount)
        assertEquals("Breakfast", kept.single().title)
        assertEquals("Live news from Salford.", kept.single().description)
    }

    @Test
    fun politeSyncRespectsRequestBudgetOnColdAndWarmStart() = runTest {
        val requestCount = AtomicInteger(0)
        val fixedNow = IptvGuideTimeline.parseXmltvTimestamp("20261226071500 +0000")!!

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestCount.incrementAndGet()
                val path = request.path.orEmpty()
                return when {
                    path.contains("action=get_live_categories") ->
                        MockResponse().setBody("""[{"category_id":"1","category_name":"UK | Entertainment"}]""")
                    path.contains("action=get_live_streams") ->
                        MockResponse().setBody(
                            """[{"num":101,"name":"BBC One HD","stream_id":101,"epg_channel_id":"bbc1.uk","category_id":"1","tv_archive":1,"tv_archive_duration":3}]""",
                        )
                    path.startsWith("/xmltv.php") ->
                        MockResponse().setBody(
                            """
                            <tv>
                              <programme start="20261226060000 +0000" stop="20261228120000 +0000" channel="bbc1.uk">
                                <title>Breakfast</title>
                                <desc>Morning news.</desc>
                              </programme>
                            </tv>
                            """.trimIndent(),
                        )
                    path.startsWith("/player_api.php") ->
                        MockResponse().setBody(
                            """{"user_info":{"auth":1,"status":"Active","active_cons":"1","max_connections":"2"},"server_info":{"timezone":"UTC"}}""",
                        )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val repo = IptvRepository(
            context = context,
            db = db,
            credentialStore = InMemoryIptvCredentialStore(),
            settingsStore = IptvSettingsStore(context),
            clockMs = { fixedNow },
        )

        val added = repo.addXtreamAccount(
            name = "Home Provider",
            serverUrl = server.url("/").toString(),
            username = "silo_user",
            password = "secret",
        )
        assertTrue(added.isSuccess, "Expected addXtreamAccount success, got ${added.exceptionOrNull()}")
        // Cold start budget: accountInfo + categories + streams + xmltv = at most 4 requests
        assertEquals(4, requestCount.get())

        // Warm launch inside refresh window must make 0 provider requests
        repo.syncIfDue()
        assertEquals(4, requestCount.get())

        // Verify local guide queries work with 0 additional requests
        val channels = db.channelDao().getByAccount(added.getOrThrow().id)
        assertEquals(1, channels.size)
        val progs = repo.getProgramsForChannels(
            channels = listOf(
                IptvChannel(
                    accountId = channels[0].accountId,
                    channelKey = channels[0].channelKey,
                    streamId = channels[0].streamId,
                    number = channels[0].number,
                    name = channels[0].name,
                    categoryId = channels[0].categoryId,
                    epgChannelId = channels[0].epgChannelId,
                    hasArchive = channels[0].hasArchive,
                ),
            ),
            windowStartMs = fixedNow - 3_600_000L,
            windowEndMs = fixedNow + 6L * 3_600_000L,
        )
        assertEquals(1, progs.values.flatten().size)
        assertEquals(4, requestCount.get())
    }
}
