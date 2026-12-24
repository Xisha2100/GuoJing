import pytest

from guojing.api import middleware
from guojing.domain.device_access import AccessDenied


def test_rate_window_expires_individual_hits_and_does_not_extend_on_denial(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    now = 0.0
    monkeypatch.setattr(middleware, "monotonic", lambda: now)
    rates = middleware.SlidingRateLimit()
    rates.check("a", 2)
    now = 10
    rates.check("b", 1)
    now = 20
    rates.check("a", 2)
    now = 59
    with pytest.raises(AccessDenied) as rejected:
        rates.check("a", 2)
    assert rejected.value.retry_after == 1
    now = 60
    rates.check("a", 2)
    with pytest.raises(AccessDenied) as rejected:
        rates.check("a", 2)
    assert rejected.value.retry_after == 20
    now = 70
    rates.check("b", 1)
    now = 80
    rates.check("a", 2)


def test_capacity_reclaims_expired_keys_but_keeps_recently_used_keys(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    now = 0.0
    monkeypatch.setattr(middleware, "monotonic", lambda: now)
    rates = middleware.SlidingRateLimit()
    for i in range(10_000):
        rates.check(str(i), 2)
    now = 30
    rates.check("0", 2)
    with pytest.raises(AccessDenied) as rejected:
        rates.check("new", 2)
    assert rejected.value.status == 429
    now = 60
    rates.check("new", 2)
    rates.check("0", 2)
    with pytest.raises(AccessDenied) as rejected:
        rates.check("0", 2)
    assert rejected.value.retry_after == 30
