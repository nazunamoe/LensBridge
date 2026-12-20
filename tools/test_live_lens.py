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
                conn.send({"type": "stop"})
                self.assertEqual(conn.recv()["type"], "stopped")


if __name__ == "__main__":
    unittest.main()
