package com.xisha.guojing.session

import com.xisha.guojing.data.AgentHttpException
import com.xisha.guojing.data.AgentRepository
import com.xisha.guojing.guidance.GuidanceOverlayPort
import com.xisha.guojing.guidance.OverlayActions
import com.xisha.guojing.guidance.OverlayPresentation
import com.xisha.guojing.guidance.RecoveryAction
import com.xisha.guojing.model.AgentProtocolException
import com.xisha.guojing.model.AgentRunSnapshot
import com.xisha.guojing.model.AgentRunStatus
import com.xisha.guojing.model.AgentSessionHandle
import com.xisha.guojing.model.CaptureGeometry
import com.xisha.guojing.model.validInvitation
import com.xisha.guojing.model.GuidanceDecision
import com.xisha.guojing.model.GuidanceStatus
import com.xisha.guojing.model.TargetApp
import com.xisha.guojing.model.goalSafetyWarning
import com.xisha.guojing.observation.ScreenCapturePort
import com.xisha.guojing.observation.UnsafeScreenException
import com.xisha.guojing.speech.SpeechPort
import com.xisha.guojing.speech.SpeechState
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

enum class ClientPhase {
    Setup,
    CreatingSession,
    ReadyToCapture,
    Capturing,
    WaitingForAgent,
    ShowingGuidance,
    Retry,
    Stopped,
    Completed,
}

data class AgentClientUiState(
    val phase: ClientPhase = ClientPhase.Setup,
    val selectedPackage: String? = null,
    val goal: String = "",
    val entryEnabled: Boolean = true,
    val accessibilityConnected: Boolean = false,
    val targetLabel: String? = null,
    val stepNumber: Int = 0,
    val instruction: String? = null,
    val confidence: Double? = null,
    val message: String? = null,
    val deviceSetup: DeviceSetupState = DeviceSetupState.Loading,
    val speechState: SpeechState = SpeechState.Idle,
    val pairingInfo: PairingInfo? = null,
    val invitationLocked: Boolean = false,
)

class AgentSessionController(
    private val repository: AgentRepository,
    private val capture: ScreenCapturePort,
    private val overlay: GuidanceOverlayPort,
    private val speech: SpeechPort,
    private val store: ActiveSessionStore,
    private val deviceStore: DeviceAccessStore,
    private val pairing: DevicePairing,
    private val scope: CoroutineScope,
    private val entryPreference: EntryPreference,
    private val nowEpochSeconds: () -> Long = { Instant.now().epochSecond },
) : OverlayActions, AgentSessionPort {
    private val mutableUiState = MutableStateFlow(AgentClientUiState(entryEnabled = false))
    override val uiState: StateFlow<AgentClientUiState> = mutableUiState.asStateFlow()

    private val recovery = RunRecovery(repository)
    private val confirmedCapture = ConfirmedCapture(capture, repository, recovery)
    private val sessionStorage = Mutex()
    private var confirmedTarget: TargetApp? = null
    private var active: StoredAgentSession? = null
    private var runJob: Job? = null
    private var lastSpokenText: String? = null
    private var entryEnabled = false
    // Serializes local credential work with the synchronous start transition.
    // Initially locked so a save cannot race session restoration.
    private val deviceOperation = Mutex(locked = true)
    private var authorizationBlock: DeviceSetupState.Blocked? = null
    private var sessionGeneration = 0L
    private var observationGeneration = 0L

    init {
        speech.setRangeListener { start, end -> overlay.showSpeechRange(start, end) }
        scope.launch {
            speech.state.collect { speechState ->
                mutableUiState.update { it.copy(speechState = speechState) }
                overlay.setSpeechAvailable(speechState != SpeechState.Unavailable)
            }
        }
        scope.launch {
            capture.connected.collect { connected ->
                if (!connected && mutableUiState.value.accessibilityConnected) onTargetLeft()
                mutableUiState.update { it.copy(accessibilityConnected = connected) }
            }
        }
        val initialGeneration = sessionGeneration
        scope.launch {
            try {
                initialize(initialGeneration)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                mutableUiState.update { it.copy(message = "本地会话读取失败，请重新打开应用后重试") }
            } finally {
                deviceOperation.unlock()
            }
        }
    }

    private fun idleForPairing() =
        runJob?.isActive != true && active == null && uiState.value.phase == ClientPhase.Setup

    override suspend fun exportPairingRequest(): String? {
        if (!deviceOperation.tryLock()) return null
        try {
            if (!idleForPairing()) return null
            val access = deviceStore.load() ?: newInstallation().also { deviceStore.save(it) }
            val request = pairing.request(access)
            mutableUiState.update {
                it.copy(pairingInfo = it.pairingInfo ?: request.info, message = null)
            }
            return request.csr
        } finally {
            deviceOperation.unlock()
        }
    }

    override suspend fun importPairingCertificate(pem: String): Boolean {
        if (!deviceOperation.tryLock()) return false
        try {
            if (!idleForPairing()) return false
            val existing = deviceStore.load() ?: return false
            val updated = existing.copy(certificate = pem)
            pairing.check(updated)
            deviceStore.save(updated)
            pairing.discardConnections()
            if (authorizationBlock?.message == SessionStop.Pairing.message) authorizationBlock = null
            readDeviceSetup()
            mutableUiState.update { it.copy(message = null) }
            return true
        } finally {
            deviceOperation.unlock()
        }
    }

    override suspend fun saveInvitation(value: String): InvitationSaveResult {
        if (!deviceOperation.tryLock()) {
            return InvitationSaveResult.Failed("正在处理本地资料，请稍后重试")
        }
        try {
            if (!idleForPairing()) {
                return InvitationSaveResult.Failed("请先结束当前指引")
            }
            // Saving an invitation is local; activation requires goal confirmation.
            val existing = deviceStore.load()
            if (existing == null || uiState.value.deviceSetup == DeviceSetupState.PairingRequired) {
                return InvitationSaveResult.Failed("请先配对此手机")
            }
            if (existing.deviceId != null || existing.activationPending) {
                return InvitationSaveResult.Failed("本机已开通或正在核实开通结果，请联系家人。")
            }
            require(validInvitation(value.trim()))
            pairing.check(existing)
            deviceStore.save(existing.copy(invitation = value.trim()))
            currentCoroutineContext().ensureActive()
            authorizationBlock = null
            mutableUiState.update {
                it.copy(deviceSetup = DeviceSetupState.InvitationSaved, message = null)
            }
            return InvitationSaveResult.Saved
        } catch (error: CancellationException) {
            throw error
        } catch (_: IllegalArgumentException) {
            return InvitationSaveResult.Failed("邀请码格式不正确，请检查后重试")
        } catch (_: Exception) {
            return InvitationSaveResult.Failed("邀请码保存失败，请稍后重试")
        } finally {
            deviceOperation.unlock()
        }
    }

    override fun readHome(text: String?) {
        // The setup screen cannot interrupt instructions owned by the active overlay.
        if (uiState.value.phase != ClientPhase.Setup) return
        if (text == null) speech.stop() else speech.speak(text)
    }

    override fun refreshDeviceStatus() {
        if (!deviceOperation.tryLock()) return
        if (runJob?.isActive == true || active != null) {
            deviceOperation.unlock()
            return
        }
        scope.launch {
            try {
                readDeviceSetup()
            } finally {
                deviceOperation.unlock()
            }
        }
    }

    private suspend fun readDeviceSetup() {
        val knownBlock = authorizationBlock
        mutableUiState.update { it.copy(deviceSetup = DeviceSetupState.Loading) }
        try {
            val device = deviceStore.load()
            val info = try {
                device?.let { pairing.check(it) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            val setup = when {
                device == null || info == null -> DeviceSetupState.PairingRequired
                knownBlock != null -> knownBlock
                device.deviceId != null -> DeviceSetupState.Activated
                device.invitation == null -> DeviceSetupState.MissingInvitation
                else -> DeviceSetupState.InvitationSaved
            }
            mutableUiState.update {
                it.copy(
                    deviceSetup = setup,
                    pairingInfo = info ?: it.pairingInfo?.copy(certificateExpiresAt = null),
                    invitationLocked = device?.deviceId != null || device?.activationPending == true,
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            mutableUiState.update {
                it.copy(deviceSetup = DeviceSetupState.Failed("本地设备资料读取失败，请重试"))
            }
        }
    }

    private suspend fun ensureActivated(generation: Long) {
        val access = deviceStore.load() ?: throw AgentHttpException(401, "device_not_activated")
        ensureCurrent(generation)
        if (access.deviceId != null) return
        if (access.invitation == null) throw AgentHttpException(401, "device_not_activated")
        // An interrupted activation may already have consumed the invitation. Reuse the same
        // installation and invitation until there is a definitive answer.
        if (!access.activationPending) deviceStore.save(access.copy(activationPending = true))
        mutableUiState.update { it.copy(invitationLocked = true) }
        ensureCurrent(generation)
        val activation = try {
            repository.activate(access)
        } catch (error: AgentHttpException) {
            if (SessionStop.from(error) == SessionStop.Invitation) {
                deviceStore.save(access.copy(activationPending = false))
                mutableUiState.update { it.copy(invitationLocked = false) }
            }
            throw error
        }
        ensureCurrent(generation)
        deviceStore.save(access.copy(
            deviceId = activation.deviceId, expiresAt = activation.expiresAt,
            invitation = null, activationPending = false,
        ))
        ensureCurrent(generation)
        authorizationBlock = null
        mutableUiState.update { it.copy(deviceSetup = DeviceSetupState.Activated) }
    }

    override fun setEntryEnabled(enabled: Boolean) {
        if (entryEnabled == enabled && mutableUiState.value.deviceSetup != DeviceSetupState.Loading) return
        entryPreference.setEnabled(enabled)
        entryEnabled = enabled
        mutableUiState.update { it.copy(entryEnabled = enabled) }
        if (!enabled) endSession() else overlay.present(OverlayPresentation.Entry)
    }

    override fun onStartInApp(app: TargetApp, goal: String) {
        if (!deviceOperation.tryLock()) {
            mutableUiState.update { it.copy(message = "正在处理本地资料，请稍后重新开始") }
            return
        }
        try {
            if (!entryEnabled || !capture.connected.value || goal.isBlank() || goal.length > MAX_GOAL_LENGTH) return
            if (mutableUiState.value.phase == ClientPhase.CreatingSession) return
            when (uiState.value.deviceSetup) {
                DeviceSetupState.Activated, DeviceSetupState.InvitationSaved -> Unit
                else -> {
                    overlay.showMessage(authorizationBlock?.message ?: "请先回到老牌子首页，完成配对和开通。")
                    return
                }
            }
            goalSafetyWarning(goal)?.let { warning ->
                overlay.showMessage(warning)
                return
            }
            authorizationBlock?.let { block ->
                overlay.showMessage(block.message)
                return
            }
            sessionGeneration += 1
            val generation = sessionGeneration
            val confirmedObservation = observationGeneration
            confirmedTarget = app
            val previousJob = runJob
            val previous = active
            lastSpokenText = null
            speech.stop()
            mutableUiState.update {
                it.copy(
                    phase = ClientPhase.CreatingSession, selectedPackage = app.packageName,
                    targetLabel = app.label, goal = goal.trim(), message = null,
                    stepNumber = 0, instruction = null, confidence = null,
                )
            }
            overlay.present(OverlayPresentation.Loading(app.packageName, preparing = true))
            runJob = scope.launch {
                previousJob?.cancelAndJoin()
                ensureCurrent(generation)
                active = null
                try {
                    clearStoredSession()
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) {
                    mutableUiState.update { it.copy(phase = ClientPhase.Setup, message = "本地会话清除失败，请重试") }
                    overlay.present(OverlayPresentation.Entry)
                    return@launch
                }
                previous?.let {
                    runCatching {
                        withTimeout(5_000) { repository.closeSession(it.sessionId, it.accessToken) }
                    }
                }
                currentCoroutineContext().ensureActive()
                createSession(app, generation)
                if (mutableUiState.value.phase != ClientPhase.ReadyToCapture) return@launch
                if (confirmedObservation != observationGeneration) {
                    showRetry("等待时页面变了，还没有截图。请确认当前页面再继续。")
                    return@launch
                }
                captureAndRun(generation, justCreated = true)
            }
        } finally {
            deviceOperation.unlock()
        }
    }

    override fun onTargetLeft() = invalidateObservation(pageChanged = false)

    override fun onPageChanged() = invalidateObservation(pageChanged = true)

    private fun invalidateObservation(pageChanged: Boolean) {
        observationGeneration += 1
        if (uiState.value.phase == ClientPhase.Setup) return
        if (!pageChanged || uiState.value.phase == ClientPhase.ShowingGuidance) speech.stop()
        if (uiState.value.phase !in setOf(ClientPhase.Retry, ClientPhase.Completed, ClientPhase.Stopped)) {
            lastSpokenText = null
        }
        val session = active ?: return
        if (mutableUiState.value.phase == ClientPhase.ShowingGuidance) {
            mutableUiState.update {
                it.copy(phase = ClientPhase.ReadyToCapture, instruction = null, confidence = null)
            }
            overlay.present(OverlayPresentation.Ready(session.targetPackage, afterStep = true))
        }
    }

    override fun onPrimaryAction() {
        val state = uiState.value
        when {
            state.phase == ClientPhase.Completed -> endSession()
            state.phase == ClientPhase.Retry && active == null -> {
                val target = confirmedTarget ?: return
                if (runJob?.isActive == true) return
                if (capture.canRestart(target)) {
                    onStartInApp(target, state.goal)
                } else {
                    presentStartFailure(target, "页面变了。请点结束指引，再从“帮我”开始。", retry = false)
                }
            }
            else -> requestGuidance()
        }
    }

    override fun onReplay() {
        lastSpokenText?.let(speech::speak)
    }

    override fun onEndSession() {
        endSession()
    }

    fun requestGuidance() {
        if (runJob?.isActive == true || active == null) return
        if (mutableUiState.value.phase !in setOf(
                ClientPhase.ReadyToCapture,
                ClientPhase.ShowingGuidance,
                ClientPhase.Retry,
            )
        ) {
            return
        }
        val generation = sessionGeneration
        confirmedTarget = null // A new user step may be in a different window of the same app.
        runJob = scope.launch { captureAndRun(generation) }
    }

    override fun endSession() {
        // An IO-backed startup read may already hold an old session snapshot.
        // Invalidating its generation also covers closing then reopening the entry.
        sessionGeneration += 1
        val session = active
        runJob?.cancel()
        active = null
        confirmedTarget = null
        speech.stop()
        if (entryEnabled) overlay.present(OverlayPresentation.Entry) else overlay.hide()
        lastSpokenText = null
        mutableUiState.update {
            AgentClientUiState(
                entryEnabled = entryEnabled,
                accessibilityConnected = it.accessibilityConnected,
                deviceSetup = it.deviceSetup,
                pairingInfo = it.pairingInfo,
                invitationLocked = it.invitationLocked,
                speechState = speech.state.value,
            )
        }
        runJob = scope.launch {
            try {
                clearStoredSession()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                mutableUiState.update { it.copy(message = "本地会话清除失败，请重试") }
            }
            session?.currentRunId?.let { runId ->
                runCatching { repository.cancelRun(runId, session.accessToken) }
            }
            session?.let {
                runCatching { repository.closeSession(it.sessionId, it.accessToken) }
            }
        }
    }

    private suspend fun initialize(generation: Long) {
        val enabled = try {
            entryPreference.isEnabled()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
        if (generation == sessionGeneration) {
            entryEnabled = enabled
            mutableUiState.update { it.copy(entryEnabled = enabled) }
            if (enabled) overlay.present(OverlayPresentation.Entry) else overlay.hide()
        }
        readDeviceSetup()
        if (!entryEnabled || uiState.value.deviceSetup == DeviceSetupState.PairingRequired) {
            clearStoredSession()
            return
        }
        if (generation != sessionGeneration) return
        val restored = store.load() ?: return
        if (generation != sessionGeneration) return
        if (nowEpochSeconds() - restored.createdAtEpochSeconds >= SESSION_TTL_SECONDS) {
            clearStoredSession()
            return
        }
        // Pre-upgrade sessions did not check sensitive goals locally. Never replay,
        // look up or display such text, even when an old upload was outstanding.
        if (goalSafetyWarning(restored.goal) != null ||
            restored.lastDecision?.instruction?.let(::goalSafetyWarning) != null
        ) {
            clearStoredSession()
            if (generation == sessionGeneration) {
                mutableUiState.update { it.copy(message = "上次的需求可能涉及隐私或风险，已停止指引。") }
            }
            return
        }
        active = restored
        showRestored(restored)
        if (restored.stopped != null) return
        if (restored.currentRunId != null) {
            runJob = scope.launch { resumeRun(restored, restored.currentRunId, generation) }
        } else if (restored.pendingTurnId != null) {
            runJob = scope.launch {
                try {
                    val found = recovery.findUploaded(restored, restored.pendingTurnId)
                    ensureCurrent(generation, restored.sessionId)
                    val updated = restored.copy(currentRunId = found.runId)
                    persistSession(updated, generation)
                    resumeRun(updated, found.runId, generation, found)
                } catch (error: CancellationException) { throw error }
                catch (error: Exception) {
                    ensureCurrent(generation, restored.sessionId)
                    handleFailure(error, generation, "暂时查不到上次的结果，请检查网络。")
                }
            }
        }
    }

    private suspend fun createSession(app: TargetApp, generation: Long) {
        val state = mutableUiState.value
        try {
            ensureActivated(generation)
            ensureCurrent(generation)
            if (!capture.isTargetCurrent(app)) {
                throw IllegalStateException("目标应用已变化，请返回后重新开始")
            }
            val handle = repository.createSession(
                clientSessionId = UUID.randomUUID(),
                goal = state.goal.trim(),
                targetPackage = app.packageName,
            )
            ensureCurrent(generation)
            authorizationBlock = null
            mutableUiState.update { it.copy(deviceSetup = DeviceSetupState.Activated) }
            val session = StoredAgentSession(
                sessionId = handle.sessionId,
                accessToken = handle.accessToken,
                goal = state.goal.trim(),
                targetPackage = app.packageName,
                targetLabel = app.label,
                createdAtEpochSeconds = nowEpochSeconds(),
                stepNumber = 0,
                currentRunId = null,
                eventsEndpoint = null,
                lastDecision = null,
                displayWidth = null,
                displayHeight = null,
                rotation = null,
            )
            persistSession(session, generation)
            mutableUiState.update {
                it.copy(
                    phase = ClientPhase.ReadyToCapture,
                    targetLabel = app.label,
                    stepNumber = 0,
                    instruction = null,
                    confidence = null,
                    message = null,
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            ensureCurrent(generation)
            active = null
            val explanation = userMessage(error, "暂时连不上，请检查网络。")
            val transient = when (error) {
                is AgentHttpException -> error.statusCode in setOf(408, 429, 500, 502, 503, 504)
                is java.io.IOException -> true
                else -> false
            }
            presentStartFailure(app, explanation, retry = transient && SessionStop.from(error) == null)
        }
    }

    private fun presentStartFailure(app: TargetApp, explanation: String, retry: Boolean) {
        val message = if (retry) "$explanation\n还没截图。点“再试一次”会上传当前截图。" else explanation
        val action = if (retry) RecoveryAction.StartAgain else RecoveryAction.Stop
        if (!retry) confirmedTarget = null
        mutableUiState.update {
            it.copy(phase = if (retry) ClientPhase.Retry else ClientPhase.Stopped, message = message)
        }
        lastSpokenText = message
        overlay.present(OverlayPresentation.Retry(app.packageName, message, action))
        if (capture.isTargetCurrent(app)) speech.speak(message)
    }

    private suspend fun captureAndRun(generation: Long, justCreated: Boolean = false) {
        var session = active ?: return
        ensureCurrent(generation, session.sessionId)
        if (session.currentRunId != null || session.pendingTurnId != null) {
            speech.stop()
            mutableUiState.update { it.copy(phase = ClientPhase.WaitingForAgent, message = null) }
            overlay.present(OverlayPresentation.Loading(session.targetPackage, lookingUp = true))
            try {
                val found = recovery.findPending(session)
                ensureCurrent(generation, session.sessionId)
                if (found != null) {
                    session = session.copy(currentRunId = found.runId)
                    persistSession(session, generation)
                    resumeRun(session, found.runId, generation, found)
                    return
                }
                clearCompletedRun(session, generation = generation)
                showRetry("没查到上次的结果。需要再试时，点“重新截图”上传当前页面。")
                return
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                ensureCurrent(generation, session.sessionId)
                handleFailure(error, generation, "暂时查不到上次的结果，请检查网络。")
                return
            }
        }
        speech.stop()
        mutableUiState.update { it.copy(phase = ClientPhase.Capturing, message = null) }
        overlay.present(OverlayPresentation.Loading(session.targetPackage))
        try {
            val target = confirmedTarget ?: TargetApp(session.targetPackage, session.targetLabel)
            val observation = observationGeneration
            if (!justCreated) {
                if (nowEpochSeconds() - session.createdAtEpochSeconds >= SESSION_TTL_SECONDS) {
                    expireSession(generation, "上次指引已结束，请点“帮我”重新开始。")
                    return
                }
                repository.checkSession(AgentSessionHandle(session.sessionId, session.accessToken))
                ensureCurrent(generation, session.sessionId)
                check(observation == observationGeneration && capture.canRestart(target))
            }
            val submitted = confirmedCapture.submit(
                session, target,
                ensureCurrent = { ensureCurrent(generation, session.sessionId) },
                checkObservation = { check(observation == observationGeneration) { "Observation changed" } },
                persist = { persistSession(it, generation) },
            )
            session = submitted.session
            ensureCurrent(generation, session.sessionId, session.currentRunId)
            mutableUiState.update { it.copy(phase = ClientPhase.WaitingForAgent) }
            val terminal = submitted.recoveredResult ?: recovery.awaitTerminal(
                session, submitted.accepted.runId, submitted.accepted.eventsEndpoint,
            )
            ensureCurrent(generation, session.sessionId, session.currentRunId)
            applyTerminal(session, submitted.geometry, terminal, generation, observation)
        } catch (_: TimeoutCancellationException) {
            ensureCurrent(generation, session.sessionId)
            showRetry("结果还没回来。稍后可以查一次，不会再截图。")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            ensureCurrent(generation, session.sessionId)
            handleFailure(error, generation, "暂时没能识别，请稍后再试。")
        }
    }

    private suspend fun applyTerminal(
        session: StoredAgentSession,
        screenshot: CaptureGeometry,
        snapshot: AgentRunSnapshot,
        generation: Long,
        observation: Long,
    ) {
        ensureCurrent(generation, session.sessionId, snapshot.runId)
        require(snapshot.runId == requireNotNull(session.currentRunId))
        require(snapshot.sessionId == session.sessionId)
        val decision = checkedDecision(session, snapshot, generation) ?: return
        if (observation != observationGeneration) {
            clearCompletedRun(session, generation = generation)
            showRetry("页面变了。请确认当前页面后再试。")
            return
        }
        when (decision.status) {
            GuidanceStatus.Continue -> {
                if (observation != observationGeneration || !targetIsCurrent(session, screenshot) || !capture.isDisplayCurrent(
                        session.targetPackage,
                        screenshot.displayWidth,
                        screenshot.displayHeight,
                        screenshot.rotation,
                    )
                ) {
                    clearCompletedRun(session, generation = generation)
                    showRetry("界面已发生变化，请重新识别")
                    return
                }
                val next = completedStep(session, decision, generation)
                if (observation != observationGeneration || !targetIsCurrent(session, screenshot) || !capture.isDisplayCurrent(
                        session.targetPackage, screenshot.displayWidth,
                        screenshot.displayHeight, screenshot.rotation,
                    )
                ) {
                    clearCompletedRun(next, generation = generation)
                    showRetry("界面已发生变化，请重新识别")
                    return
                }
                val instruction = requireNotNull(decision.instruction)
                overlay.present(
                    OverlayPresentation.Guidance(
                        targetPackage = session.targetPackage,
                        stepNumber = next.stepNumber,
                        instruction = instruction,
                        target = requireNotNull(decision.target),
                        displayWidth = screenshot.displayWidth,
                        displayHeight = screenshot.displayHeight,
                        rotation = screenshot.rotation,
                    ),
                )
                lastSpokenText = instruction
                speech.speak(instruction)
                mutableUiState.update {
                    it.copy(
                        phase = ClientPhase.ShowingGuidance,
                        stepNumber = next.stepNumber,
                        instruction = instruction,
                        confidence = decision.confidence,
                        message = null,
                    )
                }
            }

            GuidanceStatus.CannotDetermine -> {
                clearCompletedRun(session, decision, generation)
                showRetry(decision.instruction ?: "当前界面无法确定，请保持页面稳定后重试")
            }

            GuidanceStatus.Completed -> {
                val next = completedStep(session, decision, generation)
                if (observation != observationGeneration) {
                    clearCompletedRun(next, generation = generation)
                    showRetry("界面已发生变化，请重新识别")
                    return
                }
                val message = decision.instruction ?: "目标已经完成"
                overlay.present(OverlayPresentation.Completed(session.targetPackage, message))
                lastSpokenText = message
                speech.speak(message)
                mutableUiState.update {
                    it.copy(
                        phase = ClientPhase.Completed,
                        stepNumber = next.stepNumber,
                        instruction = message,
                        confidence = decision.confidence,
                        message = null,
                    )
                }
            }
        }
    }

    private suspend fun completedStep(
        session: StoredAgentSession,
        decision: GuidanceDecision,
        generation: Long,
    ): StoredAgentSession {
        val next = SessionReducer.finish(session, decision, incrementStep = true)
        persistSession(next, generation)
        return next
    }

    private suspend fun clearCompletedRun(
        session: StoredAgentSession,
        decision: GuidanceDecision? = null,
        generation: Long,
    ) {
        persistSession(SessionReducer.finish(session, decision, incrementStep = false), generation)
    }

    private suspend fun resumeRun(
        session: StoredAgentSession,
        runId: UUID,
        generation: Long,
        known: AgentRunSnapshot? = null,
    ) {
        ensureCurrent(generation, session.sessionId, runId)
        mutableUiState.update { it.copy(phase = ClientPhase.WaitingForAgent) }
        overlay.present(OverlayPresentation.Loading(session.targetPackage, lookingUp = true))
        try {
            val terminal = recovery.resume(session, runId, known)
            ensureCurrent(generation, session.sessionId, runId)
            val decision = checkedDecision(session, terminal, generation) ?: return
            val updated = SessionReducer.finish(
                session, decision,
                incrementStep = decision.status != GuidanceStatus.CannotDetermine,
            )
            persistSession(updated, generation)
            showRestored(updated)
        } catch (_: TimeoutCancellationException) {
            ensureCurrent(generation, session.sessionId)
            showRetry("结果还没回来。稍后可以查一次，不会再截图。")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            ensureCurrent(generation, session.sessionId)
            handleFailure(error, generation, "暂时查不到上次的结果，请检查网络。")
        }
    }

    private suspend fun expireSession(generation: Long, message: String) {
        ensureCurrent(generation)
        // Invalidate actions and coordinates before suspending for local deletion.
        active = null
        confirmedTarget = null
        lastSpokenText = null
        speech.stop()
        if (entryEnabled) overlay.present(OverlayPresentation.Entry) else overlay.hide()
        mutableUiState.update {
            AgentClientUiState(
                entryEnabled = entryEnabled,
                accessibilityConnected = it.accessibilityConnected,
                deviceSetup = it.deviceSetup,
                pairingInfo = it.pairingInfo,
                invitationLocked = it.invitationLocked,
                speechState = speech.state.value,
                message = message,
            )
        }
        overlay.showMessage(message)
        try {
            clearStoredSession()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ensureCurrent(generation)
            mutableUiState.update { it.copy(message = "本地会话清除失败，请重试") }
        }
    }

    private suspend fun ensureCurrent(
        generation: Long,
        sessionId: UUID? = null,
        runId: UUID? = null,
    ) {
        currentCoroutineContext().ensureActive()
        if (!SessionReducer.accepts(generation, sessionGeneration, sessionId, active, runId)) {
            throw CancellationException("Stale session result")
        }
    }

    private suspend fun persistSession(session: StoredAgentSession, generation: Long) {
        sessionStorage.withLock {
            ensureCurrent(generation)
            store.save(session)
            ensureCurrent(generation)
            active = session
        }
    }

    private suspend fun clearStoredSession() {
        sessionStorage.withLock { store.clear() }
    }

    private fun targetIsCurrent(session: StoredAgentSession, geometry: CaptureGeometry) = capture.isTargetCurrent(
        TargetApp(session.targetPackage, session.targetLabel, geometry.windowId),
    )

    private fun showRestored(session: StoredAgentSession) {
        session.stopped?.let {
            presentStop(session, it, speak = false)
            return
        }
        // Recovered coordinates no longer describe the live screen. Only completion
        // can be replayed, and every other state waits for a new user action.
        val completed = session.lastDecision?.takeIf { it.status == GuidanceStatus.Completed }
        val message = completed?.let { it.instruction ?: "目标已经完成" }
        lastSpokenText = message
        overlay.present(
            if (message != null) OverlayPresentation.Completed(session.targetPackage, message)
            else OverlayPresentation.Ready(session.targetPackage, afterStep = session.stepNumber > 0),
        )
        mutableUiState.update {
            it.copy(
                phase = if (completed != null) ClientPhase.Completed else ClientPhase.ReadyToCapture,
                selectedPackage = session.targetPackage,
                targetLabel = session.targetLabel,
                goal = session.goal,
                stepNumber = session.stepNumber,
                instruction = message,
                confidence = completed?.confidence,
                message = if (session.lastDecision != null && completed == null) {
                    "会话已恢复，请重新识别当前界面"
                } else null,
            )
        }
    }

    private suspend fun handleFailure(error: Exception, generation: Long, fallback: String) {
        val reason = SessionStop.from(error)
        when {
            error is MissingTurn -> {
                clearCompletedRun(requireNotNull(active), generation = generation)
                showRetry("没查到上次的结果。需要再试时，点“重新截图”上传当前页面。")
            }
            error is AgentHttpException && error.statusCode == 404 ->
                expireSession(generation, "上次指引已结束，请点“帮我”重新开始。")
            reason == SessionStop.Pairing || reason == SessionStop.SecureConnection -> {
                if (reason.blocksDevice) recordAuthorizationBlock(reason.message)
                expireSession(generation, reason.message)
            }
            reason != null -> stopSession(requireNotNull(active), reason, generation)
            else -> showRetry(userMessage(error, fallback))
        }
    }

    /** Use the same safety checks on the live, lookup, and process-restoration paths. */
    private suspend fun checkedDecision(
        session: StoredAgentSession,
        snapshot: AgentRunSnapshot,
        generation: Long,
    ): GuidanceDecision? {
        val reason = SessionStop.from(snapshot)
        if (reason != null) {
            stopSession(session, reason, generation)
        } else if (snapshot.status != AgentRunStatus.Completed) {
            clearCompletedRun(session, generation = generation)
            showRetry(runFailureMessage(snapshot))
        } else {
            return snapshot.result ?: throw AgentProtocolException("Missing result")
        }
        return null
    }

    private suspend fun stopSession(session: StoredAgentSession, reason: SessionStop, generation: Long) {
        val stopped = SessionReducer.finish(session, null, incrementStep = false).copy(stopped = reason)
        // Block the action before suspending. A failed disk write must not enable retry.
        active = stopped
        presentStop(stopped, reason, speak = true)
        try {
            persistSession(stopped, generation)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            try {
                clearStoredSession()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // An older pending run can only be queried, never automatically resubmitted.
            }
        }
    }

    private fun presentStop(session: StoredAgentSession, reason: SessionStop, speak: Boolean) {
        if (reason.blocksDevice) recordAuthorizationBlock(reason.message)
        lastSpokenText = reason.message
        mutableUiState.update {
            it.copy(
                phase = ClientPhase.Stopped, message = reason.message,
                goal = session.goal, selectedPackage = session.targetPackage,
                targetLabel = session.targetLabel, stepNumber = session.stepNumber,
                instruction = null, confidence = null,
            )
        }
        overlay.present(OverlayPresentation.Retry(session.targetPackage, reason.message, RecoveryAction.Stop))
        if (speak) speech.speak(reason.message)
    }

    private fun showRetry(message: String) {
        val session = active ?: return
        lastSpokenText = message
        val action = if (session.pendingTurnId != null || session.currentRunId != null) {
            RecoveryAction.LookUp
        } else RecoveryAction.Recapture
        overlay.present(OverlayPresentation.Retry(session.targetPackage, message, action))
        speech.speak(message)
        mutableUiState.update {
            it.copy(phase = ClientPhase.Retry, message = message, instruction = null, confidence = null)
        }
    }

    private fun recordAuthorizationBlock(message: String) {
        val blocked = DeviceSetupState.Blocked(message)
        authorizationBlock = blocked
        mutableUiState.update { it.copy(deviceSetup = blocked) }
    }

    private fun userMessage(error: Exception, fallback: String): String {
        if (error.isTlsFailure()) return SessionStop.SecureConnection.message
        if (error is AgentHttpException) {
            SessionStop.from(error)?.let { reason ->
                if (reason.blocksDevice) recordAuthorizationBlock(reason.message)
                return reason.message
            }
            return when (error.code) {
                "service_busy", "queue_full", "service_paused", "service_unavailable" -> "服务繁忙，请稍后重试"
                "device_capacity_reached" -> "试点设备名额已满，请联系邀请人"
                "session_capacity_reached" -> "本机保留的会话已达上限，请稍后重试"
                "device_run_in_progress" -> "原任务仍在处理，请稍后重试"
                else -> when (error.statusCode) {
                    404 -> "暂时没找到上次的结果。"
                    409 -> "当前任务状态已变化，请稍后重试"
                    422 -> "暂时无法识别这张图，请检查页面。"
                    429, 503 -> "服务繁忙，请稍后重试"
                    else -> fallback
                }
            }
        }
        return when (error) {
            is AgentProtocolException -> "服务器响应格式不兼容，请更新应用"
            is UnsafeScreenException -> UnsafeScreenException.MESSAGE
            is IllegalStateException -> "页面变了或保存失败。请回到原来的页面再试。"
            else -> fallback
        }
    }

    private fun runFailureMessage(snapshot: AgentRunSnapshot): String = when {
        snapshot.status == AgentRunStatus.Cancelled -> "这次识别已取消。需要帮助时可以再试。"
        snapshot.errorCode in setOf("queue_full", "queue_timeout", "service_busy", "service_paused") ->
            "当前使用人数较多，请稍后重试"
        snapshot.errorCode == "agent_timeout" -> "这次等得有点久。请让页面保持不动，再试一次。"
        else -> "识别服务暂时不可用，请稍后重试"
    }

    private companion object {
        const val MAX_GOAL_LENGTH = 500
        const val SESSION_TTL_SECONDS = 60 * 60L
    }
}
