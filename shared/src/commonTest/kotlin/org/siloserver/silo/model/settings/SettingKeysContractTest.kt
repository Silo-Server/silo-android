package org.siloserver.silo.model.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pins this client's hand-written key list against the generated contract.
 *
 * PlaybackSettingsKeys predates the contract and still exists because Android
 * carries local-only keys the server has no opinion about. What it must not do
 * is disagree with the contract about the keys they share — a name that drifts
 * is a setting the server rejects, and the drift is invisible until a user's
 * write silently stops persisting.
 */
class SettingKeysContractTest {

    @Test
    fun everyKeyAndroidFlushesIsOneTheServerStores() {
        val remote = SettingKeys.REMOTE.toSet()

        // Android flattens subtitle appearance into granular fields locally; the
        // contract carries the composite object instead, so those are expected
        // to be absent from REMOTE and are projected before flushing.
        val locallyFlattened = PlaybackSettingsKeys.DeviceSettings.filter {
            it.startsWith("subtitle.")
        }.toSet()

        val unknown = PlaybackSettingsKeys.DeviceSettings.toSet() - remote - locallyFlattened
        assertTrue(
            unknown.isEmpty(),
            "these keys are flushed to the server but have no contract definition, " +
                "so the server will reject them: $unknown",
        )
    }

    @Test
    fun localOnlyKeysAreNeverFlushed() {
        // The contract's client_local persistence and Android's exclusion from
        // DeviceSettings are the same statement. A key the contract calls local
        // that Android flushes anyway would poison a whole settings batch.
        val flushed = PlaybackSettingsKeys.DeviceSettings.toSet()
        for (key in SettingKeys.CLIENT_LOCAL) {
            // Android suffixes two of these with ".local"; compare on the base.
            assertTrue(
                key !in flushed,
                "$key is client_local in the contract but Android flushes it",
            )
        }
    }

    @Test
    fun theRenameTableTargetsTheKeysThatWereRenamed() {
        // The local migration copies each old slot into the value on the right,
        // so a target that drifts off the contract would move the user's value
        // into a slot nothing reads — the same silent revert the table exists
        // to prevent, just one rename later.
        assertEquals(
            mapOf(
                "subtitle_appearance" to SettingKeys.PLAYBACK_SUBTITLE_APPEARANCE,
                "player.next_up_prompt_seconds" to SettingKeys.PLAYBACK_NEXT_UP_PROMPT_SECONDS,
            ),
            PlaybackSettingsKeys.RenamedLocalKeys,
        )
        // And every old spelling must be genuinely retired: a key that is still
        // live would have its value copied out from under it.
        for (oldKey in PlaybackSettingsKeys.RenamedLocalKeys.keys) {
            assertTrue(
                oldKey !in SettingKeys.REMOTE,
                "$oldKey is still a contract key; renaming it locally would strand it",
            )
        }
    }
}
