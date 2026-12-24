package org.siloserver.silo.model.playback

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.siloserver.silo.model.catalog.AudioTrack

/**
 * The server's row of a series' audio or subtitle choice as a read found it.
 * [choice] is null when the profile has none for the series.
 */
@Serializable
data class SavedTrackChoice<T>(
    val choice: T? = null,
    /** When the server last changed the row, on its own clock. */
    @SerialName("updated_at_ms") val updatedAtMs: Long? = null,
)

/** A track picked in a download, waiting to reach the server. */
@Serializable
data class OfflineTrackPick<T>(
    val choice: T,
    /** On this device's clock. */
    @SerialName("picked_at_ms") val pickedAtMs: Long,
    /** [SavedTrackChoice.updatedAtMs] of the row known when it was made; null when there was none. */
    @SerialName("over_updated_at_ms") val overUpdatedAtMs: Long? = null,
)

/**
 * What this device knows of one series' audio or subtitle choice with no
 * connection: the server's row as last [seen], and a [pick] made since in a
 * download.
 */
@Serializable
data class OfflineTrackChoice<T>(
    val seen: SavedTrackChoice<T>? = null,
    val pick: OfflineTrackPick<T>? = null,
) {
    /** The choice a download starts with, or null to leave it to the profile. */
    val current: T? get() = pick?.choice ?: seen?.choice

    /** A viewer's pick, which replaces an earlier one still waiting. */
    fun picked(choice: T, atMs: Long): OfflineTrackChoice<T> =
        copy(pick = OfflineTrackPick(choice, atMs, overUpdatedAtMs = seen?.updatedAtMs))
}

/**
 * Whether [this] pick may replace [row], read from the server at [serverTimeMs]
 * (its clock) and [readAtMs] (this device's). Another device may have chosen
 * since, and the later of the two choices stands:
 * - no row, or the row the pick was made over, takes the pick;
 * - otherwise the pick must be later than the row, with the pick's time moved
 *   onto the server's clock, so a device with a wrong clock can't win or lose
 *   by it.
 */
fun OfflineTrackPick<*>.replaces(row: SavedTrackChoice<*>, serverTimeMs: Long?, readAtMs: Long): Boolean {
    val rowTime = row.updatedAtMs
    if (row.choice == null || rowTime == null || rowTime == overUpdatedAtMs) return true
    val clockOffset = serverTimeMs?.let { it - readAtMs } ?: 0L
    return pickedAtMs + clockOffset > rowTime
}

/**
 * [this] with a series' subtitle [choice] over it, as the server does it: a
 * blank language or mode keeps what applied without the choice.
 */
fun EffectiveSubtitleFields.withSeriesChoice(choice: SeriesSubtitleChoice?): EffectiveSubtitleFields =
    if (choice == null) this else withPending(PendingSeriesSubtitleChoice(choice))

/**
 * The position in a download's [tracks] a series' audio choice plays, or null
 * to keep the download's default. Only an original download lists the source
 * file's own tracks in order ([sourceOrder]); a converted one reorders them,
 * so there the remembered position means nothing and the language decides.
 *
 * A download lists a track's title and embedded title as one, so both sides
 * are compared that way. That can make two tracks look the same (title
 * `English`, embedded titles `Main` and `Commentary`); the remembered position
 * then tells them apart.
 */
fun SeriesAudioChoice.resolveOnDownload(tracks: List<AudioTrack>, sourceOrder: Boolean): Int? {
    val listed = tracks.map { it.copy(title = it.title.orIfBlank(it.embeddedTitle), embeddedTitle = null) }
    val signature = trackSignature?.let { it.copy(title = it.title.orIfBlank(it.embeddedTitle), embeddedTitle = null) }
    val found = copy(audioTrackIndex = if (sourceOrder) audioTrackIndex else -1, trackSignature = signature)
        .resolveOn(listed) ?: return null
    if (!sourceOrder || signature == null) return found
    val looksTheSame = listed.getOrNull(audioTrackIndex)
        ?.let { it.matchesSignature(signature) && it.language == listed[found].language } == true
    return if (looksTheSame) audioTrackIndex else found
}

private fun String?.orIfBlank(other: String?): String? = this?.takeIf { it.isNotBlank() } ?: other

/**
 * An audio pick at [ordinal] of a download's [tracks], as the server can use
 * it. The download's track list folds titles together, so no signature is
 * sent; null when the track has no language, since nothing could then find it
 * again.
 */
fun offlineAudioChoice(
    tracks: List<AudioTrack>,
    ordinal: Int,
    sourceOrder: Boolean,
): SeriesAudioChoice? {
    val language = serverLanguageTag(tracks.getOrNull(ordinal)?.language) ?: return null
    return SeriesAudioChoice(audioTrackIndex = if (sourceOrder) ordinal else -1, audioLanguage = language)
}

/**
 * [this] choice, made on a download's own subtitle list, as the server can use
 * it: the download's positions and media types mean nothing there. Null for a
 * track with neither a language nor a name.
 */
fun SeriesSubtitleChoice.madeOffline(): SeriesSubtitleChoice? {
    val signature = trackSignature ?: return this
    if (signature.language == null && signature.label == null) return null
    return copy(
        subtitleTrackIndex = -1,
        trackSignature = signature.copy(codec = signature.codec?.takeUnless { '/' in it }),
    )
}
