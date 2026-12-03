"""仰卧起坐稳定性改造的离线自测

不需要 onnx 模型、摄像头或 PyQt，只用合成关键点驱动 ExerciseCounter，
所以可以在没装依赖的机器上直接跑：

    cd <仓库根目录>
    py tests/test_situp_gates.py

覆盖：
  1. 正常 3 次起身计满 3 次
  2. 同一动作远近两种尺度结果一致（归一化位移的尺度不变性）
  3. 单帧抖动不计数（停留时间）
  4. 躺着扭动不计数（归一化位移），并证明改造前的逻辑会误计
  5. 段长比值崩帧被拒绝，且不影响本次动作计数与状态机
  6. 脚踝偏高导致旧逻辑系统性漏计的场景，新逻辑能计
  7. 帧级 CSV 日志的表头、行数与计数一致性
  8. 深蹲等未启用 gate 的动作行为不变
"""

import csv
import math
import os
import sys
import tempfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, ROOT)
os.chdir(ROOT)  # get_exercises_file_path() 用相对路径 data/exercises.json

import numpy as np  # noqa: E402

import exercise_counters as ec_module  # noqa: E402
from core.frame_logger import COLUMNS  # noqa: E402
from exercise_counters import ExerciseCounter  # noqa: E402

TICK = 1.0 / 20.0  # video_processor 把推理节流在 20Hz


class Skip(Exception):
    """依赖缺失时明确跳过，而不是伪装成通过"""

# 侧视机位下的刚体人体（图像 y 轴向下）。躯干绕髋旋转，所以躯干长恒定。
HIP = (384.0, 288.0)
KNEE = (500.0, 220.0)
ANKLE = (430.0, 300.0)      # 双脚踩地、靠近臀部：躺平时髋角约 165 度
TORSO_R = 234.0


class FakeClock:
    """把模块内的 time.time() 换成可控时钟，让 0.12s 停留时间可测"""

    def __init__(self, start=1000.0):
        self.now = start

    def time(self):
        return self.now

    def advance(self, dt):
        self.now += dt


def situp_keypoints(phi_deg, ankle=ANKLE, knee=KNEE, scale=1.0, corrupt_knee=False):
    """phi_deg 为躯干相对水平面的抬起角；0=躺平，60=起身到位"""
    rad = math.radians(phi_deg)
    hx, hy = HIP
    shoulder = (hx - TORSO_R * math.cos(rad), hy - TORSO_R * math.sin(rad))

    kp = np.zeros((17, 2), dtype=np.float64)
    for i in range(5):  # 头/眼/耳占位，避免坐标恰为 0 被判成无效点
        kp[i] = (shoulder[0] - 20.0, shoulder[1] - 30.0 + i)
    kp[5] = shoulder
    kp[6] = (shoulder[0] + 1.0, shoulder[1])
    kp[7] = ((shoulder[0] + hx) / 2.0, (shoulder[1] + hy) / 2.0 - 10.0)
    kp[8] = (kp[7][0] + 1.0, kp[7][1])
    kp[9] = (shoulder[0] + 12.0, shoulder[1] - 22.0)
    kp[10] = (kp[9][0] + 1.0, kp[9][1])
    kp[11] = HIP
    kp[12] = (HIP[0], HIP[1] + 1.0)
    kp[13] = knee
    kp[14] = (knee[0], knee[1] + 1.0)
    kp[15] = ankle
    kp[16] = (ankle[0], ankle[1] + 1.0)

    if corrupt_knee:
        # 大腿长突然减半：真实人体不可能出现，等价于关键点崩掉
        half = (HIP[0] + (knee[0] - HIP[0]) * 0.5, HIP[1] + (knee[1] - HIP[1]) * 0.5)
        kp[13] = half
        kp[14] = (half[0], half[1] + 1.0)

    return kp * scale


def squat_keypoints(squatting, scale=1.0):
    """深蹲三点组是 髋(11)-膝(13)-踝(15)，顶点在膝；站立约 180 度，蹲下约 63 度"""
    if squatting:
        hip, knee, ankle = (240.0, 260.0), (330.0, 250.0), (300.0, 330.0)
    else:
        hip, knee, ankle = (300.0, 140.0), (300.0, 240.0), (300.0, 330.0)
    kp = np.zeros((17, 2), dtype=np.float64)
    kp[0] = (hip[0] - 5.0, hip[1] - 120.0)
    for i in range(1, 5):
        kp[i] = (kp[0][0] + i, kp[0][1] - i)
    kp[5] = (hip[0] - 10.0, hip[1] - 110.0)
    kp[6] = (hip[0] - 9.0, hip[1] - 110.0)
    kp[7] = (hip[0] - 40.0, hip[1] - 60.0)
    kp[8] = (hip[0] - 39.0, hip[1] - 60.0)
    kp[9] = (hip[0] - 60.0, hip[1] - 20.0)
    kp[10] = (hip[0] - 59.0, hip[1] - 20.0)
    kp[11] = hip
    kp[12] = (hip[0] + 1.0, hip[1])
    kp[13] = knee
    kp[14] = (knee[0] + 1.0, knee[1])
    kp[15] = ankle
    kp[16] = (ankle[0] + 1.0, ankle[1])
    return kp * scale


def new_counter():
    clock = FakeClock()
    ec_module.time = clock
    return ExerciseCounter(), clock


def disable_gates(counter, exercise='situp'):
    """还原成改造前的算法，用来对照新旧行为差异"""
    cfg = counter.exercise_configs[exercise]
    cfg['rise_gate'] = False
    cfg['ratio_gate'] = False
    cfg['min_engage_time'] = 0.0


def expand(plan):
    """plan: [(keypoints, seconds), ...] -> 逐帧列表"""
    frames = []
    for kp, seconds in plan:
        frames.extend([kp] * max(1, int(round(seconds / TICK))))
    return frames


def run_plan(plan, exercise='situp', gates=True):
    """新建计数器与时钟并跑完一段序列，返回 (counter, 判定帧数)。

    计数器与时钟必须成对创建：ExerciseCounter 取的是模块级 time.time()，
    先建 A 再建 B 会让 A 读到 B 的时钟，停留时间判定会整段失效。
    """
    counter, clock = new_counter()
    if not gates:
        disable_gates(counter)
    frames = expand(plan)
    for kp in frames:
        counter.count_exercise(kp, exercise)
        clock.advance(TICK)
    return counter, len(frames)


def situp_plan(*, reps=3, sit=0.35, lie=0.9, **kw):
    plan = [(situp_keypoints(0, **kw), 0.6)]
    for _ in range(reps):
        plan.append((situp_keypoints(60, **kw), sit))
        plan.append((situp_keypoints(0, **kw), lie))
    return plan


# ---------------------------------------------------------------- 用例

def test_counts_three_reps():
    counter, _ = run_plan(situp_plan(reps=3))
    assert counter.counter == 3, f"期望 3 次，实际 {counter.counter}"


def test_scale_invariance():
    counter, _ = run_plan(situp_plan(reps=3, scale=0.5))
    assert counter.counter == 3, f"远距离尺度下期望 3 次，实际 {counter.counter}"


def test_single_frame_jitter_is_rejected():
    """抖动只持续 1 帧（50ms），短于 0.12s 停留时间，不应计数"""
    plan = [(situp_keypoints(0), 0.6)]
    for _ in range(5):
        plan.append((situp_keypoints(60), TICK))     # 单帧冲进触发区
        plan.append((situp_keypoints(0), 0.6))
    counter, _ = run_plan(plan)
    assert counter.counter == 0, f"抖动被误计了 {counter.counter} 次"


def test_twisting_while_lying_does_not_count():
    """躺着挪脚踝使髋角跌破 145，但躯干没抬起：新逻辑不认，旧逻辑会误计"""
    lying = situp_keypoints(0)
    twisted = situp_keypoints(0, ankle=(390.0, 340.0))
    plan = [(lying, 0.6), (twisted, 0.5), (lying, 0.9)]

    counter, _ = run_plan(plan)
    assert counter.counter == 0, f"躺着扭动被误计 {counter.counter} 次"

    old, _ = run_plan(plan, gates=False)
    assert old.counter == 1, \
        f"对照组应体现旧逻辑的误计，实际 {old.counter}（说明用例几何已失效）"


def test_corrupted_frame_is_dropped_without_breaking_the_rep():
    """起身途中插入一帧大腿长崩掉：该帧被拒，但整次动作仍只计 1 次"""
    clean, _ = run_plan(situp_plan(reps=1))
    assert clean.counter == 1, f"干净序列应计 1 次，实际 {clean.counter}"

    plan = [(situp_keypoints(0), 0.6),
            (situp_keypoints(60), 0.15),
            (situp_keypoints(60, corrupt_knee=True), TICK),
            (situp_keypoints(60), 0.2),
            (situp_keypoints(0), 0.9)]
    counter, _ = run_plan(plan)
    assert counter.counter == 1, f"崩帧影响了计数：{counter.counter}"
    assert counter.last_diagnostics.get('reject') == '', \
        f"末帧不应处于拒绝状态：{counter.last_diagnostics.get('reject')}"

    # 单独验证比值门确实会拦下崩帧，且不产生任何计数
    probe_plan = [(situp_keypoints(0), 0.8)]
    probe_plan += [(situp_keypoints(0, corrupt_knee=True), TICK)] * 4
    probe, _ = run_plan(probe_plan)
    assert probe.last_diagnostics.get('reject') == 'ratio', \
        f"比值门没有拦截崩帧：{probe.last_diagnostics.get('reject')}"
    assert probe.counter == 0, f"崩帧不该产生计数：{probe.counter}"


def test_high_ankle_case_that_old_logic_missed():
    """脚踝挂得偏高时躺平髋角只有约 127 度，旧逻辑永远不上膛；新逻辑能计"""
    high_ankle = (420.0, 240.0)
    plan = situp_plan(reps=3, ankle=high_ankle)

    old, _ = run_plan(plan, gates=False)
    assert old.counter == 0, f"对照组应体现旧逻辑漏计，实际 {old.counter}"

    counter, _ = run_plan(plan)
    assert counter.counter == 3, f"新逻辑期望 3 次，实际 {counter.counter}"


def test_frame_log_matches_counter():
    path = os.path.join(tempfile.gettempdir(), f"goodgym_framelog_{os.getpid()}.csv")
    if os.path.exists(path):
        os.remove(path)
    os.environ['GOOD_GYM_FRAME_LOG'] = path
    try:
        counter, ticks = run_plan(situp_plan(reps=2))
        assert counter.frame_logger is not None, "日志器未创建"
        counter.frame_logger.close()  # Windows 上不关句柄就无法再打开读取
    finally:
        del os.environ['GOOD_GYM_FRAME_LOG']

    with open(path, 'r', encoding='utf-8', newline='') as handle:
        rows = list(csv.DictReader(handle))
    assert list(rows[0].keys()) == COLUMNS, f"表头不一致：{list(rows[0].keys())}"
    assert len(rows) == ticks, f"行数 {len(rows)} 应等于判定次数 {ticks}"
    counted = sum(int(row['counted']) for row in rows)
    assert counted == counter.counter == 2, f"日志计数 {counted} 与计数器不符"
    assert rows[0]['run_id'], "缺少 run_id"
    assert rows[0]['rise'] not in ('', None), "缺少 rise 列数据"
    os.remove(path)


def test_other_exercises_unchanged():
    cfg = ExerciseCounter().exercise_configs
    for name in ('squat', 'pushup', 'bicep_curl', 'crunch'):
        assert cfg[name]['rise_gate'] is False, f"{name} 不该默认开启位移门"
        assert cfg[name]['ratio_gate'] is False, f"{name} 不该默认开启比值门"
        assert cfg[name]['min_engage_time'] == 0.0, f"{name} 不该默认开启停留时间"

    plan = [(squat_keypoints(False), 0.6)]
    for _ in range(5):
        plan.append((squat_keypoints(True), 0.35))
        plan.append((squat_keypoints(False), 0.6))
    counter, _ = run_plan(plan, exercise='squat')
    assert counter.counter == 5, f"深蹲期望 5 次，实际 {counter.counter}"


def test_model_switch_re_establishes_ratio_reference():
    """换模型档会让投影比例整体平移；不重估参考值就会持续误判成崩帧"""
    counter, clock = new_counter()
    normal = situp_keypoints(0)
    for _ in range(20):                      # 先用正常帧建立比值参考
        counter.count_exercise(normal, 'situp')
        clock.advance(TICK)

    # 模拟投影比例整体平移 33%（远超实测的合法摆动 ~22%，但我们换档实测
    # lightweight↔balanced 只差 20%，在 0.30 容差内，故这里取更大的偏移）
    shifted = situp_keypoints(0)
    shifted[13] = (HIP[0] + (KNEE[0] - HIP[0]) * 1.5, HIP[1] + (KNEE[1] - HIP[1]) * 1.5)
    shifted[14] = (shifted[13][0], shifted[13][1] + 1.0)

    counter.count_exercise(shifted, 'situp')
    assert counter.last_diagnostics.get('reject') == 'ratio', \
        "未重估参考值时应当判为崩帧（这是问题现象本身）"

    counter.reset_pose_reference()           # 换档后重估
    for _ in range(20):
        counter.count_exercise(shifted, 'situp')
        clock.advance(TICK)
    assert counter.last_diagnostics.get('reject') == '', \
        f"重估后不该继续误杀：{counter.last_diagnostics.get('reject')}"


def test_config_only_exercise_is_dispatched():
    """只写进 exercises.json 的动作也必须能计数，不能被硬编码 map 静默丢掉"""
    try:
        from core.rtmpose_processor import RTMPoseProcessor
    except Exception as error:  # 没装 onnxruntime 时明确跳过
        raise Skip(f"需要 onnxruntime: {error}")

    counter, clock = new_counter()
    counter.exercise_configs['my_squat_clone'] = dict(counter.exercise_configs['squat'])

    # 不加载模型，只借这个对象的分发逻辑
    processor = RTMPoseProcessor.__new__(RTMPoseProcessor)
    processor.exercise_counter = counter
    processor.exercise_configs = {'my_squat_clone': {'angle_point': [12, 14, 16]}}

    standing, squatting = squat_keypoints(False), squat_keypoints(True)
    angles = []
    for _ in range(3):
        for kp in [standing] * 6:
            angle, _ = processor.get_exercise_angle(kp, 'my_squat_clone')
            angles.append(angle)
            clock.advance(TICK)
        for kp in [squatting] * 6:
            angle, _ = processor.get_exercise_angle(kp, 'my_squat_clone')
            angles.append(angle)
            clock.advance(TICK)

    assert any(a is not None for a in angles), "分发没回落到通用路径（角度全是 None）"
    assert counter.counter == 3, f"配置驱动的新动作应计 3 次，实际 {counter.counter}"

    # 反向验证：完全没在配置里的名字不能被静默计数
    before = counter.counter
    angle, _ = processor.get_exercise_angle(standing, 'not_in_config_at_all')
    assert angle is None, "未配置的动作不该算出角度"
    assert counter.counter == before, "未配置的动作不该计数"


def test_frame_meta_columns_and_schema_migration():
    """新增的 rotate/frame_w/frame_h/valid_points 要落进 CSV；旧表头文件要自动改名"""
    import core.frame_logger as frame_logger_module
    path = os.path.join(tempfile.gettempdir(), f"goodgym_schema_{os.getpid()}.csv")
    if os.path.exists(path):
        os.remove(path)
    # 造一个旧 schema 文件（缺少新列）
    with open(path, 'w', encoding='utf-8', newline='') as handle:
        handle.write('run_id,frame,ts,clock,exercise\nrun-old,1,0,0,situp\n')

    counter = ExerciseCounter()
    counter.frame_logger = frame_logger_module.FrameLogger(path)
    counter.set_frame_meta({'rotate': 1, 'frame_w': 1280, 'frame_h': 960, 'valid_points': 3})
    counter.count_exercise(situp_keypoints(0), 'situp')
    counter.frame_logger.close()

    folder = os.path.dirname(path)
    base = os.path.basename(path)
    backups = [n for n in os.listdir(folder) if n.startswith(base + '.') and n.endswith('.bak')]
    assert backups, "旧 schema 文件没有被备份，可能被覆盖了"

    with open(path, encoding='utf-8', newline='') as handle:
        rows = list(csv.DictReader(handle))
    assert list(rows[0].keys()) == COLUMNS, "新文件表头应包含新增列"
    assert rows[0]['rotate'] == '1', f"rotate 未写入: {rows[0]['rotate']}"
    assert rows[0]['frame_w'] == '1280', f"frame_w 未写入: {rows[0]['frame_w']}"
    assert rows[0]['frame_h'] == '960', f"frame_h 未写入: {rows[0]['frame_h']}"
    assert rows[0]['valid_points'] == '3', f"valid_points 未写入: {rows[0]['valid_points']}"

    os.remove(path)
    for name in backups:
        os.remove(os.path.join(folder, name))


TESTS = [
    ("正常 3 次仰卧起坐计满 3 次", test_counts_three_reps),
    ("远/近两种尺度计数一致", test_scale_invariance),
    ("单帧抖动不计数（停留时间）", test_single_frame_jitter_is_rejected),
    ("躺着扭动不计数（归一化位移）", test_twisting_while_lying_does_not_count),
    ("段长比值崩帧被拒且不断送计数", test_corrupted_frame_is_dropped_without_breaking_the_rep),
    ("脚踝偏高场景：旧漏计新能计", test_high_ankle_case_that_old_logic_missed),
    ("帧级 CSV 日志与计数器一致", test_frame_log_matches_counter),
    ("换模型档后重估比值参考", test_model_switch_re_establishes_ratio_reference),
    ("其他动作默认行为不变", test_other_exercises_unchanged),
    ("配置驱动的新动作能被分发计数", test_config_only_exercise_is_dispatched),
    ("新增诊断列与旧表头自动迁移", test_frame_meta_columns_and_schema_migration),
]


def main():
    failed = 0
    skipped = 0
    for name, fn in TESTS:
        try:
            fn()
            print(f"PASS  {name}")
        except Skip as error:
            skipped += 1
            print(f"SKIP  {name} -> {error}")
        except AssertionError as error:
            failed += 1
            print(f"FAIL  {name} -> {error}")
        except Exception as error:  # noqa: BLE001
            failed += 1
            print(f"ERROR {name} -> {type(error).__name__}: {error}")
    passed = len(TESTS) - failed - skipped
    tail = f"（跳过 {skipped}）" if skipped else ""
    print(f"\n{passed}/{len(TESTS)} 通过{tail}")
    return 1 if failed else 0


if __name__ == '__main__':
    sys.exit(main())
