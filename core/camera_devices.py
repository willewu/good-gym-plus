"""枚举本机摄像头（Windows / DirectShow），供控制面板按设备名显示

优先用 ffmpeg 的 -list_devices 拿设备名（约 0.6s，调用方应放到后台线程）；
ffmpeg 不可用时返回空列表，由调用方退回索引列表。

顺序说明：ffmpeg 与 OpenCV 的 CAP_DSHOW 都按 DirectShow 的枚举顺序编号，
所以这里给出的 index 可以直接交给 cv2.VideoCapture(index, CAP_DSHOW)。
VideoThread 实际会先尝试 MSMF；在多摄像头机器上如果出现"选中的名字和打开
的画面不符"，说明两种后端顺序不同，届时可改成只用 DSHOW 打开。
"""

import os
import re
import shutil
import subprocess

_WINGET_FFMPEG = os.path.join(
    os.environ.get('LOCALAPPDATA', r'C:\Users\Default\AppData\Local'),
    'Microsoft', 'WinGet', 'Links', 'ffmpeg.exe')

_VIDEO_PATTERN = re.compile(r'"([^"]+)"\s*\(video\)')


def _find_ffmpeg():
    found = shutil.which('ffmpeg')
    if found:
        return found
    if os.path.exists(_WINGET_FFMPEG):
        return _WINGET_FFMPEG
    return None


def list_cameras(timeout=8.0):
    """返回 [(index, name), ...]；枚举失败返回 []（调用方退回索引列表）"""
    exe = _find_ffmpeg()
    if not exe:
        return []
    try:
        result = subprocess.run(
            [exe, '-hide_banner', '-list_devices', 'true', '-f', 'dshow', '-i', 'dummy'],
            capture_output=True, text=True, encoding='utf-8', errors='replace',
            timeout=timeout,
        )
    except Exception as error:  # noqa: BLE001
        print(f'Camera enumeration failed: {error}')
        return []

    text = (result.stderr or '') + (result.stdout or '')
    names = [match.group(1) for match in _VIDEO_PATTERN.finditer(text)]
    return [(index, name) for index, name in enumerate(names)]
