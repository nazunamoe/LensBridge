"""Check live switching over a single control/video connection to fake_device.py."""
import unittest
from lb_receive import LineSocket, open_channel, recv_exact, HEADER, FLAG_CONFIG, PTS_MASK


class LiveLensTest(unittest.TestCase):
    def test_switch_and_zoom(self):
        with open_channel("127.0.0.1", 27183, b"C") as control:
            conn = LineSocket(control)
            conn.send({"type": "hello", "version": 1})
            self.assertTrue(conn.recv()["liveLens"])
            with open_channel("127.0.0.1", 27183, b"V") as video:
                conn.send({"type": "start", "cameraId": "0", "fps": 30})
                self.assertEqual(conn.recv()["type"], "started")
                self.assertEqual(conn.recv()["type"], "stabilization")
                self.assertEqual(conn.recv()["type"], "lens")
                self.assertEqual(conn.recv()["type"], "controls")  # 화면 조정의 지금 값

                # 바꿀 항목만 보내면 나머지는 그대로, 전체 값이 돌아온다
                conn.send({"type": "setControls", "wb": "lock"})
                controls = conn.recv()
                self.assertEqual((controls["type"], controls["wb"], controls["manual"]), ("controls", "lock", False))
                conn.send({"type": "setControls", "manual": True})
                controls = conn.recv()
                self.assertEqual((controls["wb"], controls["manual"], controls["shutter"]), ("lock", True, 120))

                def frame():
                    while True:
                        pts, size = HEADER.unpack(recv_exact(video, HEADER.size))
                        self.assertTrue(recv_exact(video, size))
                        if not pts & FLAG_CONFIG:
                            return pts & PTS_MASK

                last = frame()
                for physical in ["2", "3", ""] * 3:
                    conn.send({"type": "setLens", "cameraId": "0", "physicalCameraId": physical, "zoom": 1})
                    lens = conn.recv()
                    self.assertEqual(lens["type"], "lens")
                    self.assertEqual(lens["fixed"], bool(physical))
                    self.assertEqual(lens["activePhysicalId"], physical or "4")
                    conn.send({"type": "setZoom", "zoom": 3})
                    response = conn.recv()
                    if physical:
                        self.assertEqual(response["type"], "notice")
                    else:
                        self.assertEqual(response["activePhysicalId"], "3")
                    pts = frame()
                    self.assertGreater(pts, last)
                    last = pts
                # 재연결 없이 해상도·FPS 변경: started가 다시 오고 영상은 같은 채널로 이어진다
                conn.send({"type": "reconfigure", "cameraId": "0", "physicalCameraId": "", "zoom": 1,
                           "width": 1280, "height": 720, "fps": 60, "codec": "hevc", "bitrateKbps": 8000,
                           "stabilization": "off", "oisWithEis": True, "hdr": False})
                started = conn.recv()
                self.assertEqual(started["type"], "started")
                self.assertEqual(started["applied"]["width"], 1280)
                self.assertEqual(conn.recv()["type"], "lens")
                self.assertGreater(frame(), last)
                conn.send({"type": "stop"})
                self.assertEqual(conn.recv()["type"], "stopped")


if __name__ == "__main__":
    unittest.main()
