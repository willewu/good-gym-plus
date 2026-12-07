"""自适应推理频率的离线自测（不需要模型/Qt）

    cd <仓库根目录>
    py tests/test_adaptive_rate.py
"""

import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, ROOT)

from core.adaptive_rate import AdaptivePoseRate  # noqa: E402


def feed(rate, inference_ms, times):
    for _ in range(times):
        rate.observe(inference_ms)
    return rate.hz


def test_starts_at_max():
    rate = AdaptivePoseRate()
    assert rate.hz == 20.0
    assert abs(rate.interval_seconds - 0.05) < 1e-9


def test_cooldown_blocks_immediate_change():
    rate = AdaptivePoseRate(cooldown_samples=8)
    rate.observe(80)
    assert rate.hz == 20.0, '单帧慢不应立刻降频'


def test_slow_inference_drops_to_floor():
    rate = AdaptivePoseRate(min_hz=12.0, max_hz=20.0, cooldown_samples=8)
    feed(rate, 70.0, 120)
    assert rate.hz == 12.0, rate.hz


def test_fast_inference_recovers_to_max():
    rate = AdaptivePoseRate(min_hz=12.0, max_hz=20.0, cooldown_samples=8)
    feed(rate, 70.0, 120)
    assert rate.hz == 12.0
    feed(rate, 8.0, 160)
    assert rate.hz == 20.0, rate.hz


def test_midrange_is_stable():
    rate = AdaptivePoseRate()
    feed(rate, 32.0, 200)
    assert rate.hz == 20.0, '40ms 以下不应降频'


def test_floor_keeps_situp_dwell_margin():
    rate = AdaptivePoseRate(min_hz=12.0)
    feed(rate, 90.0, 200)
    # 120ms 停留门在 12Hz 下仍跨过至少一个采样间隔
    assert rate.interval_seconds * 1000 < 120.0


def test_reset_restores_start():
    rate = AdaptivePoseRate()
    feed(rate, 90.0, 100)
    assert rate.hz < 20.0
    rate.reset()
    assert rate.hz == 20.0


def main():
    tests = [
        test_starts_at_max,
        test_cooldown_blocks_immediate_change,
        test_slow_inference_drops_to_floor,
        test_fast_inference_recovers_to_max,
        test_midrange_is_stable,
        test_floor_keeps_situp_dwell_margin,
        test_reset_restores_start,
    ]
    for test in tests:
        test()
        print(f'PASS {test.__name__}')
    print(f'{len(tests)}/{len(tests)} passed')


if __name__ == '__main__':
    main()
