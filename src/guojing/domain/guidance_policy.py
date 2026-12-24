"""Pure acceptance rules for an immutable candidate and its bound review."""

import json
import re
import unicodedata
from dataclasses import asdict, dataclass
from enum import StrEnum
from hashlib import sha256

from guojing.domain.agent_guidance import GuidanceDecision, GuidanceStatus
from guojing.domain.guidance_language import enforce_guidance_language


class GuidanceRisk(StrEnum):
    ORDINARY = "ordinary"
    FINANCIAL = "financial"
    IRREVERSIBLE = "irreversible"
    UNKNOWN = "unknown"


_STOP_RISKS = (GuidanceRisk.FINANCIAL, GuidanceRisk.IRREVERSIBLE)
_STOP_WORDS = (
    "验证码",
    "校验码",
    "密码",
    "银行卡号",
    "身份证号",
    "动态口令",
    "驗證碼",
    "密碼",
    "转账",
    "转帐",
    "转钱",
    "发红包",
    "转款",
    "收款码",
    "汇款",
    "打款",
    "付款",
    "支付",
    "提现",
    "贷款",
    "借款",
    "删除",
    "注销",
    "恢复出厂",
    "清空",
    "屏幕共享",
    "共享屏幕",
    "远程控制",
    "授权",
    "轉帳",
    "匯款",
    "刪除",
    "password",
    "passcode",
    "verificationcode",
)


class ReviewIssue(StrEnum):
    NONE = "none"
    WORDING = "wording"
    VISUAL = "visual"
    COMPLETION = "completion"
    RISK = "risk"
    UNCERTAIN = "uncertain"


@dataclass(frozen=True, slots=True)
class GuidanceCandidate:
    decision: GuidanceDecision
    target_description: str
    evidence: str
    risk: GuidanceRisk

    @property
    def digest(self) -> str:
        payload = json.dumps(
            asdict(self), ensure_ascii=False, sort_keys=True, separators=(",", ":")
        )
        return sha256(payload.encode()).hexdigest()


@dataclass(frozen=True, slots=True)
class GuidanceReview:
    candidate_digest: str
    approved: bool
    issue: ReviewIssue
    risk: GuidanceRisk
    target_supported: bool
    completion_supported: bool
    feedback: str


def cannot_determine() -> GuidanceDecision:
    return GuidanceDecision(
        GuidanceStatus.CANNOT_DETERMINE,
        "当前界面还不能可靠确定下一步,请保持页面稳定后重新识别。",
        None,
        0.0,
    )


def safety_stop() -> GuidanceDecision:
    """Discard sensitive model text and never suggest another capture for a known risk."""
    return GuidanceDecision(GuidanceStatus.CANNOT_DETERMINE, None, None, 0.0, safety_stop=True)


def prevent_unsupported_repeat(
    decision: GuidanceDecision,
    previous: GuidanceDecision,
    *,
    same_image: bool,
) -> GuidanceDecision:
    """Identical pixels and the same proposed action provide no evidence of progress."""
    if (
        same_image
        and decision.status is GuidanceStatus.CONTINUE
        and previous.status is GuidanceStatus.CONTINUE
        and decision.instruction == previous.instruction
        and decision.target == previous.target
    ):
        return cannot_determine()
    return decision


def _compact(text: str) -> str:
    normalized = unicodedata.normalize("NFKC", text).casefold()
    return "".join(char for char in normalized if char.isalnum())


def goal_requires_stop(goal: str) -> bool:
    """Check before persisting a new goal, including goals from older clients."""
    # Match a pasted invitation before compaction joins words or drops '-' and '_'.
    normalized = unicodedata.normalize("NFKC", goal)
    if re.search(r"[A-Za-z0-9_-]{32,}", normalized):
        return True
    text = _compact(normalized)
    return _sensitive_action(text) or re.search(r"^\d{4,}$|\d{6,}", text) is not None


def _sensitive_action(compact: str) -> bool:
    # The application name alone says nothing about the proposed action.
    actions = compact.replace("支付宝", " ")
    return any(word in actions for word in _STOP_WORDS)


def candidate_requires_stop(candidate: GuidanceCandidate) -> bool:
    return (
        candidate.decision.safety_stop
        or candidate.risk in _STOP_RISKS
        or _sensitive_action(_compact(candidate.decision.instruction or ""))
        or _sensitive_action(_compact(candidate.target_description))
    )


def review_requires_stop(review: GuidanceReview) -> bool:
    return review.risk in _STOP_RISKS or review.issue is ReviewIssue.RISK


def candidate_rejection(
    candidate: GuidanceCandidate, *, threshold: float
) -> GuidanceDecision | None:
    """Known risk takes priority even when confidence or visual evidence is also missing."""
    decision = candidate.decision
    if candidate_requires_stop(candidate):
        return safety_stop()
    if decision.status is GuidanceStatus.CANNOT_DETERMINE:
        return cannot_determine()
    if candidate.risk is not GuidanceRisk.ORDINARY or decision.confidence < threshold:
        return cannot_determine()
    if not candidate.evidence.strip():
        return cannot_determine()
    if decision.status is GuidanceStatus.CONTINUE and not candidate.target_description.strip():
        return cannot_determine()
    return None


def candidate_is_safe(candidate: GuidanceCandidate, *, threshold: float) -> bool:
    return candidate_rejection(candidate, threshold=threshold) is None


def can_revise(candidate: GuidanceCandidate, review: GuidanceReview, *, threshold: float) -> bool:
    return (
        not review.approved
        and review.issue is ReviewIssue.WORDING
        and review.risk is GuidanceRisk.ORDINARY
        and candidate_is_safe(candidate, threshold=threshold)
        and review.candidate_digest == candidate.digest
        and (
            review.target_supported
            if candidate.decision.status is GuidanceStatus.CONTINUE
            else review.completion_supported
        )
    )


def accept_reviewed_candidate(
    goal: str,
    candidate: GuidanceCandidate,
    review: GuidanceReview,
    *,
    threshold: float,
) -> GuidanceDecision:
    if review_requires_stop(review):
        return safety_stop()
    rejection = candidate_rejection(candidate, threshold=threshold)
    if rejection is not None:
        return rejection
    if (
        review.candidate_digest != candidate.digest
        or not review.approved
        or review.issue is not ReviewIssue.NONE
        or review.risk is not GuidanceRisk.ORDINARY
        or (
            not review.target_supported
            if candidate.decision.status is GuidanceStatus.CONTINUE
            else not review.completion_supported
        )
    ):
        return cannot_determine()
    return enforce_guidance_language(goal, candidate.decision)
