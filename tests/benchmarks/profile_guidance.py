"""Offline microbenchmarks. Use the same script against the baseline and candidate sources."""

from collections.abc import Callable
from statistics import median
from time import perf_counter_ns
from uuid import uuid4

from guojing.api.middleware import SlidingRateLimit
from guojing.application.agent.service import AgentService
from guojing.domain.agent_guidance import GuidanceDecision, GuidanceStatus, NormalizedTarget
from guojing.infrastructure.persistence.memory_agent_repository import MemoryAgentRepository


def sample(operation: Callable[[], object], count: int) -> float:
    start = perf_counter_ns()
    for _ in range(count):
        operation()
    return (perf_counter_ns() - start) / count / 1000


def check_cost(sources: int) -> float:
    """Pre-fill outside the timer. Keep every measured hit below the five-per-minute cap."""
    keys = [f"activate:{index}" for index in range(sources)]
    samples = []
    for _ in range(9):
        rates = SlidingRateLimit()
        for key in keys:
            rates.check(key, 5)
        hits = (keys * 3)[:300]
        start = perf_counter_ns()
        for key in hits:
            rates.check(key, 5)
        samples.append((perf_counter_ns() - start) / len(hits) / 1000)
    return median(samples)


def history_costs() -> None:
    service = AgentService(MemoryAgentRepository())
    session, token = service.create_session(
        client_session_id=uuid4(), goal="测试", target_package="test.app"
    )
    decision = GuidanceDecision(
        GuidanceStatus.CONTINUE, "请点击设置", NormalizedTarget(0.1, 0.1, 0.3, 0.3), 0.95
    )
    session_id = session.session_id
    for step in range(1, 51):
        run, _ = service.create_or_get_run(
            session=session,
            client_turn_id=uuid4(),
            image_sha256="a" * 64,
            image_media_type="image/png",
            screen_width=100,
            screen_height=200,
            model_name="fake",
        )
        service.complete_run(run, session, decision, 1)
        session = service.require_session(session_id, token)
        if step in (6, 50):
            service.get_history(session_id)
            cost = median(sample(lambda: service.get_history(session_id), 100) for _ in range(9))
            print(f"history ({step} steps): {cost:.3f} us")


if __name__ == "__main__":
    for sources in (10, 1000, 10000):
        print(f"rate check ({sources} sources): {check_cost(sources):.3f} us")
    history_costs()
