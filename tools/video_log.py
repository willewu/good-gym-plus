"""tools/video_log.py — 用视频文件离线跑判定链路并输出逐帧 CSV

为什么需要它：GUI 的方式要求人对着摄像头做动作，无法复现；而且
ExerciseCounter 的停留时间/最小间隔都取墙钟，直接把视频"越快越好"地
丢进去会把多个动作压进同一个 0.5 秒窗口而丢计数。所以这里用**视频帧
时间戳推进的模拟时钟**，保证回放节奏与真实时间一致。

用法（仓库根目录）：
    .venv/Scripts/python.exe tools/video_log.py videos/01.mp4
    .venv/Scripts/python.exe tools/video_log.py videos/01.mp4 --start 10 --end 40
    .venv/Scripts/python.exe tools/video_log.py videos/01.mp4 --probe     # 每秒取1帧，快速评估素材可用性
    .venv/Scripts/python.exe tools/video_log.py videos/01.mp4 --exercise squat --out logs/x.csv

输出：
    - CSV 写到 --out（默认 logs/<视频名>_<动作>.csv）
    - 终端打印素材评估摘要（有效帧率、拒帧原因、rise/角度分位、估计次数）
"""

import argparse
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, ROOT)
os.chdir(ROOT)

import onnxruntime  # noqa: F401  顺序保护：必须先于 Qt 加载

import cv2  # noqa: E402
import numpy as np  # noqa: E402

import exercise_counters as ec_module  # noqa: E402
from core.frame_logger import FrameLogger  # noqa: E402
from core.rtmpose_processor import RTMPoseProcessor  # noqa: E402
from exercise_counters import ExerciseCounter  # noqa: E402


class VideoClock:
    """按视频时间轴推进的时钟，替换 exercise_counters 里的 time.time"""

    def __init__(self, start=1000.0):
        self.now = start

    def time(self):
        return self.now

    def advance(self, seconds):
        self.now += seconds


def fmt(values, unit=''):
    arr = np.array([v for v in values if v is not None], dtype=float)
    if arr.size == 0:
        return '无有效帧'
    return (f"min {np.min(arr):.3f}{unit} / P5 {np.percentile(arr, 5):.3f}{unit} / "
            f"中位 {np.median(arr):.3f}{unit} / P95 {np.percentile(arr, 95):.3f}{unit} / "
            f"max {np.max(arr):.3f}{unit}")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('video')
    parser.add_argument('--exercise', default='situp')
    parser.add_argument('--mode', default='balanced', choices=['lightweight', 'balanced', 'performance'])
    parser.add_argument('--start', type=float, default=0.0, help='起始秒')
    parser.add_argument('--end', type=float, default=0.0, help='结束秒（0=到结尾）')
    parser.add_argument('--probe', action='store_true', help='每秒只取1帧做可用性评估，不写CSV')
    parser.add_argument('--judge-fps', type=float, default=20.0, help='判定频率，默认20Hz与GUI一致')
    parser.add_argument('--conf-threshold', type=float, default=None,
                        help='关键点置信度门，默认 0.5；远处/小目标可降到 0.3')
    parser.add_argument('--out', default='')
    parser.add_argument('--override', action='append', default=[],
                        metavar='KEY=VALUE',
                        help='临时覆盖该动作的阈值，例如 --override rise_active=0.35 '
                             '--override ratio_tolerance=0.25（便于扫描，不改 exercises.json）')
    args = parser.parse_args()

    cap = cv2.VideoCapture(args.video)
    if not cap.isOpened():
        print(f'打不开视频: {args.video}')
        return 2
    fps = cap.get(cv2.CAP_PROP_FPS) or 25.0
    total = int(cap.get(cv2.CAP_PROP_FRAME_COUNT) or 0)
    width = int(cap.get(cv2.CAP_PROP_FRAME_WIDTH))
    height = int(cap.get(cv2.CAP_PROP_FRAME_HEIGHT))
    duration = total / fps if fps else 0
    start = max(0.0, args.start)
    end = args.end if args.end > 0 else duration
    end = min(end, duration)
    print(f'{os.path.basename(args.video)}  {width}x{height}  {fps:.2f}fps  '
          f'{duration:.1f}s  取 {start:.1f}~{end:.1f}s  动作={args.exercise}  模型={args.mode}')

    # 按比例累加选取判定帧，保证判定频率真的等于 --judge-fps。
    # 早前用整数 step=round(fps/judge_fps)，30fps 源只能取到 15Hz，
    # 与 GUI 的 20Hz 不一致，会让同一段素材在工具和界面上计数不同。
    target_fps = 1.0 if args.probe else max(args.judge_fps, 1.0)
    judge_ratio = fps / target_fps

    clock = VideoClock()
    ec_module.time = clock
    counter = ExerciseCounter()
    cfg = counter.exercise_configs.get(args.exercise)
    if cfg is None:
        print(f'配置里没有动作 {args.exercise}')
        return 2
    for item in args.override:
        key, _, raw = item.partition('=')
        key = key.strip()
        if key not in cfg:
            print(f'未知参数 {key}，可覆盖: {sorted(k for k, v in cfg.items() if not isinstance(v, (dict, list)))}')
            return 2
        if isinstance(cfg[key], dict):
            print(f'跳过 {key}: 不是标量参数')
            continue
        cfg[key] = (raw.strip().lower() in ('1', 'true', 'yes', 'on')
                    if isinstance(cfg[key], bool) else float(raw))
        print(f'  覆盖 {key} = {cfg[key]}')
    processor = RTMPoseProcessor(exercise_counter=counter, mode=args.mode)
    if args.conf_threshold is not None:
        processor.conf_threshold = args.conf_threshold
    processor.source_meta['rotate'] = 0  # 离线跑批不做旋转

    out_path = args.out or os.path.join(
        'logs', f"{os.path.splitext(os.path.basename(args.video))[0]}_{args.exercise}.csv")
    if not args.probe:
        os.makedirs(os.path.dirname(out_path) or '.', exist_ok=True)
        if os.path.exists(out_path):
            os.remove(out_path)
        counter.frame_logger = FrameLogger(out_path)

    cap.set(cv2.CAP_PROP_POS_FRAMES, int(start * fps))
    rows = []
    frame_index = int(start * fps)
    next_judge = float(frame_index)
    while True:
        ok, frame = cap.read()
        if not ok:
            break
        ts = frame_index / fps
        if ts > end:
            break
        if frame_index < next_judge:
            frame_index += 1
            clock.advance(1.0 / fps)   # 跳过的帧也要推进时钟
            continue
        _, angle, _, keypoints = processor.process_frame(frame, args.exercise)
        rows.append((ts, dict(counter.last_diagnostics)))
        next_judge += judge_ratio
        frame_index += 1
        clock.advance(1.0 / fps)
    cap.release()

    if counter.frame_logger is not None:
        counter.frame_logger.close()

    if not rows:
        print('没有判定帧')
        return 1

    rises = [d.get('rise') for _, d in rows]
    angles = [d.get('angle_smooth') for _, d in rows]
    ratios = [d.get('seg_ratio') for _, d in rows]
    rejects = {}
    for _, d in rows:
        key = d.get('reject') or 'ok'
        rejects[key] = rejects.get(key, 0) + 1
    valid = sum(1 for r in rises if r is not None)

    print(f'\n判定帧 {len(rows)}  有效 {valid} ({100.0*valid/len(rows):.0f}%)  计数 {counter.counter}')
    print(f'拒帧原因: {rejects}')
    print(f'rise      : {fmt(rises)}')
    print(f'角度      : {fmt(angles)}')
    print(f'seg_ratio : {fmt(ratios)}')
    if valid > 10:
        r = np.array([x for x in rises if x is not None], float)
        # 用 rise 越过半程的次数粗略估计这段素材里"看起来有几个动作"
        peaks = int(np.sum((r[:-1] <= 0.45) & (r[1:] > 0.45)))
        print(f'rise 自下而上穿过 0.45 的次数 ≈ {peaks}（粗略的动作数估计）')
    if not args.probe:
        print(f'CSV 已写入 {out_path}')
    return 0


if __name__ == '__main__':
    sys.exit(main())
