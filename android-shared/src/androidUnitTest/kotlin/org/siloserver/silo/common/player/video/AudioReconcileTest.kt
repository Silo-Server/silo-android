package org.siloserver.silo.common.player.video

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.siloserver.silo.model.catalog.AudioTrack
import org.siloserver.silo.model.playback.PlaybackDelivery
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The decision half of desired-audio reconciliation.
 *
 * Every review round of this area produced a case that neither reasoning nor
 * the pure-matcher tests caught — a discarded intent, a false confirmation, a
 * cross-file ordinal — so the cases below are those failures written down.
 */
class AudioReconcileTest {

    private val english = AudioTrack(
        codec = "dts", channels = 6, language = "en", title = "English DTS 5.1", isDefault = true,
    )
    private val dutch = AudioTrack(
        codec = "aac", channels = 2, language = "nl", title = "Dutch AAC Stereo",
    )
    private val catalog = listOf(english, dutch)

    /** Mounted order is the REVERSE of catalog order, as on the device. */
    private val mounted = listOf(
        MountedAudioTrack(0, "nl", "audio/mp4a-latm", 2, "Dutch AAC Stereo"),
        MountedAudioTrack(1, "en", "audio/vnd.dts", 6, "English DTS 5.1"),
    )

    private fun desire(ordinal: Int, fileId: Int? = 1) =
        DesiredAudio(
            generation = 1L,
            catalogOrdinal = ordinal,
            explicit = true,
            fileId = fileId,
        )

    private fun reconcile(
        desired: DesiredAudio?,
        mountedTracks: List<MountedAudioTrack> = mounted,
        selectedOrdinal: Int? = 1,
        activeFileId: Int? = 1,
        planAudioOrdinal: Int? = null,
        requiresMountedIdentity: Boolean = false,
    ) = reconcileDesiredAudioAction(
        desired = desired,
        activeFileId = activeFileId,
        catalog = catalog,
        mounted = mountedTracks,
        selectedOrdinal = selectedOrdinal,
        planAudioOrdinal = planAudioOrdinal,
        requiresMountedIdentity = requiresMountedIdentity,
    )

    /** Ordinals are per-file; an intent from the outgoing version is abandoned. */
    @Test
    fun intentFromAnotherFileIsDropped() {
        assertEquals(
            AudioReconcileAction.DropForeignFile,
            reconcile(desire(1, fileId = 7), activeFileId = 9),
        )
    }

    /**
     * A transcode delivers a recoded representation that cannot identity-match
     * its source. The server saying it delivered the row is what satisfies it —
     * otherwise the intent retries an impossible match forever.
     */
    @Test
    fun absentTrackIsSatisfiedOnlyWhenThePlanNamesIt() {
        val transcoded = listOf(MountedAudioTrack(0, null, "audio/mp4a-latm", 2, null))

        assertEquals(
            AudioReconcileAction.Confirm,
            reconcile(desire(0), mountedTracks = transcoded, selectedOrdinal = 0, planAudioOrdinal = 0),
        )
        assertEquals(
            AudioReconcileAction.None,
            reconcile(desire(0), mountedTracks = transcoded, selectedOrdinal = 0, planAudioOrdinal = 1),
        )
        assertEquals(
            AudioReconcileAction.None,
            reconcile(desire(0), mountedTracks = transcoded, selectedOrdinal = 0, planAudioOrdinal = null),
        )
    }

    /**
     * A server remux or transcode mounts only the plan's audio row. Its main
     * mix must not confirm a pick of the commentary, which matches it on
     * language and codec: the main mix kept playing under the new pick.
     */
    @Test
    fun aServerStreamCarriesOnlyThePlansAudioRow() {
        val main = AudioTrack(codec = "eac3", channels = 6, language = "en", title = "English")
        val commentary = AudioTrack(codec = "eac3", channels = 2, language = "en", title = "Commentary")
        val remux = listOf(MountedAudioTrack(0, "en", "audio/eac3", 6, null))
        fun reconcileRemux(ordinal: Int) = reconcileDesiredAudioAction(
            desired = desire(ordinal),
            activeFileId = 1,
            catalog = listOf(main, commentary),
            mounted = remux,
            selectedOrdinal = 0,
            planAudioOrdinal = 0,
            delivery = PlaybackDelivery.SERVER_REMUX_PROGRESSIVE,
        )

        assertEquals(AudioReconcileAction.None, reconcileRemux(1))
        assertEquals(AudioReconcileAction.Confirm, reconcileRemux(0))
    }

    @Test
    fun originalFileRequiresMountedIdentityBeforeConfirmingThePlanSelection() {
        val transcodedLookingSnapshot = listOf(
            MountedAudioTrack(0, null, "audio/mp4a-latm", 2, null),
        )
        val desired = desire(0)
        val action = reconcile(
            desired = desired,
            mountedTracks = transcodedLookingSnapshot,
            selectedOrdinal = 0,
            planAudioOrdinal = 0,
            requiresMountedIdentity = true,
        )

        assertEquals(AudioReconcileAction.None, action)
        assertTrue(
            shouldVerifyOriginalAudioSelection(
                desired = desired,
                delivery = PlaybackDelivery.ORIGINAL_HTTP,
                planAudioOrdinal = 0,
                mounted = transcodedLookingSnapshot,
                action = action,
            ),
        )
        assertFalse(
            shouldVerifyOriginalAudioSelection(
                desired = desired,
                delivery = PlaybackDelivery.SERVER_REMUX_HLS,
                planAudioOrdinal = 0,
                mounted = transcodedLookingSnapshot,
                action = action,
            ),
        )
    }

    /**
     * Media3 normalizes every mounted language to ISO 639-1 while the catalog
     * carries ffprobe's 639-2 code. A byte-identical original mount must not
     * look like it is missing its own track just because the alias table did
     * not know the language, or because a JOC mount is named apart from the
     * E-AC-3 family the catalog gives.
     */
    @Test
    fun originalFileConfirmsAnIso6392CatalogRowAgainstMedia3sIso6391Mount() {
        val catalog = listOf(
            AudioTrack(codec = "aac", channels = 2, language = "eng", title = "English"),
            AudioTrack(codec = "eac3", channels = 6, language = "ita", title = "Italiano"),
        )
        val mountedTracks = listOf(
            MountedAudioTrack(0, "en", "audio/mp4a-latm", 2, "English"),
            MountedAudioTrack(1, "it", "audio/eac3-joc", 6, "Italiano"),
        )
        val action = reconcileDesiredAudioAction(
            desired = desire(1),
            activeFileId = 1,
            catalog = catalog,
            mounted = mountedTracks,
            selectedOrdinal = 1,
            planAudioOrdinal = 1,
            requiresMountedIdentity = true,
        )
        assertEquals(AudioReconcileAction.Confirm, action)
    }

    /** Untitled main mix and commentary: identity ties, but an original mount is positional. */
    @Test
    fun originalFileFallsBackToPositionWhenIdentityTiesOnAFullInventory() {
        val catalog = listOf(
            AudioTrack(codec = "aac", channels = 2, language = "eng"),
            AudioTrack(codec = "aac", channels = 2, language = "eng"),
        )
        val mountedTracks = listOf(
            MountedAudioTrack(0, "en", "audio/mp4a-latm", 2, null),
            MountedAudioTrack(1, "en", "audio/mp4a-latm", 2, null),
        )
        val confirmed = reconcileDesiredAudioAction(
            desired = desire(1),
            activeFileId = 1,
            catalog = catalog,
            mounted = mountedTracks,
            selectedOrdinal = 1,
            planAudioOrdinal = 1,
            requiresMountedIdentity = true,
        )
        assertEquals(AudioReconcileAction.Confirm, confirmed)

        val apply = reconcileDesiredAudioAction(
            desired = desire(1),
            activeFileId = 1,
            catalog = catalog,
            mounted = mountedTracks,
            selectedOrdinal = 0,
            planAudioOrdinal = 1,
            requiresMountedIdentity = true,
        )
        assertEquals(AudioReconcileAction.Apply(1), apply)
    }

    /** Position is not evidence when the inventories differ or a stated field disagrees. */
    @Test
    fun positionalFallbackRefusesPartialOrContradictoryMounts() {
        val catalog = listOf(
            AudioTrack(codec = "aac", channels = 2, language = "eng"),
            AudioTrack(codec = "dts", channels = 6, language = "ita"),
        )
        val partial = listOf(MountedAudioTrack(0, "en", "audio/mp4a-latm", 2, null))
        assertEquals(
            AudioReconcileAction.None,
            reconcileDesiredAudioAction(
                desired = desire(1), activeFileId = 1, catalog = catalog, mounted = partial,
                selectedOrdinal = 0, planAudioOrdinal = 1, requiresMountedIdentity = true,
            ),
        )
        val contradictory = listOf(
            MountedAudioTrack(0, "en", "audio/mp4a-latm", 2, null),
            MountedAudioTrack(1, "en", "audio/mp4a-latm", 2, null),
        )
        assertEquals(
            AudioReconcileAction.None,
            reconcileDesiredAudioAction(
                desired = desire(1), activeFileId = 1, catalog = catalog, mounted = contradictory,
                selectedOrdinal = 1, planAudioOrdinal = 1, requiresMountedIdentity = true,
            ),
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun verificationDeadlineDoesNotSlideOrRearmAfterExpiry() = runTest {
        val expired = mutableListOf<Long>()
        val watchdog = AudioSelectionWatchdog(
            scope = this,
            timeoutMs = 1_000,
            onExpired = expired::add,
        )

        watchdog.arm(7)
        advanceTimeBy(500)
        watchdog.arm(7)
        advanceTimeBy(499)
        runCurrent()
        assertEquals(emptyList(), expired)

        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(7L), expired)

        watchdog.arm(7)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf(7L), expired)
        watchdog.reset()
    }

    /**
     * Main mix and commentary share language and codec. Resolving against a
     * one-element list let them confirm each other, because the matcher stops
     * as soon as one candidate remains.
     */
    @Test
    fun commentaryDoesNotConfirmTheMainMix() {
        val withCommentary = listOf(
            AudioTrack(codec = "aac", channels = 2, language = "en", title = "Main", isDefault = true),
            AudioTrack(codec = "aac", channels = 2, language = "en", title = "Director Commentary"),
        )
        val mountedBoth = listOf(
            MountedAudioTrack(0, "en", "audio/mp4a-latm", 2, "Director Commentary"),
            MountedAudioTrack(1, "en", "audio/mp4a-latm", 2, "Main"),
        )

        // Wanting Main while Commentary is selected must not confirm.
        val action = reconcileDesiredAudioAction(
            desired = DesiredAudio(1L, catalogOrdinal = 0, explicit = true, fileId = 1),
            activeFileId = 1,
            catalog = withCommentary,
            mounted = mountedBoth,
            selectedOrdinal = 0,
            planAudioOrdinal = null,
        )
        assertEquals(AudioReconcileAction.Apply(1), action)
    }
}
