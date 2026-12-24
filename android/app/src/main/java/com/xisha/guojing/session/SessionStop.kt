package com.xisha.guojing.session

import com.xisha.guojing.data.AgentHttpException
import com.xisha.guojing.model.AgentRunSnapshot
import com.xisha.guojing.model.AgentRunStatus
import com.xisha.guojing.model.goalSafetyWarning
import java.security.cert.CertificateException
import javax.net.ssl.SSLException

internal fun Throwable.isTlsFailure(): Boolean = generateSequence(this) { it.cause }.take(8)
    .any { it is SSLException || it is CertificateException }

/** Only a local reason is saved. Never display or speak untrusted server error text. */
enum class SessionStop(val message: String, val blocksDevice: Boolean = false) {
    Pairing("这台手机需要重新配对，请联系家人。", true),
    SecureConnection("暂时无法安全连接，请联系家人检查。"),
    Safety("先别点。这一步可能涉及钱款、隐私或无法撤销的操作。请找信任的人一起确认。"),
    NotActivated("未开通，请在老牌子首页保存邀请码", true),
    Revoked("设备已停用，请联系邀请人", true),
    Expired("设备授权已到期，请联系邀请人", true),
    Invitation("邀请码无效、已使用或已过期，请联系邀请人", true),
    Unauthorized("设备未获授权，请联系邀请人", true),
    DeviceQuota("设备今日额度已用完，北京时间零点重置"),
    ServiceQuota("全站今日额度已用完，北京时间零点重置"),
    Failed("这次指引无法继续。请结束指引，稍后再试。");

    companion object {
        private fun fromCode(code: String?): SessionStop? = when (code) {
            "safety_stop" -> Safety
            "installation_denied" -> Pairing
            "device_not_activated", "invalid_device_credentials" -> NotActivated
            "device_revoked" -> Revoked
            "device_expired" -> Expired
            "invalid_invitation", "invitation_expired", "invitation_already_used" -> Invitation
            "device_daily_quota_exhausted" -> DeviceQuota
            "global_daily_quota_exhausted" -> ServiceQuota
            else -> null
        }

        fun from(error: Exception): SessionStop? {
            if (error.isTlsFailure()) return SecureConnection
            if (error !is AgentHttpException) return null
            return fromCode(error.code) ?: when (error.statusCode) {
                401, 403 -> Unauthorized
                409 -> Failed.takeUnless { error.code == "device_run_in_progress" }
                else -> null
            }
        }

        fun from(snapshot: AgentRunSnapshot): SessionStop? {
            // Earlier servers can still send a valid-looking instruction for a risky action.
            if (snapshot.result?.instruction?.let(::goalSafetyWarning) != null) return Safety
            return fromCode(snapshot.errorCode) ?: Failed.takeIf {
                snapshot.status == AgentRunStatus.Failed && !snapshot.retryable
            }
        }
    }
}
