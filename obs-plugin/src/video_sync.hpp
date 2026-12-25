// 해상도·FPS·비트레이트를 OBS 설정과 폰 사이에서 맞춘다. LensSync와 같은 규칙: 마지막에 바꾼 쪽이 이긴다.
#pragma once

namespace lensbridge {

struct VideoChoice {
	int width = 1920;
	int height = 1080;
	int fps = 30;
	int kbps = 30000;

	bool same_size(const VideoChoice &o) const { return width == o.width && height == o.height; }
	bool operator==(const VideoChoice &o) const { return same_size(o) && fps == o.fps && kbps == o.kbps; }
	bool valid() const { return width > 0 && height > 0 && fps > 0 && kbps > 0; }
};

class VideoSync {
public:
	/** OBS 설정이 갱신됐다. 실제로 바뀐 항목만 반영한다. 바뀐 것이 있으면 true. */
	bool from_obs(const VideoChoice &v)
	{
		const bool changed = !started_ || !(v == shown_);
		if (!started_ || !v.same_size(shown_)) {
			now_.width = v.width;
			now_.height = v.height;
		}
		if (!started_ || v.fps != shown_.fps)
			now_.fps = v.fps;
		if (!started_ || v.kbps != shown_.kbps)
			now_.kbps = v.kbps;
		started_ = true;
		shown_ = v;
		return changed;
	}

	void from_phone(const VideoChoice &v)
	{
		if (v.valid())
			now_ = v;
	}

	const VideoChoice &now() const { return now_; }
	const VideoChoice &shown() const { return shown_; }
	bool stale() const { return !(now_ == shown_); }
	void written() { shown_ = now_; }

private:
	VideoChoice shown_;
	VideoChoice now_;
	bool started_ = false;
};

} // namespace lensbridge
