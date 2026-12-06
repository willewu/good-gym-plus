"""姿态质量提示的离线自测（不需要模型、摄像头或 Qt）

    cd <仓库根目录>
    py tests/test_pose_quality.py
"""

import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, ROOT)

from core.pose_quality import PoseQualityMonitor, build_sample  # noqa: E402

SITUP_JOINTS = [5, 11, 15, 6, 12, 16]


def keypoints(missing=()):
    missing = set(missing)
    return [[0, 0] if index in missing else [100 + index, 120 + index]
            for index in range(17)]


def sample(missing=(), reject='', stream=False, portrait=False, rotate=False,
           joints=SITUP_JOINTS):
    return build_sample(
        keypoints(missing), joints, reject=reject,
        is_stream=stream, frame_portrait=portrait, rotate=rotate)


def feed(monitor, item, times):
    text = None
    for _ in range(times):
        text = monitor.update(item)
    return text


def test_warmup_and_good_frames():
    monitor = PoseQualityMonitor(window_samples=20, min_samples=5)
    assert feed(monitor, sample(), 4) is None, '样本不足时不应提示'
    assert feed(monitor, sample(), 6) is None, '全部正常时不应提示'


def test_missing_ankles_hint():
    monitor = PoseQualityMonitor(window_samples=20, min_samples=5)
    text = feed(monitor, sample(missing={15, 16}), 8)
    assert text and '脚踝' in text, text
    assert monitor.active_code == 'ankles'


def test_no_person_has_priority():
    monitor = PoseQualityMonitor(window_samples=20, min_samples=5)
    item = build_sample(keypoints({*range(17)}), SITUP_JOINTS)
    text = feed(monitor, item, 8)
    assert text and '未检测到人' in text, text
    assert monitor.active_code == 'no_person'


def test_rotation_only_for_stream():
    monitor = PoseQualityMonitor(window_samples=20, min_samples=5)
    local = sample(stream=False, portrait=True, rotate=False)
    assert feed(monitor, local, 8) is None, '本地视频不应提示推流方向'

    monitor.reset()
    stream = sample(stream=True, portrait=True, rotate=False)
    text = feed(monitor, stream, 8)
    assert text and '竖屏' in text, text
    assert monitor.active_code == 'rotation'


def test_hysteresis_keeps_then_clears():
    monitor = PoseQualityMonitor(window_samples=10, min_samples=5,
                                 show_ratio=0.6, hide_ratio=0.3)
    assert feed(monitor, sample(missing={15, 16}), 10)
    assert monitor.active_code == 'ankles'

    # 窗口里 5 坏 5 好：0.5 仍高于 hide_ratio，继续显示
    for _ in range(5):
        monitor.update(sample())
        monitor.update(sample(missing={15, 16}))
    assert monitor.active_text and monitor.active_code == 'ankles'

    # 再连续 10 个好帧：坏帧占比 0，低于 hide_ratio，提示消失
    assert feed(monitor, sample(), 10) is None
    assert monitor.active_code is None


def test_numpy_keypoints_input():
    import numpy as np
    points = np.array(keypoints({15, 16}), dtype=float)
    item = build_sample(points, SITUP_JOINTS)
    assert item['valid_points'] == 15
    assert item['ankles_missing'] is True


def test_build_sample_fields():
    item = build_sample(keypoints({15, 16}), SITUP_JOINTS)
    assert item['valid_points'] == 15
    assert item['required_missing'] == 2
    assert item['ankles_required'] is True
    assert item['ankles_missing'] is True

    item = build_sample(None, SITUP_JOINTS)
    assert item['valid_points'] == 0
    assert item['required_missing'] == 6
    assert item['ankles_missing'] is True


def test_reset_clears_state():
    monitor = PoseQualityMonitor(window_samples=20, min_samples=5)
    assert feed(monitor, sample(missing={15, 16}), 8)
    monitor.reset()
    assert monitor.active_code is None
    assert monitor.active_text is None
    assert monitor.update(sample()) is None


def main():
    tests = [
        test_warmup_and_good_frames,
        test_missing_ankles_hint,
        test_no_person_has_priority,
        test_rotation_only_for_stream,
        test_hysteresis_keeps_then_clears,
        test_numpy_keypoints_input,
        test_build_sample_fields,
        test_reset_clears_state,
    ]
    for test in tests:
        test()
        print(f'PASS {test.__name__}')
    print(f'{len(tests)}/{len(tests)} passed')


if __name__ == '__main__':
    main()
