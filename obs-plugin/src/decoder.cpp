#include "decoder.hpp"

#include <cstring>

extern "C" {
#include <libavutil/hwcontext.h>
#include <libavutil/pixdesc.h>
}

namespace lensbridge {

namespace {

AVHWDeviceType preferred_hw_type()
{
#if defined(_WIN32)
	return AV_HWDEVICE_TYPE_D3D11VA;
#elif defined(__APPLE__)
	return AV_HWDEVICE_TYPE_VIDEOTOOLBOX;
#else
	return AV_HWDEVICE_TYPE_VAAPI;
#endif
}

} // namespace

Decoder::~Decoder()
{
	close();
}

/** 디코더가 고를 수 있는 포맷 중 하드웨어 포맷을, 없으면 첫 소프트웨어 포맷을 고른다. */
AVPixelFormat Decoder::pick_format(AVCodecContext *ctx, const AVPixelFormat *formats)
{
	const auto *self = static_cast<const Decoder *>(ctx->opaque);
	for (const AVPixelFormat *p = formats; *p != AV_PIX_FMT_NONE; p++) {
		if (*p == self->hw_pix_fmt_)
			return *p;
	}
	for (const AVPixelFormat *p = formats; *p != AV_PIX_FMT_NONE; p++) {
		const AVPixFmtDescriptor *d = av_pix_fmt_desc_get(*p);
		if (d && !(d->flags & AV_PIX_FMT_FLAG_HWACCEL))
			return *p;
	}
	return AV_PIX_FMT_NONE;
}

bool Decoder::open(bool hevc, bool hw)
{
	close();
	hevc_ = hevc;
	const AVCodec *codec = avcodec_find_decoder(hevc ? AV_CODEC_ID_HEVC : AV_CODEC_ID_H264);
	if (!codec)
		return false;

	ctx_ = avcodec_alloc_context3(codec);
	if (!ctx_)
		return false;
	// 지연 최소화: 프레임 재정렬 버퍼를 쓰지 않는다
	ctx_->flags |= AV_CODEC_FLAG_LOW_DELAY;
	ctx_->flags2 |= AV_CODEC_FLAG2_FAST;

	if (hw) {
		const AVHWDeviceType type = preferred_hw_type();
		for (int i = 0;; i++) {
			const AVCodecHWConfig *cfg = avcodec_get_hw_config(codec, i);
			if (!cfg)
				break;
			if ((cfg->methods & AV_CODEC_HW_CONFIG_METHOD_HW_DEVICE_CTX) && cfg->device_type == type) {
				hw_pix_fmt_ = cfg->pix_fmt;
				break;
			}
		}
		if (hw_pix_fmt_ != AV_PIX_FMT_NONE &&
		    av_hwdevice_ctx_create(&hw_device_, type, nullptr, nullptr, 0) == 0) {
			ctx_->hw_device_ctx = av_buffer_ref(hw_device_);
			ctx_->opaque = this;
			ctx_->get_format = &Decoder::pick_format;
			ctx_->thread_count = 1; // GPU가 디코딩하므로 CPU 스레드는 지연만 늘린다
			hw_name_ = av_hwdevice_get_type_name(type);
		} else {
			hw_pix_fmt_ = AV_PIX_FMT_NONE;
		}
	}
	if (hw_pix_fmt_ == AV_PIX_FMT_NONE) {
		// 소프트웨어: 프레임 스레딩(=지연) 대신 슬라이스 스레딩
		ctx_->thread_type = FF_THREAD_SLICE;
		ctx_->thread_count = 0;
	}

	if (avcodec_open2(ctx_, codec, nullptr) < 0) {
		const bool was_hw = !hw_name_.empty();
		close();
		return was_hw ? open(hevc, false) : false;
	}
	pkt_ = av_packet_alloc();
	frame_ = av_frame_alloc();
	sw_frame_ = av_frame_alloc();
	return pkt_ && frame_ && sw_frame_;
}

bool Decoder::fallback_to_software()
{
	const std::vector<uint8_t> config = config_;
	if (!open(hevc_, false))
		return false;
	config_ = config;
	config_pending_ = !config_.empty();
	return true;
}

void Decoder::close()
{
	if (sw_frame_)
		av_frame_free(&sw_frame_);
	if (frame_)
		av_frame_free(&frame_);
	if (pkt_)
		av_packet_free(&pkt_);
	if (ctx_)
		avcodec_free_context(&ctx_);
	if (hw_device_)
		av_buffer_unref(&hw_device_);
	hw_pix_fmt_ = AV_PIX_FMT_NONE;
	hw_name_.clear();
	config_.clear();
	config_pending_ = false;
}

void Decoder::set_config(const uint8_t *data, size_t size)
{
	config_.assign(data, data + size);
	config_pending_ = true;
}

bool Decoder::decode(const uint8_t *data, size_t size, int64_t pts_us, bool keyframe, const FrameCallback &cb)
{
	if (!ctx_)
		return false;

	const uint8_t *payload = data;
	size_t payload_size = size;
	if (keyframe && config_pending_ && !config_.empty()) {
		scratch_.resize(config_.size() + size);
		std::memcpy(scratch_.data(), config_.data(), config_.size());
		std::memcpy(scratch_.data() + config_.size(), data, size);
		payload = scratch_.data();
		payload_size = scratch_.size();
		config_pending_ = false;
	}

	// av_packet_from_data는 소유권을 가져가므로, 패딩을 둔 복사본을 만든다
	if (av_new_packet(pkt_, int(payload_size)) < 0)
		return false;
	std::memcpy(pkt_->data, payload, payload_size);
	pkt_->pts = pts_us;
	pkt_->dts = pts_us;
	if (keyframe)
		pkt_->flags |= AV_PKT_FLAG_KEY;

	int ret = avcodec_send_packet(ctx_, pkt_);
	av_packet_unref(pkt_);
	if (ret < 0 && ret != AVERROR(EAGAIN)) {
		// 소프트웨어에서는 깨진 패킷 하나는 건너뛴다. 하드웨어 오류는 알려서 소프트웨어로 바꾸게 한다.
		return hw_name_.empty() && ret == AVERROR_INVALIDDATA;
	}

	for (;;) {
		ret = avcodec_receive_frame(ctx_, frame_);
		if (ret == AVERROR(EAGAIN) || ret == AVERROR_EOF)
			break;
		if (ret < 0)
			return false;
		const int64_t out_pts = frame_->pts != AV_NOPTS_VALUE ? frame_->pts : pts_us;
		if (frame_->format == hw_pix_fmt_ && hw_pix_fmt_ != AV_PIX_FMT_NONE) {
			// GPU 프레임 → 시스템 메모리(NV12 / P010)로 옮겨 OBS에 넘긴다
			av_frame_unref(sw_frame_);
			if (av_hwframe_transfer_data(sw_frame_, frame_, 0) < 0) {
				av_frame_unref(frame_);
				return false;
			}
			av_frame_copy_props(sw_frame_, frame_);
			cb(sw_frame_, out_pts);
			av_frame_unref(sw_frame_);
		} else {
			cb(frame_, out_pts);
		}
		av_frame_unref(frame_);
	}
	return true;
}

} // namespace lensbridge
