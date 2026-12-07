"""连接手机摄像头对话框

S1：手动输入 IP:端口（含"测试连接"）。
S3：预留发现列表接口 set_devices()，由 core/phone_discovery.py 填充。

规则：连接前先做同网段校验，不同网段直接拒绝（net_utils.check_peer_same_lan）。
"""

import os
from urllib.parse import quote

from PyQt5.QtCore import QThread, QTimer, pyqtSignal
from PyQt5.QtWidgets import (
    QDialog, QDialogButtonBox, QHBoxLayout, QLabel, QLineEdit,
    QListWidget, QListWidgetItem, QMessageBox, QPushButton, QVBoxLayout,
)

import cv2

from core import net_utils
from core.translations import Translations as T

# 让 FFMPEG 打开超时可控（微秒），避免点"测试"时界面长时间无响应
os.environ.setdefault('OPENCV_FFMPEG_CAPTURE_OPTIONS', 'timeout;3000000')


class _ProbeThread(QThread):
    """在后台试开一次流，避免阻塞界面"""

    finished_probe = pyqtSignal(bool, str)

    def __init__(self, url, parent=None):
        super().__init__(parent)
        self.url = url

    def run(self):
        cap = cv2.VideoCapture(self.url, cv2.CAP_FFMPEG)
        try:
            if not cap.isOpened():
                self.finished_probe.emit(False, T.get('probe_failed_open'))
                return
            ok, frame = cap.read()
            if not ok or frame is None:
                self.finished_probe.emit(False, T.get('probe_no_frame'))
                return
            height, width = frame.shape[:2]
            self.finished_probe.emit(True, T.get('probe_ok').format(width, height))
        except Exception as error:  # noqa: BLE001
            self.finished_probe.emit(False, str(error))
        finally:
            cap.release()


class PhoneStreamDialog(QDialog):
    def __init__(self, parent=None, devices=None, discovery=None):
        super().__init__(parent)
        self.setWindowTitle(T.get('phone_stream'))
        self.resize(460, 380)
        self.selected_url = None
        self._probe = None
        self._discovery = discovery
        self._refresh_timer = None

        layout = QVBoxLayout(self)

        layout.addWidget(QLabel(T.get('phone_stream_hint')))

        layout.addWidget(QLabel(T.get('discovered_devices')))
        self.device_list = QListWidget(self)
        self.device_list.setMinimumHeight(110)
        self.device_list.itemDoubleClicked.connect(lambda _item: self._accept_clicked())
        layout.addWidget(self.device_list)
        self.no_discovery_label = QLabel(T.get('discovery_unavailable'))
        self.no_discovery_label.setWordWrap(True)
        layout.addWidget(self.no_discovery_label)

        manual_row = QHBoxLayout()
        manual_row.addWidget(QLabel(T.get('manual_ip')))
        self.ip_edit = QLineEdit(self)
        self.ip_edit.setPlaceholderText('192.168.1.23')
        self.port_edit = QLineEdit(self)
        self.port_edit.setText('8080')
        self.port_edit.setFixedWidth(70)
        manual_row.addWidget(self.ip_edit, 1)
        manual_row.addWidget(QLabel(':'))
        manual_row.addWidget(self.port_edit)
        layout.addLayout(manual_row)

        code_row = QHBoxLayout()
        code_row.addWidget(QLabel(T.get('access_code')))
        self.token_edit = QLineEdit(self)
        self.token_edit.setPlaceholderText(T.get('access_code_placeholder'))
        self.token_edit.setMaxLength(16)
        code_row.addWidget(self.token_edit, 1)
        layout.addLayout(code_row)

        self.status_label = QLabel('')
        self.status_label.setWordWrap(True)
        layout.addWidget(self.status_label)

        buttons = QDialogButtonBox(self)
        self.test_button = QPushButton(T.get('test_connection'))
        self.connect_button = QPushButton(T.get('connect'))
        buttons.addButton(self.test_button, QDialogButtonBox.ActionRole)
        buttons.addButton(self.connect_button, QDialogButtonBox.AcceptRole)
        # 不用标准 Cancel 按钮：Qt 自带按钮没有加载中文翻译，会显示 "Cancel"
        self.cancel_button = QPushButton(T.get('cancel'))
        buttons.addButton(self.cancel_button, QDialogButtonBox.RejectRole)
        buttons.rejected.connect(self.reject)
        layout.addWidget(buttons)

        self.test_button.clicked.connect(self._test_clicked)
        self.connect_button.clicked.connect(self._accept_clicked)
        self.device_list.itemSelectionChanged.connect(self._device_selected)
        # accept() 不会触发 closeEvent，用 finished 统一回收发现线程
        self.finished.connect(lambda _code: self._cleanup())

        if devices:
            self.set_devices(devices)

        # S3：mDNS 自动发现（不可用时静默退化为手动输入）
        if self._discovery is not None and getattr(self._discovery, 'available', False):
            if self._discovery.start():
                self._refresh_timer = QTimer(self)
                self._refresh_timer.timeout.connect(self._refresh_devices)
                self._refresh_timer.start(1000)
                self._refresh_devices()
        else:
            self.no_discovery_label.setText(T.get('discovery_unavailable'))

    def _refresh_devices(self):
        if self._discovery is None:
            return
        devices = self._discovery.snapshot()
        current = [self.device_list.item(i).data(1000) for i in range(self.device_list.count())]
        def key(device):
            return (device.get('ip'), device.get('port'), bool(device.get('auth'))) if device else None
        if {key(d) for d in devices} != {key(d) for d in current}:
            self.set_devices(devices)

    def _cleanup(self):
        if self._refresh_timer is not None:
            self._refresh_timer.stop()
            self._refresh_timer = None
        if self._discovery is not None:
            self._discovery.stop()

    def closeEvent(self, event):
        self._cleanup()
        super().closeEvent(event)

    # ---- S3 预留 ----
    def set_devices(self, devices):
        """devices: [{name, ip, port, auth}]，来自 mDNS 发现"""
        self.device_list.clear()
        for device in devices:
            suffix = f" [{T.get('device_requires_code')}]" if device.get('auth') else ''
            label = (f"{device.get('name', 'Good-GYM Cam')}  "
                     f"{device['ip']}:{device.get('port', 8080)}{suffix}")
            item = QListWidgetItem(label)
            item.setData(1000, device)
            self.device_list.addItem(item)
        if devices:
            self.no_discovery_label.hide()

    def _device_selected(self):
        item = self.device_list.currentItem()
        if item is None:
            return
        device = item.data(1000)
        self.ip_edit.setText(device.get('ip', ''))
        self.port_edit.setText(str(device.get('port', 8080)))
        if device.get('auth'):
            self.status_label.setText(T.get('access_code_required'))
            self.token_edit.setFocus()

    def _selected_device(self):
        """按当前 IP/端口在发现列表里找对应设备，判断它是否要求访问码。"""
        host = self.ip_edit.text().strip()
        try:
            port = int(self.port_edit.text().strip() or 8080)
        except ValueError:
            port = 8080
        for index in range(self.device_list.count()):
            device = self.device_list.item(index).data(1000)
            if (device and device.get('ip') == host
                    and int(device.get('port', 8080)) == port):
                return device
        return None

    # ---- 动作 ----
    def _url(self):
        host = self.ip_edit.text().strip()
        try:
            port = int(self.port_edit.text().strip() or 8080)
        except ValueError:
            port = 8080
        if not host:
            return None
        url = f'http://{host}:{port}/video'
        code = self.token_edit.text().strip()
        if code:
            url += f'?token={quote(code, safe="")}'
        return url

    def _ensure_access_code(self):
        """发现列表里明确标了 auth 的设备，没填码就不发起连接。"""
        device = self._selected_device()
        if device and device.get('auth') and not self.token_edit.text().strip():
            message = T.get('access_code_required')
            self.status_label.setText(message)
            QMessageBox.warning(self, T.get('phone_stream'), message)
            self.token_edit.setFocus()
            return False
        return True

    def _test_clicked(self):
        url = self._url()
        if not url:
            self.status_label.setText(T.get('need_ip'))
            return
        if not self._ensure_access_code():
            return
        ok, message = net_utils.check_peer_same_lan(self.ip_edit.text().strip())
        if ok is False:
            self.status_label.setText(message)
            QMessageBox.warning(self, T.get('phone_stream'), message)
            return
        self.status_label.setText(T.get('probing'))
        self.test_button.setEnabled(False)
        self._probe = _ProbeThread(url, self)
        self._probe.finished_probe.connect(self._probe_done)
        self._probe.start()

    def _probe_done(self, success, message):
        self.test_button.setEnabled(True)
        self.status_label.setText(message)
        if not success:
            QMessageBox.warning(self, T.get('phone_stream'), message)

    def _accept_clicked(self):
        url = self._url()
        if not url:
            self.status_label.setText(T.get('need_ip'))
            return
        if not self._ensure_access_code():
            return
        ok, message = net_utils.check_peer_same_lan(self.ip_edit.text().strip())
        if ok is False:
            self.status_label.setText(message)
            QMessageBox.warning(self, T.get('phone_stream'), message)
            return
        self.selected_url = url
        self.accept()
