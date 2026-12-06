"""局域网地址与同网段判定（手机摄像头功能用）

只依赖标准库：不引入 psutil，用 UDP connect 的技巧拿到"通往某个地址时使用的本机 IPv4"。
前缀长度默认按 /24 处理——家庭 WiFi 几乎都是这个，判断错时会退回"提示但允许手动连接"，
不会把用户锁死。
"""

import ipaddress
import socket
from urllib.parse import parse_qsl, urlencode, urlsplit, urlunsplit

# Android 模拟器 NAT 网段：真机校验时放行，便于不开真机也能测
EMULATOR_NETWORKS = (ipaddress.ip_network('10.0.2.0/24'),)


def redact_stream_url(url):
    """Hide access tokens before putting a stream URL into logs or the UI."""
    try:
        parts = urlsplit(url)
        if not parts.query:
            return url
        kept = [(key, value) for key, value in parse_qsl(parts.query, keep_blank_values=True)
                if key.lower() != 'token']
        return urlunsplit((parts.scheme, parts.netloc, parts.path,
                           urlencode(kept), parts.fragment))
    except Exception:  # noqa: BLE001 - redaction must never break streaming
        return str(url).split('?', 1)[0]


def local_ip_towards(remote_host, timeout=1.0):
    """返回本机通向 remote_host 时使用的 IPv4，失败返回 None。

    不会真的发包：UDP connect 只设置路由，不产生流量。
    """
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
            sock.settimeout(timeout)
            sock.connect((remote_host, 9))
            return sock.getsockname()[0]
    except (OSError, ValueError):
        return None


def _in_emulator_network(ip_str):
    try:
        addr = ipaddress.ip_address(ip_str)
    except ValueError:
        return False
    return any(addr in net for net in EMULATOR_NETWORKS)


def same_subnet(host_a, host_b, prefix=24):
    """两个 IP 是否在同一 /prefix 网段。解析失败返回 None（表示无法判定）。"""
    try:
        a = ipaddress.ip_network(f'{host_a}/{prefix}', strict=False)
        b = ipaddress.ip_address(host_b)
    except ValueError:
        return None
    if b in EMULATOR_NETWORKS[0] or _in_emulator_network(str(a.network_address)):
        return True
    return b in a


def check_peer_same_lan(peer_host, prefix=24):
    """电脑侧预校验：本机与 peer_host 是否同网段。

    返回 (ok, message)：ok 为 True/False/None（None=无法判定，按放行处理并提示）。
    """
    local = local_ip_towards(peer_host)
    if local is None:
        return None, f'无法确定本机网段（目标 {peer_host}）'
    verdict = same_subnet(local, peer_host, prefix=prefix)
    if verdict is None:
        return None, f'地址解析失败：本机 {local}，手机 {peer_host}'
    if verdict:
        return True, f'同一网段：本机 {local}，手机 {peer_host}'
    return False, f'不在同一网段：本机 {local}，手机 {peer_host}。请让手机与电脑连接同一个 WiFi'
