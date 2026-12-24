package com.xisha.guojing.data

import androidx.test.platform.app.InstrumentationRegistry
import com.xisha.guojing.BuildConfig
import com.xisha.guojing.GuoJingApplication
import com.xisha.guojing.session.DeviceSetupState
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Opt in only on a disposable emulator. A maintainer signs the public request between phases. */
class FamilyPairingSmokeTest {
    @Test
    fun local_pairing_with_the_offline_issuer() {
        val phase = InstrumentationRegistry.getArguments().getString("guojingFamilySmoke")
        assumeTrue(phase == "request" || phase == "import")
        assumeTrue(android.os.Build.MODEL.contains("sdk"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val session = (context.applicationContext as GuoJingApplication).agentSessionController
        check(BuildConfig.CLIENT_CA_DER.isNotEmpty())
        runBlocking {
            withTimeout(10000) {
                session.uiState.first { it.deviceSetup != DeviceSetupState.Loading }
            }
            check(session.uiState.value.deviceSetup == DeviceSetupState.PairingRequired)
            val id = File(context.filesDir, "installation.txt")
            if (phase == "request") {
                val csr = withContext(Dispatchers.Main) { checkNotNull(session.exportPairingRequest()) }
                val info = checkNotNull(session.uiState.value.pairingInfo)
                File(context.filesDir, "phone.csr").writeText(csr)
                id.writeText("${info.installationId}\n${info.fingerprint}\n")
            } else {
                val pem = File(context.filesDir, "leaf.pem").readText()
                withContext(Dispatchers.Main) {
                    assertTrue(session.importPairingCertificate(pem))
                    assertTrue(runCatching { session.importPairingCertificate(pem + pem) }.isFailure)
                }
                val info = checkNotNull(session.uiState.value.pairingInfo)
                assertEquals(id.readLines(), listOf(info.installationId.toString(), info.fingerprint))
                assertEquals(DeviceSetupState.MissingInvitation, session.uiState.value.deviceSetup)
            }
        }
    }
}
