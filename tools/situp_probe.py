"""tools/situp_probe.py — 用一张真人图片端到端验证姿态链路与新增判定列

不打开摄像头、不弹 GUI，专门用来确认"模型 + rtmlib + 新阈值"这条链路真的通，
并打印出标定时最关心的几个量。

在仓库根目录运行：
    .venv/Scripts/python.exe tools/situp_probe.py <图片路径> [lightweight|balanced|performance]
"""

import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, ROOT)
os.chdir(ROOT)  # models/ 与 data/ 都按相对路径解析

import onnxruntime  # noqa: F401  必须在 Qt 之前；此处单独运行也保持同一约定

import cv2  # noqa: E402
from core.rtmpose_processor import RTMPoseProcessor  # noqa: E402
from exercise_counters import ExerciseCounter  # noqa: E402

COCO = ['nose', 'L.eye', 'R.eye', 'L.ear', 'R.ear', 'L.shoulder', 'R.shoulder',
        'L.elbow', 'R.elbow', 'L.wrist', 'R.wrist', 'L.hip', 'R.hip',
        'L.knee', 'R.knee', 'L.ankle', 'R.ankle']


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return 2
    image_path = os.path.abspath(sys.argv[1])
    mode = sys.argv[2] if len(sys.argv) > 2 else 'balanced'

    frame = cv2.imread(image_path)
    if frame is None:
        print(f"读不到图片: {image_path}")
        return 2
    print(f"图片 {image_path}  尺寸 {frame.shape[1]}x{frame.shape[0]}  模型档 {mode}")

    counter = ExerciseCounter()
    processor = RTMPoseProcessor(exercise_counter=counter, mode=mode)

    _, angle, angle_point, keypoints = processor.process_frame(frame, 'situp')
    if keypoints is None:
        print("未检测到人体")
        return 1

    print("\n关键点（像素坐标，0,0 表示被置信度门丢弃）:")
    for i, (x, y) in enumerate(keypoints[:17]):
        print(f"  {i:2d} {COCO[i]:<11s} ({x:7.1f}, {y:7.1f})")

    diag = counter.last_diagnostics
    print("\n判定诊断（这些列会逐帧写进 CSV）:")
    for key in ('angle_left', 'angle_right', 'angle_avg', 'angle_smooth',
                'rise', 'torso_px', 'thigh_px', 'seg_ratio', 'armed',
                'engaged_ms', 'counted', 'counter', 'reject'):
        print(f"  {key:<13s} = {diag.get(key)}")

    print(f"\n返回角度 = {angle}")
    if angle_point is not None:
        print(f"绘制用 angle_point = {[(round(float(p[0]),1), round(float(p[1]),1)) for p in angle_point]}")
    return 0


if __name__ == '__main__':
    sys.exit(main())
