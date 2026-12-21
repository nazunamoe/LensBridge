// LensBridge 전송 프로토콜 v1 (docs/protocol.md). OBS 의존성 없음 → 단위 테스트 가능.
#pragma once

#include <cstddef>
#include <algorithm>
#include <cstdint>
#include <cstdlib>
#include <deque>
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
constexpr uint8_t kChannelAudio = 'A';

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

/**
 * 폰 시계 ↔ PC 시계 맞추기 (ping/pong).
 * ping에 PC 시각 t를 넣어 보내면 폰이 자기 시각(deviceUs, PTS와 같은 elapsedRealtime 기준)을 돌려준다.
 * 왕복 시간(RTT)의 절반이 편도라고 보고 오프셋 = deviceUs − (t + RTT/2).
 * USB·스케줄링 지연이 섞인 표본이 많으므로, 최근 표본 중 RTT가 가장 짧은 것(가장 덜 흔들린 것)을 쓴다.
 */
class ClockSync {
public:
	/** 표본 하나. send/recv = PC µs, device = 폰 µs. RTT가 비정상이면 무시. */
	void add(int64_t pc_send_us, int64_t device_us, int64_t pc_recv_us)
	{
		const int64_t rtt = pc_recv_us - pc_send_us;
		if (rtt < 0 || rtt > 2'000'000)
			return;
		samples_.push_back({rtt, device_us - (pc_send_us + rtt / 2)});
		while (samples_.size() > kWindow)
			samples_.pop_front();
		last_rtt_us_ = rtt;
	}

	bool ready() const { return !samples_.empty(); }

	/** 폰 시각 − PC 시각 (µs). */
	int64_t offset_us() const { return best().offset; }
	/** 오프셋을 정한 표본의 RTT: 오프셋 오차는 이것의 절반 이하. */
	int64_t best_rtt_us() const { return best().rtt; }
	int64_t last_rtt_us() const { return last_rtt_us_; }

	int64_t device_to_pc_us(int64_t device_us) const { return device_us - offset_us(); }

	void reset()
	{
		samples_.clear();
		last_rtt_us_ = 0;
	}

private:
	struct Sample {
		int64_t rtt;
		int64_t offset;
	};
	static constexpr size_t kWindow = 30; // ping 2초 간격 → 최근 1분
	Sample best() const
	{
		Sample b{0, 0};
		bool first = true;
		for (const auto &x : samples_) {
			if (first || x.rtt < b.rtt) {
				b = x;
				first = false;
			}
		}
		return b;
	}
	std::deque<Sample> samples_;
	int64_t last_rtt_us_ = 0;
};

/**
 * 지연 통계: 최근 N개 값의 평균·최소·최대 (ms 단위로 보여 주기용).
 * 값은 "카메라 센서가 찍은 순간 → OBS에 프레임을 넘긴 순간" (인코딩 + USB 전송 + 디코딩 포함).
 */
class LatencyStats {
public:
	explicit LatencyStats(size_t window = 120) : window_(window) {}

	void add(int64_t us)
	{
		values_.push_back(us);
		sum_ += us;
		while (values_.size() > window_) {
			sum_ -= values_.front();
			values_.pop_front();
		}
	}
	bool empty() const { return values_.empty(); }
	size_t count() const { return values_.size(); }
	int64_t avg_us() const { return values_.empty() ? 0 : sum_ / int64_t(values_.size()); }
	int64_t min_us() const { return values_.empty() ? 0 : *std::min_element(values_.begin(), values_.end()); }
	int64_t max_us() const { return values_.empty() ? 0 : *std::max_element(values_.begin(), values_.end()); }
	void reset()
	{
		values_.clear();
		sum_ = 0;
	}

private:
	size_t window_;
	std::deque<int64_t> values_;
	int64_t sum_ = 0;
};

/**
 * 소리를 영상에 맞추는 위치 조정기.
 *
 * OBS는 소스 오디오 타임스탬프가 연속된 위치에서 70 ms 안쪽으로 어긋나면 무시하고 이어 붙인다
 * (obs-source.c TS_SMOOTHING_THRESHOLD). 그래서 타임스탬프만 바꿔서는 작은 보정이 먹히지 않는다.
 * 대신 소리 자체를 늘리거나 줄인다: 늦춰야 하면 무음을 끼우고, 당겨야 하면 앞 샘플을 버린다.
 * 같은 방식으로 폰 오디오 클록과 PC 클록이 조금씩 벌어지는 것(드리프트)도 잡힌다.
 *
 * desired = 이 패킷 첫 샘플이 재생돼야 할 OBS 시각(ns). 반환한 Plan대로 내보내면 된다.
 */
class AudioAligner {
public:
	struct Plan {
		bool reset = false;          // 처음이거나 크게 벗어남: ts에서 새로 시작
		uint32_t silence_frames = 0; // 패킷 앞에 끼울 무음
		uint32_t drop_frames = 0;    // 패킷 앞에서 버릴 샘플
		uint64_t ts = 0;             // 내보낼 첫 샘플(무음 포함) 시각
		bool spliced() const { return reset || silence_frames || drop_frames; }
	};

	/** threshold_ns 이상 어긋나야 고친다 (흔들림마다 고치지 않게). 사람은 40 ms 안팎부터 어긋남을 느낀다. */
	explicit AudioAligner(int64_t threshold_ns = 15'000'000, int64_t max_step_ns = 200'000'000)
		: threshold_(threshold_ns), max_step_(max_step_ns)
	{
	}

	Plan next(int64_t desired_ns, uint32_t frames, uint32_t rate)
	{
		Plan p;
		if (!started_ || std::llabs(desired_ns - expected_) > kResetNs) {
			started_ = true;
			p.reset = true;
			p.ts = uint64_t(desired_ns);
			expected_ = desired_ns + dur(frames, rate);
			return p;
		}
		const int64_t err = desired_ns - expected_; // +: 소리가 너무 이르게 나가는 중 → 늦춘다
		p.ts = uint64_t(expected_);
		if (err > threshold_) {
			const int64_t step = std::min(err, max_step_);
			p.silence_frames = uint32_t(step * rate / 1'000'000'000LL);
		} else if (err < -threshold_) {
			const int64_t step = std::min(-err, max_step_);
			p.drop_frames = uint32_t(std::min<int64_t>(frames, step * rate / 1'000'000'000LL));
		}
		expected_ += dur(int64_t(p.silence_frames) + frames - p.drop_frames, rate);
		applied_ += (p.silence_frames ? dur(p.silence_frames, rate) : 0) - (p.drop_frames ? dur(p.drop_frames, rate) : 0);
		return p;
	}

	/** 지금까지 무음/버리기로 옮긴 양 (ns, +면 늦춤). 표시용. */
	int64_t applied_ns() const { return applied_; }
	void reset()
	{
		started_ = false;
		applied_ = 0;
	}

private:
	static constexpr int64_t kResetNs = 2'000'000'000LL; // OBS MAX_TS_VAR 와 같은 2초
	static int64_t dur(int64_t frames, uint32_t rate) { return frames * 1'000'000'000LL / int64_t(rate); }
	int64_t threshold_, max_step_;
	bool started_ = false;
	int64_t expected_ = 0;
	int64_t applied_ = 0;
};

} // namespace lensbridge
