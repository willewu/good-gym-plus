"""mDNS 浏览：发现局域网内正在推流的 Android 手机

手机端通过 NSD 注册 _goodgym._tcp.，这里用 zeroconf 浏览同一类型。
zeroconf 缺失时 ZEROCONF_AVAILABLE 为 False，上层应退化为手动输入 IP。

设计说明：回调来自 zeroconf 自己的线程，这里只更新加锁的 devices 字典；
界面侧用定时器轮询 snapshot()，避免跨线程碰 Qt 对象。
"""

import socket
import threading

try:
    from zeroconf import ServiceBrowser, ServiceStateChange, Zeroconf
    ZEROCONF_AVAILABLE = True
except Exception as _error:  # noqa: BLE001
    ZEROCONF_AVAILABLE = False
    _IMPORT_ERROR = str(_error)

SERVICE_TYPE = '_goodgym._tcp.local.'


class PhoneDiscovery:
    """发现器：start() 后台浏览，snapshot() 取当前设备列表，stop() 释放"""

    def __init__(self):
        self._zeroconf = None
        self._browser = None
        self._lock = threading.Lock()
        self._devices = {}

    @property
    def available(self):
        return ZEROCONF_AVAILABLE

    def start(self):
        if not ZEROCONF_AVAILABLE:
            return False
        try:
            self._zeroconf = Zeroconf()
            self._browser = ServiceBrowser(
                self._zeroconf, SERVICE_TYPE, handlers=[self._on_change]
            )
            return True
        except Exception as error:  # noqa: BLE001
            print(f'mDNS start failed: {error}')
            self._zeroconf = None
            return False

    def stop(self):
        try:
            if self._browser is not None:
                self._browser.cancel()
        except Exception:
            pass
        try:
            if self._zeroconf is not None:
                self._zeroconf.close()
        except Exception:
            pass
        self._browser = None
        self._zeroconf = None

    def snapshot(self):
        with self._lock:
            return list(self._devices.values())

    def _on_change(self, zeroconf, service_type, name, state_change):
        try:
            if state_change is ServiceStateChange.Removed:
                with self._lock:
                    self._devices.pop(name, None)
                return
            if state_change not in (ServiceStateChange.Added, ServiceStateChange.Updated):
                return
            info = zeroconf.get_service_info(service_type, name, timeout=2000)
            if info is None or not info.addresses:
                return
            ipv4 = None
            for raw in info.addresses:
                try:
                    candidate = socket.inet_ntoa(raw)
                except OSError:
                    continue
                if '.' in candidate:
                    ipv4 = candidate
                    break
            if ipv4 is None:
                return
            label = None
            auth_required = False
            try:
                if info.properties:
                    raw_label = info.properties.get(b'name')
                    if raw_label:
                        label = raw_label.decode('utf-8', 'ignore')
                    raw_auth = info.properties.get(b'auth')
                    if raw_auth:
                        auth_required = raw_auth.decode('ascii', 'ignore').strip() == '1'
            except Exception:
                label = None
            device = {
                'name': label or (info.server or name).split('.')[0],
                'ip': ipv4,
                'port': info.port or 8080,
                'auth': auth_required,
                'raw': name,
            }
            with self._lock:
                self._devices[name] = device
        except Exception as error:  # noqa: BLE001
            print(f'mDNS browse error: {error}')
