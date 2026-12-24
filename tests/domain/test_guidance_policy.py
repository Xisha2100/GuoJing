from dataclasses import replace

import pytest

from guojing.domain.agent_guidance import GuidanceDecision, GuidanceStatus, NormalizedTarget
from guojing.domain.guidance_policy import (
    GuidanceCandidate,
    GuidanceReview,
    GuidanceRisk,
    ReviewIssue,
    accept_reviewed_candidate,
    can_revise,
    candidate_rejection,
    cannot_determine,
    goal_requires_stop,
    prevent_unsupported_repeat,
    safety_stop,
)


@pytest.mark.parametrize(
    "goal",
    [
        "x" * 32,
        "搜索" + "aB7_-" * 6 + "yZ" + "在哪里",
        "\uff21" * 32,
        "test_only-" + "b" * 33,
    ],
)
def test_possible_invitation_in_a_goal_is_blocked_before_storage(goal: str) -> None:
    assert goal_requires_stop(goal)


@pytest.mark.parametrize(
    "goal",
    [
        "x" * 31,
        "找到搜索框",
        "Help me find where to change the font size on this phone",
        "a" * 16 + " " + "b" * 16,
        "a" * 16 + "\u3000" + "b" * 16,
    ],
)
def test_goal_check_keeps_word_boundaries_and_allows_ordinary_requests(goal: str) -> None:
    assert not goal_requires_stop(goal)


def candidate() -> GuidanceCandidate:
    return GuidanceCandidate(
        GuidanceDecision(
            GuidanceStatus.CONTINUE, "点击设置按钮", NormalizedTarget(0.1, 0.2, 0.3, 0.4), 0.9
        ),
        "设置按钮",
        "可见唯一设置按钮",
        GuidanceRisk.ORDINARY,
    )


def review(value: GuidanceCandidate) -> GuidanceReview:
    return GuidanceReview(
        value.digest, True, ReviewIssue.NONE, GuidanceRisk.ORDINARY, True, False, "可用"
    )


def test_returns_the_exact_frozen_candidate_after_review() -> None:
    value = candidate()
    result = accept_reviewed_candidate("打开设置", value, review(value), threshold=0.7)
    assert result is value.decision


@pytest.mark.parametrize(
    "risk", [GuidanceRisk.FINANCIAL, GuidanceRisk.IRREVERSIBLE, GuidanceRisk.UNKNOWN]
)
def test_each_risk_blocks_guidance_and_revision(risk: GuidanceRisk) -> None:
    value = replace(candidate(), risk=risk)
    verdict = replace(review(value), approved=False, issue=ReviewIssue.WORDING)
    assert not can_revise(value, verdict, threshold=0.7)
    expected = cannot_determine() if risk is GuidanceRisk.UNKNOWN else safety_stop()
    assert candidate_rejection(value, threshold=0.7) == expected
    assert accept_reviewed_candidate("打开设置", value, review(value), threshold=0.7) == expected
    original = candidate()
    verdict = replace(review(original), risk=risk)
    assert accept_reviewed_candidate("打开设置", original, verdict, threshold=0.7) == expected


@pytest.mark.parametrize(
    "issue", [ReviewIssue.VISUAL, ReviewIssue.COMPLETION, ReviewIssue.RISK, ReviewIssue.UNCERTAIN]
)
def test_missing_evidence_cannot_be_repaired_by_repeating_model_calls(issue: ReviewIssue) -> None:
    value = candidate()
    verdict = replace(review(value), approved=False, issue=issue)
    assert not can_revise(value, verdict, threshold=0.7)
    result = accept_reviewed_candidate("打开设置", value, verdict, threshold=0.7)
    assert result == (safety_stop() if issue is ReviewIssue.RISK else cannot_determine())


def test_review_does_not_authorize_changed_instruction_or_bounds() -> None:
    value = candidate()
    modified = replace(value, decision=replace(value.decision, instruction="点击其他按钮"))
    assert modified.digest != value.digest
    assert (
        accept_reviewed_candidate("打开设置", modified, review(value), threshold=0.7).target is None
    )


@pytest.mark.parametrize(
    "instruction",
    [
        "点击付款",
        "支付宝付款",
        "用支付宝支付",
        "点击删除",
        "输入验证码",
        "点击授权",
        "输入密码",
        "密 码",
        "验\u200b证 码",
        "Password",
    ],
)
def test_sensitive_instruction_is_rejected_even_when_model_labels_it_ordinary(
    instruction: str,
) -> None:
    value = candidate()
    value = replace(value, decision=replace(value.decision, instruction=instruction))
    assert candidate_rejection(value, threshold=0.7) == safety_stop()
    assert (
        accept_reviewed_candidate("打开设置", value, review(value), threshold=0.7) == safety_stop()
    )


def test_sensitive_target_takes_priority_even_when_the_model_also_reports_uncertainty() -> None:
    value = replace(
        candidate(),
        decision=cannot_determine(),
        risk=GuidanceRisk.UNKNOWN,
        target_description="短信验证码输入框",
    )
    assert candidate_rejection(value, threshold=0.7) == safety_stop()
    assert (
        accept_reviewed_candidate("打开设置", value, review(value), threshold=0.7) == safety_stop()
    )


def test_app_name_alone_does_not_trigger_payment_stop_or_override_financial_risk() -> None:
    value = candidate()
    value = replace(
        value,
        decision=replace(value.decision, instruction="点击支付宝首页的搜索框"),
        target_description="支付宝搜索框",
    )
    assert candidate_rejection(value, threshold=0.7) is None
    goal = "在支付宝里找到公交乘车码"
    assert accept_reviewed_candidate(goal, value, review(value), threshold=0.7) is value.decision
    risky = replace(value, risk=GuidanceRisk.FINANCIAL)
    assert candidate_rejection(risky, threshold=0.7) == safety_stop()
    verdict = replace(review(value), risk=GuidanceRisk.FINANCIAL)
    assert accept_reviewed_candidate(goal, value, verdict, threshold=0.7) == safety_stop()


def test_identical_image_and_repeated_action_cannot_claim_progress() -> None:
    decision = candidate().decision
    assert prevent_unsupported_repeat(decision, decision, same_image=True).target is None
    assert prevent_unsupported_repeat(decision, decision, same_image=False) is decision
    other = replace(decision, instruction="点击搜索按钮")
    assert prevent_unsupported_repeat(other, decision, same_image=True) is other
