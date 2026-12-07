"""自适应推理频率：机器吃力时降频，空闲时回升。

VideoProcessor 原来固定 20Hz 推理。低配机上单帧耗时接近/超过 50ms 时，
UI 与计数时延会被拖高；这里用 inference_ms 的 EWMA 做迟滞调节：

- 连续偏慢 (> slow_ms) 时每 cooldown_samples 帧降 step_down Hz，最低 min_hz
- 连续偏快 (< fast_ms) 时缓慢升回 max_hz
- 12Hz 下限仍高于仰卧起坐 120ms 停留门所需的最低采样（~8Hz），
  并有 tests/test_adaptive_rate.py 覆盖。

只依赖标准库，可离线单测。
"""


class AdaptivePoseRate:
    def __init__(self, min_hz=12.0, max_hz=20.0, start_hz=20.0,
                 slow_ms=40.0, fast_ms=25.0,
                 step_down=2.0, step_up=1.0,
                 cooldown_samples=8, ewma_alpha=0.25):
        self.min_hz = float(min_hz)
        self.max_hz = float(max_hz)
        self.slow_ms = float(slow_ms)
        self.fast_ms = float(fast_ms)
        self.step_down = float(step_down)
        self.step_up = float(step_up)
        self.cooldown_samples = max(1, int(cooldown_samples))
        self.ewma_alpha = float(ewma_alpha)
        self._start_hz = min(max(float(start_hz), self.min_hz), self.max_hz)
        self.reset()

    @property
    def hz(self):
        return self._hz

    @property
    def interval_seconds(self):
        return 1.0 / self._hz

    def reset(self):
        self._hz = self._start_hz
        self._ewma_ms = None
        self._samples = 0
        self._last_change = 0

    def observe(self, inference_ms):
        """喂入一帧推理耗时，返回本帧之后的目标频率（Hz）。"""
        try:
            elapsed = max(float(inference_ms), 0.1)
        except (TypeError, ValueError):
            return self._hz
        if self._ewma_ms is None:
            self._ewma_ms = elapsed
        else:
            self._ewma_ms = (
                self.ewma_alpha * elapsed
                + (1.0 - self.ewma_alpha) * self._ewma_ms
            )
        self._samples += 1
        if self._samples - self._last_change < self.cooldown_samples:
            return self._hz

        target = self._hz
        if self._ewma_ms > self.slow_ms:
            target = max(self.min_hz, self._hz - self.step_down)
        elif self._ewma_ms < self.fast_ms:
            target = min(self.max_hz, self._hz + self.step_up)

        if target != self._hz:
            self._hz = target
            self._last_change = self._samples
        return self._hz
