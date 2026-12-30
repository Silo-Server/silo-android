package org.siloserver.silo.companion

import org.siloserver.silo.model.companion.RecapBullet
import org.siloserver.silo.model.companion.RecapRange
import org.siloserver.silo.model.companion.RecapSection
import org.siloserver.silo.model.companion.RecapState

/** What a recap shows in place of text, or beside it. */
enum class RecapStatus {
    /** Not opened yet. */
    Closed,

    /** Being read, asked for or written. */
    Preparing,
    Ready,

    /** Nothing to recap; see [RecapView.emptyReason]. */
    Empty,

    /** Could not be written; [RecapView.canRetry] says whether the viewer may ask again. */
    Failed,
    Off,
}

/** How the text on screen relates to the language it was written in. */
sealed interface RecapTranslationView {
    /** Both the original and the translation are there to choose from. */
    val canSwitch: Boolean get() = this is Translated || this == Original

    /** The text is the original while its translation is written. */
    data object Translating : RecapTranslationView

    /** The text is the original, because it could not be translated. */
    data object Failed : RecapTranslationView

    /** The text is a translation from [language]. */
    data class Translated(val language: String, val originalFailed: Boolean) : RecapTranslationView

    /** The viewer asked for the text as written. */
    data object Original : RecapTranslationView
}

/** One recap as a screen draws it. */
data class RecapView(
    val status: RecapStatus = RecapStatus.Closed,
    /** The text to read. It can stand beside [RecapStatus.Preparing] or Failed, when it covers an earlier point. */
    val bullets: List<RecapBullet> = emptyList(),
    val emptyReason: String? = null,
    val canRetry: Boolean = false,
    val range: RecapRange? = null,
    /** On So far: the point [bullets] cover. */
    val upToSeconds: Int? = null,
    val translation: RecapTranslationView? = null,
)

/**
 * One recap's text and standing, from the reads that arrive to what may be
 * shown. Text the viewer is on never changes under them: while [busy], newer
 * text waits until they leave the rows. What the viewer asks for by name, the
 * original or the translation, shows at once.
 */
internal class RecapSlot(private val events: Boolean = false) {
    private var latest: RecapSection? = null
    private var shown: RecapSection? = null
    private var original: RecapSection? = null
    private var wantsOriginal = false
    private var originalFailed = false
    private var translationFailed = false
    private var failure: RecapFailure? = null
    private var failedLanguage: String? = null
    private var retryAllowed = false
    private var opened = false

    val section: RecapSection? get() = latest
    val asksOriginal: Boolean get() = wantsOriginal
    val hasOriginal: Boolean get() = original != null

    /** The text on screen is a translation whose original has not been read yet. */
    val lacksOriginal: Boolean
        get() = original == null && !originalFailed && shown?.translation != null && !shown?.text().isNullOrEmpty()
    /** The recap, or its translation, waits for Try again. */
    val hasFailed: Boolean get() = failure != null || translationFailed

    /** There is text to read. A closed Last season is ready without it. */
    val hasText: Boolean get() = !shown?.text().isNullOrEmpty()
    val shownUpTo: Int? get() = shown?.upToSeconds
    val latestUpTo: Int? get() = latest?.upToSeconds
    val retryAfterSeconds: Int? get() = (failure as? RecapFailure.Failed)?.retryAfterSeconds

    private fun RecapSection.text(): List<RecapBullet> = if (this@RecapSlot.events) events else bullets

    /** Whether this has text for the same point and episodes as [other]. */
    private fun RecapSection.isOf(other: RecapSection?): Boolean = text().isNotEmpty() && upToSeconds == other?.upToSeconds &&
        text().mapTo(mutableSetOf()) { it.episode?.id } == other?.text()?.mapTo(mutableSetOf()) { it.episode?.id }

    /** Recaps are off. Stored text stays, though no newer one is on its way. */
    fun turnOff(failure: RecapFailure.Off) {
        when {
            !hasText -> fail(failure)
            latest?.status != RecapState.Ready -> fail(RecapFailure.Failed(retryAfterSeconds = null))
            latest?.translation.need() != RecapNeed.Nothing -> failTranslation()
        }
    }

    /** The viewer opened the recap: it is asked for from here on. */
    fun open() {
        opened = true
        failure = null
        translationFailed = false
        retryAllowed = false
    }

    /** It is asked for once more under the same action, so an earlier failure is over. False when there was none. */
    fun reopen(): Boolean = hasFailed.also { if (it) open() }

    fun close() {
        opened = false
    }

    fun clear() {
        latest = null
        shown = null
        original = null
        wantsOriginal = false
        originalFailed = false
        translationFailed = false
        failure = null
        retryAllowed = false
    }

    fun receive(section: RecapSection?, busy: Boolean) {
        latest = section
        val inNewLanguage = (section?.status == RecapState.Preparing || section?.status == RecapState.Failed) &&
            section.language != null && failedLanguage != null && section.language != failedLanguage
        // Somebody wrote it after all, or has turned to another language, where it can fail anew.
        if ((section?.status == RecapState.Ready || inNewLanguage) && failure is RecapFailure.Failed) failure = null
        if (!busy || shown?.text().isNullOrEmpty()) settle()
    }

    /** The text that waits for the viewer to leave the rows must not show after all. */
    fun dropWaiting() {
        latest = shown
    }

    /** The viewer left the rows: the newest text may take their place. */
    fun settle() {
        // A new recap has a new original, and one that is gone has none. While that is on its way, the text it is for tells.
        if (latest?.isOf(original ?: shown) != true) dropOriginal()
        shown = latest
    }

    /** False when it had failed already: the first failure's wait for Try again stands. */
    fun fail(failure: RecapFailure): Boolean {
        if (this.failure != null && failure is RecapFailure.Failed) return false
        this.failure = failure
        failedLanguage = latest?.language
        // An earlier failure's wait can have ended meanwhile. This one has its own.
        retryAllowed = false
        return true
    }

    fun failTranslation() {
        translationFailed = true
    }

    fun allowRetry() {
        retryAllowed = true
    }

    /** Asking reads the original again: what the viewer may see can have changed since it was last shown. */
    fun askOriginal(asked: Boolean) {
        settle()
        wantsOriginal = asked
        original = null
        originalFailed = false
    }

    fun receiveOriginal(section: RecapSection?) {
        if (!section?.text().isNullOrEmpty()) {
            original = section
        } else {
            failOriginal()
        }
    }

    fun failOriginal() {
        wantsOriginal = false
        originalFailed = true
    }

    private fun dropOriginal() {
        original = null
        wantsOriginal = false
        originalFailed = false
    }

    fun view(): RecapView {
        val current = latest
        val showsOriginal = wantsOriginal && original != null
        val text = (if (showsOriginal) original else shown)?.text().orEmpty()
        val status = when {
            !opened -> RecapStatus.Closed
            failure is RecapFailure.Off -> RecapStatus.Off
            failure != null -> RecapStatus.Failed
            current == null -> RecapStatus.Preparing
            else -> when (current.status) {
                // A closed Last season is ready without its text, which arrives once it is opened.
                RecapState.Ready -> if (text.isEmpty()) RecapStatus.Preparing else RecapStatus.Ready
                RecapState.Empty -> RecapStatus.Empty
                RecapState.Off -> RecapStatus.Off
                RecapState.NotStarted, RecapState.Preparing, RecapState.Failed -> RecapStatus.Preparing
            }
        }
        return RecapView(
            status = status,
            bullets = if (status == RecapStatus.Off || status == RecapStatus.Closed) emptyList() else text,
            emptyReason = current?.reason,
            canRetry = retryAllowed && failure != null,
            range = current?.range,
            upToSeconds = shown?.upToSeconds,
            translation = shown?.takeIf { text.isNotEmpty() }?.let { translationOf(it, showsOriginal) },
        )
    }

    private fun translationOf(section: RecapSection, showsOriginal: Boolean): RecapTranslationView? {
        val translation = section.translation ?: return null
        return when {
            showsOriginal -> RecapTranslationView.Original
            translation.status == RecapState.Ready ->
                RecapTranslationView.Translated(section.language.orEmpty(), originalFailed)
            translationFailed || translation.status == RecapState.Failed -> RecapTranslationView.Failed
            else -> RecapTranslationView.Translating
        }
    }
}
