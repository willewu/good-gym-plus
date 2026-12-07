"""帧级 CSV 日志滚动/表头自测（不需要模型或 Qt）

    cd <仓库根目录>
    py tests/test_frame_logger.py
"""

import csv
import glob
import os
import sys
import tempfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, ROOT)

from core.frame_logger import FrameLogger, HEADER_LINE  # noqa: E402


def row(index):
    return {
        'exercise': 'situp',
        'angle_avg': 100 + index,
        'counter': index,
        'reject': '',
    }


def data_rows(path):
    with open(path, 'r', encoding='utf-8', newline='') as handle:
        return list(csv.DictReader(handle))


def test_rotates_and_keeps_every_row():
    with tempfile.TemporaryDirectory() as folder:
        path = os.path.join(folder, 'situp.csv')
        logger = FrameLogger(path, max_bytes=500)
        for index in range(60):
            logger.log(row(index))
        logger.close()

        files = glob.glob(path + '*')
        backups = [name for name in files if name.endswith('.bak') or '.bak.' in name]
        assert backups, '小阈值下应产生至少一个滚动文件'
        assert os.path.exists(path), '当前日志文件应继续存在'

        total = 0
        for name in files:
            with open(name, 'r', encoding='utf-8', newline='') as handle:
                assert handle.readline().rstrip('\r\n') == HEADER_LINE, name
            total += len(data_rows(name))
        assert total == 60, total
        assert logger.frame_index == 60


def test_zero_threshold_disables_rotation():
    with tempfile.TemporaryDirectory() as folder:
        path = os.path.join(folder, 'situp.csv')
        logger = FrameLogger(path, max_bytes=0)
        for index in range(20):
            logger.log(row(index))
        logger.close()
        assert not glob.glob(path + '.*.bak'), '阈值为 0 时不应滚动'
        assert len(data_rows(path)) == 20


def test_env_max_size_is_read():
    with tempfile.TemporaryDirectory() as folder:
        path = os.path.join(folder, 'situp.csv')
        logger = FrameLogger.from_env({
            'GOOD_GYM_FRAME_LOG': path,
            'GOOD_GYM_FRAME_LOG_MAX_MB': '0',
        })
        assert logger is not None
        assert logger.max_bytes == 0
        logger.close()


def main():
    tests = [
        test_rotates_and_keeps_every_row,
        test_zero_threshold_disables_rotation,
        test_env_max_size_is_read,
    ]
    for test in tests:
        test()
        print(f'PASS {test.__name__}')
    print(f'{len(tests)}/{len(tests)} passed')


if __name__ == '__main__':
    main()
