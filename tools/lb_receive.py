#!/usr/bin/env python3
"""LensBridge 검증용 수신기 (OBS 없이 Phase 0 테스트).

폰 앱에 adb로 연결해 카메라 기능을 출력하고, 지정한 안정화 모드로 스트림을 받아
Annex-B 파일(.h265/.h264)로 저장한다. ffplay 등으로 바로 재생할 수 있다.

예:
  python tools/lb_receive.py --probe
  python tools/lb_receive.py --stab preview --fps 60 -o preview.h265 --seconds 10
  python tools/lb_receive.py --stab video --no-ois-with-eis -o video_noois.h265
  python tools/lb_receive.py --zoom-sweep 0.6,1,3,1 --seconds 10      # 줌에 따른 렌즈 자동 전환 확인
  python tools/lb_receive.py --camera 0 --physical 2 -o ultrawide.h265 # 물리 렌즈 고정
"""
from __future__ import annotations

import argparse
import json
import socket
import struct
import subprocess
import sys
import threading
import time
import wave

SOCKET_NAME = "lensbridge"
ACTIVITY = "app.lensbridge/.MainActivity"
START_ACTION = "app.lensbridge.START"
FLAG_CONFIG = 1 << 63
FLAG_KEYFRAME = 1 << 62
PTS_MASK = (1 << 62) - 1
HEADER = struct.Struct(">QI")
MAX_PACKET = 32 << 20


# --------------------------------------------------------------------------- adb

class Adb:
    def __init__(self, path: str, serial: str | None):
        self.path = path
        self.serial = serial

    def _run(self, *args: str, check: bool = True) -> str:
        cmd = [self.path]
        if self.serial:
            cmd += ["-s", self.serial]
        cmd += list(args)
        res = subprocess.run(cmd, capture_output=True, text=True, timeout=20)
        if check and res.returncode != 0:
            raise RuntimeError(f"{' '.join(cmd)} 실패: {res.stdout}{res.stderr}".strip())
        return res.stdout

    def pick_device(self) -> str:
        out = subprocess.run([self.path, "devices", "-l"], capture_output=True, text=True, timeout=20).stdout
        devices = []
        for line in out.splitlines():
            parts = line.split()
            if len(parts) >= 2 and not line.startswith(("List of", "*")):
                devices.append((parts[0], parts[1], next((p[6:] for p in parts if p.startswith("model:")), "")))
        ready = [d for d in devices if d[1] == "device" and (not self.serial or d[0] == self.serial)]
        if not ready:
            states = ", ".join(f"{s}={st}" for s, st, _ in devices) or "없음"
            raise RuntimeError(f"사용 가능한 기기 없음 (발견: {states}). USB 디버깅 허용 여부를 확인하세요.")
        self.serial = ready[0][0]
        return f"{ready[0][0]} ({ready[0][2] or 'unknown'})"

    def forward(self, port: int) -> None:
        self._run("forward", f"tcp:{port}", f"localabstract:{SOCKET_NAME}")

    def remove_forward(self, port: int) -> None:
        self._run("forward", "--remove", f"tcp:{port}", check=False)

    def start_app(self) -> None:
        self._run("shell", "am", "start", "-n", ACTIVITY, "-a", START_ACTION, check=False)


# --------------------------------------------------------------------------- 소켓

def open_channel(host: str, port: int, channel: bytes, timeout: float = 3.0) -> socket.socket:
    s = socket.create_connection((host, port), timeout=timeout)
    s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    s.sendall(channel)
    return s


class LineSocket:
    def __init__(self, sock: socket.socket):
        self.sock = sock
        self.buf = b""
        self.lock = threading.Lock()

    def send(self, obj: dict) -> None:
        data = (json.dumps(obj, ensure_ascii=False) + "\n").encode()
        with self.lock:
            self.sock.sendall(data)

    def recv(self) -> dict | None:
        while b"\n" not in self.buf:
            chunk = self.sock.recv(65536)
            if not chunk:
                return None
            self.buf += chunk
        line, self.buf = self.buf.split(b"\n", 1)
        line = line.strip()
        return json.loads(line) if line else self.recv()


def recv_exact(sock: socket.socket, n: int) -> bytes | None:
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            return None
        buf += chunk
    return bytes(buf)


# --------------------------------------------------------------------------- 지연 측정

def now_us() -> int:
    return time.monotonic_ns() // 1000


class ClockSync:
    """ping/pong으로 폰 시계(PTS 기준) ↔ PC 시계 오프셋 추정. RTT가 가장 짧은 최근 표본을 쓴다."""

    def __init__(self) -> None:
        self.samples: list[tuple[int, int]] = []  # (rtt, offset)
        self.lock = threading.Lock()

    def add(self, sent_us: int, device_us: int, recv_us: int) -> None:
        rtt = recv_us - sent_us
        if not 0 <= rtt <= 2_000_000:
            return
        with self.lock:
            self.samples = (self.samples + [(rtt, device_us - (sent_us + rtt // 2))])[-30:]

    def best(self) -> tuple[int, int] | None:
        with self.lock:
            return min(self.samples) if self.samples else None

    def device_to_pc(self, device_us: int) -> int | None:
        b = self.best()
        return None if b is None else device_us - b[1]


def fmt_latency(values: list[int]) -> str:
    if not values:
        return ""
    ms = [v / 1000 for v in values]
    return f"지연 {sum(ms) / len(ms):5.1f} ms ({min(ms):.0f}~{max(ms):.0f})"


# --------------------------------------------------------------------------- 출력

def print_capabilities(caps: dict) -> None:
    dev = caps.get("device", {})
    print(f"\n기기: {dev.get('manufacturer')} {dev.get('model')}  (Android {dev.get('release')}, SDK {dev.get('sdk')})")
    print(f"{'ID':<5}{'방향':<7}{'종류':<10}{'초점':<8}{'OIS':<5}{'EIS 모드':<20}{'최대 fps':<9}{'최대 크기':<12}{'10bit':<6}{'OIS샘플'}")
    for c in caps.get("cameras", []):
        kind = f"물리({c['physicalOf']})" if c.get("physicalOf") else ("논리" if c.get("logical") else "단일")
        fps = max((r[1] for r in c.get("fpsRanges", [])), default=0)
        size = c.get("sizes", [[0, 0]])[0] if c.get("sizes") else [0, 0]
        focal = f"{c['focalLength']:.1f}mm" if c.get("focalLength") else "-"
        print(f"{c['id']:<5}{c.get('facing', ''):<7}{kind:<10}{focal:<8}{'O' if c.get('ois') else '-':<5}"
              f"{','.join(c.get('videoStabilization', [])):<20}{fps:<9}{size[0]}x{size[1]:<7}"
              f"{'O' if c.get('tenBit') else '-':<6}{'O' if c.get('oisSamples') else '-'}")
    zoomed = [c for c in caps.get("cameras", []) if c.get("zoomMax")]
    for c in zoomed:
        print(f"  카메라 {c['id']} 줌 범위 {c['zoomMin']}x ~ {c['zoomMax']}x (이 안에서 렌즈 자동 전환)")
    encs = [e for e in caps.get("encoders", []) if e.get("hardware")]
    if encs:
        print("\n하드웨어 인코더:")
        for e in encs:
            print(f"  {e['name']:<40}{e['mime']:<12}max {e['maxWidth']}x{e['maxHeight']}"
                  f"  main10={'O' if e.get('main10') else '-'} cbr={'O' if e.get('cbr') else '-'}")
    print()


# --------------------------------------------------------------------------- main

def connect_control(args, adb: Adb | None) -> tuple[LineSocket, dict]:
    last_err: Exception | None = None
    for attempt in range(6):
        try:
            ctrl = LineSocket(open_channel(args.host, args.port, b"C"))
            ctrl.sock.settimeout(3.0)
            ctrl.send({"type": "hello", "version": 1, "client": "lb_receive.py"})
            while True:
                msg = ctrl.recv()
                if msg is None:
                    raise ConnectionError("control 채널이 닫힘 (앱이 실행 중이 아닐 수 있음)")
                if msg.get("type") == "capabilities":
                    ctrl.sock.settimeout(None)
                    return ctrl, msg
        except (OSError, ConnectionError, json.JSONDecodeError) as e:
            last_err = e
            if adb and attempt == 0:
                print("앱 응답 없음 → 폰에서 LensBridge 실행 시도")
                adb.start_app()
            time.sleep(1.5)
    raise RuntimeError(f"폰 앱에 연결 실패: {last_err}")


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--adb", default="adb", help="adb 경로")
    p.add_argument("--serial", help="기기 시리얼 (생략 시 첫 번째 기기)")
    p.add_argument("--no-adb", action="store_true", help="adb를 쓰지 않고 host:port에 바로 접속 (테스트용)")
    p.add_argument("--host", default="127.0.0.1")
    p.add_argument("--port", type=int, default=27183)
    p.add_argument("--probe", action="store_true", help="기능 목록만 출력하고 종료")
    p.add_argument("--caps-json", help="capabilities 원본 JSON 저장 경로")
    p.add_argument("--camera", default="0")
    p.add_argument("--size", default="1920x1080")
    p.add_argument("--fps", type=int, default=30)
    p.add_argument("--codec", choices=["hevc", "h264"], default="hevc")
    p.add_argument("--bitrate", type=int, default=30000, help="kbps")
    p.add_argument("--stab", choices=["off", "ois", "preview", "video"], default="preview")
    p.add_argument("--no-ois-with-eis", action="store_true", help="EIS 사용 시 OIS를 끈다")
    p.add_argument("--hdr", action="store_true", help="10비트 HLG (HEVC). --color hlg 와 같음")
    p.add_argument("--color", choices=["bt709", "hlg", "pq"], help="색 공간 (hlg·pq는 10비트 HEVC)")
    p.add_argument("--range", choices=["limited", "full"], default="limited", help="색 범위")
    p.add_argument("--zoom", type=float, default=1.0, help="줌 배율 (논리 카메라는 배율로 렌즈 자동 전환)")
    p.add_argument("--physical", help="논리 카메라 안의 물리 렌즈 ID로 고정 (--probe 의 '물리(...)' 항목)")
    p.add_argument("--zoom-sweep", help="스트리밍 중 2초마다 바꿀 줌 배율 목록, 예: 0.6,1,3")
    p.add_argument("-o", "--output", help="저장할 Annex-B 파일 (.h265 / .h264)")
    p.add_argument("--meta", help="프레임 메타를 JSON lines로 저장")
    p.add_argument("--audio-out", help="폰 마이크 소리를 WAV로 저장 (audio 채널)")
    p.add_argument("--seconds", type=float, default=0, help="이 시간 후 종료 (0 = Ctrl+C 까지)")
    args = p.parse_args()

    color = args.color or ("hlg" if args.hdr else "bt709")
    if color != "bt709":
        args.codec = "hevc"
    width, height = (int(v) for v in args.size.lower().split("x"))

    adb = None
    if not args.no_adb:
        adb = Adb(args.adb, args.serial)
        print(f"기기: {adb.pick_device()}")
        adb.forward(args.port)

    try:
        ctrl, caps = connect_control(args, adb)
        print_capabilities(caps)
        if args.caps_json:
            with open(args.caps_json, "w", encoding="utf-8") as f:
                json.dump(caps, f, ensure_ascii=False, indent=2)
        if args.probe:
            return 0

        stop = threading.Event()
        clock = ClockSync()

        def ping_loop() -> None:
            # 시계 맞춤: 1초마다 ping (폰은 PTS와 같은 elapsedRealtime 시각으로 pong)
            while not stop.wait(1.0):
                try:
                    ctrl.send({"type": "ping", "t": now_us()})
                except OSError:
                    return

        def control_loop() -> None:
            while not stop.is_set():
                try:
                    msg = ctrl.recv()
                except OSError:
                    break
                if msg is None:
                    print("control 채널 끊김")
                    stop.set()
                    break
                t = msg.get("type")
                if t == "started":
                    print(f"[폰] 시작: {json.dumps(msg.get('applied'), ensure_ascii=False)}")
                elif t == "stabilization":
                    print(f"[폰] 실제 적용 안정화: OIS={'on' if msg.get('ois') else 'off'}, EIS={msg.get('videoMode')}")
                elif t == "status":
                    print(f"[폰] 발열 {msg.get('thermal')} · 배터리 {msg.get('battery')}% · "
                          f"{msg.get('bitrateKbps')} kbps{' (발열로 낮춤)' if msg.get('throttled') else ''}")
                elif t == "lens":
                    lens = msg.get("activePhysicalId") or "-"
                    print(f"[폰] 렌즈 {lens}{' (고정)' if msg.get('fixed') else ''} · {msg.get('zoom', 1):.2f}x")
                elif t == "notice":
                    print(f"[폰] 알림: {msg.get('message')}")
                elif t == "error":
                    print(f"[폰] 오류: {msg.get('message')}")
                elif t == "pong":
                    if "deviceUs" in msg and isinstance(msg.get("t"), int):
                        clock.add(msg["t"], msg["deviceUs"], now_us())
                elif t == "audio":
                    if msg.get("running"):
                        print(f"[폰] 마이크 {msg.get('sampleRate')} Hz, {msg.get('channels')} ch, {msg.get('format')}")
                    else:
                        print(f"[폰] 마이크 사용 불가 ({msg.get('reason')})")
                elif t not in ("log", "logs"):
                    print(f"[폰] {msg}")

        threading.Thread(target=control_loop, daemon=True).start()
        threading.Thread(target=ping_loop, daemon=True).start()

        ctrl.send({
            "type": "start", "cameraId": args.camera, "width": width, "height": height, "fps": args.fps,
            "codec": args.codec, "bitrateKbps": args.bitrate, "stabilization": args.stab,
            "oisWithEis": not args.no_ois_with_eis, "hdr": color != "bt709", "color": color, "range": args.range,
            "zoom": args.zoom, "physicalCameraId": args.physical,
        })

        if args.zoom_sweep:
            steps = [float(z) for z in args.zoom_sweep.split(",") if z.strip()]

            def sweep() -> None:
                for z in steps:
                    if stop.wait(2.0):
                        return
                    print(f"→ 줌 {z}x 요청")
                    try:
                        ctrl.send({"type": "setZoom", "zoom": z})
                    except OSError:
                        return

            threading.Thread(target=sweep, daemon=True).start()

        meta_file = None
        if args.meta:
            meta_file = open(args.meta, "w", encoding="utf-8")
            meta_sock = open_channel(args.host, args.port, b"M")
            meta_sock.settimeout(None)

            def meta_loop() -> None:
                buf = b""
                while not stop.is_set():
                    try:
                        chunk = meta_sock.recv(65536)
                    except OSError:
                        break
                    if not chunk:
                        break
                    buf += chunk
                    *lines, buf = buf.split(b"\n")
                    for line in lines:
                        if line.strip():
                            meta_file.write(line.decode() + "\n")

            threading.Thread(target=meta_loop, daemon=True).start()

        audio_stats = {"packets": 0, "frames": 0, "first_pts": None}
        if args.audio_out:
            wav = wave.open(args.audio_out, "wb")
            wav.setnchannels(1)
            wav.setsampwidth(2)
            wav.setframerate(48000)
            audio_sock = open_channel(args.host, args.port, b"A")
            audio_sock.settimeout(None)

            def audio_loop() -> None:
                while not stop.is_set():
                    try:
                        header = recv_exact(audio_sock, HEADER.size)
                        if header is None:
                            break
                        pts, size = HEADER.unpack(header)
                        data = recv_exact(audio_sock, size)
                    except OSError:  # 종료하면서 소켓을 닫았다
                        break
                    if data is None:
                        break
                    wav.writeframes(data)
                    audio_stats["packets"] += 1
                    audio_stats["frames"] += size // 2
                    if audio_stats["first_pts"] is None:
                        audio_stats["first_pts"] = pts & PTS_MASK

            audio_thread = threading.Thread(target=audio_loop, daemon=True)
            audio_thread.start()

        video = open_channel(args.host, args.port, b"V")
        video.settimeout(5.0)
        out = open(args.output, "wb") if args.output else None

        start = time.monotonic()
        last_report = start
        frames = keyframes = 0
        bytes_total = bytes_window = frames_window = 0
        first_pts = last_pts = None
        lat_window: list[int] = []
        lat_all: list[int] = []
        try:
            while not stop.is_set():
                header = recv_exact(video, HEADER.size)
                if header is None:
                    print("video 채널 끊김")
                    break
                pts_flags, size = HEADER.unpack(header)
                if size > MAX_PACKET:
                    print(f"비정상 패킷 크기 {size}")
                    break
                payload = recv_exact(video, size)
                if payload is None:
                    break
                if out:
                    out.write(payload)
                bytes_total += size
                bytes_window += size
                if not pts_flags & FLAG_CONFIG:
                    frames += 1
                    frames_window += 1
                    keyframes += bool(pts_flags & FLAG_KEYFRAME)
                    pts = pts_flags & PTS_MASK
                    first_pts = pts if first_pts is None else first_pts
                    last_pts = pts
                    # 센서가 찍은 순간 → PC가 받은 순간 (인코딩 + USB, 디코딩 제외)
                    sensor_pc = clock.device_to_pc(pts)
                    if sensor_pc is not None:
                        lat = now_us() - sensor_pc
                        if 0 <= lat <= 5_000_000:
                            lat_window.append(lat)
                            lat_all.append(lat)

                now = time.monotonic()
                if now - last_report >= 1.0:
                    dt = now - last_report
                    print(f"  {frames_window / dt:5.1f} fps  {bytes_window * 8 / dt / 1e6:6.2f} Mbps  "
                          f"{fmt_latency(lat_window)}  (총 {frames}프레임, 키프레임 {keyframes})")
                    last_report, bytes_window, frames_window = now, 0, 0
                    lat_window = []
                if args.seconds and now - start >= args.seconds:
                    break
        except KeyboardInterrupt:
            pass
        except socket.timeout:
            print("5초 동안 영상이 오지 않음 (폰 화면의 오류 메시지를 확인하세요)")
        finally:
            stop.set()
            try:
                ctrl.send({"type": "stop"})
            except OSError:
                pass
            if out:
                out.close()
            if meta_file:
                meta_file.close()
            video.close()
            if args.audio_out:
                audio_sock.close()
                audio_thread.join(1.0)
                wav.close()

        if first_pts is not None and last_pts is not None and frames > 1:
            span = (last_pts - first_pts) / 1e6
            print(f"\n수신: {frames}프레임, PTS 기준 {span:.2f}초 → 평균 {(frames - 1) / span if span else 0:.1f} fps, "
                  f"{bytes_total / 1e6:.1f} MB")
        if lat_all:
            best = clock.best()
            print(f"수신 {fmt_latency(lat_all)} · 시계 맞춤 왕복 {best[0] / 1000:.1f} ms "
                  f"(센서 → PC 수신, 인코딩·USB 포함 / 디코딩 제외)")
        if args.audio_out:
            secs = audio_stats["frames"] / 48000
            print(f"소리: {audio_stats['packets']}개 패킷, {secs:.2f}초 → {args.audio_out}")
            if audio_stats["first_pts"] is not None and first_pts is not None:
                print(f"  첫 소리 PTS − 첫 영상 PTS = {(audio_stats['first_pts'] - first_pts) / 1000:+.1f} ms")
        if args.output:
            print(f"저장: {args.output}  (재생: ffplay {args.output})")
        return 0
    finally:
        if adb:
            adb.remove_forward(args.port)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except RuntimeError as e:
        print(f"오류: {e}", file=sys.stderr)
        sys.exit(1)
