// FFmpeg(libavcodec) H.264 / HEVC 디코더 래퍼.
#pragma once

#include <cstddef>
#include <cstdint>
#include <functional>
#include <vector>

extern "C" {
#include <libavcodec/avcodec.h>
}

namespace lensbridge {

class Decoder {
public:
	using FrameCallback = std::function<void(const AVFrame *frame, int64_t pts_us)>;

	~Decoder();

	bool open(bool hevc);
	void close();
	bool is_open() const { return ctx_ != nullptr; }

	/** 코덱 설정(VPS/SPS/PPS)을 기억해 두었다가 다음 키프레임 앞에 붙인다. */
	void set_config(const uint8_t *data, size_t size);
	/** 패킷 하나를 디코딩하고, 나온 프레임마다 콜백을 부른다. 심각한 오류면 false. */
	bool decode(const uint8_t *data, size_t size, int64_t pts_us, bool keyframe, const FrameCallback &cb);

private:
	AVCodecContext *ctx_ = nullptr;
	AVPacket *pkt_ = nullptr;
	AVFrame *frame_ = nullptr;
	std::vector<uint8_t> config_;
	std::vector<uint8_t> scratch_;
	bool config_pending_ = false;
};

} // namespace lensbridge
