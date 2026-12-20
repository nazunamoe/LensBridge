// LensBridge 전송 프로토콜 v1 (docs/protocol.md). OBS 의존성 없음 → 단위 테스트 가능.
#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <vector>

namespace lensbridge {

constexpr int kProtocolVersion = 1;
constexpr uint16_t kDefaultPort = 27183;
constexpr const char *kSocketName = "lensbridge";
constexpr const char *kAndroidPackage = "app.lensbridge";
constexpr const char *kAndroidActivity = "app.lensbridge/.MainActivity";
constexpr const char *kAndroidStartAction = "app.lensbridge.START";

constexpr uint8_t kChannelControl = 'C';
constexpr uint8_t kChannelVideo = 'V';
constexpr uint8_t kChannelMeta = 'M';

constexpr uint64_t kFlagConfig = 1ull << 63;
constexpr uint64_t kFlagKeyframe = 1ull << 62;
constexpr uint64_t kPtsMask = (1ull << 62) - 1;
constexpr size_t kHeaderSize = 12;
/** 이보다 큰 패킷은 스트림이 깨진 것으로 본다 (4K 키프레임도 수 MB 수준). */
constexpr uint32_t kMaxPacketSize = 32u << 20;

struct PacketHeader {
	int64_t pts_us = 0;
	bool config = false;
	bool keyframe = false;
	uint32_t size = 0;
};

inline uint64_t read_be64(const uint8_t *p)
{
	uint64_t v = 0;
	for (int i = 0; i < 8; i++)
		v = (v << 8) | p[i];
	return v;
}

inline uint32_t read_be32(const uint8_t *p)
{
	return (uint32_t(p[0]) << 24) | (uint32_t(p[1]) << 16) | (uint32_t(p[2]) << 8) | uint32_t(p[3]);
}

inline void write_be64(uint8_t *p, uint64_t v)
{
	for (int i = 7; i >= 0; i--) {
		p[i] = uint8_t(v & 0xff);
		v >>= 8;
	}
}

inline void write_be32(uint8_t *p, uint32_t v)
{
	p[0] = uint8_t(v >> 24);
	p[1] = uint8_t(v >> 16);
	p[2] = uint8_t(v >> 8);
	p[3] = uint8_t(v);
}

/** 12바이트 헤더를 해석한다. 크기가 비정상이면 false. */
inline bool parse_header(const uint8_t *buf, PacketHeader &out)
{
	const uint64_t pts_flags = read_be64(buf);
	out.config = (pts_flags & kFlagConfig) != 0;
	out.keyframe = (pts_flags & kFlagKeyframe) != 0;
	out.pts_us = int64_t(pts_flags & kPtsMask);
	out.size = read_be32(buf + 8);
	return out.size <= kMaxPacketSize;
}

inline void write_header(uint8_t *buf, const PacketHeader &h)
{
	uint64_t pts_flags = uint64_t(h.pts_us) & kPtsMask;
	if (h.config)
		pts_flags |= kFlagConfig;
	if (h.keyframe)
		pts_flags |= kFlagKeyframe;
	write_be64(buf, pts_flags);
	write_be32(buf + 8, h.size);
}

/** control/meta 채널용: 받은 바이트를 '\n' 단위 줄로 자른다. 줄 끝 '\r' 은 버린다. */
class LineSplitter {
public:
	void feed(const char *data, size_t len, std::vector<std::string> &lines)
	{
		buf_.append(data, len);
		size_t start = 0;
		for (;;) {
			const size_t nl = buf_.find('\n', start);
			if (nl == std::string::npos)
				break;
			size_t end = nl;
			if (end > start && buf_[end - 1] == '\r')
				end--;
			if (end > start)
				lines.emplace_back(buf_, start, end - start);
			start = nl + 1;
		}
		buf_.erase(0, start);
		if (buf_.size() > kMaxLine) // 줄바꿈 없이 너무 길면 버린다
			buf_.clear();
	}

	void reset() { buf_.clear(); }

private:
	static constexpr size_t kMaxLine = 1u << 20; // capabilities·로그 묶음도 수십 KB라 1 MB면 충분하다
	std::string buf_;
};

/** "1920x1080" → (1920, 1080). 실패하면 false. */
inline bool parse_resolution(const std::string &s, int &w, int &h)
{
	const size_t x = s.find_first_of("xX");
	if (x == std::string::npos || x == 0 || x + 1 >= s.size())
		return false;
	try {
		size_t a = 0, b = 0;
		w = std::stoi(s.substr(0, x), &a);
		h = std::stoi(s.substr(x + 1), &b);
		return a == x && b == s.size() - x - 1 && w > 0 && h > 0;
	} catch (...) {
		return false;
	}
}

/** 카메라 목록 값 "0" 또는 "0/2"(논리 0의 물리 렌즈 2)를 나눈다. */
inline void split_camera_value(std::string value, std::string &camera, std::string &physical)
{
	// 구버전 편집 목록에 저장된 설명에는 부모 ID가 없다. 자동 카메라로 복구한다.
	if (value.find(' ') != std::string::npos)
		value.clear();
	const size_t slash = value.find('/');
	if (slash == std::string::npos) {
		camera = value.empty() ? "0" : value;
		physical.clear();
	} else {
		camera = value.substr(0, slash);
		physical = value.substr(slash + 1);
	}
}

} // namespace lensbridge
