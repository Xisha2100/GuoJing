package com.xisha.guojing.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xisha.guojing.R
import com.xisha.guojing.model.validInvitation
import com.xisha.guojing.session.DeviceSetupState
import com.xisha.guojing.ui.theme.Amber
import com.xisha.guojing.ui.theme.Success
import com.xisha.guojing.ui.theme.SuccessTint
import com.xisha.guojing.ui.theme.WarmHighlight
import kotlinx.coroutines.launch

@Composable
internal fun PreparationCard(
    state: HomeUiState,
    onEditInvitation: () -> Unit,
    onOpenSettings: () -> Unit,
    onEntryChanged: (Boolean) -> Unit,
) {
    val session = state.session
    val colors = MaterialTheme.colorScheme
    var explainService by remember(session.accessibilityConnected) { mutableStateOf(false) }
    HomeCard(Modifier.testTag("preparation_card")) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "准备事项", style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f).semantics { heading() },
            )
            Text(
                "${state.completedItems} / 3", color = if (state.completedItems == 3) Success else colors.primary,
                style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { stateDescription = "已完成 ${state.completedItems} 项，共 3 项" },
            )
        }
        val editable = state.canEditInvitation && !state.showInvitationForm
        PreparationRow(
            icon = R.drawable.ic_key,
            title = "邀请码",
            status = when (session.deviceSetup) {
                DeviceSetupState.Activated -> "已开通"
                DeviceSetupState.InvitationSaved -> "已保存"
                DeviceSetupState.PairingRequired -> "待配对"
                DeviceSetupState.MissingInvitation -> "待填写"
                DeviceSetupState.Loading -> "读取中"
                is DeviceSetupState.Failed -> "读取失败"
                is DeviceSetupState.Blocked -> "需更换"
            },
            done = state.hasInvitation,
            showArrow = editable,
            modifier = Modifier.testTag("invitation_edit")
                .clickable(enabled = editable, onClickLabel = "更换邀请码", onClick = onEditInvitation),
        )
        if (state.hasSession) Caption("请先结束当前指引，再更换邀请码")
        HorizontalDivider(color = colors.outlineVariant)
        PreparationRow(
            icon = R.drawable.ic_compass,
            title = "界面指引服务",
            status = if (session.accessibilityConnected) "已连接" else "待开启",
            done = session.accessibilityConnected,
            showArrow = true,
            modifier = Modifier.testTag("service_settings")
                .clickable(onClickLabel = "查看和管理指引权限") {
                    if (session.accessibilityConnected) onOpenSettings() else explainService = true
                },
        )
        if (session.accessibilityConnected) {
            Caption("要收回权限，点上面的“界面指引服务”，在系统设置里关闭。")
        }
        HorizontalDivider(color = colors.outlineVariant)
        PreparationRow(
            icon = R.drawable.ic_bubble,
            title = "悬浮入口",
            status = null,
            done = session.entryEnabled,
            modifier = Modifier.testTag("entry_toggle")
                .semantics { stateDescription = if (session.entryEnabled) "已打开" else "已关闭" }
                .toggleable(
                    session.entryEnabled, enabled = session.deviceSetup != DeviceSetupState.Loading,
                    role = Role.Switch, onValueChange = onEntryChanged,
                ),
        )
    }
    if (explainService) {
        AlertDialog(
            onDismissRequest = { explainService = false },
            title = { Text("老牌子界面指引") },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text("开启后，其他应用里会出现“帮我”。需要时可以回到系统设置中关闭。")
                    PermissionNotice()
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    explainService = false
                    onOpenSettings()
                }) { Text("去系统设置") }
            },
            dismissButton = {
                TextButton(onClick = { explainService = false }) { Text("暂时不开") }
            },
        )
    }
}

@Composable
private fun PreparationRow(
    @DrawableRes icon: Int,
    title: String,
    status: String?,
    done: Boolean,
    modifier: Modifier,
    showArrow: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val (ink, tint) = when (icon) {
        R.drawable.ic_key -> Amber to WarmHighlight
        R.drawable.ic_compass -> colors.primary to colors.primaryContainer
        else -> Success to SuccessTint
    }
    BoxWithConstraints(modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        val stack = maxWidth.value < 278 * LocalDensity.current.fontScale
        Row(
            Modifier.fillMaxWidth().align(Alignment.Center),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (!stack) {
                Box(
                    Modifier.size(42.dp).background(tint, RoundedCornerShape(13.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(painterResource(icon), null, Modifier.size(23.dp), tint = ink)
                }
            }
            Column(Modifier.weight(1f)) {
                Text(
                    title, style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium, fontSize = 19.sp,
                )
                if (stack && status != null) StatusLabel(status, done)
            }
            if (status == null) {
                Switch(
                    checked = done, onCheckedChange = null,
                    colors = SwitchDefaults.colors(
                        checkedTrackColor = Success, uncheckedTrackColor = colors.outlineVariant,
                        uncheckedThumbColor = colors.onSurfaceVariant,
                    ),
                )
            } else if (!stack) {
                StatusLabel(status, done)
            }
            if (showArrow) Icon(painterResource(R.drawable.ic_right), null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun StatusLabel(label: String, done: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (done) Icon(painterResource(R.drawable.ic_check), null, Modifier.padding(end = 3.dp).size(18.dp), tint = Success)
        Text(
            label, style = MaterialTheme.typography.bodyMedium,
            color = if (done) Success else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun InvitationForm(
    state: HomeUiState,
    onChanged: (String) -> Unit,
    onSave: () -> Unit,
    onCancel: () -> Unit,
    focusRequester: FocusRequester,
) {
    val focus = LocalFocusManager.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var pasteError by remember { mutableStateOf<String?>(null) }
    var showInvitationHelp by remember { mutableStateOf(false) }
    var confirmReplacement by remember(state.invitationDraft, state.session.deviceSetup) { mutableStateOf(false) }
    val canSubmit = state.canEditInvitation && state.invitationDraft.isNotBlank() && !confirmReplacement
    val submit: () -> Unit = {
        if (canSubmit) {
            focus.clearFocus()
            if (state.hasInvitation) confirmReplacement = true else onSave()
        }
    }
    val errorMessage = pasteError ?: state.invitationError
    OutlinedTextField(
        value = state.invitationDraft,
        onValueChange = { pasteError = null; onChanged(it) },
        label = { Text("请输入邀请码", style = MaterialTheme.typography.bodyMedium) },
        trailingIcon = {
            val empty = state.invitationDraft.isEmpty()
            TextButton(
                enabled = state.canEditInvitation,
                onClick = {
                    if (empty) {
                        scope.launch {
                            // Read only plain text from an explicit paste. Never open a clipboard URI.
                            val clip = try {
                                clipboard.getClipEntry()?.clipData
                            } catch (_: SecurityException) {
                                null
                            }
                            val code = clip?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text?.toString()?.trim()
                            if (code != null && validInvitation(code)) {
                                pasteError = null
                                onChanged(code)
                            } else {
                                pasteError = "请先复制完整的邀请码，或手动输入。"
                            }
                        }
                    } else {
                        pasteError = null
                        onChanged("")
                    }
                },
            ) {
                Text(if (empty) "粘贴" else "清空", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
            }
        },
        shape = RoundedCornerShape(15.dp),
        textStyle = MaterialTheme.typography.bodyLarge,
        singleLine = true,
        enabled = state.canEditInvitation,
        isError = errorMessage != null,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(
            autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(onDone = { submit() }),
        modifier = Modifier.fillMaxWidth().testTag("invitation_input").focusRequester(focusRequester)
            .semantics { errorMessage?.let { error(it) } },
    )
    errorMessage?.let { HomeMessage(it) }
    HomePrimaryButton(
        if (state.invitationSaving) "正在保存…" else "保存邀请码",
        onClick = submit, enabled = canSubmit, modifier = Modifier.testTag("invitation_save"),
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(
            painterResource(R.drawable.ic_lock), null, Modifier.padding(top = 3.dp).size(19.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Caption("仅加密保存在本机。首次确认目标时才会联网激活。")
    }
    if (state.session.deviceSetup != DeviceSetupState.MissingInvitation) {
        TextButton(onClick = onCancel, enabled = !state.invitationSaving) { Text("取消更换") }
    } else {
        TextButton(
            onClick = { focus.clearFocus(); showInvitationHelp = true },
            modifier = Modifier.testTag("invitation_help").heightIn(min = 48.dp),
        ) {
            Icon(painterResource(R.drawable.ic_help), null, Modifier.size(21.dp))
            Text("没有邀请码怎么办？", Modifier.padding(start = 6.dp), style = MaterialTheme.typography.bodyMedium)
        }
    }
    if (showInvitationHelp) InvitationHelp { showInvitationHelp = false }
    if (confirmReplacement) {
        AlertDialog(
            onDismissRequest = { confirmReplacement = false },
            title = { Text("要更换邀请码吗？") },
            text = {
                Text("更换会保留配对资料。新邀请码要到首次开始指引时才能验证。", style = MaterialTheme.typography.bodyLarge)
            },
            confirmButton = {
                TextButton(
                    onClick = { confirmReplacement = false; onSave() },
                    enabled = state.canEditInvitation,
                ) { Text("确认更换") }
            },
            dismissButton = {
                TextButton(onClick = { confirmReplacement = false }) { Text("先不换") }
            },
        )
    }
}
