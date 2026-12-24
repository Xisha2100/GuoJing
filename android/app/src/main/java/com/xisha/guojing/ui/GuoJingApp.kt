package com.xisha.guojing.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.xisha.guojing.R
import com.xisha.guojing.session.AgentSessionPort
import com.xisha.guojing.session.PairingDocuments
import com.xisha.guojing.speech.SpeechState

@Composable
fun GuoJingApp(
    controller: AgentSessionPort,
    documents: PairingDocuments,
    onOpenAccessibilitySettings: () -> Unit,
) {
    val model: AgentViewModel = viewModel(factory = AgentViewModel.factory(controller))
    val state by model.uiState.collectAsStateWithLifecycle()
    GuoJingScreen(
        state = state,
        onEntryChanged = model::setEntryEnabled,
        onReadHome = controller::readHome,
        exportRequest = { model.exportRequest(documents, it) },
        importCertificate = { model.importCertificate(documents, it) },
        onEnd = model::endSession,
        onOpenAccessibilitySettings = onOpenAccessibilitySettings,
        onInvitationChanged = model::setInvitationDraft,
        onSaveInvitation = model::saveInvitation,
        onInvitationExpanded = model::setInvitationExpanded,
        onRefreshDevice = model::refreshDeviceStatus,
        onConfirmDisableEntry = model::confirmDisableEntry,
        onDismissDisableEntry = model::dismissDisableEntry,
    )
}

@Composable
fun GuoJingScreen(
    state: HomeUiState,
    onEntryChanged: (Boolean) -> Unit,
    onEnd: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onInvitationChanged: (String) -> Unit = {},
    onSaveInvitation: () -> Unit = {},
    onInvitationExpanded: (Boolean) -> Unit = {},
    onRefreshDevice: () -> Unit = {},
    onConfirmDisableEntry: () -> Unit = {},
    onDismissDisableEntry: () -> Unit = {},
    onReadHome: (String?) -> Unit = {},
    exportRequest: (String) -> Unit = {},
    importCertificate: (String) -> Unit = {},
) {
    val scroll = rememberScrollState()
    var showHelp by rememberSaveable { mutableStateOf(false) }
    val reading = state.homeReading()
    var largeHelp by remember(reading) { mutableStateOf(false) }
    var askedToRead by remember(reading) { mutableStateOf(false) }
    val speech = state.session.speechState
    LifecycleStartEffect(reading) {
        onStopOrDispose { if (reading != null) onReadHome(null) }
    }
    LaunchedEffect(speech, reading) {
        if (askedToRead && speech == SpeechState.Unavailable) largeHelp = true
        if (speech != SpeechState.Speaking) askedToRead = false
    }
    var focusInvitation by remember { mutableStateOf(false) }
    val invitationFocus = remember { FocusRequester() }
    val editInvitation: () -> Unit = {
        onInvitationExpanded(true)
        focusInvitation = true
    }
    LaunchedEffect(focusInvitation, state.showInvitationForm) {
        if (focusInvitation && state.showInvitationForm && state.canEditInvitation) {
            scroll.scrollTo(0)
            invitationFocus.requestFocus()
            focusInvitation = false
        }
    }
    LaunchedEffect(state.invitationSaved, state.session.accessibilityConnected) {
        // Returning from Settings can otherwise leave the new instructions above the viewport.
        if (state.invitationSaved || state.session.accessibilityConnected) scroll.scrollTo(0)
    }
    Scaffold(containerColor = MaterialTheme.colorScheme.background) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).imePadding()
                .testTag("home_scroll").verticalScroll(scroll)
                .padding(horizontal = 18.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                Modifier.widthIn(max = 560.dp).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                HomeHeader(
                    speech = speech.takeIf { reading != null },
                    onRead = {
                        when (speech) {
                            SpeechState.Idle -> {
                                askedToRead = true
                                onReadHome(reading)
                            }
                            SpeechState.Speaking -> onReadHome(null)
                            SpeechState.Unavailable -> largeHelp = true
                        }
                    },
                    onHelp = {
                        onReadHome(null)
                        showHelp = true
                    },
                )
                if (state.hasSession) {
                    CurrentSessionCard(state.session, onEnd)
                } else if (nextPreparation(state.session) == PreparationAction.Pairing) {
                    PairingCard(state, exportRequest, importCertificate)
                } else {
                    NextStepCard(
                        state = state,
                        onEditInvitation = editInvitation,
                        onOpenSettings = onOpenAccessibilitySettings,
                        onEnableEntry = { onEntryChanged(true) },
                        onRefreshDevice = onRefreshDevice,
                    ) {
                        InvitationForm(
                            state, onInvitationChanged, onSaveInvitation,
                            onCancel = { onInvitationExpanded(false) },
                            focusRequester = invitationFocus,
                        )
                    }
                    state.session.message?.takeUnless {
                        it == devicePreparationLabel(state.session.deviceSetup)
                    }?.let { HomeMessage(it) }
                }
                PreparationCard(state, editInvitation, onOpenAccessibilitySettings, onEntryChanged)
                if (!state.hasSession && state.session.pairingInfo?.certificateExpiresAt != null) {
                    PairingCard(state, exportRequest, importCertificate)
                }
                PrivacyNote()
            }
        }
    }
    if (largeHelp && reading != null) LargePrintHelp(reading, onClose = { largeHelp = false })
    if (showHelp) UsageHelp(onClose = { showHelp = false })
    if (state.confirmDisableEntry) {
        AlertDialog(
            modifier = Modifier.testTag("disable_entry_dialog"),
            onDismissRequest = onDismissDisableEntry,
            title = { Text("关闭悬浮入口？", style = MaterialTheme.typography.titleLarge) },
            text = { Text("关闭后会结束当前指引。需要帮助时，可以在首页重新打开入口。") },
            confirmButton = {
                TextButton(onClick = onConfirmDisableEntry) { Text("关闭并结束指引") }
            },
            dismissButton = {
                TextButton(onClick = onDismissDisableEntry) { Text("继续本次指引") }
            },
        )
    }
}

@Composable
internal fun HomePrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(16.dp),
        colors = ButtonDefaults.buttonColors(
            disabledContainerColor = colors.primaryContainer,
            disabledContentColor = colors.onSurfaceVariant,
        ),
        modifier = modifier.fillMaxWidth().heightIn(min = 58.dp),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 14.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f, fill = false))
        if (enabled) {
            Icon(
                painterResource(R.drawable.ic_arrow), null,
                Modifier.padding(start = 10.dp).size(22.dp),
            )
        }
    }
}
