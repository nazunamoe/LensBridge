// FFmpeg(libavcodec) H.264 / HEVC 디코더 래퍼. 가능하면 GPU(하드웨어) 디코딩을 쓴다.
#pragma once

#include <cstddef>
#include <cstdint>
#include <functional>
#include <string>
#include <vector>

extern "C" {
#include <libavcodec/avcodec.h>
}

namespace lensbridge {

class Decoder {
public:
	using FrameCallback = std::function<void(const AVFrame *frame, int64_t pts_us)>;

	~Decoder();

	/**
	 * @param hw true면 하드웨어 디코딩을 먼저 시도한다 (Windows D3D11VA, macOS VideoToolbox, Linux VAAPI).
	 *           장치를 만들 수 없으면 조용히 소프트웨어로 연다.
	 */
	bool open(bool hevc, bool hw);
	void close();
	bool is_open() const { return ctx_ != nullptr; }
	/** 하드웨어 디코딩 중이면 장치 이름("d3d11va" 등), 아니면 빈 문자열. */
	const std::string &hw_name() const { return hw_name_; }
	/** 하드웨어 디코딩이 실패했을 때 소프트웨어로 다시 연다. 코덱 설정은 유지한다. */
	bool fallback_to_software();

	/** 코덱 설정(VPS/SPS/PPS)을 기억해 두었다가 다음 키프레임 앞에 붙인다. */
	void set_config(const uint8_t *data, size_t size);
	/** 패킷 하나를 디코딩하고, 나온 프레임마다 콜백을 부른다. 심각한 오류면 false. */
	bool decode(const uint8_t *data, size_t size, int64_t pts_us, bool keyframe, const FrameCallback &cb);

private:
	static AVPixelFormat pick_format(AVCodecContext *ctx, const AVPixelFormat *formats);

	AVCodecContext *ctx_ = nullptr;
	AVBufferRef *hw_device_ = nullptr;
	AVPixelFormat hw_pix_fmt_ = AV_PIX_FMT_NONE;
	std::string hw_name_;
	bool hevc_ = false;
	AVPacket *pkt_ = nullptr;
	AVFrame *frame_ = nullptr;
	AVFrame *sw_frame_ = nullptr; // GPU 프레임을 시스템 메모리로 옮길 곳
	std::vector<uint8_t> config_;
	std::vector<uint8_t> scratch_;
	bool config_pending_ = false;
};

} // namespace lensbridge
