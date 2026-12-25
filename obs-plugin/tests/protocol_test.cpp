// OBS 없이 빌드되는 프로토콜·adb 파서 테스트.
#include "../src/adb.hpp"
#include "../src/controls_sync.hpp"
#include "../src/lens_sync.hpp"
#include "../src/video_sync.hpp"
#include "../src/protocol.hpp"

#include <cstdio>
#include <cstdlib>
#include <string>
#include <vector>

using namespace lensbridge;

static int failures = 0;
#define CHECK(cond)                                                          \
	do {                                                                 \
		if (!(cond)) {                                               \
			std::fprintf(stderr, "FAIL %s:%d  %s\n", __FILE__, __LINE__, #cond); \
			failures++;                                          \
		}                                                            \
	} while (0)

static void test_header_roundtrip()
{
	uint8_t buf[kHeaderSize];
	PacketHeader in;
	in.pts_us = 1234567890123LL;
	in.keyframe = true;
	in.size = 65536;
	write_header(buf, in);

	PacketHeader out;
	CHECK(parse_header(buf, out));
	CHECK(out.pts_us == in.pts_us);
	CHECK(out.keyframe);
	CHECK(!out.config);
	CHECK(out.size == 65536);
}

static void test_header_flags_and_bytes()
{
	// 안드로이드 쪽 DataOutputStream.writeLong((pts & MASK) | FLAG_CONFIG) 와 같은 바이트여야 한다
	uint8_t buf[kHeaderSize];
	PacketHeader cfg;
	cfg.config = true;
	cfg.size = 30;
	write_header(buf, cfg);
	CHECK(buf[0] == 0x80);
	for (int i = 1; i < 8; i++)
		CHECK(buf[i] == 0);
	CHECK(buf[8] == 0 && buf[9] == 0 && buf[10] == 0 && buf[11] == 30);

	PacketHeader out;
	CHECK(parse_header(buf, out));
	CHECK(out.config && !out.keyframe && out.pts_us == 0);
}

static void test_header_rejects_huge()
{
	uint8_t buf[kHeaderSize] = {0};
	write_be32(buf + 8, kMaxPacketSize + 1);
	PacketHeader out;
	CHECK(!parse_header(buf, out));
}

static void test_line_splitter()
{
	LineSplitter s;
	std::vector<std::string> lines;
	const std::string a = "{\"type\":\"hel";
	const std::string b = "lo\"}\r\n\n{\"type\":\"pong\"}\n{\"par";
	s.feed(a.data(), a.size(), lines);
	CHECK(lines.empty());
	s.feed(b.data(), b.size(), lines);
	CHECK(lines.size() == 2);
	CHECK(lines[0] == "{\"type\":\"hello\"}");
	CHECK(lines[1] == "{\"type\":\"pong\"}");
	const std::string c = "tial\":1}\n";
	s.feed(c.data(), c.size(), lines);
	CHECK(lines.size() == 3 && lines[2] == "{\"partial\":1}");
}

static void test_resolution()
{
	int w = 0, h = 0;
	CHECK(parse_resolution("1920x1080", w, h) && w == 1920 && h == 1080);
	CHECK(parse_resolution("3840X2160", w, h) && w == 3840 && h == 2160);
	CHECK(!parse_resolution("1920", w, h));
	CHECK(!parse_resolution("x1080", w, h));
	CHECK(!parse_resolution("19a0x1080", w, h));
}

static void test_adb_devices()
{
	const std::string out = "* daemon not running; starting now at tcp:5037\r\n"
				"* daemon started successfully\r\n"
				"List of devices attached\r\n"
				"10AB1C2D3E   device usb:1-1 product:PD2309 model:V2309A device:PD2309 transport_id:1\r\n"
				"R5CX12345    unauthorized usb:1-2 transport_id:2\r\n"
				"\r\n";
	auto devs = parse_adb_devices(out);
	CHECK(devs.size() == 2);
	CHECK(devs[0].serial == "10AB1C2D3E" && devs[0].state == "device" && devs[0].model == "V2309A");
	CHECK(devs[1].serial == "R5CX12345" && devs[1].state == "unauthorized" && devs[1].model.empty());
}

static void test_lens_values()
{
	std::string id, physical;
	split_camera_value("0/12", id, physical);
	CHECK(id == "0" && physical == "12");
	split_camera_value("1", id, physical);
	CHECK(id == "1" && physical.empty());
	split_camera_value("2 · back · physical", id, physical);
	CHECK(id == "0" && physical.empty());
	split_camera_value("", id, physical);
	CHECK(id == "0" && physical.empty());
}

static void test_clock_sync()
{
	ClockSync c;
	CHECK(!c.ready());
	// 폰 시계가 PC보다 5초 앞섬. 편도 1ms(RTT 2ms) 표본과 흔들린 표본(RTT 40ms, 비대칭)
	const int64_t skew = 5'000'000;
	c.add(1'000'000, 1'001'000 + skew, 1'002'000);   // 정확한 표본
	c.add(3'000'000, 3'035'000 + skew, 3'040'000);   // 응답이 늦게 처리된 표본 (오프셋 +15ms 오차)
	CHECK(c.ready());
	CHECK(c.offset_us() == skew);                    // RTT가 짧은 표본을 쓴다
	CHECK(c.best_rtt_us() == 2000);
	CHECK(c.last_rtt_us() == 40000);
	CHECK(c.device_to_pc_us(10'000'000 + skew) == 10'000'000);
	c.add(5'000'000, 0, 4'000'000);                  // RTT 음수 → 무시
	CHECK(c.last_rtt_us() == 40000);
}

static void test_latency_stats()
{
	LatencyStats s(3);
	CHECK(s.empty());
	s.add(40'000);
	s.add(60'000);
	s.add(50'000);
	CHECK(s.avg_us() == 50'000 && s.min_us() == 40'000 && s.max_us() == 60'000);
	s.add(90'000); // 창 크기 3 → 40ms 빠짐
	CHECK(s.count() == 3 && s.min_us() == 50'000 && s.avg_us() == 66'666);
}

static void test_audio_aligner()
{
	const uint32_t rate = 48000, frames = 480; // 10 ms 패킷
	const int64_t ms = 1'000'000;
	AudioAligner a; // 문턱 15 ms
	auto p = a.next(1000 * ms, frames, rate);
	CHECK(p.reset && p.ts == uint64_t(1000 * ms));
	// 정상: 10 ms씩 이어짐 → 그대로
	p = a.next(1010 * ms, frames, rate);
	CHECK(!p.spliced() && p.ts == uint64_t(1010 * ms));
	// 작은 흔들림(5 ms)은 무시하고 이어 붙인다
	p = a.next(1025 * ms, frames, rate);
	CHECK(!p.spliced() && p.ts == uint64_t(1020 * ms));
	// 영상 지연이 60 ms 늘어 소리를 60 ms 늦춰야 함 → 무음 60 ms(2880 프레임) 삽입
	p = a.next(1030 * ms + 60 * ms, frames, rate);
	CHECK(p.silence_frames == 2880 && p.drop_frames == 0 && p.ts == uint64_t(1030 * ms));
	CHECK(a.applied_ns() == 60 * ms);
	// 그다음은 다시 이어짐
	p = a.next(1100 * ms, frames, rate);
	CHECK(!p.spliced() && p.ts == uint64_t(1100 * ms));
	// 지연이 25 ms 줄어 소리를 당겨야 함 → 앞 10 ms(패킷 전체) 버리고, 다음 패킷에서 나머지 15 ms
	p = a.next(1110 * ms - 25 * ms, frames, rate);
	CHECK(p.drop_frames == 480);
	p = a.next(1120 * ms - 25 * ms, frames, rate);
	CHECK(p.drop_frames == 720 - 480 || p.drop_frames == 0); // 남은 15 ms는 문턱 경계: 버리거나 그대로
	// 2초 넘게 벗어나면 새로 시작
	p = a.next(9000 * ms, frames, rate);
	CHECK(p.reset && p.ts == uint64_t(9000 * ms));
}

static LensChoice lens(const char *camera, const char *physical, double zoom)
{
	LensChoice v;
	v.camera = camera;
	v.physical = physical;
	v.zoom = zoom;
	return v;
}

static void test_lens_sync()
{
	// 폰에서 줌을 바꾼 뒤 OBS에서 색 공간을 바꿈 → 렌즈·줌 설정은 그대로 다시 들어온다 → 폰의 줌을 지킨다
	LensSync s;
	auto c = s.from_obs(lens("0", "", 1.0));
	CHECK(c.lens && c.zoom);
	s.requested();
	s.from_phone("0", "", 1.0);
	CHECK(!s.stale());
	s.from_phone("0", "", 2.5);
	c = s.from_obs(lens("0", "", 1.0));
	CHECK(!c.lens && !c.zoom);
	CHECK(s.now().zoom == 2.5 && s.stale());

	// OBS 설정에 적은 뒤 같은 값이 돌아와도 바뀐 것으로 보지 않는다
	s.written();
	c = s.from_obs(lens("0", "", 2.5));
	CHECK(!c.lens && !c.zoom && !s.stale());

	// OBS에서 줌을 바꾸면 OBS가 이긴다. 렌즈는 폰에서 고른 것을 지킨다
	s.from_phone("0", "3", 1.0);
	c = s.from_obs(lens("0", "", 4.0));
	CHECK(!c.lens && c.zoom);
	CHECK(s.now().physical == "3" && s.now().zoom == 4.0);

	// OBS에서 렌즈를 바꾸면 그 렌즈로
	c = s.from_obs(lens("1", "", 4.0));
	CHECK(c.lens && !c.zoom && s.now().camera == "1" && s.now().physical.empty());

	// 폰이 물리 렌즈 고정을 거부 → 고른 렌즈를 지우지 않는다. 그 뒤 줌 보고가 와도 마찬가지
	LensSync r;
	r.from_obs(lens("0", "2", 1.0));
	r.requested();
	r.from_phone("0", "", 1.0);
	r.from_phone("0", "", 3.0);
	CHECK(r.now().physical == "2" && r.now().zoom == 3.0);
	// 받아들인 뒤 폰에서 자동 렌즈로 바꾼 것은 반영한다
	r.requested();
	r.from_phone("0", "2", 1.0);
	r.from_phone("0", "", 1.0);
	CHECK(r.now().physical.empty() && r.stale());

	// 예전 앱: cameraId 없음, 폰의 반올림 오차는 무시, 이상한 줌 값은 버린다
	LensSync o;
	o.from_obs(lens("1", "", 1.3));
	o.from_phone("", "", 1.2999);
	CHECK(o.now().camera == "1" && o.now().zoom == 1.3 && !o.stale());
	o.from_phone("", "", 0.0);
	CHECK(o.now().zoom == 1.3);
}

static void test_controls_sync()
{
	ControlsSync s;
	ImageControls v;
	CHECK(s.from_obs(v).any());
	CHECK(!s.from_obs(v).any() && !s.stale());

	// 폰에서 바꾼 뒤 OBS의 다른 설정이 갱신돼도 폰 값을 지킨다
	ImageControls phone = v;
	phone.wb = "lock";
	phone.ev = 1.0;
	s.from_phone(phone);
	CHECK(!s.from_obs(v).any() && s.stale() && s.now().wb == "lock");

	// OBS에서 수동 노출만 켜면 그 항목만 보내고, 폰이 정해 준 ISO·셔터를 받아 적는다
	v.manual = true;
	auto c = s.from_obs(v);
	CHECK(c.manual && !c.wb && !c.ev && !c.iso && !c.shutter);
	CHECK(s.now().manual && s.now().wb == "lock");
	phone = s.now();
	phone.iso = 160;
	phone.shutter = 120;
	s.from_phone(phone);
	CHECK(s.stale() && s.now().iso == 160);
	s.written();
	CHECK(!s.stale() && !s.from_obs(s.now()).any());

	// 폰이 float으로 돌려준 밝기의 오차는 바뀐 것이 아니다
	phone.ev = 1.0000001;
	s.from_phone(phone);
	CHECK(!s.stale() && s.now().ev == 1.0);
}

static void test_video_sync()
{
	VideoSync s;
	VideoChoice obs;
	s.from_obs(obs);
	VideoChoice phone = obs;
	phone.kbps = 15000;
	s.from_phone(phone);
	// OBS의 다른 설정이 갱신돼도 폰에서 정한 비트레이트를 지킨다
	CHECK(!s.from_obs(obs) && s.now().kbps == 15000 && s.stale());
	// OBS에서 FPS만 바꾸면 비트레이트는 폰 값 그대로
	obs.fps = 60;
	CHECK(s.from_obs(obs) && s.now().fps == 60 && s.now().kbps == 15000);
	s.written();
	CHECK(!s.stale() && !s.from_obs(s.now()));
	s.from_phone(VideoChoice{0, 0, 0, 0});
	CHECK(!s.stale());
}

int main()
{
	test_header_roundtrip();
	test_header_flags_and_bytes();
	test_header_rejects_huge();
	test_line_splitter();
	test_resolution();
	test_lens_values();
	test_adb_devices();
	test_clock_sync();
	test_latency_stats();
	test_audio_aligner();
	test_lens_sync();
	test_controls_sync();
	test_video_sync();
	if (failures) {
		std::fprintf(stderr, "%d check(s) failed\n", failures);
		return EXIT_FAILURE;
	}
	std::puts("all protocol tests passed");
	return EXIT_SUCCESS;
}
