// OBS 없이 빌드되는 프로토콜·adb 파서 테스트.
#include "../src/adb.hpp"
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

int main()
{
	test_header_roundtrip();
	test_header_flags_and_bytes();
	test_header_rejects_huge();
	test_line_splitter();
	test_resolution();
	test_lens_values();
	test_adb_devices();
	if (failures) {
		std::fprintf(stderr, "%d check(s) failed\n", failures);
		return EXIT_FAILURE;
	}
	std::puts("all protocol tests passed");
	return EXIT_SUCCESS;
}
