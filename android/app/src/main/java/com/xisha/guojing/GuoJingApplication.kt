package com.xisha.guojing

import android.app.Application
import com.xisha.guojing.data.FamilyTransport
import com.xisha.guojing.data.HttpAgentRepository
import com.xisha.guojing.observation.AccessibilityRuntimeBridge
import com.xisha.guojing.session.AgentSessionController
import com.xisha.guojing.session.EncryptedDeviceAccessStore
import com.xisha.guojing.session.EncryptedActiveSessionStore
import com.xisha.guojing.session.LocalEntryPreference
import com.xisha.guojing.speech.AndroidSpeechPort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

class GuoJingApplication : Application() {
    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var speech: AndroidSpeechPort

    lateinit var agentSessionController: AgentSessionController
        private set

    override fun onCreate() {
        super.onCreate()
        check(BuildConfig.API_BASE_URL.startsWith("https://")) {
            "Release API_BASE_URL must use HTTPS"
        }
        speech = AndroidSpeechPort(this)
        val deviceStore = EncryptedDeviceAccessStore(this)
        val transport = FamilyTransport(BuildConfig.CLIENT_CA_DER)
        agentSessionController = AgentSessionController(
            pairing = transport,
            repository = HttpAgentRepository(BuildConfig.API_BASE_URL, deviceStore, transport),
            capture = AccessibilityRuntimeBridge,
            overlay = AccessibilityRuntimeBridge,
            speech = speech,
            store = EncryptedActiveSessionStore(this),
            scope = applicationScope,
            deviceStore = deviceStore,
            entryPreference = LocalEntryPreference(this),
        )
        AccessibilityRuntimeBridge.setActions(agentSessionController)
    }

    override fun onTerminate() {
        speech.close()
        applicationScope.cancel()
        super.onTerminate()
    }
}
