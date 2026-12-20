#!/usr/bin/env python3
"""렌즈를 여러 번 바꿔 보며 실패·끊김을 세는 장시간 시험.

가짜 기기:  python tools/fake_device.py --port 27183 &  python tools/soak_test.py --switches 50
실제 폰:    python tools/soak_test.py --adb adb --switches 200 --hold 1.5

렌즈를 바꿀 때마다 (1) 폰이 "lens" 응답을 보내고 (2) 그 뒤 영상 프레임이 다시 흐르는지 본다.
제한 시간 안에 안 되면 실패, 연결이 끊기면 다시 연결하고 끊김으로 센다. 하나라도 있으면 종료 코드 1.
"""
from __future__ import annotations

import argparse
import queue
import random
import socket
import statistics
import subprocess
import sys
import threading
import time

from lb_receive import HEADER, FLAG_CONFIG, SOCKET_NAME, LineSocket, open_channel, recv_exact


class Disconnected(Exception):
    pass


class Session:
    """control·video 채널 한 쌍. 받은 control 메시지는 큐로, 영상은 프레임 수만 센다."""

    def __init__(self, host: str, port: int):
        self.control = open_channel(host, port, b"C")
        self.control.settimeout(None)  # 읽기 스레드가 기다리므로 시간 제한 없음 (제한은 wait에서)
        self.conn = LineSocket(self.control)
        self.messages: queue.Queue[dict | None] = queue.Queue()
        self.frames = 0
        self.frame_cv = threading.Condition()
        self.video: socket.socket | None = None
        self.closed = False
        self.logs = 0
        self.host, self.port = host, port

    def start_reader(self) -> None:
        def read() -> None:
            try:
                while (msg := self.conn.recv()) is not None:
                    self.messages.put(msg)
            except OSError:
                pass
            self.messages.put(None)

        threading.Thread(target=read, daemon=True).start()

    def open_video(self) -> None:
        self.video = open_channel(self.host, self.port, b"V")
        self.video.settimeout(None)

        def read() -> None:
            try:
                while True:
                    head = recv_exact(self.video, HEADER.size)
                    if head is None:
                        break
                    pts, size = HEADER.unpack(head)
                    if recv_exact(self.video, size) is None:
                        break
                    if not pts & FLAG_CONFIG:
                        with self.frame_cv:
                            self.frames += 1
                            self.frame_cv.notify_all()
            except OSError:
                pass
            with self.frame_cv:
                self.closed = True
                self.frame_cv.notify_all()

        threading.Thread(target=read, daemon=True).start()

    def wait(self, pred, timeout: float) -> dict | None:
        """pred를 만족하는 control 메시지를 기다린다. 오류·알림은 출력하고 넘긴다."""
        deadline = time.monotonic() + timeout
        while (left := deadline - time.monotonic()) > 0:
            try:
                msg = self.messages.get(timeout=left)
            except queue.Empty:
                break
            if msg is None:
                raise Disconnected("control 채널 끊김")
            t = msg.get("type")
            if t == "error":
                print(f"    폰 오류: {msg.get('message')}")
            elif t == "notice":
                print(f"    폰 알림: {msg.get('message')}")
            elif t in ("log", "logs"):
                self.logs += len(msg.get("lines", [])) if t == "logs" else 1
            if pred(msg):
                return msg
        return None

    def wait_frames(self, count: int, timeout: float) -> bool:
        with self.frame_cv:
            target = self.frames + count
            return self.frame_cv.wait_for(lambda: self.frames >= target or self.closed, timeout) and not self.closed

    def close(self) -> None:
        for s in (self.video, self.control):
            if s:
                try:
                    s.close()
                except OSError:
                    pass


def connect(args) -> tuple[Session, dict]:
    s = Session(args.host, args.port)
    s.start_reader()
    s.conn.send({"type": "hello", "version": 1, "client": "soak-test"})
    caps = s.wait(lambda m: m.get("type") == "capabilities", 10)
    if not caps:
        raise Disconnected("capabilities 응답 없음")
    s.conn.send({"type": "getLogs", "epoch": -1, "after": 0})
    if not s.wait(lambda m: m.get("type") == "logs", 5):
        print("  경고: getLogs 응답 없음 (구버전 앱?)")
    s.open_video()
    cam = next(c for c in caps["cameras"] if c.get("facing") == "back" and not c.get("physicalOf"))
    s.conn.send({"type": "start", "cameraId": cam["id"], "width": args.width, "height": args.height,
                 "fps": args.fps, "codec": "h264", "bitrateKbps": 8000, "stabilization": "off", "zoom": 1.0})
    if not s.wait(lambda m: m.get("type") == "started", args.switch_timeout):
        raise Disconnected("started 응답 없음")
    if not s.wait_frames(5, args.switch_timeout):
        raise Disconnected("시작 후 영상이 오지 않음")
    return s, cam


def main() -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--host", default="127.0.0.1")
    p.add_argument("--port", type=int, default=27183)
    p.add_argument("--adb", help="adb 경로. 주면 adb forward를 먼저 건다 (실제 폰)")
    p.add_argument("--serial", help="adb 기기 serial")
    p.add_argument("--switches", type=int, default=50)
    p.add_argument("--hold", type=float, default=0.5, help="렌즈마다 머무는 시간(초)")
    p.add_argument("--switch-timeout", type=float, default=20.0)
    p.add_argument("--width", type=int, default=1920)
    p.add_argument("--height", type=int, default=1080)
    p.add_argument("--fps", type=int, default=30)
    p.add_argument("--seed", type=int)
    args = p.parse_args()
    rng = random.Random(args.seed)

    if args.adb:
        cmd = [args.adb] + (["-s", args.serial] if args.serial else [])
        subprocess.run(cmd + ["forward", f"tcp:{args.port}", f"localabstract:{SOCKET_NAME}"], check=True)

    times: list[float] = []
    failures = 0
    disconnects = 0
    session: Session | None = None
    cam: dict = {}
    current = ""
    i = 0
    started = time.monotonic()
    while i < args.switches:
        try:
            if session is None:
                session, cam = connect(args)
                current = ""
                print(f"연결됨: 카메라 {cam['id']}, 렌즈 {cam.get('physicalIds')}")
            choices = [x for x in [""] + list(cam.get("physicalIds", [])) if x != current]
            if not choices:
                print("바꿀 렌즈가 없습니다 (물리 렌즈가 없는 기기)")
                return 2
            target = rng.choice(choices)
            i += 1
            t0 = time.monotonic()
            session.conn.send({"type": "setLens", "cameraId": cam["id"], "physicalCameraId": target, "zoom": 1.0})

            def matches(m: dict) -> bool:
                if m.get("type") != "lens":
                    return False
                return m.get("activePhysicalId") == target and m.get("fixed") if target else not m.get("fixed")

            lens = session.wait(matches, args.switch_timeout)
            if lens is None:
                failures += 1
                print(f"[{i}] 실패: 렌즈 {current or '자동'} → {target or '자동'} 응답 없음")
                continue
            current = target
            if not session.wait_frames(3, args.switch_timeout):
                if session.closed:
                    raise Disconnected("영상 채널 끊김")
                failures += 1
                print(f"[{i}] 실패: 렌즈 {target or '자동'} 전환 뒤 영상이 오지 않음")
                continue
            ms = (time.monotonic() - t0) * 1000
            times.append(ms)
            print(f"[{i}] {target or '자동':>4}  {ms:7.0f} ms")
            session.wait(lambda m: False, args.hold)  # 머무는 동안 들어온 알림·로그 처리
        except (Disconnected, OSError) as e:
            disconnects += 1
            print(f"[{i}] 끊김: {e} → 다시 연결")
            if session:
                session.close()
            session = None
            time.sleep(2)

    if session:
        try:
            session.conn.send({"type": "stop"})
            session.wait(lambda m: m.get("type") == "stopped", 5)
        except OSError:
            pass
        print(f"받은 폰 로그 {session.logs}줄")
        session.close()

    print(f"\n렌즈 전환 {args.switches}회 ({time.monotonic() - started:.0f}초): 성공 {len(times)}, 실패 {failures}, 끊김 {disconnects}")
    if times:
        q = statistics.quantiles(times, n=20) if len(times) >= 2 else times
        print(f"전환 시간: 중앙값 {statistics.median(times):.0f} ms, 95% {q[-1]:.0f} ms, 최대 {max(times):.0f} ms")
    return 1 if failures or disconnects else 0


if __name__ == "__main__":
    sys.exit(main())
