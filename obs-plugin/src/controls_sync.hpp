// 화면 조정(화이트밸런스·밝기·수동 노출)을 OBS 설정과 폰 사이에서 맞춘다. (OBS 없이 테스트할 수 있게 따로 둔다)
#pragma once

#include <cmath>
#include <string>

namespace lensbridge {

struct ImageControls {
	std::string wb = "auto"; // auto | lock | incandescent | fluorescent | daylight | cloudy
	double ev = 0.0;
	bool manual = false;
	int iso = 400;
	int shutter = 60; // 1/n초

	bool same_ev(const ImageControls &o) const { return std::fabs(ev - o.ev) <= 0.011; }
	bool operator==(const ImageControls &o) const
	{
		return wb == o.wb && same_ev(o) && manual == o.manual && iso == o.iso && shutter == o.shutter;
	}
};

/**
 * LensSync와 같은 규칙: 마지막에 바꾼 쪽이 이긴다. OBS에서는 실제로 바뀐 항목만 폰에 보낸다.
 * (수동 노출을 켜기만 하면 폰이 지금 밝기에 맞는 ISO·셔터를 정해 알려 주고, 그 값이 OBS 설정에 적힌다)
 */
class ControlsSync {
public:
	struct Change {
		bool wb = false, ev = false, manual = false, iso = false, shutter = false;
		bool any() const { return wb || ev || manual || iso || shutter; }
	};

	Change from_obs(const ImageControls &v)
	{
		Change c;
		c.wb = !started_ || v.wb != shown_.wb;
		c.ev = !started_ || v.ev != shown_.ev;
		c.manual = !started_ || v.manual != shown_.manual;
		c.iso = !started_ || v.iso != shown_.iso;
		c.shutter = !started_ || v.shutter != shown_.shutter;
		started_ = true;
		if (c.wb)
			now_.wb = v.wb;
		if (c.ev)
			now_.ev = v.ev;
		if (c.manual)
			now_.manual = v.manual;
		if (c.iso)
			now_.iso = v.iso;
		if (c.shutter)
			now_.shutter = v.shutter;
		shown_ = v;
		return c;
	}

	void from_phone(const ImageControls &v)
	{
		const double ev = now_.ev;
		const bool keep_ev = now_.same_ev(v) || !std::isfinite(v.ev);
		now_ = v;
		if (keep_ev)
			now_.ev = ev;
	}

	const ImageControls &now() const { return now_; }
	const ImageControls &shown() const { return shown_; }
	bool stale() const { return !(now_ == shown_); }
	void written() { shown_ = now_; }

private:
	ImageControls shown_;
	ImageControls now_;
	bool started_ = false;
};

} // namespace lensbridge
