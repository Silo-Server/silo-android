package org.siloserver.silo.cast

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Wire-parity tests against silo-apple's SiloControlMessage encoder
 * (iosApp/Control/SiloControlProtocol.swift). Apple cannot change, so every
 * golden fixture here is the byte-semantics Apple actually produces/expects:
 * camelCase payload fields, the `{type, v, <kind>}` envelope, payloadless
 * ping/pong/close, Int64 track ids, and the Name enum's exact strings.
 * Fixtures are compared as parsed JSON so key order is irrelevant.
 */
class SiloCastMessageTest {
    private val json = Json { encodeDefaults = false; ignoreUnknownKeys = true }

    private fun assertWireEquals(expected: String, message: SiloCastMessage) {
        assertEquals(
            Json.parseToJsonElement(expected),
            Json.parseToJsonElement(json.encodeToString(SiloCastMessage.serializer(), message)),
        )
    }

    @Test
    fun launchNestsPlaybackRequestLikeApple() {
        assertWireEquals(
            """
            {"type":"launch","v":2,"launch":{
                "serverId":"srv-1",
                "playback":{
                    "contentId":"movie-42",
                    "fileId":7,
                    "audioTrackIndex":1,
                    "startFromBeginning":false,
                    "resumePosition":120.5,
                    "pinsVersion":true
                }
            }}
            """,
            SiloCastMessage.Launch(
                SiloCastLaunchRequest(
                    serverId = "srv-1",
                    playback = SiloCastPlaybackRequest(
                        contentId = "movie-42",
                        fileId = 7,
                        audioTrackIndex = 1,
                        subtitleTrackIndex = null,
                        startFromBeginning = false,
                        resumePosition = 120.5,
                        pinsVersion = true,
                    ),
                ),
            ),
        )
    }

    /** The examples every Silo repository builds `live_tv_v1` to. */
    @Test
    fun channelMessagesMatchTheSharedContract() {
        val request = "6f1c1c0e-7a55-4a6e-9d0e-0b6f3a1f2c11"
        val launch = SiloCastMessage.LaunchChannel(SiloCastChannelLaunchRequest("srv-1", "ch-5", request))
        val launchFrame = """{"type":"launch_channel","v":2,"launchChannel":{"serverId":"srv-1","channelId":"ch-5","requestId":"$request"}}"""
        assertWireEquals(launchFrame, launch)
        assertEquals(launch, SiloCastMessage.decodeOrNull(json, launchFrame))

        val stateFields = """
            "title":"Evening News","subtitle":"5 News","isPlaying":true,"isLoading":false,"isBuffering":false,
            "currentTime":1800.0,"duration":1812.0,"audioTracks":[],"subtitleTracks":[],"qualityOptions":[],
            "activeQualityId":"auto","isQualitySwitching":false,"playbackSpeed":1.0,"videoGravity":"fit","hdrEnabled":false,
            "supportsVideoGravity":false,"supportsHDRToggle":false,"volume":1.0,"isMuted":false,"hasNextEpisode":false
        """
        fun stateFrame(channel: String) = """{"type":"state","v":2,"state":{$stateFields,"channel":$channel}}"""
        val playing = """{"id":"ch-5","kind":"live","canPause":true,"seekStart":12.0,"livePosition":1812.0,"requestId":"$request"}"""
        val state = assertIs<SiloCastMessage.State>(SiloCastMessage.decodeOrNull(json, stateFrame(playing)))
        assertEquals(SiloCastChannelState("ch-5", "live", canPause = true, seekStart = 12.0, livePosition = 1812.0, requestId = request), state.state.channel)
        assertWireEquals(stateFrame(playing), state)
        assertFalse(state.state.isIdle, "a live channel has no contentId")

        // Opened on the TV, and it cannot seek.
        val bare = """{"id":"ch-5","kind":"scheduled","canPause":false}"""
        assertWireEquals(stateFrame(bare), SiloCastMessage.State(state.state.copy(channel = SiloCastChannelState("ch-5", "scheduled", canPause = false))))

        assertWireEquals("""{"type":"control","v":2,"control":{"name":"go_live"}}""", SiloCastMessage.Control(SiloCastControlCommand.goLive()))
    }

    @Test
    fun controlCommandsUseAppleNamesAndFields() {
        assertWireEquals(
            """{"type":"control","v":2,"control":{"name":"play_pause"}}""",
            SiloCastMessage.Control(SiloCastControlCommand.playPause()),
        )
        assertWireEquals(
            """{"type":"control","v":2,"control":{"name":"set_quality","value":"hd-1080"}}""",
            SiloCastMessage.Control(SiloCastControlCommand.setQuality("hd-1080")),
        )
        assertWireEquals(
            """{"type":"control","v":2,"control":{"name":"select_audio_track","trackId":3}}""",
            SiloCastMessage.Control(SiloCastControlCommand.selectAudioTrack(3L)),
        )
        assertWireEquals(
            """{"type":"control","v":2,"control":{"name":"set_subtitle_sync_ms","milliseconds":-250}}""",
            SiloCastMessage.Control(SiloCastControlCommand.setSubtitleSyncMs(-250)),
        )
        assertWireEquals(
            """{"type":"control","v":2,"control":{"name":"play_next"}}""",
            SiloCastMessage.Control(SiloCastControlCommand.playNext()),
        )
    }

    @Test
    fun subtitleOffOmitsTrackIdLikeApple() {
        val message = SiloCastMessage.Control(SiloCastControlCommand.selectSubtitleTrack(null))
        assertWireEquals(
            """{"type":"control","v":2,"control":{"name":"select_subtitle_track"}}""",
            message,
        )
        val decoded = json.decodeFromString(
            SiloCastMessage.serializer(),
            """{"type":"control","v":2,"control":{"name":"select_subtitle_track"}}""",
        )
        assertNull(assertIs<SiloCastMessage.Control>(decoded).control.trackId)
    }

    @Test
    fun decodesApplePlaybackState() {
        val decoded = json.decodeFromString(
            SiloCastMessage.serializer(),
            """
            {"type":"state","v":2,"state":{
                "contentId":"ep-9","title":"S01E09","isPlaying":true,"isLoading":false,
                "isBuffering":false,"currentTime":42.0,"duration":2700.0,
                "audioTracks":[{"kind":"audio","trackId":1,"title":"English","detail":"EAC3 5.1"}],
                "subtitleTracks":[],
                "selectedAudioTrackId":1,
                "qualityOptions":[{"id":"auto","label":"Auto"}],
                "activeQualityId":"auto","isQualitySwitching":false,
                "playbackSpeed":1.0,"videoGravity":"fit","hdrEnabled":true,
                "supportsVideoGravity":true,"supportsHDRToggle":false,
                "subtitlePosition":"standard",
                "volume":1.0,"isMuted":false,"hasNextEpisode":true,
                "nextEpisodeTitle":"S01E10"
            }}
            """,
        )
        val state = assertIs<SiloCastMessage.State>(decoded).state
        assertEquals("ep-9", state.contentId)
        assertEquals(1L, state.audioTracks.single().trackId)
        assertEquals("EAC3 5.1", state.audioTracks.single().detail)
        assertEquals("auto", state.activeQualityId)
        assertEquals("standard", state.subtitlePosition)
        assertNull(state.subtitleSyncMs)
        assertNull(state.supportsPlaybackSpeed)
        val channel = state.copy(supportsPlaybackSpeed = false)
        val encoded = json.encodeToString(SiloCastMessage.serializer(), SiloCastMessage.State(channel))
        assertTrue("\"supportsPlaybackSpeed\":false" in encoded)
        assertEquals(SiloCastMessage.State(channel), SiloCastMessage.decodeOrNull(json, encoded))
    }

    @Test
    fun v2HandoffMessagesMatchAppleShapes() {
        assertWireEquals(
            """{"type":"handoff_offer","v":2,"handoffOffer":{"requestId":"req-1","serverId":"srv-1","serverURL":"https://silo.example","serverName":"Home","profileId":"profile-1","profileName":"Alex"}}""",
            SiloCastMessage.HandoffOffer(
                SiloCastHandoffOffer(
                    requestId = "req-1",
                    serverId = "srv-1",
                    serverURL = "https://silo.example",
                    serverName = "Home",
                    profileId = "profile-1",
                    profileName = "Alex",
                ),
            ),
        )
        assertWireEquals(
            """{"type":"handoff_challenge","v":2,"handoffChallenge":{"requestId":"req-1","userCode":"ABCD","matchCode":"MATCH","expiresAt":"2099-01-01T00:00:00Z"}}""",
            SiloCastMessage.HandoffChallenge(
                SiloCastHandoffChallenge("req-1", "ABCD", "MATCH", "2099-01-01T00:00:00Z"),
            ),
        )
        assertWireEquals(
            """{"type":"handoff_approved","v":2,"handoffApproved":{"requestId":"req-1"}}""",
            SiloCastMessage.HandoffApproved(SiloCastHandoffApproved("req-1")),
        )
        assertWireEquals(
            """{"type":"handoff_ready","v":2,"handoffReady":{"requestId":"req-1","serverId":"srv-1","profileId":"profile-1","sessionExpiresAt":"2099-01-02T00:00:00Z","reused":false}}""",
            SiloCastMessage.HandoffReady(
                SiloCastHandoffReady("req-1", "srv-1", "profile-1", "2099-01-02T00:00:00Z", false),
            ),
        )
        assertWireEquals(
            """{"type":"handoff_cancel","v":2,"handoffCancel":{"requestId":"req-1","reason":"denied","message":"No"}}""",
            SiloCastMessage.HandoffCancel(SiloCastHandoffCancel("req-1", "denied", "No")),
        )
    }

    @Test
    fun acceptsContextActionAndReceiptFromOtherPeers() {
        val action = SiloCastMessage.decodeOrNull(json,
            """{"type":"control","v":2,"control":{"name":"context_action","value":"intro-1","commandId":"a","sessionId":"s"}}""")
        val receipt = SiloCastMessage.decodeOrNull(json,
            """{"type":"command_receipt","v":2,"commandReceipt":{"commandId":"a","accepted":false,"code":"command_failed"}}""")
        assertTrue(action != null && receipt != null)
    }

    @Test
    fun unknownMessageTypeIsDroppedNotFatal() {
        assertNull(SiloCastMessage.decodeOrNull(json, """{"type":"queue_update","v":3,"queueUpdate":{"items":[]}}"""))
        assertIs<SiloCastMessage.Ping>(SiloCastMessage.decodeOrNull(json, """{"type":"ping","v":2}"""))
        // A known kind with a broken payload is still a protocol error.
        assertFailsWith<SerializationException> {
            SiloCastMessage.decodeOrNull(json, """{"type":"state","v":2,"state":{"title":"x"}}""")
        }
        assertEquals(
            setOf(
                "hello", "handoff_offer", "handoff_challenge", "handoff_approved", "handoff_ready", "handoff_cancel",
                "launch", "launch_channel", "control", "command_receipt", "state", "error", "presence", "ping", "pong", "close",
            ),
            SiloCastMessage.knownTypes,
        )
    }

    @Test
    fun phoneHelloCarriesFeaturesPassiveAndIdentity() {
        assertWireEquals(
            """
            {"type":"hello","v":2,"hello":{
                "role":"phone","deviceName":"Pixel 9","deviceId":"android-abc",
                "serverId":"srv-1","serverName":"Home","supportedVersions":[2],
                "serverIdentity":"deploy-1",
                "features":["close_reason","resume_token","replace_confirmation","handoff_approved","context_actions_v1","command_receipt_v1","live_tv_v1"],
                "passive":true
            }}
            """,
            SiloCastMessage.Hello(
                SiloCastHello(
                    role = SiloCastPeerRole.Phone,
                    deviceName = "Pixel 9",
                    deviceId = "android-abc",
                    serverId = "srv-1",
                    serverName = "Home",
                    supportedVersions = SiloCastProtocol.supportedVersions,
                    serverIdentity = "deploy-1",
                    features = SiloCastFeature.phoneFeatures,
                    passive = true,
                ),
            ),
        )
    }

    @Test
    fun decodesAppleMultiControllerTvHello() {
        val hello = assertIs<SiloCastMessage.Hello>(
            json.decodeFromString(
                SiloCastMessage.serializer(),
                """{"type":"hello","v":2,"hello":{"role":"tv","deviceName":"Den","deviceId":"atv-1",""" +
                    """"serverId":"srv-1","serverName":"Home","supportedVersions":[1,2],"serverIdentity":"deploy-1",""" +
                    """"features":["multi_controller","close_reason","resume_token","replace_confirmation","presence"]}}""",
            ),
        ).hello
        assertTrue(hello.supports(SiloCastFeature.MultiController))
        assertTrue(hello.supports(SiloCastFeature.Presence))
        assertEquals("deploy-1", hello.serverIdentity)
        // An older TV lists nothing.
        assertFalse(SiloCastHello(SiloCastPeerRole.Tv, "Old", "atv-0", supportedVersions = listOf(2)).supports(SiloCastFeature.MultiController))
    }

    @Test
    fun closeCarriesAReasonOnlyWhenGiven() {
        assertWireEquals(
            """{"type":"close","v":2,"close":{"reason":"replaced"}}""",
            SiloCastMessage.Close.withReason(SiloCastCloseReason.Replaced),
        )
        assertWireEquals("""{"type":"close","v":2}""", SiloCastMessage.Close.withReason(null))
        fun reason(frame: String) = assertIs<SiloCastMessage.Close>(SiloCastMessage.decodeOrNull(json, frame)).reason
        assertEquals("tv_disconnected", reason("""{"type":"close","v":2,"close":{"reason":"tv_disconnected"}}"""))
        assertNull(reason("""{"type":"close","v":2}"""))
        // A malformed payload is no reason, never a broken frame (Apple decodes it with try?).
        assertNull(reason("""{"type":"close","v":2,"close":{"reason":5}}"""))
        assertNull(reason("""{"type":"close","v":2,"close":"replaced"}"""))
    }

    @Test
    fun offerCarriesIdentityResumeTokenAndConsent() {
        assertWireEquals(
            """{"type":"handoff_offer","v":2,"handoffOffer":{"requestId":"req-2","serverId":"srv-1",""" +
                """"serverURL":"https://silo.example","profileId":"p","profileName":"Alex","serverIdentity":"deploy-1",""" +
                """"resumeToken":"tok","replaceConfirmed":true,"replacingContentId":"oak"}}""",
            SiloCastMessage.HandoffOffer(
                SiloCastHandoffOffer(
                    requestId = "req-2",
                    serverId = "srv-1",
                    serverURL = "https://silo.example",
                    profileId = "p",
                    profileName = "Alex",
                    serverIdentity = "deploy-1",
                    resumeToken = "tok",
                    replaceConfirmed = true,
                    replacingContentId = "oak",
                ),
            ),
        )
    }

    @Test
    fun offerCarriesTheServersOtherAddresses() {
        assertWireEquals(
            """{"type":"handoff_offer","v":2,"handoffOffer":{"requestId":"req-3","serverId":"srv-1",""" +
                """"serverURL":"https://silo.example","profileId":"p","serverIdentity":"deploy-1",""" +
                """"serverEndpoints":[{"url":"https://silo.example","kind":"public"},""" +
                """{"url":"https://silo.tail.ts.net","kind":"provider","provider":"tailscale","displayName":"Tailscale"}]}}""",
            SiloCastMessage.HandoffOffer(
                SiloCastHandoffOffer(
                    requestId = "req-3",
                    serverId = "srv-1",
                    serverURL = "https://silo.example",
                    profileId = "p",
                    serverIdentity = "deploy-1",
                    serverEndpoints = listOf(
                        SiloCastServerEndpoint(url = "https://silo.example", kind = "public"),
                        SiloCastServerEndpoint(
                            url = "https://silo.tail.ts.net",
                            kind = "provider",
                            provider = "tailscale",
                            displayName = "Tailscale",
                        ),
                    ),
                ),
            ),
        )
    }

    @Test
    fun decodesAppleReadyWithResumeTokenAndCancelWithNowPlaying() {
        val ready = assertIs<SiloCastMessage.HandoffReady>(
            json.decodeFromString(
                SiloCastMessage.serializer(),
                """{"type":"handoff_ready","v":2,"handoffReady":{"requestId":"r","serverId":"s","profileId":"p",""" +
                    """"sessionExpiresAt":"2099-01-01T00:00:00Z","reused":true,"resumeToken":"tok"}}""",
            ),
        ).handoffReady
        assertEquals("tok", ready.resumeToken)

        val cancel = assertIs<SiloCastMessage.HandoffCancel>(
            json.decodeFromString(
                SiloCastMessage.serializer(),
                """{"type":"handoff_cancel","v":2,"handoffCancel":{"requestId":"r","reason":"replace_confirmation_required",""" +
                    """"message":"Alex is watching Oak Street on this TV.","nowPlaying":{"contentId":"oak","title":"Oak Street",""" +
                    """"profileName":"Alex","controllerName":"Sam's iPhone"}}}""",
            ),
        ).handoffCancel
        assertEquals(SiloCastHandoffCancelReason.ReplaceConfirmationRequired, cancel.reason)
        assertEquals(
            SiloCastNowPlayingSummary(contentId = "oak", title = "Oak Street", profileName = "Alex", controllerName = "Sam's iPhone"),
            cancel.nowPlaying,
        )
    }
}
