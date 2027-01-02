package org.siloserver.silo.common.player

import androidx.annotation.StringRes
import org.siloserver.silo.common.R

/** Why playback stopped before the title's end, as Up Next tells the viewer. */
enum class EarlyEndReason(@StringRes val titleRes: Int, @StringRes val textRes: Int) {
    CONNECTION_LOST(R.string.player_notice_connectionLostTitle, R.string.player_notice_connectionLostBeforeEnd),
    DOWNLOAD_INCOMPLETE(R.string.player_notice_downloadIncompleteTitle, R.string.player_notice_downloadEndsEarly),
}
