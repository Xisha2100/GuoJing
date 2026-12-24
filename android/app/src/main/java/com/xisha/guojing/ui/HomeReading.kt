package com.xisha.guojing.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.xisha.guojing.session.DeviceSetupState

/** Fixed phrases only. Never interpolate the invitation, goal, clipboard, or server response. */
internal fun HomeUiState.homeReading(): String? {
    if (hasSession) return null
    if (showInvitationForm) return when {
        invitationSaving -> "正在保存邀请码，请稍等。"
        invitationError != null -> "没能保存。请让邀请人帮忙，看看邀请码有没有复制完整。"
        session.deviceSetup != DeviceSetupState.MissingInvitation ->
            "更换后，会保留原有配对资料。如果只是不小心点进来，请点取消更换。"
        invitationDraft.isNotBlank() -> "邀请码已经填好。请点保存邀请码。现在只保存在这台手机上。"
        else -> "第一次用，请找邀请你的人拿到老牌子邀请码。复制整段邀请码，回到这里，点粘贴，再点保存邀请码。不要填短信验证码。"
    }
    return when (nextPreparation(session)) {
        PreparationAction.Loading -> "正在看看手机准备好了没有，请稍等。"
        PreparationAction.Accessibility ->
            "在系统设置里找到老牌子界面指引，打开服务开关。系统可能会问能否完全控制手机。这项权限能查看屏幕。老牌子只在你确认后截图上传，不会替你点击。不放心可以选拒绝，以后再开。"
        PreparationAction.Entry -> "请点打开悬浮入口。以后在别的应用里，需要帮助时，点屏幕边上的帮我。"
        PreparationAction.Ready ->
            "准备好了。打开需要帮助的应用，点屏幕边上的帮我。选一件事，或者自己写。确认屏幕上没有隐私，再点开始指引，会上传当前截图。随时可以点结束。"
        PreparationAction.Blocked -> "开通资料暂时不能用。请找邀请你的人帮忙，别把密码或验证码告诉别人。"
        PreparationAction.Failed -> "没能读出手机上的开通资料。请点重试读取。"
        PreparationAction.Pairing -> "请家人当面帮忙。先保存配对申请，核对安装编号和公钥指纹，再导入家人签发的证书。"
        PreparationAction.Invitation -> null
    }
}

@Composable
internal fun LargePrintHelp(reading: String, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text("接下来怎么做", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(reading, style = MaterialTheme.typography.headlineSmall)
                Caption("这台手机暂时不能离线朗读中文。可以请家人帮忙检查系统的语音设置。")
            }
        },
        confirmButton = { HomePrimaryButton("知道了", onClose, Modifier.testTag("dismiss_large_help")) },
    )
}

@Composable
internal fun InvitationHelp(onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text("邀请码从哪儿来？", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text("老牌子目前只对受邀用户开放。请联系邀请你的人，索取这台手机专用的邀请码。",
                    style = MaterialTheme.typography.bodyLarge)
                Text("可以请家人帮忙复制整段邀请码，回到首页，点“粘贴”，再点“保存邀请码”。",
                    style = MaterialTheme.typography.bodyLarge)
                HomeMessage("这里只填老牌子邀请码。不要填短信验证码、银行卡号或密码。")
            }
        },
        confirmButton = { HomePrimaryButton("知道了", onClose) },
    )
}
