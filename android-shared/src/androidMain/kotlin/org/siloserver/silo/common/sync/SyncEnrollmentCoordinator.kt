package org.siloserver.silo.common.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class EnrollmentStep { Choosing, Enrolling, Resolving, Backup, Completed, Dismissed }
enum class MembershipOutcome { Enrolled, RequiresPin, Renew, Conflict, Denied, Disabled, Changed, Unavailable }
enum class EnrollmentFailure { Retry, Capacity, Unsupported, ServerKeyChanged, Changed }

internal fun Exception.enrollmentFailure() = when (this) {
    is SyncListFull -> EnrollmentFailure.Capacity
    is UnsupportedListFormat -> EnrollmentFailure.Unsupported
    is SyncPinMismatch -> EnrollmentFailure.ServerKeyChanged
    is SyncReviewChanged -> EnrollmentFailure.Changed
    else -> EnrollmentFailure.Retry
}

class EnrollmentMember internal constructor(
    val account: SyncAccount,
    internal val login: EnrollmentLogin,
    internal val join: String,
    internal val list: EnrollmentList,
)

@ConsistentCopyVisibility
data class EnrollmentResult internal constructor(
    val membership: MembershipOutcome,
    val member: EnrollmentMember? = null,
    val profiles: EnrollmentProfileOutcome? = null,
    val failure: EnrollmentFailure? = null,
    internal val pinProfile: String? = null,
    val wrongPin: Boolean = false,
    val needsPinForConflict: Boolean = false,
    internal val conflict: EnrollmentConflict? = null,
) {
    val resolved get() = member != null && (profiles == EnrollmentProfileOutcome.Synced || profiles == EnrollmentProfileOutcome.Separate)
}

@ConsistentCopyVisibility
data class EnrollmentProgress internal constructor(
    val step: EnrollmentStep = EnrollmentStep.Choosing,
    val selected: Set<String>,
    val syncProfiles: Boolean = true,
    val results: Map<String, EnrollmentResult> = emptyMap(),
    val activationFailure: EnrollmentFailure? = null,
    val enabledHere: Boolean = false,
    val current: EnrollmentRow? = null,
    val completed: Int = 0,
    val total: Int = 0,
)

internal class EnrollmentActions(
    val enroll: suspend (EnrollmentLogin, String?, String?, EnrollmentConflict?, ReviewIdentity) -> EnrollmentMember,
    val enable: suspend () -> Unit,
    val enabled: () -> Boolean,
    val profiles: suspend (EnrollmentMember, Boolean, Boolean, String?) -> EnrollmentProfileOutcome,
    val committed: (String) -> EnrollmentMember? = { null },
)

/** Keep only reviewed login identities and membership joins across a renewal. PINs and
 * credentials are never part of the progress state or Android saved instance state. */
class SyncEnrollmentCoordinator internal constructor(
    val rows: List<EnrollmentRow>,
    private val logins: MutableMap<String, EnrollmentLogin>,
    val initiallyEnabled: Boolean,
    val hadLocalAccounts: Boolean,
    private val actions: EnrollmentActions,
) {
    private val progress = MutableStateFlow(EnrollmentProgress(selected = logins.keys.toSet()))
    val state = progress.asStateFlow()
    private var current: EnrollmentProgress
        get() = progress.value
        set(value) { progress.value = value }

    fun select(row: EnrollmentRow, include: Boolean) {
        if (current.step != EnrollmentStep.Choosing || row.id !in logins || current.results[row.id]?.member != null) return
        current = current.copy(selected = if (include) current.selected + row.id else current.selected - row.id)
    }

    fun useProfiles(enabled: Boolean) {
        if (current.step == EnrollmentStep.Choosing) current = current.copy(syncProfiles = enabled)
    }

    private fun record(id: String, result: EnrollmentResult) {
        current = current.copy(results = current.results + (id to result))
    }

    internal fun renewal(row: EnrollmentRow): EnrollmentLogin {
        check(current.step == EnrollmentStep.Resolving && current.results[row.id]?.membership == MembershipOutcome.Renew)
        return logins.getValue(row.id)
    }

    internal fun resumed(previous: EnrollmentLogin, renewed: EnrollmentLogin) {
        val id = previous.account
        if (logins[id]?.matches(previous) != true || !previous.matches(renewed, renewed = true) ||
            current.results[id]?.membership != MembershipOutcome.Renew || current.step != EnrollmentStep.Resolving) {
            throw SyncReviewChanged()
        }
        logins[id] = renewed
        // Ask for consent again for the renewed login. Keep other attempts and the
        // original profile preference, including committed but undelivered choices.
        current = current.copy(step = EnrollmentStep.Choosing, results = current.results - id)
    }

    suspend fun start(review: ReviewIdentity) {
        if (current.step != EnrollmentStep.Choosing || current.selected.isEmpty() && (initiallyEnabled || !hadLocalAccounts)) return
        val pending = rows.filter { it.id in current.selected && current.results[it.id]?.member == null }
        perform(pending, null, false, review)
    }

    suspend fun retry(row: EnrollmentRow, pin: String? = null, replace: Boolean = false, review: ReviewIdentity) {
        if (current.step != EnrollmentStep.Resolving || row.id !in current.selected) return
        val previous = current.results[row.id] ?: return
        if (previous.resolved || replace != (previous.conflict != null)) return
        perform(listOf(row), pin, replace, review)
    }

    suspend fun retryActivation() {
        if (current.step != EnrollmentStep.Resolving || current.activationFailure == null) return
        perform(emptyList(), null, false) { IdentityChoice.Cancel }
    }

    private suspend fun perform(attempts: List<EnrollmentRow>, pin: String?, replace: Boolean, review: ReviewIdentity) {
        val retryId = attempts.singleOrNull()?.id
        val profileRetry = retryId?.let { current.results[it]?.member } != null
        current = current.copy(step = EnrollmentStep.Enrolling, completed = 0, total = attempts.size, activationFailure = null)
        try {
            for (row in attempts) {
                currentCoroutineContext().ensureActive()
                current = current.copy(current = row)
                if (!profileRetry) attempt(row.id, pin, replace, review)
                current = current.copy(completed = current.completed + 1)
            }
            current = current.copy(current = null)
            currentCoroutineContext().ensureActive()
            if (!initiallyEnabled && !current.enabledHere) {
                if (!hadLocalAccounts && current.results.values.none { it.member != null }) return
                try {
                    actions.enable()
                    if (!actions.enabled()) throw SyncReviewChanged()
                    current = current.copy(enabledHere = true)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (failure: Exception) {
                    current = current.copy(activationFailure = failure.enrollmentFailure())
                    return
                }
            }
            for (row in rows) {
                val result = current.results[row.id] ?: continue
                val member = result.member ?: continue
                val retry = row.id == retryId && profileRetry
                if (result.profiles != null && !retry) continue
                currentCoroutineContext().ensureActive()
                current = current.copy(current = row)
                val updated = try {
                    val outcome = actions.profiles(member, current.syncProfiles, retry, pin.takeIf { row.id == retryId })
                    result.copy(profiles = outcome)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: SyncReviewChanged) {
                    EnrollmentResult(MembershipOutcome.Changed)
                } catch (_: Exception) {
                    result.copy(profiles = EnrollmentProfileOutcome.Unavailable)
                }
                record(row.id, updated)
            }
        } finally {
            // An Android lifecycle cancellation can race the successful vault write.
            // Keep any actionable prior error, and never enroll committed rows twice.
            if (!initiallyEnabled && actions.enabled()) current = current.copy(enabledHere = true)
            for (id in current.selected) {
                val result = current.results[id]
                if (result == null) record(id, EnrollmentResult(MembershipOutcome.Unavailable))
                else if (result.member != null && result.profiles == null && (initiallyEnabled || current.enabledHere)) {
                    record(id, result.copy(profiles = EnrollmentProfileOutcome.Unavailable))
                }
            }
            if (!initiallyEnabled && !current.enabledHere && current.activationFailure == null &&
                (hadLocalAccounts || current.results.values.any { it.member != null })) {
                current = current.copy(activationFailure = EnrollmentFailure.Retry)
            }
            settle()
        }
    }

    private suspend fun attempt(id: String, pin: String?, replace: Boolean, review: ReviewIdentity) {
        val previous = current.results[id]
        val result = try {
            val target = logins.getValue(id)
            val member = actions.enroll(target, previous?.pinProfile, pin, previous?.conflict.takeIf { replace }, review)
            EnrollmentResult(MembershipOutcome.Enrolled, member)
        } catch (cancel: CancellationException) {
            // The vault may have committed before the return to the UI dispatcher.
            actions.committed(id)?.let { record(id, EnrollmentResult(MembershipOutcome.Enrolled, it)) }
            throw cancel
        } catch (problem: EnrollmentPinRequired) {
            EnrollmentResult(MembershipOutcome.RequiresPin, pinProfile = problem.profile, wrongPin = problem.wrong)
        } catch (problem: EnrollmentConflict) {
            EnrollmentResult(MembershipOutcome.Conflict, pinProfile = previous?.pinProfile,
                needsPinForConflict = previous?.pinProfile != null, conflict = problem)
        } catch (problem: EnrollmentRefused) {
            EnrollmentResult(when {
                problem.signInAgain -> MembershipOutcome.Renew
                problem.disabled -> MembershipOutcome.Disabled
                else -> MembershipOutcome.Denied
            })
        } catch (_: SyncReviewChanged) {
            EnrollmentResult(MembershipOutcome.Changed)
        } catch (_: IdentityDeclined) {
            EnrollmentResult(MembershipOutcome.Changed)
        } catch (problem: SyncProblem) {
            EnrollmentResult(when (problem.status) {
                401 -> MembershipOutcome.Renew
                403 -> MembershipOutcome.Denied
                else -> MembershipOutcome.Unavailable
            })
        } catch (failure: Exception) {
            EnrollmentResult(MembershipOutcome.Unavailable, failure = failure.enrollmentFailure())
        }
        record(id, result)
    }

    fun reviewed(member: EnrollmentMember, outcome: EnrollmentProfileOutcome) {
        val id = member.login.account
        val result = current.results[id] ?: return
        if (current.step != EnrollmentStep.Resolving || result.member !== member) return
        record(id, result.copy(profiles = outcome))
        settle()
    }

    private fun settle() {
        val unresolved = current.activationFailure != null || current.selected.any { current.results[it]?.resolved != true }
        current = current.copy(current = null, step = when {
            unresolved -> EnrollmentStep.Resolving
            current.enabledHere -> EnrollmentStep.Backup
            else -> EnrollmentStep.Completed
        })
    }

    fun finishResolution() {
        if (current.step != EnrollmentStep.Resolving && current.step != EnrollmentStep.Choosing) return
        current = current.copy(step = if (current.enabledHere) EnrollmentStep.Backup else EnrollmentStep.Dismissed)
    }
}
