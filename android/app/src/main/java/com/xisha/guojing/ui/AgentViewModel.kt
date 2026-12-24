package com.xisha.guojing.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.xisha.guojing.session.AgentSessionPort
import com.xisha.guojing.session.PairingDocuments
import com.xisha.guojing.session.ClientPhase
import com.xisha.guojing.session.InvitationSaveResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class AgentViewModel(private val controller: AgentSessionPort) : ViewModel() {
    private val mutableUiState = MutableStateFlow(HomeUiState(session = controller.uiState.value))
    val uiState: StateFlow<HomeUiState> = mutableUiState.asStateFlow()

    init {
        viewModelScope.launch {
            controller.uiState.collect { session ->
                mutableUiState.update {
                    it.copy(
                        session = session,
                        confirmDisableEntry = it.confirmDisableEntry &&
                            session.phase != ClientPhase.Setup,
                    )
                }
            }
        }
    }

    fun exportRequest(documents: PairingDocuments, destination: String) = pairingOperation(
        "申请已保存。请与家人当面核对编号和公钥指纹。",
        "未能导出申请。请检查本机存储与配对资料。",
    ) {
        documents.writeRequest(destination, checkNotNull(controller.exportPairingRequest()))
    }

    fun importCertificate(documents: PairingDocuments, source: String) = pairingOperation(
        "已导入这台手机的配对证书。",
        "证书未导入。请家人核对本机申请、签发机构和有效期。",
    ) {
        check(controller.importPairingCertificate(documents.readCertificate(source)))
    }

    private fun pairingOperation(success: String, failure: String, action: suspend () -> Unit) {
        val state = mutableUiState.value
        if (state.hasSession || state.invitationSaving || state.pairingBusy) return
        mutableUiState.update { it.copy(pairingBusy = true, pairingMessage = null) }
        viewModelScope.launch {
            try {
                action()
                mutableUiState.update { it.copy(pairingMessage = success) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                mutableUiState.update { it.copy(pairingMessage = failure) }
            } finally {
                mutableUiState.update { it.copy(pairingBusy = false) }
            }
        }
    }

    fun setInvitationDraft(value: String) {
        if (!mutableUiState.value.canEditInvitation) return
        mutableUiState.update {
            it.copy(invitationDraft = value, invitationError = null, invitationSaved = false)
        }
    }

    fun setInvitationExpanded(expanded: Boolean) {
        if (!mutableUiState.value.canEditInvitation) return
        mutableUiState.update {
            it.copy(
                invitationExpanded = expanded, invitationSaved = false, invitationError = null,
                invitationDraft = if (expanded) it.invitationDraft else "",
            )
        }
    }

    fun saveInvitation() {
        val state = mutableUiState.value
        if (!state.canEditInvitation) return
        if (state.invitationDraft.isBlank()) {
            mutableUiState.update { it.copy(invitationError = "请输入邀请码") }
            return
        }
        mutableUiState.update {
            it.copy(invitationSaving = true, invitationError = null, invitationSaved = false)
        }
        viewModelScope.launch {
            try {
                when (val result = controller.saveInvitation(state.invitationDraft)) {
                    InvitationSaveResult.Saved -> mutableUiState.update {
                        it.copy(
                            invitationDraft = "", invitationExpanded = false,
                            invitationSaved = true, invitationError = null,
                        )
                    }
                    is InvitationSaveResult.Failed -> mutableUiState.update {
                        it.copy(invitationError = result.message)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                mutableUiState.update { it.copy(invitationError = "邀请码保存失败，请重试") }
            } finally {
                mutableUiState.update { it.copy(invitationSaving = false) }
            }
        }
    }

    fun setEntryEnabled(value: Boolean) {
        if (!value && controller.uiState.value.phase != ClientPhase.Setup) {
            mutableUiState.update { it.copy(confirmDisableEntry = true) }
        } else {
            controller.setEntryEnabled(value)
        }
    }

    fun confirmDisableEntry() {
        if (!mutableUiState.value.confirmDisableEntry) return
        mutableUiState.update { it.copy(confirmDisableEntry = false) }
        controller.setEntryEnabled(false)
    }

    fun dismissDisableEntry() {
        mutableUiState.update { it.copy(confirmDisableEntry = false) }
    }

    fun refreshDeviceStatus() = controller.refreshDeviceStatus()
    fun endSession() = controller.endSession()

    companion object {
        fun factory(controller: AgentSessionPort): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T =
                    AgentViewModel(controller) as T
            }
    }
}
