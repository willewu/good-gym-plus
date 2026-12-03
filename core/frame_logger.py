"""
帧级 CSV 日志 - 用于离线标定仰卧起坐等动作的判定阈值

启用方式（二选一，两者都不设则完全不产生开销）：
  1. 环境变量  GOOD_GYM_FRAME_LOG=D:\\logs\\situp.csv
  2. 命令行    python run.py --frame-log D:\\logs\\situp.csv

设计约束：
  - 只在 ExerciseCounter 真正做一次判定时写一行，即每个推理 tick 一行
    （video_processor 把推理节流到 20Hz 并缓存结果），所以行数可直接当作
    有效判定次数来数，不会被显示帧率污染。
  - 任何 IO 异常都不得影响计数，全部吞掉并自动停用日志。
  - 用墙钟时间戳，方便和录像时间轴对齐。
"""

import csv
import os
import time
import uuid

COLUMNS = [
    "run_id",
    "frame",
    "ts",                 # epoch 秒，三位小数
    "clock",              # 进程内 perf_counter，用于算相邻帧间隔
    "exercise",
    "angle_left",
    "angle_right",
    "angle_avg",
    "angle_smooth",
    "rotate",             # 送推理前是否做了 90° 旋转（1/0，未知为空）
    "frame_w",            # 进入处理器的原始帧宽（未缩放）
    "frame_h",            # 进入处理器的原始帧高
    "valid_points",       # 置信度过滤后仍然有效的关键点个数（0~17）
    "rise",               # (hip.y - shoulder.y) / 躯干长，尺度无关的抬升量
    "torso_px",           # 肩中点到髋中点距离（像素）
    "thigh_px",           # 髋到膝距离（像素）
    "seg_ratio",          # torso_px / thigh_px，解剖学近似常量
    "seg_ratio_ref",      # 滚动中位数参考值
    "stage",              # 与原逻辑一致的 "up"/"down"，供相位显示对照
    "armed",              # 是否已满足"躺平"上膛条件
    "engaged_ms",         # 触发条件已连续满足的毫秒数
    "counted",            # 本帧是否产生一次计数
    "counter",            # 当前累计次数
    "reject",             # 丢帧原因：ratio / rise_na / invalid_points / ""
]

HEADER_LINE = ",".join(COLUMNS)


class FrameLogger:
    """逐帧判定过程的可追加 CSV 记录器"""

    def __init__(self, path, run_id=None):
        self.path = path
        self.run_id = run_id or uuid.uuid4().hex[:8]
        self.frame_index = 0
        self._handle = None
        self._writer = None
        self._disabled = False

    @classmethod
    def from_env(cls, env=None):
        """按环境变量创建；未设置则返回 None（零开销）"""
        env = os.environ if env is None else env
        path = (env.get("GOOD_GYM_FRAME_LOG") or "").strip()
        if not path:
            return None
        return cls(path)

    def _ensure_open(self):
        if self._writer is not None:
            return
        directory = os.path.dirname(os.path.abspath(self.path))
        os.makedirs(directory, exist_ok=True)
        need_header = True
        # 列结构变了（例如新增 rotate/frame_w 等）时，旧文件改名保留，
        # 另起新文件，避免新旧 schema 混在同一个 CSV 里错列
        if os.path.exists(self.path) and os.path.getsize(self.path) > 0:
            try:
                with open(self.path, "r", encoding="utf-8", newline="") as probe:
                    first_line = probe.readline().rstrip("\r\n")
            except OSError:
                first_line = ""
            if first_line == HEADER_LINE:
                need_header = False
            else:
                backup = f"{self.path}.{time.strftime('%Y%m%d-%H%M%S')}.bak"
                os.replace(self.path, backup)
                print(f"Frame log schema changed, previous file kept as {backup}")
        # 追加模式：多次训练录进同一个文件，用 run_id 区分
        self._handle = open(self.path, "a", newline="", encoding="utf-8")
        self._writer = csv.DictWriter(
            self._handle, fieldnames=COLUMNS, extrasaction="ignore"
        )
        if need_header:
            self._writer.writeheader()
            self._handle.flush()

    def log(self, row):
        """写一行；失败即永久停用，绝不影响计数"""
        if self._disabled:
            return
        try:
            self._ensure_open()
            self.frame_index += 1
            record = dict(row)
            record.setdefault("run_id", self.run_id)
            record.setdefault("frame", self.frame_index)
            record.setdefault("ts", round(time.time(), 3))
            record.setdefault("clock", round(time.perf_counter(), 4))
            self._writer.writerow(record)
            self._handle.flush()
        except Exception as error:  # noqa: BLE001 - 日志不能拖垮主流程
            self._disabled = True
            print(f"Frame log disabled: {error}")

    def close(self):
        if self._handle is not None:
            try:
                self._handle.close()
            except Exception:
                pass
            self._handle = None
            self._writer = None
