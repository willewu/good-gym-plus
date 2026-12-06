"""把逐帧姿态诊断压成一条面向用户的界面提示。

VideoProcessor 每次推理后喂入一个 sample dict（见 build_sample），这里用
滑动窗口统计"坏帧占比"，并带迟滞：超过 show_ratio 才出现，回落到 hide_ratio
才消失，避免提示在边界上闪烁。

只依赖标准库，tests/test_pose_quality.py 可以离线跑，不需要模型和 Qt。
"""

from collections import deque


class PoseQualityMonitor:
    def __init__(self, window_samples=80, min_samples=30,
                 show_ratio=0.6, hide_ratio=0.3):
        self.window_samples = max(1, int(window_samples))
        self.min_samples = max(1, int(min_samples))
        self.show_ratio = float(show_ratio)
        self.hide_ratio = float(hide_ratio)
        self._samples = deque(maxlen=self.window_samples)
        self._active_code = None
        self.active_text = None

    def reset(self):
        self._samples.clear()
        self._active_code = None
        self.active_text = None

    @property
    def active_code(self):
        return self._active_code

    def update(self, sample):
        """喂一帧诊断；返回当前应显示的提示文本，没有则返回 None。"""
        self._samples.append(dict(sample or {}))
        if len(self._samples) < self.min_samples:
            return self.active_text

        stats = self._stats()
        if self._active_code is not None:
            # 迟滞：同类问题还没明显缓解就继续显示，避免闪烁
            if stats.get(self._active_code, 0.0) >= self.hide_ratio:
                return self.active_text
            self._active_code = None
            self.active_text = None

        for code, text, threshold in self._candidates():
            if stats.get(code, 0.0) >= max(threshold, self.show_ratio):
                self._active_code = code
                self.active_text = text
                return text
        return None

    def _stats(self):
        count = len(self._samples)
        if count == 0:
            return {}

        def ratio(predicate):
            return sum(1 for sample in self._samples if predicate(sample)) / count

        def valid(sample):
            return int(sample.get('valid_points') or 0)

        def rotation_mismatch(sample):
            if not sample.get('is_stream'):
                return False
            portrait = bool(sample.get('frame_portrait'))
            rotate = bool(sample.get('rotate'))
            return (portrait and not rotate) or (not portrait and rotate)

        return {
            'no_person': ratio(lambda sample: valid(sample) == 0),
            'rotation': ratio(rotation_mismatch),
            'ankles': ratio(
                lambda sample: bool(sample.get('ankles_required'))
                and bool(sample.get('ankles_missing'))),
            'required': ratio(
                lambda sample: int(sample.get('required_missing') or 0) > 0),
            'drift': ratio(lambda sample: sample.get('reject') == 'ratio'),
            'low_valid': ratio(lambda sample: 0 < valid(sample) < 8),
        }

    @staticmethod
    def _candidates():
        return (
            ('no_person',
             '未检测到人：请确认全身在画面内，并保证光线充足', 0.8),
            ('rotation',
             '画面方向与「竖屏模式」不匹配：手机竖放请打开竖屏模式，横放请关闭', 0.6),
            ('ankles',
             '脚踝未入镜：请后退或抬高镜头，让全身（尤其脚部）进入画面', 0.6),
            ('required',
             '关键点缺失较多：请让全身入镜，避免逆光和遮挡', 0.6),
            ('drift',
             '关键点漂移：请固定手机、减少画面晃动', 0.5),
            ('low_valid',
             '画面中人体关键点偏少：请靠近一些或改善光照', 0.6),
        )


def build_sample(keypoints, required_indices, reject='',
                 is_stream=False, frame_portrait=False, rotate=False):
    """把处理器输出整理成 monitor 需要的字段。

    keypoints: 17x2 的序列；坐标为 (0, 0) 视为该点无效。
    required_indices: 当前动作计数实际依赖的关节下标（来自 exercises.json）。
    """
    valid = {}
    for index, point in enumerate(keypoints if keypoints is not None else []):
        try:
            valid[index] = not (float(point[0]) == 0.0 and float(point[1]) == 0.0)
        except (TypeError, ValueError, IndexError):
            valid[index] = False
    required = [int(index) for index in
                (required_indices if required_indices is not None else [])]
    ankle_required = [index for index in required if index in (15, 16)]
    required_missing = sum(1 for index in required if not valid.get(index, False))
    ankles_missing = bool(ankle_required) and all(
        not valid.get(index, False) for index in ankle_required)
    return {
        'valid_points': int(sum(1 for ok in valid.values() if ok)),
        'required_missing': required_missing,
        'ankles_required': bool(ankle_required),
        'ankles_missing': ankles_missing,
        'reject': reject or '',
        'is_stream': bool(is_stream),
        'frame_portrait': bool(frame_portrait),
        'rotate': bool(rotate),
    }
