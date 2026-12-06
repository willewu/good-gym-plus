"""tools/fake_phone_mjpeg.py — 模拟手机的 MJPEG 推流，用于在没有 Android App 时验证电脑端

用途：先证明 Good-GYM 的"网络流"输入可用，再去做 Android。
协议与将来的手机 App 保持字节级一致：
    GET /video   -> multipart/x-mixed-replace; boundary=frame
    GET /status  -> JSON

用法：
    .venv/Scripts/python.exe tools/fake_phone_mjpeg.py videos/01_真实侧视仰卧起坐_纯净版_BV1Dn4y1d7nm.mp4
    .venv/Scripts/python.exe tools/fake_phone_mjpeg.py --camera 0
    .venv/Scripts/python.exe tools/fake_phone_mjpeg.py videos/01.mp4 --port 8080 --fps 20 --no-loop
"""

import argparse
import json
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlsplit

import cv2

BOUNDARY = 'frame'


class FrameSource(threading.Thread):
    """把摄像头或视频文件转成最新一帧 JPEG（相当于手机端的编码管线）"""

    def __init__(self, path=None, camera=None, fps=20.0, loop=True, max_width=640, quality=70):
        super().__init__(daemon=True)
        self.path = path
        self.camera_index = camera
        self.target_fps = fps
        self.loop = loop
        self.max_width = max_width
        self.quality = quality
        self._cond = threading.Condition()
        self._jpeg = None
        self._seq = 0
        self._stop = False
        self.size = None

    def stop(self):
        self._stop = True
        with self._cond:
            self._cond.notify_all()

    def latest(self, last_seq, timeout=1.0):
        with self._cond:
            self._cond.wait_for(lambda: self._seq > last_seq or self._stop, timeout)
            return self._seq, self._jpeg

    def run(self):
        if self.path:
            cap = cv2.VideoCapture(self.path)
            src_fps = cap.get(cv2.CAP_PROP_FPS) or 25.0
            pace = 1.0 / max(min(src_fps, self.target_fps), 1.0)
            print(f'源: {self.path}  {src_fps:.1f}fps -> 节流到 {min(src_fps, self.target_fps):.1f}fps')
        else:
            cap = cv2.VideoCapture(int(self.camera_index))
            pace = 1.0 / max(self.target_fps, 1.0)
            print(f'源: 摄像头 {self.camera_index} -> {self.target_fps:.1f}fps')

        if not cap.isOpened():
            print('错误: 打不开视频源')
            self._stop = True
            return

        failures = 0
        while not self._stop:
            t0 = time.perf_counter()
            ok, frame = cap.read()
            if not ok:
                failures += 1
                if self.path and self.loop:
                    cap.set(cv2.CAP_PROP_POS_FRAMES, 0)
                    time.sleep(0.03)
                    continue
                if failures > 50:
                    print('源读取连续失败，退出')
                    break
                time.sleep(0.05)
                continue
            failures = 0
            h, w = frame.shape[:2]
            if w > self.max_width:
                scale = self.max_width / w
                frame = cv2.resize(frame, (self.max_width, int(h * scale)))
            ok, buf = cv2.imencode('.jpg', frame, [int(cv2.IMWRITE_JPEG_QUALITY), self.quality])
            if not ok:
                continue
            self.size = (frame.shape[1], frame.shape[0])
            with self._cond:
                self._jpeg = buf.tobytes()
                self._seq += 1
                self._cond.notify_all()
            remain = pace - (time.perf_counter() - t0)
            if remain > 0:
                time.sleep(remain)
        cap.release()


class Handler(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'
    source = None
    server_stop = None
    token = None

    def log_message(self, *args):
        pass

    def _authorized(self, path, query):
        if not Handler.token:
            return True
        if not (path.startswith('/video') or path.startswith('/status')):
            return True
        supplied = parse_qs(query).get('token', [''])[0]
        return supplied == Handler.token

    def do_GET(self):
        parts = urlsplit(self.path)
        path = parts.path
        if not self._authorized(path, parts.query):
            self.send_response(401)
            self.send_header('Content-Type', 'text/plain; charset=utf-8')
            self.send_header('Content-Length', '0')
            self.end_headers()
            return

        if path.startswith('/status'):
            payload = json.dumps({
                'device': 'fake-phone',
                'version': 1,
                'resolution': f'{self.source.size[0]}x{self.source.size[1]}' if self.source.size else 'unknown',
                'fps': self.source.target_fps,
                'clients': 1,
            }).encode('utf-8')
            self.send_response(200)
            self.send_header('Content-Type', 'application/json')
            self.send_header('Content-Length', str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
            return

        if not path.startswith('/video'):
            self.send_error(404)
            return

        self.send_response(200)
        self.send_header('Content-Type', f'multipart/x-mixed-replace; boundary={BOUNDARY}')
        self.send_header('Cache-Control', 'no-store, no-cache, must-revalidate')
        self.send_header('Pragma', 'no-cache')
        self.send_header('Connection', 'close')
        self.end_headers()

        seq = -1
        try:
            while not self.server_stop.is_set() and not self.source._stop:
                seq, jpeg = self.source.latest(seq, 1.0)
                if jpeg is None:
                    continue
                header = (f'--{BOUNDARY}\r\n'
                          f'Content-Type: image/jpeg\r\n'
                          f'Content-Length: {len(jpeg)}\r\n\r\n').encode('ascii')
                self.wfile.write(header)
                self.wfile.write(jpeg)
                self.wfile.write(b'\r\n')
                self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            pass


def main():
    parser = argparse.ArgumentParser()
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument('video', nargs='?', help='视频文件路径')
    group.add_argument('--camera', type=int, help='摄像头索引')
    parser.add_argument('--port', type=int, default=8080)
    parser.add_argument('--host', default='0.0.0.0')
    parser.add_argument('--fps', type=float, default=20.0)
    parser.add_argument('--max-width', type=int, default=640)
    parser.add_argument('--quality', type=int, default=70)
    parser.add_argument('--no-loop', action='store_true')
    parser.add_argument('--token', help='若设置，/video 与 /status 必须带 ?token=...')
    args = parser.parse_args()

    source = FrameSource(path=args.video, camera=args.camera, fps=args.fps,
                         loop=not args.no_loop, max_width=args.max_width,
                         quality=args.quality)
    source.start()

    Handler.source = source
    Handler.server_stop = threading.Event()
    Handler.token = args.token
    server = ThreadingHTTPServer((args.host, args.port), Handler)
    server.daemon_threads = True
    suffix = f'?token={args.token}' if args.token else ''
    print(f'假手机已启动: http://{args.host}:{args.port}/video{suffix}   （Ctrl+C 停止）')
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        Handler.server_stop.set()
        source.stop()
        server.shutdown()


if __name__ == '__main__':
    main()
