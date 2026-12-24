package com.xisha.guojing.ui

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.xisha.guojing.session.DeviceSetupState

private class LocalRequestFile : ActivityResultContracts.CreateDocument("application/octet-stream") {
    override fun createIntent(context: android.content.Context, input: String): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

private class LocalCertificate : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: android.content.Context, input: Array<String>): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

@Composable
internal fun PairingCard(
    state: HomeUiState,
    exportRequest: (String) -> Unit,
    importCertificate: (String) -> Unit,
) {
    val required = state.session.deviceSetup == DeviceSetupState.PairingRequired
    val info = state.session.pairingInfo
    var expanded by rememberSaveable { mutableStateOf(false) }
    var pickerError by remember { mutableStateOf(false) }
    val save = rememberLauncherForActivityResult(LocalRequestFile()) { uri ->
        if (uri != null) exportRequest(uri.toString())
    }
    val open = rememberLauncherForActivityResult(LocalCertificate()) { uri ->
        if (uri != null) importCertificate(uri.toString())
    }
    HomeCard(Modifier.testTag("pairing_card")) {
        if (!required) {
            if (info?.renewSoon == true) HomeMessage("配对证书将在两周内到期，请联系家人续期。")
            OutlinedButton(onClick = { expanded = !expanded }, modifier = Modifier.fillMaxWidth()) {
                Text(if (expanded) "收起配对资料" else "查看配对资料与续期")
            }
        }
        if (required || expanded) {
            Text("配对此手机", style = MaterialTheme.typography.titleLarge)
            Caption("请家人当面帮忙。把申请保存到本机，用数据线交给家人签发证书。配对不联网，不截图。")
            HomePrimaryButton(
                if (info == null) "保存配对申请" else "重新导出申请",
                {
                    pickerError = false
                    try {
                        save.launch("guojing.csr")
                    } catch (_: android.content.ActivityNotFoundException) {
                        pickerError = true
                    }
                },
                enabled = !state.pairingBusy,
                modifier = Modifier.testTag("export_pairing"),
            )
            if (info != null) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Caption("请与家人逐项核对安装编号和公钥指纹（SHA-256）")
                    Text(info.installationId.toString(), fontFamily = FontFamily.Monospace)
                    Text(info.fingerprint, fontFamily = FontFamily.Monospace)
                    info.certificateExpiresAt?.let { Caption("证书到期时间（UTC） $it") }
                }
            }
            OutlinedButton(
                onClick = {
                    pickerError = false
                    try {
                        open.launch(arrayOf("*/*"))
                    } catch (_: android.content.ActivityNotFoundException) {
                        pickerError = true
                    }
                },
                enabled = !state.pairingBusy,
                modifier = Modifier.fillMaxWidth().testTag("import_pairing"),
            ) { Text("导入这台手机的证书") }
        }
        if (pickerError) HomeMessage("找不到本机文件管理器，请联系家人。")
        if (state.pairingBusy) Caption("正在处理本机配对资料…")
        state.pairingMessage?.let { HomeMessage(it) }
    }
}
