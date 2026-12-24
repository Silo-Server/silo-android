package org.siloserver.silo.metadata

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import org.siloserver.silo.network.ApiResult
import org.siloserver.silo.network.AuthScopeSnapshot
import org.siloserver.silo.repository.MetadataAiRepository

enum class DescriptionTranslationPhase {
    Idle,
    Translating,
    Failed,
}

/**
 * Viewer-facing description translation, mirroring silo-apple's
 * DescriptionTranslationCoordinator: fire the 202 translate request, then
 * re-fetch item detail on a bounded backoff until the server clears
 * `pending_translation_language` (there is no job-status endpoint for the
 * on-view flow). One translation at a time; `auto` mode fires once per
 * (contentId, targetLanguage) via the latch helpers.
 */
class DescriptionTranslationController(
    private val repository: MetadataAiRepository,
    // Injected so tests run without real delays; production passes delay(...).
    private val delayMs: suspend (Long) -> Unit,
) {
    private val _phase = MutableStateFlow(DescriptionTranslationPhase.Idle)
    val phase: StateFlow<DescriptionTranslationPhase> = _phase.asStateFlow()

    private val _runningContentId = MutableStateFlow<String?>(null)

    /**
     * The item whose translation [phase] describes, so a surface that switches
     * items (the TV focus marquee) never shows one item's progress on another.
     * Kept after a failure so the failed item can offer a retry.
     */
    val runningContentId: StateFlow<String?> = _runningContentId.asStateFlow()

    private val _translatingContentId = MutableStateFlow<String?>(null)

    /** The item being translated right now; null once the translation ends in any way. */
    val translatingContentId: StateFlow<String?> = _translatingContentId.asStateFlow()

    private val autoFired = mutableSetOf<String>()

    private class Run(val contentId: String, val targetLanguage: String, val asked: Boolean, val job: Job) {
        var owner: AuthScopeSnapshot? = null
    }

    /** The newest [translate] call until it ends. The next one cancels it. */
    private var current: Run? = null

    /** What [stop] ended although the viewer had asked for it. */
    private var interrupted: Run? = null

    /** Counts [stop] calls, so [takeInterrupted] notices one made while it waits. */
    private var stops = 0

    /**
     * Asks for the translation and reads until it lands. A job that outlasts
     * the 45 seconds of status counts as failed, but this keeps reading
     * quietly for five more minutes, as the web and Apple clients do: a season
     * job also translates its episodes and often takes longer. Another call
     * replaces that quiet part, or a translation of the same item into a
     * language the profile no longer uses. [stop], or cancelling the caller,
     * ends every read.
     *
     * @param refetchPendingLanguage re-fetches item detail and returns the
     *   current `pending_translation_language`; null means the translation
     *   landed (the refetch has already delivered the new overview), and
     *   another language that this one is no longer wanted.
     * @param onTranslated invoked once the pending language clears.
     * @param onPoll invoked on every poll tick before the refetch, for data
     *   the job also changes but the detail does not carry (a season job
     *   translates its episodes, so the episode list refreshes here).
     * @param onQuiet invoked when the status ends and the quiet reads begin,
     *   for work that waits for this translation.
     * @param asked the viewer pressed Translate, so [takeInterrupted] reports
     *   it after a [stop].
     */
    suspend fun translate(
        contentId: String,
        targetLanguage: String,
        refetchPendingLanguage: suspend (AuthScopeSnapshot?) -> String?,
        onTranslated: suspend () -> Unit,
        onPoll: suspend (AuthScopeSnapshot?) -> Unit = {},
        onQuiet: suspend () -> Unit = {},
        asked: Boolean = false,
    ) {
        if (isBusyFor(contentId, targetLanguage)) return
        // Also ends a quiet read in flight, whose older answer could land after this one's.
        stop()
        val run = Run(contentId, targetLanguage, asked, currentCoroutineContext().job)
        current = run
        interrupted = null
        _runningContentId.value = contentId
        _translatingContentId.value = contentId
        _phase.value = DescriptionTranslationPhase.Translating

        fun end(phase: DescriptionTranslationPhase) {
            if (run !== current) return
            _phase.value = phase
            _translatingContentId.value = null
        }

        try {
            val owner = repository.captureAuthority()
            run.owner = owner

            /** Whether reading is over: nothing is left to wait for, the account or profile changed, or a newer call took over. */
            suspend fun read(): Boolean {
                if (run !== current) return true
                if (repository.isCurrent(owner)) {
                    onPoll(owner)
                    val pending = if (repository.isCurrent(owner)) refetchPendingLanguage(owner) else null
                    if (run !== current) return true
                    if (repository.isCurrent(owner)) {
                        if (pending == targetLanguage) return false
                        end(DescriptionTranslationPhase.Idle)
                        if (pending == null) onTranslated() else releaseAutoFire(run)
                        return true
                    }
                }
                end(DescriptionTranslationPhase.Failed)
                return true
            }

            if (!repository.isCurrent(owner)) return end(DescriptionTranslationPhase.Failed)
            when (val result = repository.translateDescription(contentId, targetLanguage, owner)) {
                is ApiResult.Success -> {
                    // 202 can reuse a failed job for fifteen minutes. It does
                    // not prove another execution started or text is ready.
                    if (result.data.status in setOf("failed", "canceled")) return end(DescriptionTranslationPhase.Failed)
                }
                is ApiResult.Error, is ApiResult.NetworkError -> {
                    // Also the answer when nothing is missing any more, because
                    // another page's job finished: one read shows whether it did.
                    if (!read()) end(DescriptionTranslationPhase.Failed)
                    return
                }
            }
            for (backoffSeconds in POLL_BACKOFF_SECONDS) {
                delayMs(backoffSeconds * 1_000L)
                if (read()) return
            }
            end(DescriptionTranslationPhase.Failed)
            onQuiet()
            repeat(QUIET_READS) {
                delayMs(QUIET_INTERVAL_SECONDS * 1_000L)
                if (read()) return
            }
        } catch (e: CancellationException) {
            if (run === current) stop()
            throw e
        } catch (_: Exception) {
            // A throwing refetch/onTranslated must not strand the phase at
            // Translating forever (resetFailure only clears Failed).
            end(DescriptionTranslationPhase.Failed)
        } finally {
            if (run === current) current = null
        }
    }

    /**
     * The page was left: every read ends at once, and an automatic translation
     * may start again. One the viewer asked for is kept for [takeInterrupted].
     */
    fun stop() {
        stops++
        val run = current ?: return
        current = null
        releaseAutoFire(run)
        if (run.asked) interrupted = run
        _phase.value = DescriptionTranslationPhase.Idle
        _translatingContentId.value = null
        run.job.cancel()
    }

    /**
     * Whether the viewer asked for this translation, as the same profile, and
     * left the page before it ended. True once, for the return to ask again.
     */
    suspend fun takeInterrupted(contentId: String, targetLanguage: String?): Boolean {
        val run = interrupted ?: return false
        val stopsBefore = stops
        val ownerIsCurrent = repository.isCurrent(run.owner)
        // Left again during that check, or a newer call took over: start nothing now.
        if (stops != stopsBefore || interrupted !== run) return false
        interrupted = null
        return run.contentId == contentId && run.targetLanguage == targetLanguage && ownerIsCurrent
    }

    /** Whether a running translation keeps this one from starting: any but the same item's into another language. */
    private fun isBusyFor(contentId: String, targetLanguage: String): Boolean {
        if (_phase.value != DescriptionTranslationPhase.Translating) return false
        return current?.let { it.contentId == contentId && it.targetLanguage != targetLanguage } != true
    }

    private var deferredAuto = false

    /**
     * `auto` on-view mode: claim (content, language) for a translation that
     * will start now. Returns false without claiming when it already fired, or
     * while another translation runs — that one would make [translate] a no-op
     * and the claim would block every later try. In the busy case
     * [takeDeferredAuto] reports it, so the caller tries again once the
     * running translation ends.
     */
    fun claimAutoFire(contentId: String, targetLanguage: String): Boolean {
        if (isBusyFor(contentId, targetLanguage)) {
            deferredAuto = true
            return false
        }
        if (!shouldAutoFire(contentId, targetLanguage)) return false
        markAutoFired(contentId, targetLanguage)
        return true
    }

    /** True once, after an auto claim was refused because a translation was running. */
    fun takeDeferredAuto(): Boolean = deferredAuto.also { deferredAuto = false }

    /** `auto` on-view mode: fire at most once per (content, language) per session. */
    fun shouldAutoFire(contentId: String, targetLanguage: String): Boolean =
        autoKey(contentId, targetLanguage) !in autoFired

    fun markAutoFired(contentId: String, targetLanguage: String) {
        autoFired += autoKey(contentId, targetLanguage)
    }

    private fun releaseAutoFire(run: Run) {
        autoFired -= autoKey(run.contentId, run.targetLanguage)
    }

    private fun autoKey(contentId: String, targetLanguage: String) = "$contentId|$targetLanguage"

    fun resetFailure() {
        if (_phase.value == DescriptionTranslationPhase.Failed) {
            _phase.value = DescriptionTranslationPhase.Idle
        }
    }

    private companion object {
        // Apple DescriptionTranslationCoordinator's opening backoff, held at
        // 5s to the web client's 45s budget: a season job also translates its
        // episodes before the season's pending language clears.
        val POLL_BACKOFF_SECONDS = listOf(1L, 2L, 3L, 4L, 5L, 5L, 5L, 5L, 5L, 5L, 5L)

        // Then every 10 seconds for five minutes, as web and Apple.
        const val QUIET_READS = 30
        const val QUIET_INTERVAL_SECONDS = 10L
    }
}
