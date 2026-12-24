package com.xisha.guojing.model

import java.text.Normalizer

private val privateDetails = listOf(
    "验证码", "校验码", "密码", "银行卡号", "身份证号", "动态口令", "驗證碼", "密碼",
    "password", "passcode", "verificationcode",
)
private val highRiskActions = listOf(
    "转账", "转帐", "转钱", "转款", "发红包", "收款码", "汇款", "打款", "付款", "支付", "提现", "贷款", "借款",
    "删除", "注销", "恢复出厂", "清空", "屏幕共享", "共享屏幕", "远程控制", "授权", "轉帳", "匯款", "刪除",
)
private val invitationLike = Regex("[A-Za-z0-9_-]{32}")
private val possibleSecret = Regex("""^\p{Nd}{4,}$|\p{Nd}{6,}""")
private val gaps = Regex("""[^\p{L}\p{N}]+""")

internal const val INVITATION_WARNING = "像是邀请码，没有发送。请写想做的事。"

internal fun containsPossibleInvitation(text: CharSequence): Boolean =
    text.length >= 32 && invitationLike.containsMatchIn(Normalizer.normalize(text, Normalizer.Form.NFKC))

/** A local precaution on the user's own text. Never consults accessibility node text. */
internal fun goalSafetyWarning(goal: String): String? {
    val normalized = Normalizer.normalize(goal, Normalizer.Form.NFKC)
    if (invitationLike.containsMatchIn(normalized)) return INVITATION_WARNING
    val text = normalized.lowercase()
        .replace(gaps, "").replace("支付宝", "应用")
    return when {
        privateDetails.any(text::contains) || possibleSecret.containsMatchIn(text) ->
            "没有发送。请去掉密码、验证码或长串数字。"
        highRiskActions.any(text::contains) ->
            "先别操作，请找信任的人一起确认。"
        else -> null
    }
}
