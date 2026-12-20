#include "decoder.hpp"

#include <cstring>

namespace lensbridge {

Decoder::~Decoder()
{
	close();
}

bool Decoder::open(bool hevc)
{
	close();
	const AVCodec *codec = avcodec_find_decoder(hevc ? AV_CODEC_ID_HEVC : AV_CODEC_ID_H264);
	if (!codec)
		return false;

	ctx_ = avcodec_alloc_context3(codec);
	if (!ctx_)
		return false;
	// 지연 최소화: 프레임 재정렬 버퍼를 쓰지 않고, 프레임 스레딩(=지연) 대신 슬라이스 스레딩
	ctx_->flags |= AV_CODEC_FLAG_LOW_DELAY;
	ctx_->flags2 |= AV_CODEC_FLAG2_FAST;
	ctx_->thread_type = FF_THREAD_SLICE;
	ctx_->thread_count = 0;
	// TODO(Phase 2): D3D11VA / NVDEC / VideoToolbox 하드웨어 디코딩 (hw_device_ctx)

	if (avcodec_open2(ctx_, codec, nullptr) < 0) {
		avcodec_free_context(&ctx_);
		return false;
	}
	pkt_ = av_packet_alloc();
	frame_ = av_frame_alloc();
	return pkt_ && frame_;
}

void Decoder::close()
{
	if (frame_)
		av_frame_free(&frame_);
	if (pkt_)
		av_packet_free(&pkt_);
	if (ctx_)
		avcodec_free_context(&ctx_);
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
	if (ret < 0 && ret != AVERROR(EAGAIN))
		return ret == AVERROR_INVALIDDATA; // 깨진 패킷 하나는 건너뛴다

	for (;;) {
		ret = avcodec_receive_frame(ctx_, frame_);
		if (ret == AVERROR(EAGAIN) || ret == AVERROR_EOF)
			break;
		if (ret < 0)
			return false;
		const int64_t out_pts = frame_->pts != AV_NOPTS_VALUE ? frame_->pts : pts_us;
		cb(frame_, out_pts);
		av_frame_unref(frame_);
	}
	return true;
}

} // namespace lensbridge
