import numpy as np
from collections import deque
import time
import json
import os
import sys

class ExerciseCounter:
    """Basic exercise counter with angle-based detection"""
    
    def __init__(self, smoothing_window=5):
        # Core counting variables
        self.counter = 0
        self.stage = None
        
        # Basic features
        self.smoothing_window = smoothing_window
        self.angle_history = deque(maxlen=smoothing_window)
        self.last_count_time = 0
        self.min_rep_time = 0.5  # Minimum time between reps (seconds)
        
        # Exercise configurations
        self.exercise_configs = self.get_exercise_configs()
        
        # Independent counting for leg exercises - load from config
        self.leg_exercises = [
            exercise_type for exercise_type, config in self.exercise_configs.items()
            if config.get('is_leg_exercise', False)
        ]
        self.leg_stages = {'left': None, 'right': None}  # Track each leg's stage

        # --- 仰卧起坐稳定性改造（按动作配置开关，默认全部关闭）---
        # armed 取代原来"靠 stage 值兼作上膛标志"的隐式状态，语义等价但可读
        self.armed = False
        # 触发条件已连续满足的起始时刻（停留时间防抖用，走墙钟而非帧计数，
        # 因为 video_processor 把推理节流到 20Hz 且带结果缓存）
        self.engaged_since = None
        self.segment_ratio_history = deque(maxlen=60)
        self.last_diagnostics = {}
        self.frame_meta = {}
        self.frame_logger = self._create_frame_logger()

    def set_frame_meta(self, meta):
        """姿态处理器每帧写入：是否旋转、输入帧尺寸、有效关键点数"""
        if meta:
            self.frame_meta = dict(meta)

    def _create_frame_logger(self):
        """Create the per-frame CSV logger when enabled; never break counting."""
        try:
            from core.frame_logger import FrameLogger
            return FrameLogger.from_env()
        except Exception as error:
            print(f"Frame log unavailable: {error}")
            return None
    
    def get_exercises_file_path(self):
        """Get exercises.json file path, compatible with development and packaged environments"""
        if getattr(sys, 'frozen', False):
            # Packaged environment
            # First check for external data folder next to exe (user editable)
            exe_dir = os.path.dirname(sys.executable)
            external_file = os.path.join(exe_dir, 'data', 'exercises.json')
            if os.path.exists(external_file):
                return external_file
            # Fall back to bundled data inside exe
            base_path = sys._MEIPASS
            exercises_file = os.path.join(base_path, 'data', 'exercises.json')
        else:
            # Development environment, data files are in project directory
            exercises_file = os.path.join('data', 'exercises.json')
        
        return exercises_file
    
    def get_exercise_configs(self):
        """Load exercise-specific angle thresholds from JSON file"""
        exercises_file = self.get_exercises_file_path()
        
        try:
            if os.path.exists(exercises_file):
                with open(exercises_file, 'r', encoding='utf-8') as f:
                    data = json.load(f)
                    exercises = data.get('exercises', {})
                    
                    # Convert to the format expected by the rest of the code
                    configs = {}
                    for exercise_type, config in exercises.items():
                        configs[exercise_type] = {
                            'down_angle': config.get('down_angle'),
                            'up_angle': config.get('up_angle'),
                            'keypoints': config.get('keypoints', {}),
                            'is_leg_exercise': config.get('is_leg_exercise', False),
                            'angle_direction': config.get('angle_direction'),
                        }
                        configs[exercise_type].update(self._parse_stability_gates(config))
                    
                    print(f"Loaded {len(configs)} exercises from {exercises_file}")
                    return configs
            else:
                print(f"ERROR: Exercises file not found at {exercises_file}")
                print("Please ensure data/exercises.json exists")
                return {}
        except Exception as e:
            print(f"ERROR loading exercises from JSON: {e}")
            return {}
    
    def reset_pose_reference(self):
        """Drop the segment-ratio reference without touching the rep count.

        不同模型档对同一帧的投影比例本身就有偏差（实测同一张图上
        lightweight 的 seg_ratio=1.12、balanced=0.932，相差约 20%）。
        切换模型档或推理设备后必须丢弃旧参考值，否则正常帧会被比值门
        误判成崩帧，直到滚动窗口自己重新填满。
        """
        self.segment_ratio_history.clear()
        self.engaged_since = None

    def reset_counter(self):
        """Reset counter to initial state"""
        self.counter = 0
        self.stage = None
        self.angle_history.clear()
        self.leg_stages = {'left': None, 'right': None}
        self.armed = False
        self.engaged_since = None
        self.last_diagnostics = {}
        # 比值参考值是"当前这个动作"的解剖学常量，换动作/重置后重新预热，
        # 预热期只观测不拦截，所以不会漏计开头的几个动作
        self.segment_ratio_history.clear()
    
    def calculate_angle(self, a, b, c):
        """Calculate angle between three points"""
        try:
            a = np.array(a, dtype=np.float64)
            b = np.array(b, dtype=np.float64)
            c = np.array(c, dtype=np.float64)
            
            # Check for invalid points
            if np.any(np.isnan([a, b, c])) or np.any([a, b, c] == [0, 0]):
                return None
            
            # Calculate vectors
            ba = a - b
            bc = c - b
            
            # Check for zero vectors
            ba_norm = np.linalg.norm(ba)
            bc_norm = np.linalg.norm(bc)
            
            if ba_norm == 0 or bc_norm == 0:
                return None
            
            # Calculate angle using dot product
            cosine_angle = np.dot(ba, bc) / (ba_norm * bc_norm)
            cosine_angle = np.clip(cosine_angle, -1.0, 1.0)  # Prevent numerical errors
            angle = np.arccos(cosine_angle)
            
            return np.degrees(angle)
            
        except Exception as e:
            print(f"Angle calculation error: {e}")
            return None
    
    def smooth_angle(self, angle):
        """Apply smoothing to reduce noise"""
        if angle is None:
            return None
            
        self.angle_history.append(angle)
        
        if len(self.angle_history) < 3:
            return angle
            
        # Use median filter to remove outliers, then average
        angles_array = np.array(list(self.angle_history))
        median_angle = np.median(angles_array)
        
        # Remove outliers (angles > 2 std devs from median)
        std_dev = np.std(angles_array)
        filtered_angles = angles_array[np.abs(angles_array - median_angle) <= 2 * std_dev]
        
        return np.mean(filtered_angles) if len(filtered_angles) > 0 else angle
    
    def check_rep_timing(self):
        """Prevent counting reps too quickly"""
        current_time = time.time()
        if current_time - self.last_count_time < self.min_rep_time:
            return False
        return True
    
    def get_angle_direction(self, config):
        """Infer movement direction when old exercise configs do not specify it."""
        direction = config.get('angle_direction')
        if direction in ('increasing', 'decreasing'):
            return direction
        return 'decreasing' if config['up_angle'] < config['down_angle'] else 'increasing'

    @staticmethod
    def _parse_stability_gates(config):
        """Parse the optional robustness gates; defaults keep legacy behaviour."""
        return {
            # 1) 停留时间：触发条件必须连续满足这么久才认一次，压掉单帧抖动
            'min_engage_time': float(config.get('min_engage_time', 0.0) or 0.0),
            # 2) 归一化位移：用"肩相对髋抬升了几个躯干长"判躺平/坐起
            'rise_gate': bool(config.get('rise_gate', False)),
            # 上膛阈值只管"回到躺平"，放宽不会直接造成误计（真正防误计的是
            # rise_active）。实测半程/快节奏仰卧起坐的 rise 谷底可达 0.345，
            # 0.15 会把这类动作 85% 漏掉，故默认给 0.35。
            'rise_lying': float(config.get('rise_lying', 0.35)),
            'rise_active': float(config.get('rise_active', 0.45)),
            # 3) 段长比值：躯干长/大腿长是解剖学近似常量，突变说明关键点崩了
            'ratio_gate': bool(config.get('ratio_gate', False)),
            'ratio_points': config.get('ratio_points') or {},
            'ratio_tolerance': float(config.get('ratio_tolerance', 0.30)),
            'ratio_reference_frames': int(config.get('ratio_reference_frames', 15)),
        }

    @staticmethod
    def _is_valid_point(point):
        """A point is invalid when missing or zeroed out by the pose processor."""
        try:
            return not (point[0] == 0 and point[1] == 0)
        except Exception:
            return False

    def _midpoint(self, keypoints, index_a, index_b):
        """Midpoint of two keypoints, or None when either side is unusable."""
        try:
            a = keypoints[index_a]
            b = keypoints[index_b]
        except (IndexError, TypeError):
            return None
        if not (self._is_valid_point(a) and self._is_valid_point(b)):
            return None
        return (np.array(a, dtype=np.float64) + np.array(b, dtype=np.float64)) / 2.0

    def _segment_length(self, keypoints, indices):
        """Pixel length between two keypoints, or None when unusable."""
        try:
            a, b = indices[0], indices[1]
        except (IndexError, TypeError, ValueError):
            return None
        try:
            pa, pb = keypoints[a], keypoints[b]
        except (IndexError, TypeError):
            return None
        if not (self._is_valid_point(pa) and self._is_valid_point(pb)):
            return None
        length = float(np.linalg.norm(
            np.array(pb, dtype=np.float64) - np.array(pa, dtype=np.float64)))
        return length if length > 1e-3 else None

    def _measure_geometry(self, keypoints, config):
        """Scale-free geometry derived from the exercise's own counting triple."""
        info = {
            'rise': None,
            'torso_px': None,
            'thigh_px': None,
            'seg_ratio': None,
            'seg_ratio_ref': None,
            'reject': '',
        }
        try:
            left = config['keypoints'].get('left', [])
            right = config['keypoints'].get('right', [])
            if len(left) != 3 or len(right) != 3:
                return info

            # left/right triple is (start, vertex, end); for sit-up that is
            # shoulder, hip, ankle. Deriving from config keeps this engine-agnostic.
            shoulder = self._midpoint(keypoints, left[0], right[0])
            hip = self._midpoint(keypoints, left[1], right[1])
            if shoulder is None or hip is None:
                return info

            torso = float(np.linalg.norm(hip - shoulder))
            if torso < 1e-3:
                return info
            # Image y grows downward: sitting up lifts the shoulder, so rise > 0,
            # and lying flat makes shoulder and hip level, so rise ~= 0.
            info['rise'] = float((hip[1] - shoulder[1]) / torso)
            info['torso_px'] = torso

            ratio_points = config.get('ratio_points') or {}
            torso_len = self._segment_length(keypoints, ratio_points.get('torso', []))
            thigh_len = self._segment_length(keypoints, ratio_points.get('thigh', []))
            if torso_len and thigh_len:
                info['thigh_px'] = thigh_len
                info['seg_ratio'] = torso_len / thigh_len
        except Exception as error:
            print(f"Geometry measurement error: {error}")
        return info

    def _ratio_is_valid(self, geometry, config):
        """Reject frames whose torso/femur ratio jumps away from its own median."""
        ratio = geometry.get('seg_ratio')
        if ratio is None:
            if config.get('ratio_gate'):
                geometry['reject'] = 'ratio'
            return True  # gate off or no ratio_points configured: do not block

        self.segment_ratio_history.append(ratio)
        if len(self.segment_ratio_history) < config['ratio_reference_frames']:
            geometry['seg_ratio_ref'] = None
            return True  # warm-up: never starve the counter at start-up

        reference = float(np.median(self.segment_ratio_history))
        geometry['seg_ratio_ref'] = reference
        if reference <= 1e-6:
            return True
        if abs(ratio - reference) / reference > config['ratio_tolerance']:
            geometry['reject'] = 'ratio'
            return False
        return True

    def _log_frame(self, exercise_type, row, geometry=None):
        """Merge diagnostics into one flat row; write it only if logging is on."""
        geometry = geometry or {}
        flat = {
            'exercise': exercise_type,
            'angle_left': row.get('angle_left'),
            'angle_right': row.get('angle_right'),
            'angle_avg': row.get('angle_avg'),
            'angle_smooth': row.get('angle_smooth'),
            'rotate': self.frame_meta.get('rotate'),
            'frame_w': self.frame_meta.get('frame_w'),
            'frame_h': self.frame_meta.get('frame_h'),
            'valid_points': self.frame_meta.get('valid_points'),
            'rise': geometry.get('rise'),
            'torso_px': geometry.get('torso_px'),
            'thigh_px': geometry.get('thigh_px'),
            'seg_ratio': geometry.get('seg_ratio'),
            'seg_ratio_ref': geometry.get('seg_ratio_ref'),
            'stage': self.stage,
            'armed': int(bool(self.armed)),
            'engaged_ms': row.get('engaged_ms', 0),
            'counted': int(bool(row.get('counted'))),
            'counter': self.counter,
            'reject': row.get('reject', ''),
        }
        for key in list(flat):
            if isinstance(flat[key], float):
                flat[key] = round(flat[key], 3)
        # 即使没开 CSV 也保留最近一帧诊断，方便调试和自测
        self.last_diagnostics = flat
        if self.frame_logger is None:
            return
        try:
            self.frame_logger.log(flat)
        except Exception as error:
            print(f"Frame log failed: {error}")

    def count_exercise(self, keypoints, exercise_type):
        """Generic exercise counting function"""
        try:
            if exercise_type not in self.exercise_configs:
                print(f"Unknown exercise type: {exercise_type}")
                return None
                
            config = self.exercise_configs[exercise_type]
            kp = config['keypoints']
            
            # Calculate angles for both sides
            left_angle = self.calculate_angle(
                keypoints[kp['left'][0]],  # first point
                keypoints[kp['left'][1]],  # middle point
                keypoints[kp['left'][2]]   # last point
            )
            
            right_angle = self.calculate_angle(
                keypoints[kp['right'][0]],  # first point
                keypoints[kp['right'][1]],  # middle point
                keypoints[kp['right'][2]]   # last point
            )
            
            base_row = {'angle_left': left_angle, 'angle_right': right_angle,
                        'angle_avg': None, 'angle_smooth': None,
                        'engaged_ms': 0, 'counted': False, 'reject': ''}

            if left_angle is None or right_angle is None:
                base_row['reject'] = 'invalid_points'
                self._log_frame(exercise_type, base_row)
                return None
            
            # Handle leg exercises differently
            if exercise_type in self.leg_exercises:
                return self.count_leg_exercise(left_angle, right_angle, config)
            
            # For other exercises, use average angle
            avg_angle = (left_angle + right_angle) / 2
            base_row['angle_avg'] = avg_angle

            up_threshold = config['up_angle']
            down_threshold = config['down_angle']
            direction = self.get_angle_direction(config)

            geometry = self._measure_geometry(keypoints, config)

            # Gate 3: a jumped torso/femur ratio means the keypoints collapsed.
            # This runs BEFORE smoothing, so a garbage frame cannot poison the
            # 5-frame median window, and it does not touch stage/armed so the
            # state machine cannot be corrupted mid-rep.
            if not self._ratio_is_valid(geometry, config):
                base_row['reject'] = geometry['reject']
                self._log_frame(exercise_type, base_row, geometry)
                return None

            smoothed_angle = self.smooth_angle(avg_angle)
            base_row['angle_smooth'] = smoothed_angle

            if smoothed_angle is None:
                base_row['reject'] = 'invalid_points'
                self._log_frame(exercise_type, base_row, geometry)
                return None

            use_rise = config['rise_gate']
            if use_rise and geometry['rise'] is None:
                # Rise gate enabled but rise is unmeasurable: shoulder/hip points
                # are gone, which is exactly when the angle is untrustworthy too.
                base_row['reject'] = 'rise_na'
                self._log_frame(exercise_type, base_row, geometry)
                return None

            if direction == 'decreasing':
                ready = smoothed_angle > down_threshold
                fired = smoothed_angle < up_threshold
                armed_stage, done_stage = "down", "up"
            else:
                ready = smoothed_angle > up_threshold
                fired = smoothed_angle < down_threshold
                armed_stage, done_stage = "up", "down"

            if use_rise:
                # Gate 2: arm on "lying flat" (shoulder level with hip) instead of
                # the angle > up_angle magic value, which a bent-knee sit-up often
                # never reaches. Still require the angle, plus a torso-length
                # normalized rise, so twisting while lying down cannot fire.
                ready = geometry['rise'] < config['rise_lying']
                fired = fired and geometry['rise'] > config['rise_active']

            # Gate 1: dwell time. The firing condition must hold continuously.
            now = time.time()
            engage_time = config['min_engage_time']
            counted = False
            engaged_ms = 0

            if ready:
                self.stage = armed_stage
                self.armed = True
                self.engaged_since = None
            elif fired and self.armed and self.check_rep_timing():
                if engage_time <= 0:
                    counted = True
                else:
                    if self.engaged_since is None:
                        self.engaged_since = now
                    engaged_ms = (now - self.engaged_since) * 1000.0
                    if engaged_ms >= engage_time * 1000.0:
                        counted = True
            else:
                self.engaged_since = None

            if counted:
                self.counter += 1
                self.last_count_time = now
                self.stage = done_stage
                self.armed = False
                self.engaged_since = None

            base_row['engaged_ms'] = engaged_ms
            base_row['counted'] = counted
            self._log_frame(exercise_type, base_row, geometry)

            return smoothed_angle
            
        except Exception as e:
            print(f"Exercise counting error: {e}")
            return None
    
    def count_leg_exercise(self, left_angle, right_angle, config):
        """Count leg exercises with complete up-down cycles"""
        up_threshold = config['up_angle']
        down_threshold = config['down_angle']
        direction = self.get_angle_direction(config)
        
        # Check if either leg meets the criteria
        if self.check_rep_timing():
            # Left leg
            if direction == 'decreasing':
                left_ready = left_angle > down_threshold
                left_counted = left_angle < up_threshold and self.leg_stages['left'] == "down"
            else:
                left_ready = left_angle > up_threshold
                left_counted = left_angle < down_threshold and self.leg_stages['left'] == "up"
            
            if left_ready:
                self.leg_stages['left'] = "down" if direction == 'decreasing' else "up"
            elif left_counted:
                self.counter += 1
                self.last_count_time = time.time()
                self.leg_stages['left'] = "up" if direction == 'decreasing' else "down"
            
            # Right leg
            if direction == 'decreasing':
                right_ready = right_angle > down_threshold
                right_counted = right_angle < up_threshold and self.leg_stages['right'] == "down"
            else:
                right_ready = right_angle > up_threshold
                right_counted = right_angle < down_threshold and self.leg_stages['right'] == "up"
            
            if right_ready:
                self.leg_stages['right'] = "down" if direction == 'decreasing' else "up"
            elif right_counted:
                self.counter += 1
                self.last_count_time = time.time()
                self.leg_stages['right'] = "up" if direction == 'decreasing' else "down"
        
        # Return average angle for display purposes
        return (left_angle + right_angle) / 2
    
    # Wrapper functions for different exercises
    def count_squat(self, keypoints):
        """Count squat repetitions"""
        return self.count_exercise(keypoints, 'squat')
    
    def count_pushup(self, keypoints):
        """Count pushup repetitions"""
        return self.count_exercise(keypoints, 'pushup')
    
    def count_situp(self, keypoints):
        """Count situp repetitions"""
        return self.count_exercise(keypoints, 'situp')
    
    def count_bicep_curl(self, keypoints):
        """Count bicep curl repetitions"""
        return self.count_exercise(keypoints, 'bicep_curl')
    
    def count_lateral_raise(self, keypoints):
        """Count lateral raise repetitions"""
        return self.count_exercise(keypoints, 'lateral_raise')
    
    def count_overhead_press(self, keypoints):
        """Count overhead press repetitions"""
        return self.count_exercise(keypoints, 'overhead_press')
    
    def count_leg_raise(self, keypoints):
        """Count leg raise repetitions"""
        return self.count_exercise(keypoints, 'leg_raise')
    
    def count_knee_raise(self, keypoints):
        """Count knee raise repetitions"""
        return self.count_exercise(keypoints, 'knee_raise')
    
    def count_knee_press(self, keypoints):
        """Count knee press repetitions"""
        return self.count_exercise(keypoints, 'knee_press')
    
    def count_crunch(self, keypoints):
        """Count crunch repetitions"""
        return self.count_exercise(keypoints, 'crunch')
    
    def count_pullup(self, keypoints):
        """Count pullup repetitions"""
        return self.count_exercise(keypoints, 'pullup')
