// OBS 설정에 저장된 렌즈·줌과 폰이 실제로 쓰는 렌즈·줌을 맞춘다. (OBS 없이 테스트할 수 있게 따로 둔다)
#pragma once

#include <cmath>
#include <string>

namespace lensbridge {

struct LensChoice {
	std::string camera = "0";
	std::string physical; // 비면 자동 렌즈
	double zoom = 1.0;

	bool same_lens(const LensChoice &o) const { return camera == o.camera && physical == o.physical; }
	/** 폰은 0.01배 이하의 변화는 알리지 않으므로 그만큼은 같은 것으로 본다. */
	bool same_zoom(const LensChoice &o) const { return std::fabs(zoom - o.zoom) <= 0.011; }
};

/**
 * 렌즈·줌은 OBS와 폰 양쪽에서 바꿀 수 있다. 마지막에 바꾼 쪽이 이긴다.
 *  - shown_: OBS 설정에 적혀 있는 값. 이 값이 달라졌을 때만 "OBS에서 바꿨다"고 본다.
 *  - now_:   지금 써야 하는 값. 해상도·색 등을 바꾸거나 다시 연결할 때는 항상 이 값을 보낸다.
 */
class LensSync {
public:
	struct Change {
		bool lens = false;
		bool zoom = false;
	};

	/** OBS 설정이 갱신됐다. 렌즈·줌 중 OBS에서 실제로 바뀐 것만 반영한다. */
	Change from_obs(const LensChoice &v)
	{
		Change c;
		c.lens = !started_ || !v.same_lens(shown_);
		c.zoom = !started_ || v.zoom != shown_.zoom;
		started_ = true;
		if (c.lens) {
			now_.camera = v.camera;
			now_.physical = v.physical;
			refused_ = false;
		}
		if (c.zoom)
			now_.zoom = v.zoom;
		shown_ = v;
		return c;
	}

	/** 렌즈가 들어 있는 명령(start·reconfigure·setLens)을 폰에 보내기 직전에 부른다. */
	void requested() { awaiting_ = true; }

	/** 폰이 지금 쓰는 렌즈를 알려 왔다. camera가 비면(예전 앱) 논리 카메라는 그대로라고 본다. */
	void from_phone(const std::string &camera, const std::string &physical, double zoom)
	{
		const std::string cam = camera.empty() ? now_.camera : camera;
		// 요청한 물리 렌즈를 폰이 거부해 자동 렌즈로 연 경우: 사용자가 바꾼 게 아니므로 고른 렌즈를 지우지 않는다
		if (physical.empty() && !now_.physical.empty() && cam == now_.camera)
			refused_ = refused_ || awaiting_;
		else
			refused_ = false;
		awaiting_ = false;
		if (!refused_) {
			now_.camera = cam;
			now_.physical = physical;
		}
		LensChoice reported;
		reported.zoom = zoom;
		if (std::isfinite(zoom) && zoom > 0 && !now_.same_zoom(reported))
			now_.zoom = zoom;
	}

	const LensChoice &now() const { return now_; }
	const LensChoice &shown() const { return shown_; }
	/** OBS 설정에 적힌 값이 실제와 다르다 (폰에서 바꿨다). */
	bool stale() const { return !now_.same_lens(shown_) || !now_.same_zoom(shown_); }
	/** OBS 설정에 now()를 적었다. */
	void written() { shown_ = now_; }

private:
	LensChoice shown_;
	LensChoice now_;
	bool started_ = false;
	bool awaiting_ = false;
	bool refused_ = false;
};

} // namespace lensbridge
