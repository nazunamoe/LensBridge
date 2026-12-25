#!/usr/bin/env python3
"""폰 없이 프로토콜을 시험하는 가짜 LensBridge 기기.

TCP 포트에서 폰 앱과 같은 프로토콜로 응답한다 (영상 바이트는 진짜 HEVC가 아닌 더미).
  python tools/fake_device.py --port 27183 &
  python tools/lb_receive.py --no-adb --seconds 3 -o /tmp/fake.bin

진짜 OBS에 붙여 볼 때 (영상이 디코딩돼야 "스트리밍 중"이 된다):
  ffmpeg -f lavfi -i testsrc2=s=1280x720:r=30 -t 4 -c:v libx264 -bf 0 -g 30 -x264-params aud=1 -bsf:v h264_mp4toannexb a.h264
  python tools/fake_device.py --h264 a.h264 --stdin
--stdin: 폰에서 조작한 것처럼 한 줄씩 입력한다.  zoom 2.5 | lens 0/3 | lens 1 | lock | unlock | auto | set {"wb": "daylight"}
"""
from __future__ import annotations

import argparse
import math
import json
import socket
import struct
import sys
import threading
import time

FLAG_CONFIG = 1 << 63
FLAG_KEYFRAME = 1 << 62
HEADER = struct.Struct(">QI")
FAKE_ENCODE_LATENCY_US = 40_000

CAPS = {
    "type": "capabilities", "protocol": 1, "liveLens": True, "liveReconfig": True, "imageControls": True,
    "device": {"manufacturer": "Fake", "model": "LensBridge-Sim", "sdk": 35, "release": "15"},
    "app": {"versionName": "0.1.0-fake", "versionCode": 1, "logEpoch": 0},
    "cameras": [
        {"id": "0", "facing": "back", "logical": True, "physicalIds": ["2", "3"], "ois": True,
         "videoStabilization": ["off", "on", "preview"], "fpsRanges": [[15, 30], [30, 30], [60, 60]],
         "sizes": [[3840, 2160], [1920, 1080]], "tenBit": True, "zoomRange": [0.6, 10.0],
         "wbModes": "auto,lock,incandescent,fluorescent,daylight,cloudy", "evMin": -2.0, "evMax": 2.0, "evStep": 1 / 3,
         "manualExposure": True, "isoMin": 50, "isoMax": 6400, "flash": True,
         "zoomMin": 0.6, "zoomMax": 10.0, "focalLengths": [6.7], "focalLength": 6.7, "fovH": 84.5, "focal35": 24,
         "timestampSource": "realtime", "oisSamples": True},
        {"id": "2", "physicalOf": "0", "facing": "back", "logical": False, "physicalIds": [], "ois": False,
         "videoStabilization": ["off", "on"], "fpsRanges": [[30, 30]], "sizes": [[1920, 1080]],
         "tenBit": False, "focalLengths": [2.2], "focalLength": 2.2, "fovH": 112.0, "focal35": 14, "timestampSource": "realtime",
         "oisSamples": False},
        {"id": "3", "physicalOf": "0", "facing": "back", "logical": False, "physicalIds": [], "ois": True,
         "videoStabilization": ["off", "on"], "fpsRanges": [[30, 30]], "sizes": [[1920, 1080]],
         "tenBit": False, "focalLengths": [19.0], "focalLength": 19.0, "fovH": 18.9, "focal35": 108, "timestampSource": "realtime",
         "oisSamples": False},
        {"id": "1", "wbModes": "auto,lock", "evMin": -2.0, "evMax": 2.0, "manualExposure": False, "flash": False, "facing": "front", "logical": False, "physicalIds": [], "ois": False,
         "videoStabilization": ["off"], "fpsRanges": [[30, 30]], "sizes": [[1920, 1080]],
         "tenBit": False, "timestampSource": "realtime", "oisSamples": False},
    ],
    "encoders": [{"name": "c2.fake.hevc.encoder", "mime": "video/hevc", "hardware": True,
                  "maxWidth": 3840, "maxHeight": 2160, "maxBitrate": 100_000_000, "main10": True, "cbr": True}],
}


DEFAULT_CONTROLS = {"wb": "auto", "ev": 0.0, "manual": False, "iso": 400, "shutter": 60, "torch": False}


class Device:
    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.control: socket.socket | None = None
        self.video: socket.socket | None = None
        self.meta: socket.socket | None = None
        self.audio: socket.socket | None = None
        self.config: dict | None = None
        self.fixed: str | None = None
        self.streaming = threading.Event()
        self.epoch = int(time.time() * 1000)
        self.logs: list[tuple[int, str]] = []
        self.logs_live = False
        self.focus: dict = {}
        self.locked = False
        self.zoom = 1.0
        self.controls = dict(DEFAULT_CONTROLS)
        self.frames: list[bytes] = []  # --h264: 액세스 유닛별 H.264 (비면 더미)

    def user(self, line: str) -> None:
        """폰 화면에서 조작한 것처럼 렌즈·줌·고정을 바꾼다."""
        cmd, _, arg = line.strip().partition(" ")
        if cmd == "zoom":
            self.send_lens(float(arg))
        elif cmd == "lens":
            camera, _, physical = arg.partition("/")
            self.config = {**(self.config or {}), "cameraId": camera}
            self.fixed = physical or None
            self.send_lens(1.0)
        elif cmd == "video":  # 예: video {"bitrateKbps": 15000}
            self.config = {**(self.config or {}), **json.loads(arg)}
            self.send_video()
        elif cmd == "set":  # 예: set {"wb": "daylight", "ev": 1}
            self.set_controls(json.loads(arg))
        elif cmd in ("lock", "unlock", "auto"):
            self.locked = cmd == "lock"
            if cmd == "auto":
                self.focus = {}
            self.send_control({"type": "focus", "locked": self.locked, **self.focus})

    def send_video(self) -> None:
        c = self.config or {}
        self.send_control({"type": "video", **{k: c.get(k) or d for k, d in
                           (("width", 1920), ("height", 1080), ("fps", 30), ("bitrateKbps", 30000))}})

    def set_controls(self, msg: dict) -> None:
        """폰 앱의 changeControls 흉내: 수동만 켜면 자동 노출이 쓰던 값(1/120, ISO 160)에서 시작한다."""
        new = {**self.controls, **{k: msg[k] for k in DEFAULT_CONTROLS if k in msg}}
        if new["manual"] and not self.controls["manual"] and "iso" not in msg:
            new.update(iso=160, shutter=120)
        self.controls = new
        self.send_control({"type": "controls", **new})

    def log(self, text: str) -> None:
        """폰 앱의 DiagLog 흉내: 줄 번호를 붙여 두고, getLogs 뒤로는 바로 보낸다."""
        seq = (self.logs[-1][0] if self.logs else 0) + 1
        self.logs = (self.logs + [(seq, text)])[-300:]
        if self.logs_live:
            self.send_control({"type": "log", "epoch": self.epoch, "seq": seq, "line": text})

    def send_lens(self, zoom: float) -> None:
        """논리 카메라 흉내: 0.6~1 미만은 광각(2), 1~3 미만은 메인(0의 기본), 3 이상은 망원(3)."""
        camera = (self.config or {}).get("cameraId", "0")
        if self.fixed:
            self.zoom = 1.0
            self.send_control({"type": "lens", "activePhysicalId": self.fixed, "fixed": True, "zoom": 1.0,
                               "cameraId": camera})
            return
        zoom = max(0.6, min(10.0, zoom))
        active = "2" if zoom < 1.0 else ("3" if zoom >= 3.0 else "4")
        self.zoom = zoom
        self.send_control({"type": "lens", "activePhysicalId": active, "fixed": False, "zoom": zoom, "cameraId": camera})

    def send_control(self, obj: dict) -> None:
        with self.lock:
            if self.control:
                self.control.sendall((json.dumps(obj) + "\n").encode())

    def handle_control(self, sock: socket.socket) -> None:
        with self.lock:
            self.control = sock
            self.logs_live = False
        buf = b""
        while True:
            chunk = sock.recv(65536)
            if not chunk:
                break
            buf += chunk
            *lines, buf = buf.split(b"\n")
            for line in lines:
                if not line.strip():
                    continue
                msg = json.loads(line)
                t = msg.get("type")
                if t == "hello":
                    self.send_control({**CAPS, "app": {**CAPS["app"], "logEpoch": self.epoch}})
                    self.log("PC 연결")
                elif t == "getLogs":
                    after = msg.get("after", 0) if msg.get("epoch") == self.epoch else 0
                    lines = [{"seq": s, "line": l} for s, l in self.logs if s > after]
                    self.send_control({"type": "logs", "epoch": self.epoch, "lines": lines})
                    self.logs_live = True
                elif t == "start":
                    self.config = msg
                    self.focus, self.locked = {}, False  # 실제 앱처럼 새 송출은 자동 초점·노출로 시작
                    print(f"start camera={msg.get('cameraId')}/{msg.get('physicalCameraId') or ''} zoom={msg.get('zoom')}", flush=True)
                    stab = msg.get("stabilization", "preview")
                    cam = next((c for c in CAPS["cameras"] if c["id"] == msg.get("cameraId")), CAPS["cameras"][0])
                    vs = cam["videoStabilization"]
                    effective = stab if (stab in ("off", "ois") or (stab == "preview" and "preview" in vs)
                                         or (stab == "video" and "on" in vs)) else ("ois" if cam["ois"] else "off")
                    applied = {k: msg.get(k) for k in ("cameraId", "width", "height", "fps", "codec", "bitrateKbps", "hdr", "color", "range")}
                    applied["stabilization"] = effective
                    self.send_control({"type": "started", "applied": applied})
                    self.send_control({"type": "stabilization", "ois": cam["ois"] and effective != "off",
                                       "videoMode": {"preview": "preview", "video": "video"}.get(effective, "off")})
                    self.fixed = msg.get("physicalCameraId")
                    self.send_lens(float(msg.get("zoom") or 1.0))
                    self.controls = {**DEFAULT_CONTROLS, **msg.get("controls", {}), "torch": False}
                    print(f"controls {json.dumps(self.controls)}", flush=True)
                    self.send_control({"type": "controls", **self.controls})
                    self.streaming.set()
                elif t == "reconfigure" and self.config:
                    self.config.update(msg)
                    print(f"reconfigure color={msg.get('color')} {msg.get('width')}x{msg.get('height')}@{msg.get('fps')} {msg.get('bitrateKbps')}kbps "
                          f"camera={msg.get('cameraId')}/{msg.get('physicalCameraId') or ''} zoom={msg.get('zoom')}", flush=True)
                    applied = {k: msg.get(k) for k in ("cameraId", "width", "height", "fps", "codec", "bitrateKbps", "hdr", "color", "range", "stabilization")}
                    self.log(f"설정 바로 적용: {applied}")
                    self.send_control({"type": "started", "applied": applied})
                    self.fixed = msg.get("physicalCameraId") or None
                    self.send_lens(float(msg.get("zoom") or 1.0))
                elif t == "setLens" and self.config:
                    self.log(f"렌즈 변경 요청: {msg.get('cameraId')}/{msg.get('physicalCameraId') or ''}")
                    self.config.update(msg)
                    self.fixed = msg.get("physicalCameraId") or None
                    self.send_lens(float(msg.get("zoom") or 1.0))
                elif t == "setControls":
                    print(line.decode(), flush=True)
                    self.set_controls(msg)
                elif t == "setZoom":
                    if self.fixed:
                        self.send_control({"type": "notice", "message": "렌즈가 고정되어 있어 줌을 바꿀 수 없습니다"})
                    else:
                        self.send_lens(float(msg.get("zoom", 1.0)))
                elif t in ("setFocus", "setAeAfLock", "resetFocus"):
                    print(json.dumps(msg), flush=True)
                    if t == "setFocus":
                        self.focus = {"x": msg.get("x", 0.5), "y": msg.get("y", 0.5)}
                        self.locked = bool(msg.get("lock"))
                    elif t == "setAeAfLock":
                        self.locked = not self.locked if msg.get("toggle") else bool(msg.get("lock"))
                    else:
                        self.focus, self.locked = {}, False
                    self.send_control({"type": "focus", "locked": self.locked, **self.focus})
                elif t == "stop":
                    self.streaming.clear()
                    self.send_control({"type": "stopped"})
                elif t == "latency":
                    pass  # 폰 화면 정보 표시용
                elif t == "ping":
                    self.send_control({"type": "pong", "t": msg.get("t"), "deviceUs": time.monotonic_ns() // 1000})
        # 이전 세션의 control이 늦게 닫혀도 새 세션의 스트림을 끊지 않도록 자기 소켓일 때만 정리
        with self.lock:
            if self.control is sock:
                self.control = None
                self.streaming.clear()
        sock.close()

    def stream_loop(self) -> None:
        frame = 0
        last_video = None
        while True:
            self.streaming.wait()
            fps = (self.config or {}).get("fps", 30)
            with self.lock:
                video, meta = self.video, self.meta
            # 센서가 찍은 시각 = 보내는 시각보다 40 ms 전 (인코딩 지연 흉내) → 지연 측정 시험용
            pts = time.monotonic_ns() // 1000 - FAKE_ENCODE_LATENCY_US
            if video and video is not last_video:
                frame = 0  # 새 연결은 키프레임부터
            last_video = video
            if video and self.frames:
                try:
                    au = self.frames[frame % len(self.frames)]
                    key = b"\0\0\1\x65" in au or b"\0\0\1\x25" in au  # IDR
                    video.sendall(HEADER.pack(pts | (FLAG_KEYFRAME if key else 0), len(au)) + au)
                except OSError:
                    with self.lock:
                        if video is self.video:
                            self.video = None
            elif video:
                try:
                    if frame % fps == 0:
                        cfg = b"\x00\x00\x00\x01\x40\x01fakeVPS\x00\x00\x00\x01\x42\x01fakeSPS"
                        video.sendall(HEADER.pack(FLAG_CONFIG, len(cfg)) + cfg)
                    key = frame % fps == 0
                    payload = b"\x00\x00\x00\x01" + (b"\x26\x01" if key else b"\x02\x01") + bytes(2000 if key else 400)
                    video.sendall(HEADER.pack(pts | (FLAG_KEYFRAME if key else 0), len(payload)) + payload)
                except OSError:
                    with self.lock:
                        if video is self.video:
                            self.video = None
            if meta:
                try:
                    meta.sendall((json.dumps({"type": "frame", "ptsUs": pts, "ois": 1, "videoStab": 2}) + "\n").encode())
                except OSError:
                    with self.lock:
                        if meta is self.meta:
                            self.meta = None
            frame += 1
            time.sleep(1 / fps)

    def audio_loop(self, sock: socket.socket) -> None:
        """440 Hz 사인파, 10 ms(480 샘플)씩. PTS는 영상과 같은 시계, 5 ms 전."""
        n = 0
        next_t = time.monotonic()
        while True:
            with self.lock:
                if self.audio is not sock:
                    return
            samples = bytearray()
            for i in range(480):
                v = int(8000 * math.sin(2 * math.pi * 440 * (n + i) / 48000))
                samples += struct.pack("<h", v)
            pts = time.monotonic_ns() // 1000 - 5000
            try:
                sock.sendall(HEADER.pack(pts, len(samples)) + bytes(samples))
            except OSError:
                with self.lock:
                    if self.audio is sock:
                        self.audio = None
                return
            n += 480
            next_t += 0.01
            time.sleep(max(0.0, next_t - time.monotonic()))

    def handle(self, sock: socket.socket) -> None:
        ch = sock.recv(1)
        if ch == b"C":
            self.handle_control(sock)
        elif ch == b"V":
            with self.lock:
                self.video = sock
        elif ch == b"M":
            with self.lock:
                self.meta = sock
        elif ch == b"A":
            with self.lock:
                self.audio = sock
            self.send_control({"type": "audio", "running": True, "sampleRate": 48000, "channels": 1,
                               "format": "s16le"})
            threading.Thread(target=self.audio_loop, args=(sock,), daemon=True).start()
        else:
            sock.close()


def main() -> None:
    p = argparse.ArgumentParser()
    p.add_argument("--port", type=int, default=27183)
    p.add_argument("--h264", help="더미 대신 보낼 Annex B H.264 파일 (AUD 포함, B프레임 없음)")
    p.add_argument("--stdin", action="store_true", help="표준 입력으로 폰 쪽 조작을 받는다")
    args = p.parse_args()
    dev = Device()
    if args.h264:
        with open(args.h264, "rb") as f:
            aud = b"\0\0\0\1\x09"
            dev.frames = [aud + au for au in f.read().split(aud) if au]
    if args.stdin:
        threading.Thread(target=lambda: [dev.user(l) for l in sys.stdin], daemon=True).start()
    threading.Thread(target=dev.stream_loop, daemon=True).start()
    srv = socket.create_server(("127.0.0.1", args.port), reuse_port=False)
    print(f"fake LensBridge device on 127.0.0.1:{args.port}", flush=True)
    while True:
        conn, _ = srv.accept()
        threading.Thread(target=dev.handle, args=(conn,), daemon=True).start()


if __name__ == "__main__":
    main()
