package com.xisha.guojing.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xisha.guojing.R
import com.xisha.guojing.session.AgentClientUiState
import com.xisha.guojing.session.ClientPhase
import com.xisha.guojing.session.DeviceSetupState
import com.xisha.guojing.speech.SpeechState
import com.xisha.guojing.ui.theme.Success
import com.xisha.guojing.ui.theme.WarmHighlight

@Composable
internal fun HomeHeader(
    speech: SpeechState?,
    onRead: () -> Unit,
    onHelp: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val scale = LocalDensity.current.fontScale
        val stacked = speech != null && maxWidth.value < 258 * scale
        val withLogo = stacked || maxWidth.value >= 306 * scale
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                if (stacked) Modifier.fillMaxWidth() else Modifier.heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (withLogo) Image(painterResource(R.drawable.ic_launcher), null, Modifier.size(42.dp))
                Text(
                    "老牌子", style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.padding(start = if (withLogo) 8.dp else 0.dp).semantics { heading() },
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (speech != null) {
                    FilledTonalButton(
                        onClick = onRead, modifier = Modifier.heightIn(min = 48.dp).testTag("read_home"),
                        contentPadding = PaddingValues(horizontal = 12.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.primary,
                        ),
                    ) {
                        if (speech == SpeechState.Idle) {
                            Icon(painterResource(R.drawable.ic_speaker), null, Modifier.padding(end = 5.dp).size(22.dp))
                        }
                        Text(
                            when (speech) {
                                SpeechState.Idle -> "听一听"
                                SpeechState.Speaking -> "停止朗读"
                                SpeechState.Unavailable -> "放大看"
                            },
                            style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold,
                        )
                    }
                }
                TextButton(onClick = onHelp, modifier = Modifier.testTag("usage_help").heightIn(min = 48.dp)) {
                    if (scale < 1.35f) Icon(painterResource(R.drawable.ic_help), null, Modifier.size(21.dp))
                    Text("帮助", Modifier.padding(start = 5.dp), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
internal fun HomeCard(
    modifier: Modifier = Modifier,
    header: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column {
            header()
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                content = content,
            )
        }
    }
}

@Composable
private fun IllustratedTitle(label: String, title: String, ready: Boolean) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // Let large type occupy the full width instead of covering the illustration.
        val illustrated = maxWidth.value >= 320 * LocalDensity.current.fontScale
        val titleSize = if (illustrated && maxWidth < 360.dp) 24.sp else 27.sp
        if (illustrated) {
            Image(
                painterResource(R.drawable.home_landscape), null,
                modifier = Modifier.fillMaxWidth().aspectRatio(360f / 140f),
                contentScale = ContentScale.FillBounds,
            )
        } else {
            Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(WarmHighlight, colors.surface))))
        }
        Column(
            Modifier.align(Alignment.CenterStart)
                .fillMaxWidth(if (illustrated) 0.62f else 1f)
                .padding(start = 20.dp, top = 14.dp, end = 6.dp, bottom = if (illustrated) 28.dp else 0.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val accent = if (ready) Success else colors.primary
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(18.dp, 4.dp).background(accent, CircleShape))
                Text(
                    label, Modifier.padding(start = 7.dp), color = accent,
                    style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold,
                )
            }
            Text(
                title,
                style = MaterialTheme.typography.headlineSmall,
                fontSize = titleSize,
                lineHeight = 36.sp,
                modifier = Modifier.semantics { heading(); liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}

@Composable
internal fun NextStepCard(
    state: HomeUiState,
    onEditInvitation: () -> Unit,
    onOpenSettings: () -> Unit,
    onEnableEntry: () -> Unit,
    onRefreshDevice: () -> Unit,
    invitationContent: @Composable () -> Unit,
) {
    val action = nextPreparation(state.session)
    val editing = state.showInvitationForm && action != PreparationAction.Invitation
    val ready = action == PreparationAction.Ready && !editing
    val label = when {
        editing -> "本机设置"
        ready -> "准备就绪"
        action == PreparationAction.Invitation -> "初次使用"
        action == PreparationAction.Accessibility && state.session.deviceSetup == DeviceSetupState.InvitationSaved ->
            "邀请码已保存"
        action == PreparationAction.Blocked || action == PreparationAction.Failed -> "需要处理"
        else -> "使用准备"
    }
    val title = if (editing) "更换邀请码" else when (action) {
        PreparationAction.Loading -> "正在读取资料"
        PreparationAction.Pairing -> "配对此手机"
        PreparationAction.Invitation -> "先保存邀请码"
        PreparationAction.Accessibility -> "开启指引服务"
        PreparationAction.Entry -> "入口已关闭"
        PreparationAction.Ready -> "可以开始使用了"
        PreparationAction.Blocked -> "请联系家人"
        PreparationAction.Failed -> "读取资料失败"
    }
    HomeCard(
        Modifier.testTag("next_step_card"),
        header = { IllustratedTitle(label, title, ready) },
    ) {
        if (state.showInvitationForm) {
            invitationContent()
            return@HomeCard
        }
        when (action) {
            PreparationAction.Loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
            PreparationAction.Accessibility -> {
                HelpStep("1", "在系统设置里找到\n“老牌子界面指引”")
                HelpStep("2", "打开服务开关，再返回这里")
                PermissionNotice()
                HomePrimaryButton("去开启指引服务", onOpenSettings)
            }
            PreparationAction.Entry -> {
                Text("开启后，屏幕边缘会出现“帮我”按钮。", style = MaterialTheme.typography.bodyLarge)
                HomePrimaryButton("打开悬浮入口", onEnableEntry)
            }
            PreparationAction.Ready -> {
                HelpStep("1", "打开需要帮助的应用")
                HelpStep("2", "点屏幕边缘的“帮我”")
                HelpStep("3", "选一件事，点“开始指引”")
                Caption("“帮我”挡住了？按住它，拖到另一边。")
                if (state.session.deviceSetup == DeviceSetupState.InvitationSaved) {
                    Caption("首次确认目标时，会联网激活本机。")
                }
            }
            PreparationAction.Blocked, PreparationAction.Failed -> {
                HomeMessage(devicePreparationLabel(state.session.deviceSetup))
                if (action == PreparationAction.Failed) HomePrimaryButton("重试读取", onRefreshDevice)
                else if (state.canEditInvitation) HomePrimaryButton("更换邀请码", onEditInvitation)
            }
            PreparationAction.Pairing, PreparationAction.Invitation -> Unit
        }
    }
}

@Composable
internal fun PermissionNotice() {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("permission_notice"),
        shape = RoundedCornerShape(16.dp),
        color = WarmHighlight,
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_shield), null, Modifier.size(22.dp), tint = colors.primary)
                Text(
                    "看到“完全控制”怎么办？", Modifier.padding(start = 6.dp),
                    style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold,
                )
            }
            Text(
                "这项权限能查看屏幕。老牌子只在你确认后截图上传，不会替你点击。",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                "不放心可以选“拒绝”，以后再开。", style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
internal fun Caption(text: String, modifier: Modifier = Modifier) {
    Text(
        text, modifier, style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun HomeMessage(message: String) {
    Surface(
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = RoundedCornerShape(12.dp),
    ) {
        Text(message, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun CurrentSessionCard(state: AgentClientUiState, onEnd: () -> Unit) {
    val title = when (state.phase) {
        ClientPhase.Setup -> "准备开始"
        ClientPhase.CreatingSession -> "正在准备指引"
        ClientPhase.ReadyToCapture -> "回到目标应用"
        ClientPhase.Capturing -> "正在获取界面"
        ClientPhase.WaitingForAgent -> "正在识别界面"
        ClientPhase.ShowingGuidance -> "第 ${state.stepNumber} 步"
        ClientPhase.Retry -> "需要再试一次"
        ClientPhase.Stopped -> "先停一下"
        ClientPhase.Completed -> "目标已完成"
    }
    HomeCard(
        Modifier.testTag("session_card"),
        header = { IllustratedTitle("当前指引", title, state.phase == ClientPhase.Completed) },
    ) {
        state.targetLabel?.let { Caption(it) }
        if (state.goal.isNotBlank()) Text(state.goal, style = MaterialTheme.typography.titleLarge)
        state.message?.let {
            if (state.phase == ClientPhase.ReadyToCapture) Caption(it) else HomeMessage(it)
        }
        when (state.phase) {
            ClientPhase.ShowingGuidance, ClientPhase.Completed ->
                state.instruction?.let { Text(it, style = MaterialTheme.typography.bodyLarge) }
            ClientPhase.CreatingSession, ClientPhase.Capturing, ClientPhase.WaitingForAgent ->
                LinearProgressIndicator(Modifier.fillMaxWidth())
            else -> Unit
        }
        if ((state.phase == ClientPhase.ReadyToCapture && state.message == null) ||
            state.phase == ClientPhase.ShowingGuidance ||
            state.phase == ClientPhase.Retry
        ) {
            Caption("请回到目标应用，使用悬浮按钮继续。")
        }
        OutlinedButton(
            onClick = onEnd, shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
        ) {
            Text("结束本次指引", style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
internal fun UsageHelp(onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text("怎样使用老牌子", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                HelpStep("1", "先请家人当面配对，再保存邀请码。卸载后需要重新配对。")
                HelpStep("2", "在系统无障碍设置里找到“老牌子界面指引”。系统可能提示“完全控制”。不放心可以拒绝，已保存的邀请码会保留。")
                HelpStep("3", "在需要帮助的应用里点“帮我”。选一件事或自己写，再点“开始指引”。按钮挡住了，可以按住拖开。")
                HelpStep("4", "按提示自己操作。点“下一步”会再次截图。想再听就点“重播”，没有语音时可点“放大”。随时可以点“结束”。")
                HelpStep("5", "没收到结果时，点“查结果”不会再截图。“重新截图”会上传当前页面。")
                HelpStep("6", "只想暂时隐藏“帮我”，关闭首页的悬浮入口。想收回权限，点首页的“界面指引服务”，去系统设置里关闭。")
                Caption("请避开密码、验证码和支付页面。有人催你转钱或共享屏幕时，先停下来找信任的人确认。")
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("知道了") } },
    )
}

@Composable
private fun HelpStep(number: String, text: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(
            Modifier.sizeIn(minWidth = 32.dp, minHeight = 32.dp)
                .background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(number, color = MaterialTheme.colorScheme.primary, fontSize = 17.sp, fontWeight = FontWeight.Bold)
        }
        Text(text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
    }
}

@Composable
internal fun PrivacyNote() {
    Row(
        Modifier.testTag("privacy_note").padding(start = 5.dp, end = 5.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Icon(painterResource(R.drawable.ic_shield), null, Modifier.padding(top = 2.dp).size(22.dp), tint = Success)
        Caption("点“帮我”不会截图。点“开始指引”或要求再看一步时，才会上传当前截图。")
    }
}
