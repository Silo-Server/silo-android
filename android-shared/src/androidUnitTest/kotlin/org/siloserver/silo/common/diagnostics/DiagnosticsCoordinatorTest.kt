package org.siloserver.silo.common.diagnostics

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.siloserver.silo.model.diagnostics.DiagnosticsAvailabilityStatus
import org.siloserver.silo.model.diagnostics.DiagnosticsArchive
import org.siloserver.silo.model.diagnostics.DiagnosticsConsent
import org.siloserver.silo.model.diagnostics.DiagnosticsConsentMode as ManifestConsentMode
import org.siloserver.silo.model.diagnostics.DiagnosticsDestination
import org.siloserver.silo.model.diagnostics.DiagnosticsDeviceSummary
import org.siloserver.silo.model.diagnostics.DiagnosticsLogCategory
import org.siloserver.silo.model.diagnostics.DiagnosticsLogSummary
import org.siloserver.silo.model.diagnostics.DiagnosticsManifest
import org.siloserver.silo.model.diagnostics.DiagnosticsPlatform
import org.siloserver.silo.model.diagnostics.DiagnosticsReport
import org.siloserver.silo.model.diagnostics.DiagnosticsReportType
import org.siloserver.silo.model.server.AccountEntry
import org.siloserver.silo.network.DefaultIdentityTransitionBarrier
import org.siloserver.silo.network.IdentityTransitionKind
import org.siloserver.silo.network.IdentityTransitionTarget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DiagnosticsCoordinatorTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun profileChangeClosesGateBeforeMutationAndInvalidatesTimedCapture() = runTest {
        val identity = MutableIdentityResolver(ADULT_A)
        val transitions = DefaultIdentityTransitionBarrier()
        val capture = RecordingCaptureController()
        val fixture = fixture(
            identity,
            transitions,
            capture,
            backgroundScope,
            UnconfinedTestDispatcher(testScheduler),
        )
        fixture.coordinator.start()
        fixture.coordinator.refresh()
        fixture.coordinator.startTimedCapture()

        transitions.changing(IdentityTransitionKind.PROFILE_SWITCH) {
            assertTrue(capture.gateClosed)
            identity.current = ADULT_B
        }
        fixture.coordinator.refresh()

        assertEquals(TimedCaptureStatus.INVALIDATED, fixture.coordinator.state.value.timedCapture.status)
        assertTrue(capture.cancelled.isNotEmpty())
        assertTrue(capture.persistentBreadcrumbsEnabled, "the new identity may enable fresh evidence")
    }

    @Test
    fun neverClosesCaptureAndPurgesAllBindingEvidence() = runTest {
        val identity = MutableIdentityResolver(ADULT_A)
        val transitions = DefaultIdentityTransitionBarrier()
        val capture = RecordingCaptureController()
        val fixture = fixture(
            identity,
            transitions,
            capture,
            backgroundScope,
            UnconfinedTestDispatcher(testScheduler),
        )
        fixture.coordinator.start()
        fixture.coordinator.refresh()
        fixture.coordinator.startTimedCapture()
        fixture.evidence.add(ADULT_A.binding)

        fixture.coordinator.setConsent(DiagnosticsConsentMode.NEVER)

        assertEquals(DiagnosticsConsentMode.NEVER, fixture.coordinator.state.value.consent)
        assertFalse(capture.hasPersistentEvidence)
        assertFalse(ADULT_A.binding in fixture.evidence)
        assertEquals(listOf(ADULT_A.binding), fixture.purgedBindings)

        fixture.coordinator.captureNow()
        assertEquals(1, capture.captureNowCalls)
        assertFalse(capture.hasPersistentEvidence)
    }

    @Test
    fun unresolvedProfileSwitchCannotRestoreAnAdultOfflineCache() = runTest {
        val identity = MutableIdentityResolver(ADULT_A)
        val transitions = DefaultIdentityTransitionBarrier()
        val fixture = fixture(
            identity,
            transitions,
            RecordingCaptureController(),
            backgroundScope,
            UnconfinedTestDispatcher(testScheduler),
        )
        fixture.coordinator.start()
        fixture.coordinator.refresh()
        fixture.reports.save(reportCapture(ADULT_A, "adult"))

        transitions.changing(IdentityTransitionKind.PROFILE_SWITCH) {
            identity.current = null
        }
        fixture.coordinator.refresh()

        assertEquals(DiagnosticsAvailabilityUi.OFFLINE, fixture.coordinator.state.value.availability)
        assertFalse(fixture.coordinator.state.value.profileEligible)
        assertTrue(fixture.coordinator.state.value.pending.isEmpty())
    }

    @Test
    fun stalePromptCannotGrantAlwaysForADifferentNoticeVersion() = runTest {
        val identity = MutableIdentityResolver(ADULT_A)
        val fixture = fixture(
            identity,
            DefaultIdentityTransitionBarrier(),
            RecordingCaptureController(),
            backgroundScope,
            UnconfinedTestDispatcher(testScheduler),
        )
        fixture.coordinator.start()
        fixture.coordinator.refresh()

        fixture.coordinator.setConsent(
            DiagnosticsConsentMode.ALWAYS,
            expectedNoticeVersion = ADULT_A.noticeVersion + 1,
        )

        assertEquals(DiagnosticsConsentMode.ASK, fixture.coordinator.state.value.consent)
    }

    @Test
    fun hostedDestinationNeverEnablesAutomaticCrashUploads() = runTest {
        val hosted = ADULT_A.copy(
            binding = DiagnosticsBinding(HOSTED_DIAGNOSTICS_COLLECTOR_ID, "anonymous-hosted-device"),
            profileId = null,
            sourceProfileId = ADULT_A.profileId,
            destinationKind = DiagnosticsDestinationKind.HOSTED,
            retentionDays = HOSTED_DIAGNOSTICS_RETENTION_DAYS,
        )
        val fixture = fixture(
            MutableIdentityResolver(hosted),
            DefaultIdentityTransitionBarrier(),
            RecordingCaptureController(),
            backgroundScope,
            UnconfinedTestDispatcher(testScheduler),
        )
        fixture.coordinator.start()
        fixture.coordinator.refresh()

        fixture.coordinator.setConsent(DiagnosticsConsentMode.ALWAYS)
        fixture.reports.save(reportCapture(hosted, "hosted"))
        fixture.coordinator.refresh()

        assertEquals(DiagnosticsConsentMode.ASK, fixture.coordinator.state.value.consent)
        assertFalse(fixture.coordinator.state.value.allowsAutomaticUpload)
        assertEquals(HOSTED_DIAGNOSTICS_RETENTION_DAYS, fixture.coordinator.state.value.retentionDays)
        assertEquals(
            CAPTURED_AT + PENDING_DIAGNOSTICS_RETENTION_DAYS * 24L * 60 * 60 * 1_000,
            fixture.coordinator.state.value.pending.single().expiresAtEpochMs,
            "local pending evidence expires after seven days even though uploaded reports disclose 30-day retention",
        )
    }

    @Test
    fun cachedHostedCapabilitiesCannotOpenPersistentCaptureGates() = runTest {
        val identity = MutableIdentityResolver(hostedContext()).apply {
            captureAttestationAllowed = false
        }
        val capture = RecordingCaptureController()
        val runtime = RecordingRuntimePublisher()
        val fixture = fixture(
            identity,
            DefaultIdentityTransitionBarrier(),
            capture,
            backgroundScope,
            UnconfinedTestDispatcher(testScheduler),
            runtimePublisher = runtime,
        )

        fixture.coordinator.start()
        fixture.coordinator.refresh()

        assertTrue(identity.captureAttestationCalls > 0)
        assertFalse(runtime.live)
        assertFalse(capture.debugLoggingEnabled)
        assertFalse(capture.persistentBreadcrumbsEnabled)
        assertEquals(DiagnosticsAvailabilityUi.AVAILABLE, fixture.coordinator.state.value.availability)
    }

    @Test
    fun hostedDeletePersistsErasureIntentAndRetriesAfterAnAmbiguousFailure() = runTest {
        val hosted = ADULT_A.copy(
            binding = DiagnosticsBinding(HOSTED_DIAGNOSTICS_COLLECTOR_ID, "anonymous-hosted-device"),
            profileId = null,
            sourceProfileId = ADULT_A.profileId,
            destinationKind = DiagnosticsDestinationKind.HOSTED,
            retentionDays = HOSTED_DIAGNOSTICS_RETENTION_DAYS,
        )
        val deleter = RecordingHostedReportDeleter(result = false)
        var scheduledDeletionRetries = 0
        val fixture = fixture(
            MutableIdentityResolver(hosted),
            DefaultIdentityTransitionBarrier(),
            RecordingCaptureController(),
            backgroundScope,
            UnconfinedTestDispatcher(testScheduler),
            hostedReportDeleter = deleter,
            hostedDeletionScheduler = HostedDiagnosticsDeletionScheduler { scheduledDeletionRetries += 1 },
        )
        fixture.coordinator.start()
        fixture.coordinator.refresh()
        val report = fixture.reports.save(reportCapture(hosted, "hosted-delete"))
        val bundle = FileDiagnosticsBundleBuilder().build(report, redactionTokens = emptyList())
        fixture.reports.saveHostedEnvelope(report.id, bundle)

        assertTrue(fixture.coordinator.delete(report.id))
        runCurrent()

        assertEquals(null, fixture.reports.load(report.id))
        assertEquals(listOf(report.id), fixture.reports.hostedDeletionIntents())
        assertEquals(listOf(report.id), deleter.reportIds)
        assertTrue(scheduledDeletionRetries > 0)
        assertTrue(fixture.coordinator.state.value.pending.none { it.id == report.id })

        deleter.result = true
        fixture.coordinator.refresh()
        runCurrent()

        assertTrue(fixture.reports.hostedDeletionIntents().isEmpty())
        assertEquals(listOf(report.id, report.id), deleter.reportIds)
    }

    @Test
    fun failedTurnOffStaysClosedAndRefreshRetriesDurableLocalAndRemoteErasure() = runTest {
        val hosted = hostedContext()
        var failPurge = true
        val capture = RecordingCaptureController()
        val fixture = fixture(
            MutableIdentityResolver(hosted),
            DefaultIdentityTransitionBarrier(),
            capture,
            backgroundScope,
            UnconfinedTestDispatcher(testScheduler),
            purgeFailure = {
                if (failPurge) IllegalStateException("injected Turn Off purge failure") else null
            },
        )
        fixture.coordinator.start()
        fixture.coordinator.refresh()
        val report = fixture.reports.save(reportCapture(hosted, "hosted-never-retry"))
        fixture.reports.markHostedProcessing(report.id, "ABC123")

        assertFailsWith<IllegalStateException> {
            fixture.coordinator.setConsent(DiagnosticsConsentMode.NEVER)
        }

        assertEquals(DiagnosticsConsentMode.NEVER, fixture.settings.consent(hosted.binding, hosted.noticeVersion).mode)
        assertEquals(listOf(hosted.binding), fixture.settings.pendingErasureBindings())
        assertNotNull(fixture.reports.load(report.id))
        assertTrue(capture.gateClosed)

        failPurge = false
        fixture.coordinator.refresh()

        assertTrue(fixture.settings.pendingErasureBindings().isEmpty())
        assertNull(fixture.reports.load(report.id))
        assertEquals(listOf(report.id), fixture.reports.hostedDeletionIntents())
        assertEquals(DiagnosticsAvailabilityUi.AVAILABLE, fixture.coordinator.state.value.availability)
        assertEquals(DiagnosticsConsentMode.NEVER, fixture.coordinator.state.value.consent)
    }

    @Test
    fun automaticUploadAndTurnOffShareTheCoordinatorPrivacyBoundary() = runTest {
        val uploadStarted = CompletableDeferred<Unit>()
        val releaseUpload = CompletableDeferred<Unit>()
        var uploadCalls = 0
        val selfHosted = ADULT_A.copy(destinationKind = DiagnosticsDestinationKind.SELF_HOSTED)
        val fixture = fixture(
            MutableIdentityResolver(selfHosted),
            DefaultIdentityTransitionBarrier(),
            RecordingCaptureController(),
            backgroundScope,
            UnconfinedTestDispatcher(testScheduler),
            uploaderFactory = { reports ->
                DiagnosticsUploader { reportId ->
                    uploadStarted.complete(Unit)
                    releaseUpload.await()
                    uploadCalls += 1
                    reports.delete(reportId)
                    DiagnosticsUploadDecision.Uploaded("ABC123")
                }
            },
        )
        fixture.settings.setDestinationKind(DiagnosticsDestinationKind.SELF_HOSTED)
        fixture.coordinator.start()
        fixture.coordinator.refresh()
        fixture.coordinator.setConsent(DiagnosticsConsentMode.ALWAYS)
        val report = fixture.reports.save(reportCapture(selfHosted, "worker-never-race"))

        val upload = async { fixture.coordinator.uploadAutomatically(report.id) }
        uploadStarted.await()
        val turnOff = async { fixture.coordinator.setConsent(DiagnosticsConsentMode.NEVER) }
        runCurrent()
        assertFalse(turnOff.isCompleted, "Turn Off must wait for transport that already won the actor boundary")
        releaseUpload.complete(Unit)
        assertEquals(DiagnosticsUploadDecision.Uploaded("ABC123"), upload.await())
        turnOff.await()
        assertEquals(1, uploadCalls)
        assertEquals(DiagnosticsConsentMode.NEVER, fixture.coordinator.state.value.consent)
        assertNull(fixture.reports.load(report.id))

        val later = fixture.coordinator.uploadAutomatically(report.id)
        assertEquals(DiagnosticsUploadDecision.KeptInvalid, later)
        assertEquals(1, uploadCalls, "no transport may start after Turn Off returned")
    }

    @Test
    fun childNeedsAnAdultDestinationChoiceForThisAccountEvenAfterUpgrade() = runTest {
        val identity = MutableIdentityResolver(ADULT_A)
        val runtime = RecordingRuntimePublisher()
        var account = ACCOUNT_A
        val fixture = fixture(
            identity, DefaultIdentityTransitionBarrier(), RecordingCaptureController(),
            backgroundScope, UnconfinedTestDispatcher(testScheduler),
            runtimePublisher = runtime,
            activeAccount = { account },
        )
        val selfHosted = DiagnosticsDestinationKind.SELF_HOSTED
        val child = ADULT_A.copy(profileId = "kid", isChild = true)
        val retained = fixture.reports.save(reportCapture(child, "retained"))
        fixture.dataStore.edit {
            it[stringPreferencesKey("diagnostics.device.destination_kind")] = selfHosted.name
        }
        val coordinator = fixture.coordinator
        coordinator.start()
        coordinator.refresh()
        assertEquals(selfHosted, fixture.settings.destinationKind())
        assertTrue(runtime.live)

        identity.current = child
        coordinator.refresh()
        assertFalse(runtime.live)
        assertFalse(coordinator.state.value.profileEligible)
        assertTrue(coordinator.state.value.pending.isEmpty())
        assertNull(coordinator.state.value.prompt)
        assertEquals(DiagnosticsUploadDecision.KeptUnavailable, coordinator.upload(retained.id))

        identity.current = ADULT_A
        coordinator.refresh()
        coordinator.setDestination(selfHosted)
        identity.current = child
        coordinator.refresh()
        assertTrue(runtime.live)
        assertTrue(coordinator.state.value.profileEligible)
        assertEquals(retained.id, coordinator.state.value.prompt?.reportId)

        val otherAdult = ADULT_A.copy(binding = DiagnosticsBinding("server-1", "user-2"))
        account = ACCOUNT_A.copy(localAccountId = "account-b")
        identity.current = otherAdult.copy(profileId = "kid-b", isChild = true)
        coordinator.refresh()
        assertFalse(runtime.live)
        assertFalse(coordinator.state.value.profileEligible)

        identity.current = otherAdult
        coordinator.refresh()
        coordinator.setDestination(DiagnosticsDestinationKind.HOSTED)
        assertEquals(DiagnosticsDestinationKind.HOSTED, fixture.settings.destinationKind())
        account = ACCOUNT_A
        identity.current = child
        coordinator.refresh()
        assertEquals(selfHosted, fixture.settings.destinationKind())
        assertTrue(runtime.live)

        identity.current = ADULT_A
        coordinator.refresh()
        coordinator.setDestination(DiagnosticsDestinationKind.HOSTED)
        assertFalse(fixture.settings.permitsUpload(retained.binding, child.noticeVersion, requireAlwaysConsent = false))
        identity.current = child
        coordinator.refresh()
        assertFalse(runtime.live)

        identity.current = hostedContext()
        coordinator.refresh()
        coordinator.setDestination(selfHosted)
        identity.current = child
        coordinator.refresh()
        assertTrue(runtime.live)
        assertTrue(fixture.settings.permitsUpload(retained.binding, child.noticeVersion, requireAlwaysConsent = false))
    }

    @Test
    fun existingAlwaysAppliesToChildOnlyAfterAdultConfirmsTheServer() = runTest {
        val child = ADULT_A.copy(profileId = "kid", isChild = true)
        val identity = MutableIdentityResolver(child)
        val scheduled = mutableListOf<String>()
        val fixture = fixture(
            identity, DefaultIdentityTransitionBarrier(), RecordingCaptureController(),
            backgroundScope, UnconfinedTestDispatcher(testScheduler),
            uploadScheduler = DiagnosticsUploadScheduler(scheduled::add),
        )
        val server = DiagnosticsDestinationKind.SELF_HOSTED
        fixture.dataStore.edit { it[stringPreferencesKey("diagnostics.device.destination_kind")] = server.name }
        fixture.settings.setConsent(ADULT_A.binding, DiagnosticsConsentMode.ALWAYS, ADULT_A.noticeVersion)
        val coordinator = fixture.coordinator
        coordinator.start()
        coordinator.refresh()
        assertFalse(coordinator.state.value.profileEligible)
        assertTrue(scheduled.isEmpty())

        identity.current = ADULT_A
        coordinator.refresh()
        coordinator.setDestination(server)
        val report = fixture.reports.save(reportCapture(child, "child"))
        fixture.reports.save(reportCapture(ADULT_A, "adult"))
        identity.current = child
        coordinator.refresh()
        assertEquals(listOf(report.id), scheduled)
        assertNull(coordinator.state.value.prompt)

        scheduled.clear()
        identity.current = child.copy(noticeVersion = child.noticeVersion + 1)
        coordinator.refresh()
        assertTrue(scheduled.isEmpty())
        assertEquals(report.id, coordinator.state.value.prompt?.reportId)
    }

    @Test
    fun childCanReviewOnlyOwnReportsAndCannotChangeAccountChoices() = runTest {
        val child = ADULT_A.copy(profileId = "kid", isChild = true)
        val identity = MutableIdentityResolver(child)
        val runtime = RecordingRuntimePublisher()
        var uploads = 0
        val fixture = fixture(
            identity, DefaultIdentityTransitionBarrier(), RecordingCaptureController(),
            backgroundScope, UnconfinedTestDispatcher(testScheduler),
            runtimePublisher = runtime,
            uploaderFactory = {
                DiagnosticsUploader {
                    uploads++
                    DiagnosticsUploadDecision.Uploaded("ABC123")
                }
            },
        )
        fixture.settings.setDestinationKind(DiagnosticsDestinationKind.SELF_HOSTED)
        val adultReport = fixture.reports.save(reportCapture(ADULT_A, "adult"))
        val report = fixture.reports.save(reportCapture(child, "child"))
        val coordinator = fixture.coordinator
        coordinator.start()
        coordinator.refresh()
        assertTrue(runtime.live)
        assertTrue(coordinator.state.value.isChild)
        assertNull(fixture.settings.cachedContext(), "older builds cannot distinguish a cached child from an adult")
        assertEquals(listOf(child.binding), fixture.settings.bindingsForLocalServer("local-server-1"))
        assertEquals(report.id, coordinator.state.value.prompt?.reportId)
        assertEquals(listOf(report.id), coordinator.state.value.pending.map { it.id })
        coordinator.setDestination(DiagnosticsDestinationKind.HOSTED)
        coordinator.setConsent(DiagnosticsConsentMode.ALWAYS)
        coordinator.setDebugLogging(true)
        assertEquals(DiagnosticsDestinationKind.SELF_HOSTED, fixture.settings.destinationKind())
        assertEquals(DiagnosticsConsentMode.ASK, coordinator.state.value.consent)
        assertFalse(fixture.settings.debugLogging())
        assertEquals(DiagnosticsUploadDecision.KeptIdentityChanged, coordinator.upload(adultReport.id))
        coordinator.upload(report.id)
        assertEquals(1, uploads)

        identity.current = ADULT_A.copy(destinationKind = DiagnosticsDestinationKind.HOSTED)
        fixture.settings.setDestinationKind(DiagnosticsDestinationKind.HOSTED)
        coordinator.refresh()
        assertNull(coordinator.state.value.prompt)
        assertEquals(DiagnosticsUploadDecision.KeptIdentityChanged, coordinator.upload(report.id))
        assertEquals(DiagnosticsUploadDecision.KeptIdentityChanged, coordinator.uploadAutomatically(report.id))
        assertEquals(1, uploads)

        identity.current = child
        fixture.settings.setDestinationKind(DiagnosticsDestinationKind.SELF_HOSTED)
        fixture.settings.setConsent(child.binding, DiagnosticsConsentMode.NEVER, child.noticeVersion)
        coordinator.refresh()
        assertFalse(runtime.live)
        assertFalse(coordinator.state.value.profileEligible)
        assertNull(coordinator.state.value.prompt)
        assertNull(coordinator.captureNow())
    }

    @Test
    fun settingsRequireLiveAdultEvenWhenProfileIdHasNotChanged() = runTest {
        val identity = MutableIdentityResolver(ADULT_A)
        val capture = RecordingCaptureController()
        val fixture = fixture(
            identity, DefaultIdentityTransitionBarrier(), capture, backgroundScope,
            UnconfinedTestDispatcher(testScheduler),
        )
        fixture.settings.setDestinationKind(DiagnosticsDestinationKind.SELF_HOSTED)
        val coordinator = fixture.coordinator
        coordinator.start()
        coordinator.refresh()
        identity.current = ADULT_A.copy(isChild = true)

        coordinator.setConsent(DiagnosticsConsentMode.ALWAYS)
        coordinator.setDebugLogging(true)
        coordinator.setDestination(DiagnosticsDestinationKind.HOSTED)

        assertEquals(DiagnosticsConsentMode.ASK, fixture.settings.consent(ADULT_A.binding, 2).mode)
        assertFalse(fixture.settings.debugLogging())
        assertFalse(capture.debugLoggingEnabled)
        assertEquals(DiagnosticsDestinationKind.SELF_HOSTED, fixture.settings.destinationKind())
    }

    @Test
    fun childCaptureDisablesVerboseLogsAndPreservesAdultPreference() = runTest {
        val identity = MutableIdentityResolver(ADULT_A)
        val capture = RecordingCaptureController()
        val runtime = RecordingRuntimePublisher()
        val fixture = fixture(
            identity, DefaultIdentityTransitionBarrier(), capture, backgroundScope,
            UnconfinedTestDispatcher(testScheduler),
            runtimePublisher = runtime,
        )
        fixture.settings.setDestinationKind(DiagnosticsDestinationKind.SELF_HOSTED)
        val coordinator = fixture.coordinator
        coordinator.start()
        coordinator.refresh()
        coordinator.setDebugLogging(true)
        assertTrue(capture.debugLoggingEnabled)

        val snapshots = mutableListOf<Pair<Boolean, Boolean>>()
        runtime.onPublish = { snapshots += runtime.live to capture.hasPersistentEvidence }
        identity.current = ADULT_A.copy(isChild = true)
        coordinator.refresh()
        assertTrue(capture.persistentBreadcrumbsEnabled)
        assertFalse(capture.debugLoggingEnabled)
        assertFalse(coordinator.state.value.debugLogging)
        assertTrue(fixture.settings.debugLogging())

        identity.current = ADULT_A
        coordinator.refresh()
        assertTrue(capture.debugLoggingEnabled)
        assertEquals(listOf(false to false, false to false), snapshots, "both role changes must start with a clean run")
    }

    @Test
    fun concurrentManualAndWorkerUploadCannotPostTheSameReportTwice() = runTest {
        val uploadStarted = CompletableDeferred<Unit>()
        val releaseUpload = CompletableDeferred<Unit>()
        var uploadCalls = 0
        val selfHosted = ADULT_A.copy(destinationKind = DiagnosticsDestinationKind.SELF_HOSTED)
        val fixture = fixture(
            MutableIdentityResolver(selfHosted),
            DefaultIdentityTransitionBarrier(),
            RecordingCaptureController(),
            backgroundScope,
            UnconfinedTestDispatcher(testScheduler),
            uploaderFactory = { reports ->
                DiagnosticsUploader { reportId ->
                    uploadStarted.complete(Unit)
                    releaseUpload.await()
                    uploadCalls += 1
                    reports.delete(reportId)
                    DiagnosticsUploadDecision.Uploaded("ABC123")
                }
            },
        )
        fixture.settings.setDestinationKind(DiagnosticsDestinationKind.SELF_HOSTED)
        fixture.coordinator.start()
        fixture.coordinator.refresh()
        fixture.coordinator.setConsent(DiagnosticsConsentMode.ALWAYS)
        val report = fixture.reports.save(
            reportCapture(selfHosted, "manual-worker-dedup"),
        )

        val manual = async { fixture.coordinator.upload(report.id) }
        uploadStarted.await()
        val worker = async { fixture.coordinator.uploadAutomatically(report.id) }
        runCurrent()
        releaseUpload.complete(Unit)

        assertEquals(DiagnosticsUploadDecision.Uploaded("ABC123"), manual.await())
        assertEquals(DiagnosticsUploadDecision.KeptInvalid, worker.await())
        assertEquals(1, uploadCalls)
    }

    @Test
    fun failedSynchronousSignOutPurgeAbortsMutationAndRetriesAfterCoordinatorReconstruction() = runTest {
        val hosted = hostedContext().copy(localServerId = "server-a", ownershipGeneration = 0)
        val identity = MutableIdentityResolver(hosted)
        val transitions = DefaultIdentityTransitionBarrier()
        var failNextPurge = true
        val fixture = fixture(
            identity,
            transitions,
            RecordingCaptureController(),
            backgroundScope,
            StandardTestDispatcher(testScheduler),
            purgeFailure = {
                if (failNextPurge) {
                    failNextPurge = false
                    IllegalStateException("injected purge failure")
                } else {
                    null
                }
            },
        )
        fixture.coordinator.start()
        fixture.coordinator.refresh()
        fixture.evidence += hosted.binding
        val report = fixture.reports.save(reportCapture(hosted, "failed-sign-out"))
        fixture.reports.markHostedProcessing(report.id, "REMOTE1")
        var mutationRan = false

        assertFailsWith<IllegalStateException> {
            transitions.changing(IdentityTransitionKind.SIGN_OUT) {
                mutationRan = true
                identity.current = null
            }
        }

        assertFalse(mutationRan)
        assertEquals(0, transitions.generation.value)
        assertNotNull(fixture.reports.load(report.id))
        assertTrue(hosted.binding in fixture.settings.bindingsForLocalServer("server-a"))
        assertNull(fixture.settings.cachedContext(), "settings deletion may precede the failed evidence purge")

        val reconstructedTransitions = DefaultIdentityTransitionBarrier()
        val reconstructed = DefaultDiagnosticsCoordinator(
            scope = backgroundScope,
            actorDispatcher = StandardTestDispatcher(testScheduler),
            identity = identity,
            identityTransitions = reconstructedTransitions,
            settings = fixture.settings,
            reports = fixture.reports,
            capture = RecordingCaptureController(),
            uploader = DiagnosticsUploader { DiagnosticsUploadDecision.KeptUnavailable },
            uploadScheduler = DiagnosticsUploadScheduler { },
        )
        reconstructed.start()
        reconstructed.refresh()
        reconstructedTransitions.changing(IdentityTransitionKind.SIGN_OUT) {
            assertNull(fixture.reports.load(report.id))
            assertEquals(listOf(report.id), fixture.reports.hostedDeletionIntents())
            identity.current = null
        }

        assertEquals(1, reconstructedTransitions.generation.value)
        assertFalse(hosted.binding in fixture.evidence)
        assertTrue(fixture.settings.bindingsForLocalServer("server-a").isEmpty())
    }

    @Test
    fun removingInactiveServerUsesTheDurableBindingIndexWithoutPurgingActiveEvidence() = runTest {
        val activeA = hostedContext().copy(
            binding = DiagnosticsBinding(HOSTED_DIAGNOSTICS_COLLECTOR_ID, "hosted-account-a"),
            localServerId = "server-a",
            ownershipGeneration = 0,
        )
        val inactiveB = activeA.copy(
            binding = DiagnosticsBinding(HOSTED_DIAGNOSTICS_COLLECTOR_ID, "hosted-account-b"),
            localServerId = "server-b",
        )
        val identity = MutableIdentityResolver(activeA)
        val transitions = DefaultIdentityTransitionBarrier()
        val capture = RecordingCaptureController()
        val fixture = fixture(
            identity,
            transitions,
            capture,
            backgroundScope,
            StandardTestDispatcher(testScheduler),
        )
        // Persist both scopes before constructing the coordinator mirror, as after
        // a process restart only this index can identify an inactive server's
        // one-way hosted binding.
        fixture.settings.cacheContext(inactiveB)
        fixture.settings.cacheContext(activeA)
        fixture.evidence += setOf(activeA.binding, inactiveB.binding)
        val activeReport = fixture.reports.save(reportCapture(activeA, "active-a"))
        fixture.reports.markHostedProcessing(activeReport.id, "ACTIVE1")
        val pendingB = fixture.reports.save(reportCapture(inactiveB, "pending-b"))
        fixture.reports.markHostedProcessing(pendingB.id, "REMOTE2")
        val readyB = fixture.reports.save(reportCapture(inactiveB, "ready-b"))
        fixture.reports.recordHostedReadyAndDelete(readyB.id, readyB.binding)
        fixture.coordinator.start()
        fixture.coordinator.refresh()

        transitions.changing(
            kind = IdentityTransitionKind.SERVER_REMOVE,
            target = {
                IdentityTransitionTarget(
                    serverId = "server-b",
                    affectsCurrentIdentity = false,
                )
            },
        ) {
            assertNotNull(fixture.reports.load(activeReport.id))
            assertNull(fixture.reports.load(pendingB.id))
            assertEquals(setOf(pendingB.id, readyB.id), fixture.reports.hostedDeletionIntents().toSet())
            assertTrue(activeA.binding in fixture.evidence)
            assertFalse(inactiveB.binding in fixture.evidence)
            assertEquals(0, capture.currentEvidencePurgeCount, "inactive removal must not clear active live evidence")
        }

        assertEquals(listOf(inactiveB.binding), fixture.purgedBindings)
        assertTrue(fixture.settings.bindingsForLocalServer("server-b").isEmpty())
        assertEquals(listOf(activeA.binding), fixture.settings.bindingsForLocalServer("server-a"))
    }

    @Test
    fun onlyAChangeOfTheCurrentIdentityStopsARunningRequest() = runTest {
        val transitions = DefaultIdentityTransitionBarrier()
        val privacy = DiagnosticsPrivacyBarrier()
        val fixture = fixture(
            MutableIdentityResolver(ADULT_A),
            transitions,
            RecordingCaptureController(),
            backgroundScope,
            UnconfinedTestDispatcher(testScheduler),
            privacyBarrier = privacy,
        )
        fixture.settings.cacheContext(
            ADULT_A.copy(binding = DiagnosticsBinding("server-2", "user-2"), localServerId = "server-b"),
        )
        fixture.coordinator.start()
        val request = Job()
        privacy.withTransport { privacy.admit(request) }

        transitions.changing(
            kind = IdentityTransitionKind.SERVER_REMOVE,
            target = { IdentityTransitionTarget(serverId = "server-b", affectsCurrentIdentity = false) },
        ) {}
        assertTrue(request.isActive, "removing another server must not cut this one's upload")

        transitions.changing(IdentityTransitionKind.SERVER_SWITCH) {}
        assertTrue(request.isCancelled)
    }

    @Test
    fun aHostedReportWhoseStatusCheckWasStoppedStillGetsItsPoll() = runTest {
        val polls = mutableListOf<String>()
        val hosted = hostedContext()
        val fixture = fixture(
            MutableIdentityResolver(hosted),
            DefaultIdentityTransitionBarrier(),
            RecordingCaptureController(),
            backgroundScope,
            UnconfinedTestDispatcher(testScheduler),
            uploaderFactory = { reports ->
                DiagnosticsUploader { reportId ->
                    reports.markHostedProcessing(reportId, "ABC123")
                    DiagnosticsUploadDecision.KeptIdentityChanged
                }
            },
            uploadScheduler = DiagnosticsUploadScheduler { polls += it },
        )
        fixture.coordinator.start()
        fixture.coordinator.refresh()
        val report = fixture.reports.save(reportCapture(hosted, "stopped-status-check"))

        fixture.coordinator.upload(report.id)

        assertEquals(listOf(report.id), polls)
    }

    @Test
    fun accountReplacementPurgesPendingProcessingAndReadyAuthorityBeforeMutation() = runTest {
        val hosted = hostedContext().copy(localServerId = "server-a")
        val transitions = DefaultIdentityTransitionBarrier()
        val fixture = fixture(
            MutableIdentityResolver(hosted),
            transitions,
            RecordingCaptureController(),
            backgroundScope,
            UnconfinedTestDispatcher(testScheduler),
        )
        fixture.coordinator.start()
        fixture.coordinator.refresh()
        val pending = fixture.reports.save(reportCapture(hosted, "replace-pending"))
        val processing = fixture.reports.save(reportCapture(hosted, "replace-processing"))
        fixture.reports.markHostedProcessing(processing.id, "ABC123")
        val ready = fixture.reports.save(reportCapture(hosted, "replace-ready"))
        fixture.reports.recordHostedReadyAndDelete(ready.id, ready.binding)
        var mutationRan = false

        transitions.changing(
            kind = IdentityTransitionKind.ACCOUNT_REPLACE,
            target = { IdentityTransitionTarget(serverId = "server-a") },
        ) {
            assertNull(fixture.reports.load(pending.id))
            assertNull(fixture.reports.load(processing.id))
            assertNull(fixture.reports.load(ready.id))
            assertEquals(
                listOf(pending.id, processing.id, ready.id).sorted(),
                fixture.reports.hostedDeletionIntents(),
            )
            mutationRan = true
        }

        assertTrue(mutationRan)
        assertEquals(listOf(hosted.binding), fixture.purgedBindings)
        assertTrue(fixture.settings.bindingsForLocalServer("server-a").isEmpty())
    }

    @Test
    fun failedDurableBindingRegistrationKeepsEvidenceClosedAndRecoversWithoutKillingTheActor() = runTest {
        val identity = MutableIdentityResolver(ADULT_A)
        val transitions = DefaultIdentityTransitionBarrier()
        val capture = RecordingCaptureController().apply {
            hasPersistentEvidence = true
            purgeFailuresRemaining = 3
        }
        val runtime = RecordingRuntimePublisher()
        lateinit var failingStore: FailingUpdateDataStore
        var incidentCalls = 0
        val fixture = fixture(
            identity = identity,
            transitions = transitions,
            capture = capture,
            scope = backgroundScope,
            actorDispatcher = UnconfinedTestDispatcher(testScheduler),
            dataStoreDecorator = { delegate ->
                FailingUpdateDataStore(delegate).also { failingStore = it }
            },
            runtimePublisher = runtime,
            incidentCollectorFactory = {
                DiagnosticsIncidentCollector { _, _ ->
                    incidentCalls += 1
                    emptyList()
                }
            },
        )

        fixture.coordinator.start()
        fixture.coordinator.refresh()

        assertEquals(DiagnosticsAvailabilityUi.STORAGE_UNAVAILABLE, fixture.coordinator.state.value.availability)
        assertEquals(0, runtime.publishCalls)
        assertEquals(0, incidentCalls)
        assertFalse(capture.debugLoggingEnabled)
        assertFalse(capture.persistentBreadcrumbsEnabled)
        assertTrue(capture.gateClosed)
        assertTrue(capture.hasPersistentEvidence, "the injected first purge failed")
        assertTrue(fixture.settings.bindingsForLocalServer(ADULT_A.localServerId!!).isEmpty())
        assertNull(fixture.coordinator.captureNow())
        assertEquals(0, capture.captureNowCalls)

        capture.purgeFailuresRemaining = 0
        failingStore.failUpdates = false
        fixture.coordinator.refresh()

        assertEquals(DiagnosticsAvailabilityUi.AVAILABLE, fixture.coordinator.state.value.availability)
        assertEquals(1, runtime.publishCalls)
        assertEquals(1, incidentCalls)
        assertTrue(capture.hasPersistentEvidence)
        assertEquals(4, capture.currentEvidencePurgeCount)
        assertEquals(listOf(ADULT_A.binding), fixture.settings.bindingsForLocalServer(ADULT_A.localServerId!!))
    }

    @Test
    fun priorIncidentCollectionPrecedesEnablingCurrentRunBreadcrumbs() = runTest {
        val events = mutableListOf<String>()
        val capture = RecordingCaptureController().apply {
            onPersistentBreadcrumbsChanged = { enabled ->
                if (enabled) events += "breadcrumbs-enabled"
            }
        }
        val fixture = fixture(
            identity = MutableIdentityResolver(ADULT_A),
            transitions = DefaultIdentityTransitionBarrier(),
            capture = capture,
            scope = backgroundScope,
            actorDispatcher = UnconfinedTestDispatcher(testScheduler),
            incidentCollectorFactory = {
                DiagnosticsIncidentCollector { _, _ ->
                    events += "incidents-collected"
                    emptyList()
                }
            },
        )

        fixture.coordinator.start()
        fixture.coordinator.refresh()

        assertTrue(events.indexOf("incidents-collected") in 0 until events.indexOf("breadcrumbs-enabled"), events.toString())
    }

    @Test
    fun identityMutationWaitsForOneShotCaptureThenPurgesTheNewReport() = runTest {
        val identity = MutableIdentityResolver(ADULT_A)
        val transitions = DefaultIdentityTransitionBarrier()
        val capture = RecordingCaptureController()
        val fixture = fixture(
            identity = identity,
            transitions = transitions,
            capture = capture,
            scope = backgroundScope,
            actorDispatcher = StandardTestDispatcher(testScheduler),
        )
        fixture.coordinator.start()
        fixture.coordinator.refresh()
        val captureStarted = CompletableDeferred<Unit>()
        val releaseCapture = CompletableDeferred<Unit>()
        var savedCapture: PendingReport? = null
        capture.captureNowAction = { context ->
            captureStarted.complete(Unit)
            releaseCapture.await()
            fixture.reports.save(reportCapture(context, "capture-race")).also { savedCapture = it }
        }

        val captureResult = async { fixture.coordinator.captureNow() }
        captureStarted.await()
        var mutationRan = false
        val transition = async {
            transitions.changing(IdentityTransitionKind.SIGN_OUT) {
                mutationRan = true
                identity.current = null
            }
        }
        runCurrent()
        assertFalse(mutationRan)

        releaseCapture.complete(Unit)
        transition.await()
        captureResult.await()
        runCurrent()

        assertTrue(mutationRan)
        assertNotNull(savedCapture)
        assertNull(fixture.reports.load(checkNotNull(savedCapture).id))
        assertTrue(fixture.reports.list(ADULT_A.binding).isEmpty())
    }

    @Test
    fun offlineSignOutPurgesTheCachedBinding() = runTest {
        val identity = MutableIdentityResolver(ADULT_A)
        val transitions = DefaultIdentityTransitionBarrier()
        val fixture = fixture(
            identity,
            transitions,
            RecordingCaptureController(),
            backgroundScope,
            UnconfinedTestDispatcher(testScheduler),
        )
        fixture.coordinator.start()
        fixture.coordinator.refresh()
        fixture.evidence.add(ADULT_A.binding)

        identity.current = null
        fixture.coordinator.refresh()
        transitions.changing(IdentityTransitionKind.SIGN_OUT) { }
        fixture.coordinator.refresh()

        assertFalse(ADULT_A.binding in fixture.evidence)
        assertEquals(listOf(ADULT_A.binding), fixture.purgedBindings)
    }

    private fun fixture(
        identity: MutableIdentityResolver,
        transitions: DefaultIdentityTransitionBarrier,
        capture: RecordingCaptureController,
        scope: CoroutineScope,
        actorDispatcher: CoroutineDispatcher,
        uploaderFactory: (PendingReportStore) -> DiagnosticsUploader = {
            DiagnosticsUploader { DiagnosticsUploadDecision.KeptUnavailable }
        },
        uploadScheduler: DiagnosticsUploadScheduler = DiagnosticsUploadScheduler { },
        hostedDeletionScheduler: HostedDiagnosticsDeletionScheduler = HostedDiagnosticsDeletionScheduler.None,
        hostedReportDeleter: HostedDiagnosticsReportDeleter = HostedDiagnosticsReportDeleter.None,
        purgeFailure: (() -> Throwable?)? = null,
        dataStoreDecorator: (DataStore<Preferences>) -> DataStore<Preferences> = { it },
        runtimePublisher: DiagnosticsRuntimePublisher = DiagnosticsRuntimePublisher.None,
        activeAccount: () -> AccountEntry? = { ACCOUNT_A },
        privacyBarrier: DiagnosticsPrivacyBarrier = DiagnosticsPrivacyBarrier(),
        incidentCollectorFactory: (PendingReportStore) -> DiagnosticsIncidentCollector = {
            DiagnosticsIncidentCollector { _, _ -> emptyList() }
        },
    ): Fixture {
        val files = temporaryFolder.newFolder()
        val purgedBindings = mutableListOf<DiagnosticsBinding>()
        val evidence = mutableSetOf<DiagnosticsBinding>()
        val reports = FilePendingReportStore(
            files,
            nowMs = { CAPTURED_AT },
            directorySync = {},
            atomicRename = ::testAtomicRename,
        )
        val dataStore = dataStoreDecorator(
            PreferenceDataStoreFactory.create {
                File(files, "diagnostics-${System.nanoTime()}.preferences_pb")
            },
        )
        val settings = DiagnosticsSettingsStore(
            dataStore = dataStore,
            activeAccount = activeAccount,
            bindingPurger = DiagnosticsBindingPurger { binding, includeLiveCapture ->
                purgeFailure?.invoke()?.let { throw it }
                purgedBindings += binding
                evidence -= binding
                if (includeLiveCapture) capture.purgeCurrentEvidence()
                reports.purge(binding)
            },
        )
        val coordinator = DefaultDiagnosticsCoordinator(
            scope = scope,
            actorDispatcher = actorDispatcher,
            identity = identity,
            identityTransitions = transitions,
            privacyBarrier = privacyBarrier,
            settings = settings,
            reports = reports,
            capture = capture,
            uploader = uploaderFactory(reports),
            uploadScheduler = uploadScheduler,
            hostedDeletionScheduler = hostedDeletionScheduler,
            hostedReportDeleter = hostedReportDeleter,
            runtimePublisher = runtimePublisher,
            incidentCollector = incidentCollectorFactory(reports),
        )
        return Fixture(coordinator, settings, reports, evidence, purgedBindings, dataStore)
    }

    private fun hostedContext() = ADULT_A.copy(
        binding = DiagnosticsBinding(HOSTED_DIAGNOSTICS_COLLECTOR_ID, "anonymous-hosted-device"),
        profileId = null,
        sourceProfileId = ADULT_A.profileId,
        destinationKind = DiagnosticsDestinationKind.HOSTED,
        retentionDays = HOSTED_DIAGNOSTICS_RETENTION_DAYS,
    )

    private fun reportCapture(context: DiagnosticsCaptureContext, fingerprint: String) = PendingReportCapture(
        binding = PendingReportBinding(
            serverInstanceId = context.binding.serverInstanceId,
            accountUserId = context.binding.accountUserId,
            profileId = context.profileId,
            ownershipGeneration = context.ownershipGeneration,
            destinationKind = context.destinationKind,
        ),
        manifest = DiagnosticsManifest(
            schemaVersion = 1,
            report = DiagnosticsReport(
                type = DiagnosticsReportType.MANUAL,
                capturedAt = "2026-07-22T00:00:00Z",
                captureSessionId = "capture-$fingerprint",
                appVersion = "1.0",
                appBuild = "1",
                platform = DiagnosticsPlatform.ANDROID_TV,
                osVersion = "36",
                profileId = context.profileId,
            ),
            destination = DiagnosticsDestination(context.binding.serverInstanceId),
            consent = DiagnosticsConsent(ManifestConsentMode.MANUAL, context.noticeVersion),
            deviceSummary = DiagnosticsDeviceSummary("NVIDIA", "Shield", "Android 36", "tv"),
            playbackSessionIds = emptyList(),
            logSummary = DiagnosticsLogSummary(0, 0, 0, listOf(DiagnosticsLogCategory.OTHER), false),
            archive = DiagnosticsArchive(listOf("manifest.json", "device.json"), 0, 0, "0".repeat(64)),
        ),
        artifacts = mapOf("device.json" to "{}".encodeToByteArray()),
        fingerprint = fingerprint,
        capturedAtEpochMs = CAPTURED_AT,
    )

    private class MutableIdentityResolver(
        var current: DiagnosticsCaptureContext?,
    ) : DiagnosticsIdentityResolver {
        var captureAttestationAllowed = true
        var captureAttestationCalls = 0
        override suspend fun resolve(requirePersistentCapture: Boolean): DiagnosticsCaptureContext? = current
        override suspend fun resolveForCapture(requirePersistentCapture: Boolean): DiagnosticsCaptureContext? {
            captureAttestationCalls += 1
            return if (captureAttestationAllowed) current else null
        }
        override suspend fun matchesCachedIdentity(cached: CachedDiagnosticsContext): Boolean = true
    }

    private class RecordingCaptureController : DiagnosticsCaptureController {
        var gateClosed = false
        var hasPersistentEvidence = false
        var debugLoggingEnabled = false
        var persistentBreadcrumbsEnabled = false
        val cancelled = mutableListOf<Long>()
        var currentEvidencePurgeCount = 0
        var purgeFailuresRemaining = 0
        var captureNowCalls = 0
        var onPersistentBreadcrumbsChanged: ((Boolean) -> Unit)? = null
        var captureNowAction: suspend (DiagnosticsCaptureContext) -> PendingReport? = { null }
        private var nextGeneration = 0L

        override fun closeGate() {
            gateClosed = true
        }

        override suspend fun start(context: DiagnosticsCaptureContext): ActiveDiagnosticsCapture {
            gateClosed = false
            hasPersistentEvidence = true
            debugLoggingEnabled = false
            return ActiveDiagnosticsCapture(++nextGeneration, context.identityKey, 10L)
        }

        override suspend fun stop(
            active: ActiveDiagnosticsCapture,
            context: DiagnosticsCaptureContext,
        ): PendingReport? {
            hasPersistentEvidence = false
            return null
        }

        override suspend fun cancel(active: ActiveDiagnosticsCapture) {
            cancelled += active.generation
            hasPersistentEvidence = false
        }

        override suspend fun captureNow(context: DiagnosticsCaptureContext): PendingReport? {
            captureNowCalls += 1
            return captureNowAction(context)
        }

        override suspend fun setDebugLogging(context: DiagnosticsCaptureContext?, enabled: Boolean) {
            debugLoggingEnabled = context != null && enabled
            if (debugLoggingEnabled) hasPersistentEvidence = true
        }

        override suspend fun setPersistentBreadcrumbs(context: DiagnosticsCaptureContext?, enabled: Boolean) {
            persistentBreadcrumbsEnabled = context != null && enabled
            onPersistentBreadcrumbsChanged?.invoke(persistentBreadcrumbsEnabled)
            if (persistentBreadcrumbsEnabled) hasPersistentEvidence = true
        }

        override suspend fun purgeCurrentEvidence() {
            currentEvidencePurgeCount += 1
            if (purgeFailuresRemaining > 0) {
                purgeFailuresRemaining -= 1
                throw IllegalStateException("injected live evidence purge failure")
            }
            hasPersistentEvidence = false
            debugLoggingEnabled = false
            persistentBreadcrumbsEnabled = false
        }
    }

    private class RecordingRuntimePublisher : DiagnosticsRuntimePublisher {
        var onPublish: (() -> Unit)? = null
        var live = false
        var publishCalls = 0

        override fun closeGate() {
            live = false
        }

        override suspend fun publish(context: DiagnosticsCaptureContext) {
            onPublish?.invoke()
            publishCalls += 1
            live = true
        }
    }

    private class FailingUpdateDataStore(
        private val delegate: DataStore<Preferences>,
    ) : DataStore<Preferences> {
        var failUpdates = true

        override val data: Flow<Preferences> = delegate.data

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            if (failUpdates) throw IllegalStateException("injected DataStore update failure")
            return delegate.updateData(transform)
        }
    }

    private class RecordingHostedReportDeleter(
        var result: Boolean,
    ) : HostedDiagnosticsReportDeleter {
        val reportIds = mutableListOf<String>()

        override suspend fun delete(reportId: String): Boolean {
            reportIds += reportId
            return result
        }
    }

    private data class Fixture(
        val coordinator: DiagnosticsCoordinator,
        val settings: DiagnosticsSettingsStore,
        val reports: PendingReportStore,
        val evidence: MutableSet<DiagnosticsBinding>,
        val purgedBindings: MutableList<DiagnosticsBinding>,
        val dataStore: DataStore<Preferences>,
    )

    private companion object {
        val ACCOUNT_A = AccountEntry("account-a", "local-server-1")
        val ADULT_A = DiagnosticsCaptureContext(
            binding = DiagnosticsBinding("server-1", "user-1"),
            profileId = "adult-a",
            profileEligible = true,
            noticeVersion = 2,
            status = DiagnosticsAvailabilityStatus.AVAILABLE,
            ownershipGeneration = 0,
            localServerId = "local-server-1",
        )
        val ADULT_B = ADULT_A.copy(profileId = "adult-b", ownershipGeneration = 1)
        const val CAPTURED_AT = 1_700_000_000_000L
    }
}
