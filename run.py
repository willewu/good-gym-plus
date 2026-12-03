import sys
import os

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

# onnxruntime 必须在 PyQt5 之前导入。
# 实测 onnxruntime 1.32 + PyQt5 5.15.11 (Windows)：先加载 Qt 再 import onnxruntime
# 会直接段错误退出（exit 139），反序则正常。app.main_window 的 import 顺序恰好
# 是"先 Qt 后 rtmlib"，所以在这个顺序上做一次预加载，避免启动即崩。
try:
    import onnxruntime  # noqa: F401
except Exception as _ort_error:  # 缺依赖时交给后面的 ImportError 分支统一提示
    print(f"onnxruntime preload skipped: {_ort_error}")


def _apply_frame_log_arg(argv):
    """Accept `--frame-log PATH` as a friendlier alias for GOOD_GYM_FRAME_LOG."""
    if any(arg in ("-h", "--help") for arg in argv[1:]):
        print("用法: python run.py [--frame-log <判定日志.csv>] [--conf-threshold 0.3]")
        print("      或设置环境变量 GOOD_GYM_FRAME_LOG / GOOD_GYM_CONF_THRESHOLD 后直接运行")
        raise SystemExit(0)

    for flag in ("--conf-threshold", "--conf_threshold"):
        if flag in argv:
            index = argv.index(flag)
            if index + 1 >= len(argv) or argv[index + 1].startswith("-"):
                print(f"{flag} 后面需要一个数值（默认 0.5，越小越宽松）")
                raise SystemExit(2)
            try:
                value = float(argv[index + 1])
            except ValueError:
                print(f"{flag} 需要一个数字，收到 {argv[index + 1]}")
                raise SystemExit(2)
            del argv[index:index + 2]
            os.environ["GOOD_GYM_CONF_THRESHOLD"] = str(value)
            print(f"关键点置信度门: {value}")
            break

    for flag in ("--frame-log", "--frame_log"):
        if flag in argv:
            index = argv.index(flag)
            if index + 1 >= len(argv) or argv[index + 1].startswith("-"):
                print(f"{flag} 后面需要一个 CSV 文件路径")
                raise SystemExit(2)
            log_path = os.path.abspath(argv[index + 1])
            del argv[index:index + 2]  # keep argv clean for QApplication
            os.environ["GOOD_GYM_FRAME_LOG"] = log_path
            print(f"帧级判定日志将写入: {log_path}")
            return
    return

def main():
    _apply_frame_log_arg(sys.argv)
    try:
        from PyQt5.QtWidgets import QApplication
        from app.main_window import WorkoutTrackerApp
        
        app = QApplication(sys.argv)
        app.setApplicationName("AI Fitness Assistant")
        app.setApplicationVersion("1.2.0")
        
        window = WorkoutTrackerApp()
        window.show()
        
        sys.exit(app.exec_())
        
    except ImportError as e:
        print(f"Import error: {e}")
        print("Please ensure all dependencies are installed correctly")
        print("Run: pip install -r requirements.txt")
        sys.exit(1)
    except Exception as e:
        print(f"Startup failed: {e}")
        sys.exit(1)

if __name__ == "__main__":
    main() 