// LensBridge OBS 소스: adb로 폰 앱에 연결해 HEVC/H.264 스트림을 받아 디코딩하고 비동기 비디오로 내보낸다.
#include "adb.hpp"
#include "controls_sync.hpp"
#include "decoder.hpp"
#include "diag-log.hpp"
#include "help-window.hpp"
#include "lens_sync.hpp"
#include "net.hpp"
#include "protocol.hpp"
#include "video_sync.hpp"

#include <obs-module.h>
#include <media-io/video-io.h>
#include <util/platform.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstdlib>
#include <memory>
#include <deque>
#include <exception>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

extern "C" {
#include <libavutil/pixfmt.h>
}

#define LB_LOG(level, ...) lensbridge::diag_log(level, __VA_ARGS__)
#define T(key) obs_module_text(key)

using namespace lensbridge;

namespace {

// 연결 감시 기준
constexpr int64_t kSwitchStallMs = 20000; // 시작·렌즈 전환 중: 카메라를 닫고 여느라 영상이 끊길 수 있다
constexpr int64_t kVideoStallMs = 8000;   // 평소: 이만큼 영상이 없으면 다시 연결
constexpr int64_t kPongTimeoutMs = 8000;  // ping은 2초마다. 응답이 이만큼 없으면 폰 앱이 멈춘 것으로 본다
constexpr int64_t kMaxLagNs = 500000000;  // 받은 영상이 0.5초 넘게 밀리면 다음 키프레임까지 버린다

/**
 * 폰이 보낸 글(로그·알림·오류)을 OBS 로그·상태 줄에 넣기 전에 다듬는다. 줄바꿈·제어 문자를 넣으면
 * 로그에 가짜 줄을 끼워 넣을 수 있고, 너무 길면 로그가 불어난다.
 */
std::string printable(const char *text, size_t max_len = 1000)
{
	std::string out;
	for (const char *p = text ? text : ""; *p && out.size() < max_len; p++) {
		const unsigned char c = static_cast<unsigned char>(*p);
		out.push_back(c < 0x20 || c == 0x7f ? ' ' : char(c));
	}
	return out;
}

/**
 * adb 경로 결정: 사용자가 지정했으면 그대로, 비어 있으면 플러그인에 동봉한 adb
 * (data/obs-plugins/lensbridge/adb/), 그것도 없으면 PATH의 adb.
 */
std::string resolve_adb_path(const std::string &setting)
{
	if (!setting.empty() && setting != "adb")
		return setting;
#ifdef _WIN32
	char *bundled = obs_module_file("adb/adb.exe");
#else
	char *bundled = obs_module_file("adb/adb");
#endif
	if (bundled) {
		std::string path = bundled;
		bfree(bundled);
		return path;
	}
	return "adb";
}

struct Settings {
	std::string adb_path = "adb";
	std::string serial; // 비면 첫 번째 기기
	int port = kDefaultPort;
	std::string camera_id = "0";
	std::string physical_id; // 비면 자동 렌즈
	double zoom = 1.0;
	int width = 1920;
	int height = 1080;
	int fps = 30;
	std::string codec = "h264"; // HEVC는 PC에서 CPU 디코딩이 무거워 지연이 쌓이기 쉽다
	int bitrate_kbps = 30000;
	std::string stabilization = "preview";
	bool ois_with_eis = true;
	std::string color = "bt709"; // bt709 | hlg | pq
	std::string range = "limited"; // limited | full
	bool hw_decode = true;
	bool phone_mic = true;

	void set_lens(const LensChoice &v)
	{
		camera_id = v.camera;
		physical_id = v.physical;
		zoom = v.zoom;
	}

	void set_video(const VideoChoice &v)
	{
		width = v.width;
		height = v.height;
		fps = v.fps;
		bitrate_kbps = v.kbps;
	}

	/** 연결(기기·포트·코덱·디코딩 방식)이 같으면 나머지는 다시 연결하지 않고 폰에서 바로 바꿀 수 있다. */
	bool same_connection(const Settings &o) const
	{
		return adb_path == o.adb_path && serial == o.serial && port == o.port && codec == o.codec &&
		       hw_decode == o.hw_decode && phone_mic == o.phone_mic;
	}

	bool same_stream(const Settings &o) const
	{
		return adb_path == o.adb_path && serial == o.serial && port == o.port &&
		       width == o.width && height == o.height && fps == o.fps &&
		       codec == o.codec && bitrate_kbps == o.bitrate_kbps && stabilization == o.stabilization &&
		       ois_with_eis == o.ois_with_eis && color == o.color && range == o.range && hw_decode == o.hw_decode &&
		       phone_mic == o.phone_mic;
	}
};

/** RAII obs_data_t */
struct ObsData {
	obs_data_t *d;
	explicit ObsData(obs_data_t *data) : d(data) {}
	~ObsData()
	{
		if (d)
			obs_data_release(d);
	}
	ObsData(const ObsData &) = delete;
	ObsData &operator=(const ObsData &) = delete;
};

/** 블로킹 소켓에서 JSON 줄을 하나씩 꺼낸다. */
class LineReader {
public:
	explicit LineReader(TcpSocket &s) : sock_(s) {}

	/** 1 = 줄 받음, 0 = 타임아웃, -1 = 끊김 */
	int next(std::string &line)
	{
		while (pending_.empty()) {
			char buf[4096];
			const int n = sock_.recv_some(buf, sizeof(buf));
			if (n == -2)
				return 0;
			if (n <= 0)
				return -1;
			std::vector<std::string> lines;
			splitter_.feed(buf, size_t(n), lines);
			for (auto &l : lines)
				pending_.push_back(std::move(l));
		}
		line = std::move(pending_.front());
		pending_.pop_front();
		return 1;
	}

private:
	TcpSocket &sock_;
	LineSplitter splitter_;
	std::deque<std::string> pending_;
};

class LensBridgeSource {
public:
	LensBridgeSource(obs_data_t *settings, obs_source_t *source) : source_(source)
	{
		obs_source_set_async_unbuffered(source_, true); // 지연 최소화: OBS 쪽 버퍼링 끔
		update(settings);
		worker_ = std::thread(&LensBridgeSource::worker_main, this);
	}

	~LensBridgeSource()
	{
		stopping_ = true;
		interrupt();
		if (worker_.joinable())
			worker_.join();
		if (cpu_usage_)
			os_cpu_usage_info_destroy(cpu_usage_);
	}

	void update(obs_data_t *data)
	{
		Settings s;
		s.adb_path = resolve_adb_path(obs_data_get_string(data, "adb_path"));
		s.serial = obs_data_get_string(data, "serial");
		if (s.serial.find(' ') != std::string::npos)
			s.serial.resize(s.serial.find(' '));
		s.port = int(obs_data_get_int(data, "port"));
		const LensChoice lens = read_lens(data);
		const ImageControls controls = read_controls(data);
		const VideoChoice video = read_video(data);
		s.codec = obs_data_get_string(data, "codec");
		s.stabilization = obs_data_get_string(data, "stabilization");
		s.ois_with_eis = obs_data_get_bool(data, "ois_with_eis");
		s.color = obs_data_get_string(data, "color");
		if (s.color != "hlg" && s.color != "pq")
			s.color = "bt709";
		s.range = std::string(obs_data_get_string(data, "range")) == "full" ? "full" : "limited";
		if (s.color != "bt709") {
			s.codec = "hevc"; // HDR(10비트)은 HEVC에서만 된다
			s.range = "limited";
		}
		// 받은 영상의 색 범위를 어떻게 읽을지: 폰에 보내지 않고 바로 적용한다
		const std::string read_range = obs_data_get_string(data, "read_range");
		read_range_ = read_range == "limited" ? 1 : read_range == "full" ? 2 : 0;
		s.hw_decode = obs_data_get_bool(data, "hw_decode");
		s.phone_mic = obs_data_get_bool(data, "phone_mic");
		// 소리 미세 조정은 연결과 상관없이 바로 적용한다 (same_stream 비교에 넣지 않음)
		av_offset_ms_ = int(obs_data_get_int(data, "av_offset"));
		Settings old;
		LensSync::Change changed;
		std::string controls_cmd;
		{
			std::lock_guard<std::mutex> lock(mutex_);
			old = settings_;
			// 렌즈·줌은 폰에서도 바꾼다. OBS에서 바꾼 게 아니면 폰이 지금 쓰는 값을 그대로 둔다.
			changed = lens_sync_.from_obs(lens);
			s.set_lens(lens_sync_.now());
			const bool video_changed = video_sync_.from_obs(video);
			s.set_video(video_sync_.now());
			settings_ = s;
			const ControlsSync::Change adjusted = controls_sync_.from_obs(controls);
			if (adjusted.any())
				controls_cmd = controls_json(controls_sync_.now(), adjusted);
			if (changed.lens || changed.zoom || adjusted.any() || video_changed)
				obs_lens_ms_ = now_ms();
		}
		// 화면 조정은 연결·렌즈와 상관없이 바로 적용된다. 연결 전이면 start에 실려 간다.
		if (!controls_cmd.empty() && controls_ready_)
			send_control(controls_cmd);
		const bool lens_changed = changed.lens;
		if (!s.same_stream(old) && s.same_connection(old) && streaming_ && live_reconfig_) {
			// 해상도·FPS·비트레이트·안정화·색: 연결을 끊지 않고 폰이 인코더만 새로 만든다 (약 0.3초)
			ObsData cmd(obs_data_create());
			obs_data_set_string(cmd.d, "type", "reconfigure");
			obs_data_set_string(cmd.d, "cameraId", s.camera_id.c_str());
			obs_data_set_string(cmd.d, "physicalCameraId", s.physical_id.c_str());
			obs_data_set_double(cmd.d, "zoom", s.zoom);
			obs_data_set_int(cmd.d, "width", s.width);
			obs_data_set_int(cmd.d, "height", s.height);
			obs_data_set_int(cmd.d, "fps", s.fps);
			obs_data_set_string(cmd.d, "codec", s.codec.c_str());
			obs_data_set_int(cmd.d, "bitrateKbps", s.bitrate_kbps);
			obs_data_set_string(cmd.d, "stabilization", s.stabilization.c_str());
			obs_data_set_bool(cmd.d, "oisWithEis", s.ois_with_eis);
			obs_data_set_bool(cmd.d, "hdr", s.color != "bt709"); // color를 모르는 예전 앱용
			obs_data_set_string(cmd.d, "color", s.color.c_str());
			obs_data_set_string(cmd.d, "range", s.range.c_str());
			switch_until_ms_ = now_ms() + kSwitchStallMs;
			lens_requested();
			if (send_control(obs_data_get_json(cmd.d))) {
				LB_LOG(LOG_INFO, "설정 바로 적용 (재연결 없음): %dx%d@%d, %d kbps, 안정화 %s", s.width, s.height,
				       s.fps, s.bitrate_kbps, s.stabilization.c_str());
				return;
			}
		}
		if (s.same_stream(old)) {
			if (!lens_changed && !changed.zoom)
				return;
			if (streaming_ && (!lens_changed || live_lens_)) {
				ObsData cmd(obs_data_create());
				obs_data_set_string(cmd.d, "type", lens_changed ? "setLens" : "setZoom");
				obs_data_set_double(cmd.d, "zoom", s.zoom);
				if (lens_changed) {
					obs_data_set_string(cmd.d, "cameraId", s.camera_id.c_str());
					obs_data_set_string(cmd.d, "physicalCameraId", s.physical_id.c_str());
				}
				if (lens_changed) {
					switch_until_ms_ = now_ms() + kSwitchStallMs; // 렌즈 전환 중에는 영상이 몇 초 끊길 수 있다
					lens_requested();
				}
				if (send_control(obs_data_get_json(cmd.d)))
					return;
			}
		}
		set_end_reason("설정 변경");
		generation_++;
		interrupt();
	}

	/** 초점·노출: 송출 중일 때만 폰에 보낸다 (버튼은 UI 스레드에서 불린다). */
	void toggle_ae_af_lock()
	{
		// 버튼에 적힌 대로(고정 / 고정 해제) 동작하도록 바꿀 상태를 그대로 보낸다
		if (streaming_)
			send_control(std::string("{\"type\":\"setAeAfLock\",\"lock\":") + (ae_af_locked_ ? "false" : "true") + "}");
	}

	void toggle_torch()
	{
		if (streaming_ && controls_ready_)
			send_control(std::string("{\"type\":\"setControls\",\"torch\":") + (torch_ ? "false" : "true") + "}");
	}

	void reset_focus()
	{
		if (streaming_)
			send_control("{\"type\":\"resetFocus\"}");
	}

	void reconnect()
	{
		set_end_reason("다시 연결 버튼");
		generation_++;
		interrupt();
	}

	obs_properties_t *properties();
	void save_log();

	/** 폰에서 바꾼 렌즈·줌·화면 조정을 OBS 설정에 적는다. OBS UI 스레드에서만 부른다 (속성 창과 같은 설정을 고치므로). */
	void write_lens_to_settings()
	{
		ObsData data(obs_source_get_settings(source_));
		{
			std::lock_guard<std::mutex> lock(mutex_);
			lens_write_queued_ = false;
			// 방금 OBS에서 바꾼 값이 아직 update()로 안 넘어왔으면 덮어쓰지 않는다
			const LensChoice in_obs = read_lens(data.d);
			const ImageControls adjusted = read_controls(data.d);
			if (!in_obs.same_lens(lens_sync_.shown()) || in_obs.zoom != lens_sync_.shown().zoom ||
			    !(adjusted == controls_sync_.shown()) || !(read_video(data.d) == video_sync_.shown()) ||
			    (!lens_sync_.stale() && !controls_sync_.stale() && !video_sync_.stale()))
				return;
			const VideoChoice &v = video_sync_.now();
			obs_data_set_string(data.d, "resolution",
					    (std::to_string(v.width) + "x" + std::to_string(v.height)).c_str());
			obs_data_set_int(data.d, "fps", v.fps);
			obs_data_set_int(data.d, "bitrate", v.kbps);
			video_sync_.written();
			const LensChoice &now = lens_sync_.now();
			obs_data_set_string(data.d, "camera_id",
					    (now.physical.empty() ? now.camera : now.camera + "/" + now.physical).c_str());
			obs_data_set_double(data.d, "zoom", now.zoom);
			const ImageControls &c = controls_sync_.now();
			obs_data_set_string(data.d, "white_balance", c.wb.c_str());
			obs_data_set_double(data.d, "ev", c.ev);
			obs_data_set_bool(data.d, "manual_exposure", c.manual);
			obs_data_set_int(data.d, "iso", c.iso);
			obs_data_set_int(data.d, "shutter", c.shutter);
			controls_sync_.written();
			lens_sync_.written();
		}
		obs_source_update_properties(source_);
	}

private:
	static LensChoice read_lens(obs_data_t *data)
	{
		LensChoice v;
		split_camera_value(obs_data_get_string(data, "camera_id"), v.camera, v.physical);
		v.zoom = obs_data_get_double(data, "zoom");
		return v;
	}

	static VideoChoice read_video(obs_data_t *data)
	{
		VideoChoice v;
		if (!parse_resolution(obs_data_get_string(data, "resolution"), v.width, v.height)) {
			v.width = 1920;
			v.height = 1080;
		}
		v.fps = int(obs_data_get_int(data, "fps"));
		v.kbps = int(obs_data_get_int(data, "bitrate"));
		return v;
	}

	static ImageControls read_controls(obs_data_t *data)
	{
		ImageControls c;
		c.wb = obs_data_get_string(data, "white_balance");
		c.ev = obs_data_get_double(data, "ev");
		c.manual = obs_data_get_bool(data, "manual_exposure");
		c.iso = int(obs_data_get_int(data, "iso"));
		c.shutter = int(obs_data_get_int(data, "shutter"));
		return c;
	}

	static void put_controls(obs_data_t *o, const ImageControls &c, const ControlsSync::Change &which)
	{
		if (which.wb)
			obs_data_set_string(o, "wb", c.wb.c_str());
		if (which.ev)
			obs_data_set_double(o, "ev", c.ev);
		if (which.manual)
			obs_data_set_bool(o, "manual", c.manual);
		if (which.iso)
			obs_data_set_int(o, "iso", c.iso);
		if (which.shutter)
			obs_data_set_int(o, "shutter", c.shutter);
	}

	static std::string controls_json(const ImageControls &c, const ControlsSync::Change &which)
	{
		ObsData cmd(obs_data_create());
		obs_data_set_string(cmd.d, "type", "setControls");
		put_controls(cmd.d, c, which);
		return obs_data_get_json(cmd.d);
	}

	void lens_requested()
	{
		std::lock_guard<std::mutex> lock(mutex_);
		lens_sync_.requested();
	}

	void queue_lens_write();

	void interrupt()
	{
		control_.shutdown();
		video_.shutdown();
		audio_.shutdown();
		cv_.notify_all();
	}

	bool sleep_interruptible(int ms, uint64_t gen)
	{
		std::unique_lock<std::mutex> lock(mutex_);
		cv_.wait_for(lock, std::chrono::milliseconds(ms),
			     [&] { return stopping_.load() || generation_.load() != gen; });
		return !stopping_ && generation_.load() == gen;
	}

	static int64_t now_ms() { return int64_t(os_gettime_ns() / 1000000); }

	/** 세션이 끝난 첫 번째 이유만 남긴다 (뒤따르는 소켓 오류가 덮어쓰지 않게). */
	void set_end_reason(const char *reason)
	{
		std::lock_guard<std::mutex> lock(mutex_);
		if (end_reason_.empty())
			end_reason_ = reason;
	}

	void set_status(const std::string &text)
	{
		std::lock_guard<std::mutex> lock(mutex_);
		status_ = text;
	}

	void worker_main();
	bool run_session(const Settings &s, uint64_t gen);
	bool connect_control(Adb &adb, const Settings &s, const std::string &serial, uint64_t gen);
	void control_main(uint64_t gen);
	void control_loop(uint64_t gen);
	/** run_session 도중 예외가 났을 때 소켓·스레드·디코더를 정리한다. */
	void cleanup_after_exception()
	{
		streaming_ = false;
		controls_ready_ = false;
		control_.shutdown();
		video_.shutdown();
		stop_audio();
		if (control_thread_.joinable())
			control_thread_.join();
		control_reader_.reset();
		{
			std::lock_guard<std::mutex> lock(control_send_mutex_);
			control_.close();
		}
		video_.close();
		decoder_.close();
		set_status(T("Status.Disconnected"));
		obs_source_update_properties(source_);
	}
	void handle_control(const std::string &line);
	void audio_main(uint64_t gen);
	void stop_audio()
	{
		audio_.shutdown();
		if (audio_thread_.joinable())
			audio_thread_.join();
		audio_.close();
	}
	/** 폰 PTS(µs) → OBS 시계(ns). 영상이 기준점을 정하고, 소리는 같은 기준점을 쓴다. */
	int64_t video_timestamp(int64_t pts_us);
	/** 소리 패킷 첫 샘플이 재생돼야 할 OBS 시각. 아직 기준이 없으면 false (그 소리는 버린다). */
	bool audio_target_ns(int64_t pts_us, int64_t &out);
	void note_latency(int64_t pts_us);
	std::string latency_text();
	bool send_control(const std::string &json);
	void output_frame(const AVFrame *frame, int64_t pts_us);
	bool recv_video(void *data, size_t len, uint64_t gen);
	bool should_skip(const PacketHeader &h);
	void flush_sample(int64_t now_ns);
	void log_phone_line(int64_t epoch, int64_t seq, const char *line);

	obs_source_t *source_;
	std::mutex mutex_; // settings_, status_, caps_json_
	std::condition_variable cv_;
	Settings settings_;
	std::string status_ = "starting";
	std::string lens_;
	std::string caps_json_;
	// 속성 창의 기기 목록. UI 스레드에서 adb를 부르면 adb 서버가 뜨는 동안(수 초) OBS가 멈추므로
	// worker가 연결을 시도할 때마다 받아 둔 목록을 쓴다 (mutex_).
	std::vector<AdbDevice> devices_cache_;
	std::atomic<bool> streaming_{false};
	std::atomic<bool> live_lens_{false};
	std::atomic<bool> pc_latency_{false}; // 폰 앱이 latency 메시지를 화면에 보여 줌 (capabilities.pcLatency)
	std::atomic<int> read_range_{0};      // 색 범위 읽기: 0 영상 표시대로, 1 Limited, 2 Full
	int color_key_ = -1;                  // 마지막으로 로그에 남긴 색 (영상 스레드 전용)
	std::string color_text_;              // 지금 받는 색 (mutex_)
	std::atomic<bool> live_reconfig_{false}; // 폰 앱이 reconfigure를 지원 (capabilities.liveReconfig)
	// 다시 연결할 때 건너뛸 확인 (worker 스레드만 쓴다)
	std::string adb_checked_path_;
	std::string app_checked_serial_;
	std::atomic<bool> ae_af_locked_{false};
	std::atomic<bool> focus_point_{false}; // 폰에서 탭한 지점에 맞춘 상태 (아니면 화면 전체 자동)
	// 렌즈·줌: OBS와 폰 양쪽에서 바꾼다 (모두 mutex_)
	LensSync lens_sync_;
	int64_t obs_lens_ms_ = 0;   // OBS에서 마지막으로 바꾼 시각
	int64_t phone_lens_ms_ = 0; // 폰이 마지막으로 알려 온 시각
	bool lens_write_queued_ = false;
	VideoSync video_sync_;                      // 해상도·FPS·비트레이트 (mutex_)
	ControlsSync controls_sync_;                // 화이트밸런스·밝기·수동 노출 (mutex_)
	std::atomic<bool> controls_supported_{false}; // 폰 앱이 setControls를 이해함 (capabilities.imageControls)
	std::atomic<bool> controls_ready_{false};     // start를 보낸 뒤: 바뀐 값을 바로 보내도 된다
	std::atomic<bool> torch_{false};              // 플래시. 저장하지 않는다 (OBS를 켤 때 저절로 켜지지 않게)
	std::atomic<uint64_t> generation_{0};
	std::atomic<bool> stopping_{false};
	std::thread worker_;

	TcpSocket control_;
	TcpSocket video_;
	std::unique_ptr<LineReader> control_reader_;
	std::mutex control_send_mutex_;
	std::thread control_thread_;

	Decoder decoder_;
	// 영상 스레드가 정하고 오디오 스레드가 읽는다
	std::atomic<int64_t> ts_offset_ns_{0};
	std::atomic<bool> ts_anchored_{false};
	bool warned_format_ = false;

	// 폰 마이크 (audio 채널)
	TcpSocket audio_;
	std::thread audio_thread_;
	std::atomic<int> audio_rate_{48000};
	std::atomic<int> audio_channels_{1};
	// 소리 맞춤: 소리 지연 = 영상 지연(이동 평균) − 노출 시간/2 + 미세 조정
	std::atomic<bool> clock_ready_{false};
	std::atomic<int64_t> clock_offset_us_{0};  // 폰 시각 − PC 시각
	std::atomic<bool> video_lat_valid_{false};
	std::atomic<int64_t> video_lat_ema_us_{0};
	std::atomic<int64_t> exposure_ns_{0};
	std::atomic<int> av_offset_ms_{0};
	std::atomic<int64_t> audio_delay_ms_{INT64_MIN}; // 표시용 (INT64_MIN = 아직 없음)

	// 지연 측정: ping/pong으로 폰 시계를 맞추고, 프레임마다 (OBS에 넘긴 시각 − 센서가 찍은 시각)
	std::mutex latency_mutex_;
	ClockSync clock_;
	LatencyStats latency_{120};
	int64_t latency_log_ms_ = 0;
	int64_t latency_invalid_ = 0;

	// 연결 감시
	std::atomic<int64_t> last_pong_ms_{0};
	std::atomic<int64_t> switch_until_ms_{0}; // 이 시각까지는 영상이 끊겨도 오래 기다린다 (시작·렌즈 전환)
	std::string end_reason_;                  // mutex_
	// 폰 로그 중복 방지 (control 스레드)
	int64_t log_epoch_ = -1;
	int64_t log_seq_ = 0;
	/** 5초마다 진단 로그에 남기는 측정값 (영상 수신 스레드 전용). 어디서 밀리는지 가른다. */
	struct Sample {
		int64_t start_ns = 0, last_arrival_ns = 0;
		int64_t frames = 0, bytes = 0, skipped = 0, keyframes = 0;
		int64_t wait_ns = 0, decode_ns = 0, decode_max_ns = 0, output_ns = 0, output_max_ns = 0;
		int64_t gap_max_ns = 0, lag_sum_ns = 0, lag_max_ns = 0;
		uint32_t obs_frames = 0, obs_lagged = 0;
	} sample_;
	os_cpu_usage_info_t *cpu_usage_ = nullptr;
	// 밀린 영상 버리기
	int64_t lag_base_ns_ = 0;
	bool lag_base_set_ = false;
	bool skip_to_key_ = false;
	int64_t skipped_ = 0;
};

// ------------------------------------------------------------------ 연결·세션

void LensBridgeSource::worker_main()
{
	while (!stopping_) {
		const uint64_t gen = generation_.load();
		Settings s;
		{
			std::lock_guard<std::mutex> lock(mutex_);
			s = settings_;
		}
		// 이 스레드에서 예외가 새면 OBS 전체가 종료된다. 세션 하나만 실패로 보고 다시 시도한다.
		bool settings_changed = false;
		try {
			settings_changed = run_session(s, gen);
		} catch (const std::exception &e) {
			LB_LOG(LOG_ERROR, "세션 오류 (다시 시도): %s", e.what());
			cleanup_after_exception();
		} catch (...) {
			LB_LOG(LOG_ERROR, "세션 오류 (다시 시도)");
			cleanup_after_exception();
		}
		if (stopping_)
			break;
		if (!settings_changed)
			sleep_interruptible(2000, gen); // 실패 후 재시도 간격
	}
}

/** 반환값: 설정 변경으로 끝났으면 true (바로 재연결), 실패·끊김이면 false. */
bool LensBridgeSource::run_session(const Settings &s, uint64_t gen)
{
	{
		std::lock_guard<std::mutex> lock(mutex_);
		end_reason_.clear(); // 지난 세션·시작 때 남은 이유가 이번 세션에 찍히지 않게
	}
	{
		std::lock_guard<std::mutex> lock(latency_mutex_);
		clock_.reset(); // 폰 앱이 다시 시작됐을 수도 있다 (시계 기준이 같아도 표본은 새로)
		latency_.reset();
		clock_ready_ = false;
		video_lat_valid_ = false;
		audio_delay_ms_ = INT64_MIN;
		latency_invalid_ = 0;
		latency_log_ms_ = now_ms();
	}
	Adb adb(s.adb_path);
	// adb 실행 확인·앱 설치 확인은 처음 한 번만 (다시 연결할 때 0.5초 안팎을 아낀다). 실패하면 다음에 다시 확인한다.
	if (adb_checked_path_ != s.adb_path && adb.version().empty()) {
		set_status(T("Status.NoAdb"));
		LB_LOG(LOG_WARNING, "adb 실행 실패 (%s). platform-tools 경로를 지정하세요.", s.adb_path.c_str());
		return false;
	}
	adb_checked_path_ = s.adb_path;

	const auto devices = adb.devices();
	{
		bool changed;
		{
			std::lock_guard<std::mutex> lock(mutex_);
			changed = devices_cache_.size() != devices.size();
			for (size_t i = 0; !changed && i < devices.size(); i++)
				changed = devices_cache_[i].serial != devices[i].serial || devices_cache_[i].state != devices[i].state;
			devices_cache_ = devices;
		}
		if (changed)
			obs_source_update_properties(source_); // 열려 있는 속성 창의 기기 목록을 갱신
	}
	const AdbDevice *dev = nullptr;
	for (const auto &d : devices) {
		if (d.state != "device")
			continue;
		if (s.serial.empty() || d.serial == s.serial) {
			dev = &d;
			break;
		}
	}
	if (!dev) {
		adb_checked_path_.clear(); // adb 서버가 죽었을 수도 있다
		app_checked_serial_.clear();
		bool unauthorized = false;
		for (const auto &d : devices)
			unauthorized |= d.state == "unauthorized";
		set_status(unauthorized ? T("Status.Unauthorized") : T("Status.NoDevice"));
		return false;
	}
	const std::string serial = dev->serial;
	diag_mask(serial);

	if (app_checked_serial_ != serial && !adb.is_app_installed(serial)) {
		set_status(T("Status.NoApp"));
		LB_LOG(LOG_WARNING, "%s 에 %s 앱이 없습니다", serial.c_str(), kAndroidPackage);
		return false;
	}
	app_checked_serial_ = serial;
	if (!adb.forward(serial, uint16_t(s.port))) {
		app_checked_serial_.clear();
		adb_checked_path_.clear();
		set_status(T("Status.ForwardFailed"));
		LB_LOG(LOG_WARNING, "adb forward 실패: %s", adb.last_output().c_str());
		return false;
	}

	bool ended_by_settings = false;
	const bool connected = connect_control(adb, s, serial, gen);
	if (!connected)
		app_checked_serial_.clear(); // 앱이 지워졌을 수도 있으니 다음에는 다시 확인
	if (connected) {
		torch_ = false;
		ae_af_locked_ = false; // 폰은 새 송출을 자동 초점·노출로 시작한다
		focus_point_ = false;
		// start 요청
		ObsData start(obs_data_create());
		obs_data_set_string(start.d, "type", "start");
		obs_data_set_string(start.d, "cameraId", s.camera_id.c_str());
		if (!s.physical_id.empty())
			obs_data_set_string(start.d, "physicalCameraId", s.physical_id.c_str());
		obs_data_set_double(start.d, "zoom", s.zoom);
		obs_data_set_int(start.d, "width", s.width);
		obs_data_set_int(start.d, "height", s.height);
		obs_data_set_int(start.d, "fps", s.fps);
		obs_data_set_string(start.d, "codec", s.codec.c_str());
		obs_data_set_int(start.d, "bitrateKbps", s.bitrate_kbps);
		obs_data_set_string(start.d, "stabilization", s.stabilization.c_str());
		obs_data_set_bool(start.d, "oisWithEis", s.ois_with_eis);
		obs_data_set_bool(start.d, "hdr", s.color != "bt709"); // color를 모르는 예전 앱용
		obs_data_set_string(start.d, "color", s.color.c_str());
		obs_data_set_string(start.d, "range", s.range.c_str());
		{
			ObsData controls(obs_data_create());
			std::lock_guard<std::mutex> lock(mutex_);
			put_controls(controls.d, controls_sync_.now(), {true, true, true, true, true});
			obs_data_set_obj(start.d, "controls", controls.d);
			controls_ready_ = controls_supported_.load(); // 이 뒤에 바뀌는 값은 setControls로 간다
		}
		switch_until_ms_ = now_ms() + kSwitchStallMs;
		lens_requested();
		send_control(obs_data_get_json(start.d));

		last_pong_ms_ = now_ms();
		control_thread_ = std::thread(&LensBridgeSource::control_main, this, gen);

		const bool hevc = s.codec != "h264";
		video_.set_recv_buffer(8 << 20); // 4K·고비트레이트 키프레임이 몰려도 폰 쪽 쓰기가 막히지 않게
		if (video_.connect("127.0.0.1", uint16_t(s.port), 2000) && video_.send_all(&kChannelVideo, 1) &&
		    decoder_.open(hevc, s.hw_decode)) {
			// 1초마다 깨어나 멈춤 여부를 본다 (시작·렌즈 전환 중에는 더 오래 기다린다)
			video_.set_recv_timeout(1000);
			ts_anchored_ = false;
			lag_base_set_ = false;
			if (s.phone_mic) {
				if (audio_.connect("127.0.0.1", uint16_t(s.port), 2000) && audio_.send_all(&kChannelAudio, 1)) {
					audio_.set_recv_timeout(1000);
					audio_thread_ = std::thread(&LensBridgeSource::audio_main, this, gen);
				} else {
					LB_LOG(LOG_WARNING, "폰 마이크 채널을 열 수 없음 (영상만 받음)");
				}
			}
			skip_to_key_ = false;
			skipped_ = 0;

			LB_LOG(LOG_INFO, "스트림 수신 시작 (%s %dx%d@%d, 안정화 %s, 디코딩 %s)", s.codec.c_str(),
			       s.width, s.height, s.fps, s.stabilization.c_str(),
			       decoder_.hw_name().empty() ? (s.hw_decode ? "CPU (GPU 사용 불가)" : "CPU")
							  : ("GPU " + decoder_.hw_name()).c_str());

			sample_ = Sample();
			std::vector<uint8_t> payload;
			uint8_t header_buf[kHeaderSize];
			while (!stopping_ && generation_.load() == gen) {
				PacketHeader h;
				const int64_t wait_start = int64_t(os_gettime_ns());
				if (!recv_video(header_buf, kHeaderSize, gen))
					break;
				if (!parse_header(header_buf, h)) {
					set_end_reason("영상 헤더 오류");
					break;
				}
				payload.resize(h.size);
				if (h.size && !recv_video(payload.data(), h.size, gen))
					break;
				const int64_t arrived = int64_t(os_gettime_ns());
				sample_.wait_ns += arrived - wait_start;
				flush_sample(arrived);
				if (h.config) {
					decoder_.set_config(payload.data(), payload.size());
					continue;
				}
				sample_.frames++;
				sample_.bytes += int64_t(h.size);
				sample_.keyframes += h.keyframe;
				if (sample_.last_arrival_ns)
					sample_.gap_max_ns = std::max(sample_.gap_max_ns, arrived - sample_.last_arrival_ns);
				sample_.last_arrival_ns = arrived;
				if (should_skip(h)) {
					sample_.skipped++;
					continue;
				}
				const int64_t output_before = sample_.output_ns;
				const bool decoded = decoder_.decode(payload.data(), payload.size(), h.pts_us, h.keyframe,
						    [this](const AVFrame *f, int64_t pts) {
							    const int64_t t = int64_t(os_gettime_ns());
							    output_frame(f, pts);
							    const int64_t took = int64_t(os_gettime_ns()) - t;
							    sample_.output_ns += took;
							    sample_.output_max_ns = std::max(sample_.output_max_ns, took);
						    });
				const int64_t decode_ns =
					int64_t(os_gettime_ns()) - arrived - (sample_.output_ns - output_before);
				sample_.decode_ns += decode_ns;
				sample_.decode_max_ns = std::max(sample_.decode_max_ns, decode_ns);
				if (decoded)
					continue;
				if (!decoder_.hw_name().empty() && decoder_.fallback_to_software()) {
					// GPU 디코딩이 이 스트림을 못 다룬다 → CPU로 바꾸고 키프레임부터 다시
					LB_LOG(LOG_WARNING, "GPU 디코딩 오류 → CPU 디코딩으로 전환");
					skip_to_key_ = true;
					send_control("{\"type\":\"requestKeyframe\"}");
					continue;
				}
				set_end_reason("디코딩 오류");
				break;
			}
		} else {
			set_end_reason("영상 채널 연결·디코더 열기 실패");
			set_status(T("Status.VideoFailed"));
		}
		ended_by_settings = generation_.load() != gen && !stopping_;

		send_control("{\"type\":\"stop\"}");
	}

	// 정리
	const bool was_streaming = streaming_.exchange(false);
	controls_ready_ = false;
	control_.shutdown();
	video_.shutdown();
	stop_audio();
	if (control_thread_.joinable())
		control_thread_.join();
	control_reader_.reset();
	{
		std::lock_guard<std::mutex> lock(control_send_mutex_); // UI 스레드의 setZoom 전송과 겹치지 않게
		control_.close();
	}
	video_.close();
	decoder_.close();
	adb.remove_forward(serial, uint16_t(s.port));
	{
		std::lock_guard<std::mutex> lock(mutex_);
		if (!stopping_)
			LB_LOG(LOG_INFO, "세션 종료: %s", end_reason_.empty() ? "알 수 없음" : end_reason_.c_str());
		end_reason_.clear();
	}
	if (!stopping_)
		set_status(ended_by_settings ? T("Status.Reconnecting") : T("Status.Disconnected"));
	if (was_streaming && !stopping_)
		obs_source_update_properties(source_); // 열려 있는 속성 창의 상태 줄·AE/AF 버튼을 끊긴 상태로 바꾼다
	return ended_by_settings;
}

/**
 * 영상 소켓에서 len 바이트를 받는다. 1초마다 깨어나 멈춤을 확인하고, 받던 내용은 이어 받는다.
 * 시작·렌즈 전환 중에는 kSwitchStallMs, 평소에는 kVideoStallMs 동안 아무것도 안 오면 끊는다.
 */
bool LensBridgeSource::recv_video(void *data, size_t len, uint64_t gen)
{
	char *p = static_cast<char *>(data);
	int64_t last_data = now_ms();
	while (len > 0) {
		const int n = video_.recv_some(p, len);
		if (n > 0) {
			p += n;
			len -= size_t(n);
			last_data = now_ms();
			continue;
		}
		if (n != -2) {
			set_end_reason(n == 0 ? "폰이 영상 채널을 닫음" : "영상 채널 끊김");
			return false;
		}
		if (stopping_ || generation_.load() != gen)
			return false;
		const int64_t now = now_ms();
		const int64_t limit = now < switch_until_ms_.load() ? kSwitchStallMs : kVideoStallMs;
		if (now - last_data >= limit) {
			LB_LOG(LOG_WARNING, "영상이 %lld초 동안 오지 않음 → 다시 연결", (long long)((now - last_data) / 1000));
			set_end_reason("영상 수신 멈춤");
			return false;
		}
	}
	return true;
}

/**
 * 받은 영상이 실시간보다 많이 밀렸는지(디코딩이 못 따라감·USB 정체 뒤 몰려옴) 본다.
 * 밀렸으면 다음 키프레임까지 버려서 지연이 쌓이지 않게 한다.
 * 기준점은 지금까지 가장 덜 밀린 순간(벽시계 − pts의 최솟값)이다.
 */
bool LensBridgeSource::should_skip(const PacketHeader &h)
{
	const int64_t offset = int64_t(os_gettime_ns()) - h.pts_us * 1000;
	if (!lag_base_set_ || offset < lag_base_ns_ || offset - lag_base_ns_ > 5000000000LL) {
		// 처음이거나, 더 빠른 순간이거나, pts가 크게 뛰었으면(인코더 교체) 기준을 다시 잡는다
		lag_base_ns_ = offset;
		lag_base_set_ = true;
	}
	const int64_t lag = offset - lag_base_ns_;
	sample_.lag_sum_ns += lag;
	sample_.lag_max_ns = std::max(sample_.lag_max_ns, lag);
	if (skip_to_key_) {
		if (!h.keyframe) {
			skipped_++;
			return true;
		}
		skip_to_key_ = false;
		LB_LOG(LOG_INFO, "밀린 영상 %lld프레임을 버리고 키프레임부터 다시 재생", (long long)skipped_);
		skipped_ = 0;
		lag_base_ns_ = offset; // 따라잡은 시점을 새 기준으로
		return false;
	}
	if (lag > kMaxLagNs && !h.keyframe) {
		LB_LOG(LOG_WARNING, "영상이 %lld ms 밀림 → 다음 키프레임까지 건너뜀", (long long)(lag / 1000000));
		skip_to_key_ = true;
		skipped_ = 1;
		send_control("{\"type\":\"requestKeyframe\"}");
		return true;
	}
	return false;
}

/**
 * 읽는 법: "받기 대기"가 크면 이 스레드는 놀고 있다 → 밀리면 폰이나 USB 쪽.
 * "받기 대기"가 0에 가깝고 디코딩·넘기기가 프레임 간격에 가까우면 PC 쪽.
 */
void LensBridgeSource::flush_sample(int64_t now_ns)
{
	Sample &v = sample_;
	if (!cpu_usage_)
		cpu_usage_ = os_cpu_usage_info_start();
	if (v.start_ns && now_ns - v.start_ns < 5'000'000'000LL)
		return;
	const uint32_t total = obs_get_total_frames(), lagged = obs_get_lagged_frames();
	if (v.start_ns && v.frames) {
		const double sec = double(now_ns - v.start_ns) / 1e9;
		const double ms = 1e6, n = double(v.frames), shown = double(std::max<int64_t>(1, v.frames - v.skipped));
		char buf[512];
		snprintf(buf, sizeof(buf),
			 "[측정] 도착 %.1f fps, %.1f Mbps, 키프레임 %lld | 밀림 평균 %.0f 최대 %.0f ms | %s | 받기 대기 %.0f%% | "
			 "디코딩 평균 %.1f 최대 %.1f ms | OBS로 넘기기 평균 %.1f 최대 %.1f ms | 도착 간격 최대 %.0f ms | "
			 "버림 %lld | OBS 렌더링 %.1f ms, 놓침 %u/%u | OBS CPU %.0f%%",
			 n / sec, double(v.bytes) * 8 / sec / 1e6, (long long)v.keyframes, double(v.lag_sum_ns) / n / ms,
			 double(v.lag_max_ns) / ms, latency_text().c_str(), double(v.wait_ns) / 1e7 / sec,
			 double(v.decode_ns) / shown / ms, double(v.decode_max_ns) / ms, double(v.output_ns) / shown / ms,
			 double(v.output_max_ns) / ms, double(v.gap_max_ns) / ms, (long long)v.skipped,
			 double(obs_get_average_frame_time_ns()) / ms, lagged - v.obs_lagged, total - v.obs_frames,
			 os_cpu_usage_info_query(cpu_usage_));
		diag_add(buf);
	}
	const int64_t last = v.last_arrival_ns;
	v = Sample();
	v.start_ns = now_ns;
	v.last_arrival_ns = last;
	v.obs_frames = total;
	v.obs_lagged = lagged;
}

void LensBridgeSource::save_log()
{
	std::string text;
	{
		std::lock_guard<std::mutex> lock(mutex_);
		const Settings &s = settings_;
		char buf[512];
		snprintf(buf, sizeof(buf), "설정: %dx%d@%d %s %d kbps, 안정화 %s, 색 %s %s, GPU 디코딩 %s, 폰 마이크 %s", s.width, s.height,
			 s.fps, s.codec.c_str(), s.bitrate_kbps, s.stabilization.c_str(), s.color.c_str(), s.range.c_str(),
			 s.hw_decode ? "켬" : "끔", s.phone_mic ? "켬" : "끔");
		text = std::string(buf) + "\n상태: " + status_;
	}
	save_diag_log(text);
}

/**
 * control 채널을 열고 hello → capabilities 를 받는다.
 * adb forward는 폰 쪽에 서버가 없어도 TCP 접속을 받아 주고 곧 끊으므로,
 * capabilities 응답이 와야 연결된 것으로 본다. 처음 실패하면 앱을 띄우고 다시 시도한다.
 */
bool LensBridgeSource::connect_control(Adb &adb, const Settings &s, const std::string &serial, uint64_t gen)
{
	for (int attempt = 0; attempt < 6 && !stopping_ && generation_.load() == gen; attempt++) {
		if (control_.connect("127.0.0.1", uint16_t(s.port), 2000) && control_.send_all(&kChannelControl, 1)) {
			control_reader_ = std::make_unique<LineReader>(control_);
			control_.set_recv_timeout(3000);
			ObsData hello(obs_data_create());
			obs_data_set_string(hello.d, "type", "hello");
			obs_data_set_int(hello.d, "version", kProtocolVersion);
			obs_data_set_string(hello.d, "client", "obs-plugin/0.1");
			send_control(obs_data_get_json(hello.d));

			std::string line;
			while (control_reader_->next(line) == 1) {
				ObsData msg(obs_data_create_from_json(line.c_str()));
				if (!msg.d)
					continue;
				if (std::string(obs_data_get_string(msg.d, "type")) != "capabilities")
					continue;

				live_lens_ = obs_data_get_bool(msg.d, "liveLens");
				controls_supported_ = obs_data_get_bool(msg.d, "imageControls");
				live_reconfig_ = obs_data_get_bool(msg.d, "liveReconfig");
				pc_latency_ = obs_data_get_bool(msg.d, "pcLatency");
				bool refresh;
				{
					std::lock_guard<std::mutex> lock(mutex_);
					refresh = caps_json_ != line;
					caps_json_ = line;
				}
				if (refresh)
					obs_source_update_properties(source_);
				obs_data_t *device = obs_data_get_obj(msg.d, "device");
				obs_data_array_t *cams = obs_data_get_array(msg.d, "cameras");
				LB_LOG(LOG_INFO, "연결됨: %s %s (SDK %lld), 카메라 %zu개",
				       device ? obs_data_get_string(device, "manufacturer") : "?",
				       device ? obs_data_get_string(device, "model") : "?",
				       device ? obs_data_get_int(device, "sdk") : 0LL,
				       cams ? obs_data_array_count(cams) : size_t(0));
				for (size_t i = 0; cams && i < obs_data_array_count(cams); i++) {
					obs_data_t *c = obs_data_array_item(cams, i);
					// videoStabilization은 문자열 배열이라 obs_data로 꺼내기 번거롭다 → 전체 JSON은 디버그 로그로
					LB_LOG(LOG_INFO, "  카메라 %s (%s) OIS=%s 10bit=%s",
					       obs_data_get_string(c, "id"), obs_data_get_string(c, "facing"),
					       obs_data_get_bool(c, "ois") ? "yes" : "no",
					       obs_data_get_bool(c, "tenBit") ? "yes" : "no");
					obs_data_release(c);
				}
				obs_data_array_release(cams);
				obs_data_release(device);
				obs_data_t *app = obs_data_get_obj(msg.d, "app");
				if (app) {
					LB_LOG(LOG_INFO, "폰 앱 버전 %s (빌드 %lld)", obs_data_get_string(app, "versionName"),
					       obs_data_get_int(app, "versionCode"));
					obs_data_release(app);
				}

				LB_LOG(LOG_DEBUG, "capabilities: %s", line.c_str());
				control_.set_recv_timeout(1000);
				// 지난번에 받은 데까지 알려 주고, 그 뒤 폰 로그(끊겨 있던 동안 포함)를 받는다
				send_control("{\"type\":\"getLogs\",\"epoch\":" + std::to_string(log_epoch_) +
					     ",\"after\":" + std::to_string(log_seq_) + "}");
				set_status(T("Status.Connected"));
				return true;
			}
		}
		control_reader_.reset();
		control_.close();
		if (attempt == 0) {
			set_status(T("Status.StartingApp"));
			LB_LOG(LOG_INFO, "폰 앱 실행 시도 (%s)", serial.c_str());
			adb.start_app(serial);
		}
		if (!sleep_interruptible(1500, gen))
			return false;
	}
	set_status(T("Status.AppNoResponse"));
	return false;
}

void LensBridgeSource::control_main(uint64_t gen)
{
	try {
		control_loop(gen);
	} catch (const std::exception &e) {
		LB_LOG(LOG_ERROR, "control 처리 오류: %s", e.what());
		set_end_reason("control 처리 오류");
	} catch (...) {
		set_end_reason("control 처리 오류");
	}
	video_.shutdown(); // control이 끊기면 video 루프도 끝낸다
}

void LensBridgeSource::control_loop(uint64_t gen)
{
	// 시작하자마자 한 번 보내 시계를 빨리 맞춘다 (소리 맞춤·지연 표시가 그만큼 빨리 시작된다)
	auto last_ping = std::chrono::steady_clock::now() - std::chrono::seconds(10);
	std::string line;
	while (!stopping_ && generation_.load() == gen) {
		const int r = control_reader_->next(line);
		if (r < 0) {
			if (generation_.load() == gen)
				set_end_reason("제어 채널 끊김 (폰 앱 종료·USB 끊김)");
			break;
		}
		if (r == 1)
			handle_control(line);
		queue_lens_write();

		const auto now = std::chrono::steady_clock::now();
		if (now - last_ping > std::chrono::seconds(2)) {
			last_ping = now;
			const std::string ping = "{\"type\":\"ping\",\"t\":" + std::to_string(os_gettime_ns() / 1000) + "}";
			if (!send_control(ping)) {
				set_end_reason("제어 채널 전송 실패");
				break;
			}
		}
		const int64_t silent = now_ms() - last_pong_ms_.load();
		if (silent > kPongTimeoutMs) {
			LB_LOG(LOG_WARNING, "폰이 %lld초 동안 ping에 응답하지 않음 → 다시 연결", (long long)(silent / 1000));
			set_end_reason("폰 응답 없음 (ping)");
			break;
		}
	}
}

/**
 * 폰에서 렌즈·줌을 바꿨으면 OBS 설정에도 적는다 (속성 창 슬라이더가 실제 값을 보여 주고, 장면에도 저장되게).
 * 어느 쪽이든 조작 중일 때는 기다린다. 속성 창을 다시 그리므로 드래그 중에 하면 손에서 슬라이더가 사라진다.
 */
void LensBridgeSource::queue_lens_write()
{
	{
		std::lock_guard<std::mutex> lock(mutex_);
		const int64_t now = now_ms();
		if (lens_write_queued_ || (!lens_sync_.stale() && !controls_sync_.stale() && !video_sync_.stale()) || now - obs_lens_ms_ < 1500 || now - phone_lens_ms_ < 400)
			return;
		lens_write_queued_ = true;
	}
	// 실행될 때 소스가 이미 지워졌을 수 있으므로 약한 참조로 넘긴다
	obs_queue_task(
		OBS_TASK_UI,
		[](void *param) {
			auto *weak = static_cast<obs_weak_source_t *>(param);
			obs_source_t *source = obs_weak_source_get_source(weak);
			obs_weak_source_release(weak);
			if (!source)
				return;
			if (auto *self = static_cast<LensBridgeSource *>(obs_obj_get_data(source)))
				self->write_lens_to_settings();
			obs_source_release(source);
		},
		obs_source_get_weak_source(source_), false);
}

void LensBridgeSource::handle_control(const std::string &line)
{
	ObsData msg(obs_data_create_from_json(line.c_str()));
	if (!msg.d)
		return;
	const std::string type = obs_data_get_string(msg.d, "type");

	if (type == "log") {
		log_phone_line(obs_data_get_int(msg.d, "epoch"), obs_data_get_int(msg.d, "seq"),
			       obs_data_get_string(msg.d, "line"));
	} else if (type == "logs") {
		const int64_t epoch = obs_data_get_int(msg.d, "epoch");
		obs_data_array_t *lines = obs_data_get_array(msg.d, "lines");
		for (size_t i = 0; lines && i < obs_data_array_count(lines); i++) {
			obs_data_t *l = obs_data_array_item(lines, i);
			log_phone_line(epoch, obs_data_get_int(l, "seq"), obs_data_get_string(l, "line"));
			obs_data_release(l);
		}
		obs_data_array_release(lines);
	} else if (type == "started") {
		switch_until_ms_ = 0;
		obs_data_t *applied = obs_data_get_obj(msg.d, "applied");
		if (applied) {
			LB_LOG(LOG_INFO, "폰 적용 설정: %s", obs_data_get_json(applied));
			obs_data_release(applied);
		}
	} else if (type == "stabilization") {
		LB_LOG(LOG_INFO, "실제 적용된 안정화: OIS=%s, EIS=%s", obs_data_get_bool(msg.d, "ois") ? "on" : "off",
		       obs_data_get_string(msg.d, "videoMode"));
	} else if (type == "lens") {
		switch_until_ms_ = 0;
		char buf[96];
		const char *active = obs_data_get_string(msg.d, "activePhysicalId");
		snprintf(buf, sizeof(buf), "%s %s%s · %.2fx", T("Status.Lens"), *active ? active : "-",
			 obs_data_get_bool(msg.d, "fixed") ? T("Status.LensFixed") : "",
			 obs_data_get_double(msg.d, "zoom"));
		LB_LOG(LOG_INFO, "%s", buf);
		std::lock_guard<std::mutex> lock(mutex_);
		lens_ = buf;
		lens_sync_.from_phone(obs_data_get_string(msg.d, "cameraId"),
				      obs_data_get_bool(msg.d, "fixed") ? active : "", obs_data_get_double(msg.d, "zoom"));
		settings_.set_lens(lens_sync_.now()); // 다시 연결할 때도 폰에서 고른 렌즈·줌으로 시작한다
		phone_lens_ms_ = now_ms();
	} else if (type == "notice") {
		// 폰이 스스로 복구 중일 수 있다 (멈춤 감지 → 카메라·인코더 재시작). 그동안은 영상이 끊겨도 기다린다.
		switch_until_ms_ = now_ms() + kSwitchStallMs;
		const std::string message = printable(obs_data_get_string(msg.d, "message"), 300);
		LB_LOG(LOG_INFO, "폰 알림: %s", message.c_str());
		set_status(message);
	} else if (type == "status" && streaming_) {
		std::string lens;
		{
			std::lock_guard<std::mutex> lock(mutex_);
			lens = lens_;
			if (!color_text_.empty())
				lens += (lens.empty() ? "" : " · ") + color_text_;
		}
		std::string latency = latency_text();
		if (pc_latency_ && !latency.empty()) {
			int64_t ms;
			{
				std::lock_guard<std::mutex> lock(latency_mutex_);
				ms = latency_.avg_us() / 1000;
			}
			send_control("{\"type\":\"latency\",\"ms\":" + std::to_string(ms) + "}");
		}
		const int64_t audio_ms = audio_delay_ms_.load();
		if (audio_ms != INT64_MIN) {
			char a[64];
			snprintf(a, sizeof(a), "%s%s %+lld ms", latency.empty() ? "" : " · ", T("Status.AudioDelay"),
				 (long long)audio_ms);
			latency += a;
		}
		char buf[400];
		snprintf(buf, sizeof(buf), "%s · %s %lld · %s %lld%% · %lld kbps%s%s%s%s%s%s", T("Status.Streaming"),
			 T("Status.Thermal"), obs_data_get_int(msg.d, "thermal"), T("Status.Battery"),
			 obs_data_get_int(msg.d, "battery"), obs_data_get_int(msg.d, "bitrateKbps"),
			 obs_data_get_bool(msg.d, "throttled") ? " (발열로 낮춤)" : "", lens.empty() ? "" : " · ",
			 lens.c_str(), ae_af_locked_ ? T("Status.AeAfLocked") : "", latency.empty() ? "" : " · ",
			 latency.c_str());
		set_status(buf);
	} else if (type == "focus") {
		const bool locked = obs_data_get_bool(msg.d, "locked");
		const bool point = obs_data_has_user_value(msg.d, "x");
		const bool lock_changed = ae_af_locked_.exchange(locked) != locked;
		const bool point_changed = focus_point_.exchange(point) != point;
		if (lock_changed || point_changed)
			obs_source_update_properties(source_); // 열려 있는 속성 창의 상태 줄·버튼 글자를 바꾼다
		if (point)
			LB_LOG(LOG_INFO, "초점·노출 지점 (%.2f, %.2f)%s", obs_data_get_double(msg.d, "x"),
			       obs_data_get_double(msg.d, "y"), ae_af_locked_ ? ", AE/AF 고정" : "");
		else
			LB_LOG(LOG_INFO, "초점·노출 자동%s", ae_af_locked_ ? ", AE/AF 고정" : "");
	} else if (type == "video") {
		VideoChoice v;
		v.width = int(obs_data_get_int(msg.d, "width"));
		v.height = int(obs_data_get_int(msg.d, "height"));
		v.fps = int(obs_data_get_int(msg.d, "fps"));
		v.kbps = int(obs_data_get_int(msg.d, "bitrateKbps"));
		std::lock_guard<std::mutex> lock(mutex_);
		if (v.valid() && !(v == video_sync_.now())) {
			LB_LOG(LOG_INFO, "폰에서 바꿈: %dx%d@%d, %d kbps", v.width, v.height, v.fps, v.kbps);
			video_sync_.from_phone(v);
			settings_.set_video(v); // 다른 설정을 바꾸거나 다시 연결할 때 이 값을 보낸다
			phone_lens_ms_ = now_ms();
		}
	} else if (type == "controls") {
		{
			ImageControls c;
			std::lock_guard<std::mutex> lock(mutex_);
			c.wb = obs_data_get_string(msg.d, "wb");
			c.ev = obs_data_get_double(msg.d, "ev");
			c.manual = obs_data_get_bool(msg.d, "manual");
			c.iso = int(obs_data_get_int(msg.d, "iso"));
			c.shutter = int(obs_data_get_int(msg.d, "shutter"));
			if (!c.wb.empty() && !(c == controls_sync_.now())) {
				controls_sync_.from_phone(c);
				phone_lens_ms_ = now_ms();
			}
		}
		const bool torch = obs_data_get_bool(msg.d, "torch");
		if (torch_.exchange(torch) != torch) {
			LB_LOG(LOG_INFO, "플래시 %s", torch ? "켜짐" : "꺼짐");
			obs_source_update_properties(source_);
		}
	} else if (type == "pong") {
		last_pong_ms_ = now_ms();
		const int64_t now_us = int64_t(os_gettime_ns() / 1000);
		const int64_t sent_us = obs_data_get_int(msg.d, "t");
		if (obs_data_has_user_value(msg.d, "deviceUs")) {
			std::lock_guard<std::mutex> lock(latency_mutex_);
			clock_.add(sent_us, obs_data_get_int(msg.d, "deviceUs"), now_us);
			if (clock_.ready()) {
				clock_offset_us_ = clock_.offset_us();
				clock_ready_ = true;
			}
		}
		if (obs_data_has_user_value(msg.d, "exposureNs")) {
			const int64_t exp = obs_data_get_int(msg.d, "exposureNs");
			if (exp >= 0 && exp < 1'000'000'000LL)
				exposure_ns_ = exp;
		}
		if (now_us - sent_us > 50000)
			LB_LOG(LOG_DEBUG, "control 왕복 %lld ms", (long long)((now_us - sent_us) / 1000));
	} else if (type == "audio") {
		if (obs_data_get_bool(msg.d, "running")) {
			const int rate = int(obs_data_get_int(msg.d, "sampleRate"));
			const int channels = int(obs_data_get_int(msg.d, "channels"));
			if (rate >= 8000 && rate <= 192000)
				audio_rate_ = rate;
			if (channels == 1 || channels == 2)
				audio_channels_ = channels;
			LB_LOG(LOG_INFO, "폰 마이크 수신 (%d Hz, %d ch)", audio_rate_.load(), audio_channels_.load());
		} else {
			LB_LOG(LOG_WARNING, "폰 마이크 사용 불가 (%s)",
			       printable(obs_data_get_string(msg.d, "reason"), 40).c_str());
		}
	} else if (type == "error") {
		const std::string message = printable(obs_data_get_string(msg.d, "message"), 300);
		LB_LOG(LOG_WARNING, "폰 오류: %s", message.c_str());
		set_status(std::string(T("Status.PhoneError")) + ": " + message);
	}
}

/** 폰 로그 한 줄을 OBS 로그로. 재연결 때 getLogs로 다시 받은 줄은 건너뛴다. */
void LensBridgeSource::log_phone_line(int64_t epoch, int64_t seq, const char *line)
{
	if (epoch != log_epoch_) { // 폰 앱이 다시 시작됐다
		log_epoch_ = epoch;
		log_seq_ = 0;
	}
	if (seq <= log_seq_)
		return;
	log_seq_ = seq;
	LB_LOG(LOG_INFO, "[폰] %s", printable(line).c_str());
}

bool LensBridgeSource::send_control(const std::string &json)
{
	std::lock_guard<std::mutex> lock(control_send_mutex_);
	return control_.send_line(json);
}

// ------------------------------------------------------------------ 프레임 출력

void LensBridgeSource::output_frame(const AVFrame *frame, int64_t pts_us)
{
	video_format format;
	switch (frame->format) {
	case AV_PIX_FMT_YUV420P:
	case AV_PIX_FMT_YUVJ420P:
		format = VIDEO_FORMAT_I420;
		break;
	case AV_PIX_FMT_NV12:
		format = VIDEO_FORMAT_NV12;
		break;
	case AV_PIX_FMT_YUV420P10LE:
		format = VIDEO_FORMAT_I010;
		break;
	case AV_PIX_FMT_P010LE:
		format = VIDEO_FORMAT_P010;
		break;
	default:
		if (!warned_format_) {
			LB_LOG(LOG_WARNING, "지원하지 않는 픽셀 포맷 %d", frame->format);
			warned_format_ = true;
		}
		return;
	}

	obs_source_frame out = {};
	for (int i = 0; i < MAX_AV_PLANES && i < AV_NUM_DATA_POINTERS; i++) {
		out.data[i] = frame->data[i];
		out.linesize[i] = uint32_t(std::abs(frame->linesize[i]));
	}
	out.width = uint32_t(frame->width);
	out.height = uint32_t(frame->height);
	out.format = format;

	// 색은 요청한 값이 아니라 영상에 표시된 값(SPS의 VUI)을 따른다. 폰이 다른 색으로 보낼 수도 있다.
	bool full = frame->color_range == AVCOL_RANGE_JPEG || frame->format == AV_PIX_FMT_YUVJ420P;
	const int read_range = read_range_.load();
	if (read_range)
		full = read_range == 2; // 표시가 실제와 다른 폰: 사용자가 정한 대로 읽는다
	const video_range_type range = full ? VIDEO_RANGE_FULL : VIDEO_RANGE_PARTIAL;
	video_colorspace cs = VIDEO_CS_709;
	const char *cs_name = "BT.709";
	if (frame->color_trc == AVCOL_TRC_ARIB_STD_B67) {
		cs = VIDEO_CS_2100_HLG;
		out.trc = VIDEO_TRC_HLG;
		cs_name = "BT.2020 HLG";
	} else if (frame->color_trc == AVCOL_TRC_SMPTE2084) {
		cs = VIDEO_CS_2100_PQ;
		out.trc = VIDEO_TRC_PQ;
		out.max_luminance = 1000; // 폰은 최대 밝기를 알려 주지 않는다. HDR10 영상의 일반적인 값
		cs_name = "BT.2020 PQ";
	} else if (frame->colorspace == AVCOL_SPC_SMPTE170M || frame->colorspace == AVCOL_SPC_BT470BG) {
		cs = VIDEO_CS_601;
		cs_name = "BT.601";
	}
	const int color_key = int(cs) * 8 + (full ? 1 : 0) + read_range * 2;
	if (color_key != color_key_) {
		color_key_ = color_key;
		const std::string text = std::string(cs_name) + (full ? " Full" : " Limited");
		LB_LOG(LOG_INFO, "받는 색: %s%s", text.c_str(), read_range ? " (범위는 OBS 설정으로 고정)" : "");
		std::lock_guard<std::mutex> lock(mutex_);
		color_text_ = text;
	}
	video_format_get_parameters_for_format(cs, range, format, out.color_matrix, out.color_range_min,
					       out.color_range_max);
	out.full_range = full;

	out.timestamp = uint64_t(video_timestamp(pts_us));
	note_latency(pts_us);

	obs_source_output_video(source_, &out);
	if (!streaming_.exchange(true)) {
		set_status(T("Status.Streaming"));
		obs_source_update_properties(source_);
	}
}

int64_t LensBridgeSource::video_timestamp(int64_t pts_us)
{
	// 폰 PTS(µs)를 OBS 시계(ns)로 옮긴다. 많이 어긋나면(재연결·시계 차이) 다시 맞춘다.
	const int64_t now = int64_t(os_gettime_ns());
	int64_t ts = pts_us * 1000 + ts_offset_ns_.load();
	if (!ts_anchored_ || std::llabs(ts - now) > 250'000'000LL) {
		ts_offset_ns_ = now - pts_us * 1000;
		ts_anchored_ = true;
		ts = now;
	}
	return ts;
}

/**
 * 센서가 찍은 순간 → OBS에 넘기는 순간 (인코딩 + USB + 디코딩).
 * 영상 PTS는 카메라 SENSOR_TIMESTAMP(elapsedRealtime 기준)라 pong의 deviceUs와 같은 시계다.
 * 기준이 다른 기기(타임스탬프 소스 UNKNOWN)는 값이 말이 안 되게 나오므로 버린다.
 */
void LensBridgeSource::note_latency(int64_t pts_us)
{
	const int64_t now_us = int64_t(os_gettime_ns() / 1000);
	std::lock_guard<std::mutex> lock(latency_mutex_);
	if (!clock_.ready())
		return;
	const int64_t lat = now_us - clock_.device_to_pc_us(pts_us);
	if (lat < 0 || lat > 5'000'000) {
		if (latency_invalid_++ == 0)
			LB_LOG(LOG_INFO, "지연을 잴 수 없음: 이 카메라의 타임스탬프 기준이 폰 시계와 다름 (%lld ms)",
			       (long long)(lat / 1000));
		return;
	}
	latency_.add(lat);
	// 소리 맞춤용 이동 평균 (약 20프레임 ≈ 0.7초에 걸쳐 따라간다: 모드 전환 뒤 1~2초 안에 소리가 맞춰진다)
	if (!video_lat_valid_) {
		video_lat_ema_us_ = lat;
		video_lat_valid_ = true;
	} else {
		video_lat_ema_us_ = video_lat_ema_us_ + (lat - video_lat_ema_us_) / 20;
	}
	if (now_us / 1000 - latency_log_ms_ >= 30000) {
		latency_log_ms_ = now_us / 1000;
		LB_LOG(LOG_INFO, "지연 평균 %lld ms (최소 %lld, 최대 %lld) · 시계 맞춤 왕복 %lld ms",
		       (long long)(latency_.avg_us() / 1000), (long long)(latency_.min_us() / 1000),
		       (long long)(latency_.max_us() / 1000), (long long)(clock_.best_rtt_us() / 1000));
	}
}

std::string LensBridgeSource::latency_text()
{
	std::lock_guard<std::mutex> lock(latency_mutex_);
	if (latency_.empty())
		return {};
	char buf[96];
	snprintf(buf, sizeof(buf), "%s %lld ms (%lld~%lld)", T("Status.Latency"),
		 (long long)(latency_.avg_us() / 1000), (long long)(latency_.min_us() / 1000),
		 (long long)(latency_.max_us() / 1000));
	return buf;
}

/**
 * 폰 마이크: 12바이트 헤더 + PCM s16le. PTS는 영상과 같은 시계이므로 영상이 정한 기준점으로 옮긴다.
 * 영상은 버퍼 없이 도착 즉시 보여 주므로, 같은 기준점을 쓰면 소리 타임스탬프가 영상 지연만큼 뒤로 잡혀
 * OBS가 그만큼 소리를 늦게 내보낸다 → 입 모양과 소리가 맞는다.
 */
bool LensBridgeSource::audio_target_ns(int64_t pts_us, int64_t &out)
{
	const int64_t manual_ns = int64_t(av_offset_ms_.load()) * 1'000'000;
	if (clock_ready_ && video_lat_valid_) {
		// 센서→OBS 영상 지연만큼 소리를 늦춘다. 영상 프레임이 보여 주는 순간은 노출의 가운데이므로 그 절반만큼은 덜 늦춘다.
		const int64_t delay_ns = video_lat_ema_us_.load() * 1000 - exposure_ns_.load() / 2 + manual_ns;
		out = (pts_us - clock_offset_us_.load()) * 1000 + delay_ns;
		audio_delay_ms_ = delay_ns / 1'000'000;
		return true;
	}
	// 시계를 아직 못 맞췄거나 이 카메라의 타임스탬프 기준이 달라 지연을 못 잴 때: 영상이 정한 기준점을 쓴다
	if (ts_anchored_) {
		out = pts_us * 1000 + ts_offset_ns_.load() + manual_ns;
		return true;
	}
	return false;
}

/**
 * 폰 마이크: 12바이트 헤더 + PCM s16le. PTS는 영상과 같은 시계.
 * 각 패킷이 재생될 시각을 audio_target_ns 로 정하고, AudioAligner가 무음 삽입/샘플 버리기로 실제 위치를 맞춘다.
 * 패킷을 하나씩 늦게 내보내는 이유: 이어 붙인 자리 앞 패킷 끝을 줄여(페이드 아웃) 딸깍 소리를 없애려고.
 */
void LensBridgeSource::audio_main(uint64_t gen)
{
	try {
		AudioAligner aligner;
		std::vector<uint8_t> payload, pending, silence;
		uint64_t pending_ts = 0;
		uint32_t pending_frames = 0;
		uint8_t header[kHeaderSize];

		auto recv_exact = [&](uint8_t *p, size_t len) {
			while (len > 0) {
				const int n = audio_.recv_some(p, len);
				if (n > 0) {
					p += n;
					len -= size_t(n);
				} else if (n == -2) {
					if (stopping_ || generation_.load() != gen)
						return false;
				} else {
					return false;
				}
			}
			return true;
		};
		auto emit = [&](const uint8_t *data, uint32_t frames, uint64_t ts, int channels, int rate) {
			if (!frames)
				return;
			obs_source_audio a = {};
			a.data[0] = data;
			a.frames = frames;
			a.speakers = channels == 2 ? SPEAKERS_STEREO : SPEAKERS_MONO;
			a.format = AUDIO_FORMAT_16BIT;
			a.samples_per_sec = uint32_t(rate);
			a.timestamp = ts;
			obs_source_output_audio(source_, &a);
		};
		// s16 인터리브 샘플에 선형 페이드 (2 ms)
		auto fade = [](uint8_t *data, uint32_t frames, int channels, int rate, bool in) {
			const uint32_t n = std::min<uint32_t>(frames, uint32_t(rate / 500));
			auto *pcm = reinterpret_cast<int16_t *>(data);
			for (uint32_t i = 0; i < n; i++) {
				const uint32_t f = in ? i : frames - n + i;
				const float g = in ? float(i) / float(n) : float(n - 1 - i) / float(n);
				for (int c = 0; c < channels; c++)
					pcm[f * channels + c] = int16_t(float(pcm[f * channels + c]) * g);
			}
		};

		while (!stopping_ && generation_.load() == gen) {
			PacketHeader h;
			if (!recv_exact(header, kHeaderSize) || !parse_header(header, h) || h.size > (1u << 20))
				break;
			payload.resize(h.size);
			if (h.size && !recv_exact(payload.data(), h.size))
				break;

			int64_t desired = 0;
			if (!audio_target_ns(h.pts_us, desired))
				continue; // 영상이 기준점을 정하기 전 소리는 버린다
			const int channels = audio_channels_.load();
			const int rate = audio_rate_.load();
			const uint32_t bytes_per_frame = uint32_t(2 * channels);
			const uint32_t frames = h.size / bytes_per_frame;
			if (!frames)
				continue;

			const AudioAligner::Plan plan = aligner.next(desired, frames, uint32_t(rate));
			if (plan.spliced() && !plan.reset && (plan.silence_frames || plan.drop_frames))
				LB_LOG(LOG_INFO, "소리 위치 조정: %s %.1f ms (영상 지연 %lld ms, 노출 %.1f ms, 미세 조정 %d ms)",
				       plan.silence_frames ? "늦춤" : "당김",
				       double(plan.silence_frames ? plan.silence_frames : plan.drop_frames) * 1000.0 / rate,
				       (long long)(video_lat_ema_us_.load() / 1000), double(exposure_ns_.load()) / 1e6,
				       av_offset_ms_.load());

			// 앞 패킷: 이어 붙이는 자리면 끝을 줄여서 내보낸다
			if (pending_frames) {
				if (plan.spliced())
					fade(pending.data(), pending_frames, channels, rate, false);
				emit(pending.data(), pending_frames, pending_ts, channels, rate);
				pending_frames = 0;
			}
			uint64_t ts = plan.ts;
			if (plan.silence_frames) {
				silence.assign(size_t(plan.silence_frames) * bytes_per_frame, 0);
				emit(silence.data(), plan.silence_frames, ts, channels, rate);
				ts += uint64_t(plan.silence_frames) * 1'000'000'000ULL / uint64_t(rate);
			}
			const uint32_t keep = frames - std::min(frames, plan.drop_frames);
			if (!keep)
				continue;
			pending.assign(payload.begin() + ptrdiff_t(size_t(frames - keep) * bytes_per_frame),
				       payload.begin() + ptrdiff_t(size_t(frames) * bytes_per_frame));
			if (plan.spliced() && !plan.reset)
				fade(pending.data(), keep, channels, rate, true);
			pending_ts = ts;
			pending_frames = keep;
		}
		if (pending_frames)
			emit(pending.data(), pending_frames, pending_ts, audio_channels_.load(), audio_rate_.load());
	} catch (...) {
		LB_LOG(LOG_WARNING, "폰 마이크 수신 오류");
	}
	audio_delay_ms_ = INT64_MIN;
}

// ------------------------------------------------------------------ 속성 창

static bool reconnect_clicked(obs_properties_t *, obs_property_t *, void *data)
{
	static_cast<LensBridgeSource *>(data)->reconnect();
	return false;
}

static bool ae_af_lock_clicked(obs_properties_t *, obs_property_t *, void *data)
{
	static_cast<LensBridgeSource *>(data)->toggle_ae_af_lock();
	return false;
}

static bool torch_clicked(obs_properties_t *, obs_property_t *, void *data)
{
	static_cast<LensBridgeSource *>(data)->toggle_torch();
	return false;
}

/** 수동 노출이면 밝기(노출 보정)가 듣지 않으므로 끈다. */
static bool manual_changed(obs_properties_t *props, obs_property_t *, obs_data_t *settings)
{
	obs_property_t *ev = obs_properties_get(props, "ev");
	const bool usable = !obs_data_get_bool(settings, "manual_exposure") && obs_property_float_max(ev) > obs_property_float_min(ev);
	const bool changed = obs_property_enabled(ev) != usable;
	obs_property_set_enabled(ev, usable);
	return changed;
}

static bool focus_reset_clicked(obs_properties_t *, obs_property_t *, void *data)
{
	static_cast<LensBridgeSource *>(data)->reset_focus();
	return false;
}

/** 설정 이름 옆 물음표에 마우스를 올리면 뜨는 설명. 전체 설명은 도움말 창에 있다. */
static void add_tip(obs_property_t *p, const char *text)
{
	// 그냥 글자로 넘기면 말풍선이 줄바꿈 없이 화면을 가로지르는 한 줄로 뜬다. 문단 태그로 감싸면 Qt가 줄을 바꾼다.
	obs_property_set_long_description(p, (std::string("<p>") + text + "</p>").c_str());
}

static bool save_log_clicked(obs_properties_t *, obs_property_t *, void *data)
{
	static_cast<LensBridgeSource *>(data)->save_log();
	return false;
}

static bool help_clicked(obs_properties_t *, obs_property_t *, void *)
{
	show_help_window();
	return false;
}

obs_properties_t *LensBridgeSource::properties()
{
	Settings s;
	std::string status, caps;
	std::vector<AdbDevice> devices;
	{
		std::lock_guard<std::mutex> lock(mutex_);
		s = settings_;
		status = status_;
		caps = caps_json_;
		devices = devices_cache_;
	}

	obs_properties_t *props = obs_properties_create();

	obs_properties_add_text(props, "status_info", (std::string(T("Status")) + ": " + status).c_str(),
				OBS_TEXT_INFO);

	obs_properties_add_button2(props, "help", T("Help"), help_clicked, this);
	obs_properties_add_button2(props, "save_log", T("SaveLog"), save_log_clicked, this);

	// 초점·노출: 지금 상태를 글자로 보여 주고, 버튼에는 누르면 일어날 일을 적는다. 폰이 상태를 알려 올 때마다 다시 그린다.
	const bool live = streaming_, locked = live && ae_af_locked_, point = focus_point_;
	const char *focus_state = !live    ? T("AeAf.Offline")
				  : locked ? T("AeAf.Locked")
				  : point  ? T("AeAf.Point")
					   : T("AeAf.Auto");
	obs_property_t *focus_info = obs_properties_add_text(
		props, "ae_af_info", (std::string(T("AeAf")) + ": " + focus_state).c_str(), OBS_TEXT_INFO);
	obs_property_text_set_info_word_wrap(focus_info, false); // 글자 길이에 따라 줄 높이가 달라져 버튼이 움직이지 않게
	obs_property_t *lock_btn = obs_properties_add_button2(props, "ae_af_lock", locked ? T("AeAfUnlock") : T("AeAfLock"),
							      ae_af_lock_clicked, this);
	obs_property_set_enabled(lock_btn, live);
	add_tip(lock_btn, T("AeAfLock.Description"));
	obs_property_t *reset_btn = obs_properties_add_button2(props, "focus_reset", T("FocusReset"), focus_reset_clicked, this);
	obs_property_set_enabled(reset_btn, live && (locked || point));

	obs_property_t *dev = obs_properties_add_list(props, "serial", T("Device"), OBS_COMBO_TYPE_LIST,
						      OBS_COMBO_FORMAT_STRING);
	obs_property_list_add_string(dev, T("Device.Auto"), "");
	bool found_device = s.serial.empty();
	for (const auto &d : devices) {
		found_device |= s.serial == d.serial;
		const std::string label = d.serial + (d.model.empty() ? "" : " (" + d.model + ")") +
					  (d.state == "device" ? "" : " [" + d.state + "]");
		obs_property_list_add_string(dev, label.c_str(), d.serial.c_str());
	}

	if (!found_device)
		obs_property_list_add_string(dev, s.serial.c_str(), s.serial.c_str());

	// 카메라 목록: 마지막 capabilities 응답으로 채운다
	obs_property_t *cam = obs_properties_add_list(props, "camera_id", T("Camera"), OBS_COMBO_TYPE_LIST,
						      OBS_COMBO_FORMAT_STRING);
	obs_property_list_add_string(cam, T("Camera.AutoLens"), "0");
	const auto selected = s.physical_id.empty() ? s.camera_id : s.camera_id + "/" + s.physical_id;
	bool found_camera = selected == "0";
	bool any_cam = false;
	double ev_min = -2.0, ev_max = 2.0;
	int iso_min = 50, iso_max = 6400;
	bool manual_ok = true, flash_ok = true, controls_ok = true; // 연결 전에는 다 되는 것으로 보여 준다
	std::string wb_modes = ",auto,lock,incandescent,fluorescent,daylight,cloudy,";
	double zoom_min = 0.5, zoom_max = 10.0;
	bool zoom_known = false;
	bool colors_known = false, has_hlg = false, has_pq = false;
	if (!caps.empty()) {
		ObsData msg(obs_data_create_from_json(caps.c_str()));
		obs_data_array_t *cams = msg.d ? obs_data_get_array(msg.d, "cameras") : nullptr;
		controls_ok = msg.d && obs_data_get_bool(msg.d, "imageControls");
		for (size_t i = 0; cams && i < obs_data_array_count(cams); i++) {
			obs_data_t *c = obs_data_array_item(cams, i);
			const std::string id = obs_data_get_string(c, "id");
			const std::string parent = obs_data_get_string(c, "physicalOf");
			std::string label = id + " · " + obs_data_get_string(c, "facing");
			if (!parent.empty())
				label += std::string(" · ") + T("Camera.Physical");
			else if (obs_data_get_bool(c, "logical"))
				label += std::string(" · ") + T("Camera.Logical");
			if (obs_data_has_user_value(c, "fovH") && obs_data_has_user_value(c, "focal35")) {
				// "초광각 · 화각 106° · 15mm 환산" (폰이 초점거리·센서 크기로 계산해 보낸다)
				const long long eq = obs_data_get_int(c, "focal35");
				const char *kind = eq < 20 ? T("Lens.UltraWide") : eq <= 35 ? T("Lens.Main") : T("Lens.Tele");
				char f[160];
				snprintf(f, sizeof(f), " · %s · %s %.0f° · %lld%s", kind, T("Lens.Fov"),
					 obs_data_get_double(c, "fovH"), eq, T("Lens.Equiv"));
				label += f;
			} else if (obs_data_has_user_value(c, "focalLength")) {
				char f[32];
				snprintf(f, sizeof(f), " · f%.1fmm", obs_data_get_double(c, "focalLength"));
				label += f;
			}
			if (obs_data_get_bool(c, "ois"))
				label += " · OIS";
			if (obs_data_get_bool(c, "tenBit"))
				label += " · 10bit";
			// 물리 렌즈는 "논리ID/물리ID" 로 보내 폰이 논리 카메라를 열고 렌즈를 지정하게 한다
			const std::string value = parent.empty() ? id : parent + "/" + id;
			found_camera |= value == selected;
			if (value == selected && obs_data_has_user_value(c, "hlg")) {
				colors_known = true;
				has_hlg = obs_data_get_bool(c, "hlg");
				has_pq = obs_data_get_bool(c, "pq");
			}
			if (value != "0")
				obs_property_list_add_string(cam, label.c_str(), value.c_str());
			any_cam = true;

			// 줌 슬라이더 범위: 지금 고른 논리 카메라의 범위
			if (parent.empty() && id == s.camera_id && obs_data_has_user_value(c, "zoomMax")) {
				zoom_min = obs_data_get_double(c, "zoomMin");
				zoom_max = obs_data_get_double(c, "zoomMax");
				zoom_known = zoom_max > zoom_min;
			}
			// 화면 조정: 물리 렌즈를 고정해도 논리 카메라가 받으므로 논리 카메라가 할 수 있는 것을 본다
			if (parent.empty() && id == s.camera_id && controls_ok) {
				ev_min = obs_data_get_double(c, "evMin"); // 없으면 0 → 조절 불가
				ev_max = obs_data_get_double(c, "evMax");
				manual_ok = obs_data_get_bool(c, "manualExposure");
				if (manual_ok) {
					iso_min = int(obs_data_get_int(c, "isoMin"));
					iso_max = int(obs_data_get_int(c, "isoMax"));
				}
				flash_ok = obs_data_get_bool(c, "flash");
				wb_modes = std::string(",") + obs_data_get_string(c, "wbModes") + ",";
			}
			obs_data_release(c);
		}
		obs_data_array_release(cams);
	}
	if (!zoom_known) {
		zoom_min = 0.5;
		zoom_max = 10.0;
	}
	if (!any_cam) {
		obs_property_list_add_string(cam, "1 (front)", "1");
		found_camera |= selected == "1";
	}
	if (!found_camera)
		obs_property_list_add_string(cam, selected.c_str(), selected.c_str());
	add_tip(cam, T("Camera.Description"));

	obs_property_t *zoom = obs_properties_add_float_slider(props, "zoom", T("Zoom"), zoom_min, zoom_max, 0.1);
	obs_property_float_set_suffix(zoom, "x");
	add_tip(zoom, zoom_known ? T("Zoom.Description") : T("Zoom.DescriptionUnknown"));

	// 화면 조정: 재연결 없이 바로 적용된다
	ImageControls adjusted;
	{
		std::lock_guard<std::mutex> lock(mutex_);
		adjusted = controls_sync_.now();
	}
	obs_properties_t *adjust = obs_properties_create();
	if (!controls_ok)
		obs_properties_add_text(adjust, "controls_note", T("Controls.OldApp"), OBS_TEXT_INFO);
	obs_property_t *wb = obs_properties_add_list(adjust, "white_balance", T("WhiteBalance"), OBS_COMBO_TYPE_LIST,
						     OBS_COMBO_FORMAT_STRING);
	const std::pair<const char *, const char *> wb_names[] = {
		{"auto", T("WhiteBalance.Auto")},
		{"lock", T("WhiteBalance.Lock")},
		{"incandescent", T("WhiteBalance.Incandescent")},
		{"fluorescent", T("WhiteBalance.Fluorescent")},
		{"daylight", T("WhiteBalance.Daylight")},
		{"cloudy", T("WhiteBalance.Cloudy")},
	};
	for (const auto &w : wb_names)
		if (wb_modes.find(std::string(",") + w.first + ",") != std::string::npos || adjusted.wb == w.first)
			obs_property_list_add_string(wb, w.second, w.first);
	add_tip(wb, T("WhiteBalance.Description"));
	obs_property_t *ev = obs_properties_add_float_slider(adjust, "ev", T("Ev"), ev_min, ev_max, 0.1);
	obs_property_float_set_suffix(ev, " EV");
	add_tip(ev, T("Ev.Description"));

	obs_properties_t *manual = obs_properties_create();
	obs_property_t *shutter = obs_properties_add_list(manual, "shutter", T("Shutter"), OBS_COMBO_TYPE_LIST,
							  OBS_COMBO_FORMAT_INT);
	bool found_shutter = false;
	for (int n : {24, 25, 30, 40, 48, 50, 60, 80, 100, 120, 160, 200, 240, 320, 400, 500, 640, 800, 1000, 1600, 2000,
		      4000, 8000}) {
		if (n < s.fps && n != adjusted.shutter)
			continue; // 한 프레임보다 긴 셔터는 쓸 수 없다
		if (!found_shutter && n > adjusted.shutter)
			obs_property_list_add_int(shutter, ("1/" + std::to_string(adjusted.shutter)).c_str(), adjusted.shutter);
		found_shutter |= n >= adjusted.shutter;
		obs_property_list_add_int(shutter, ("1/" + std::to_string(n)).c_str(), n);
	}
	obs_properties_add_int_slider(manual, "iso", T("Iso"), iso_min, iso_max, 10);
	obs_property_t *manual_group =
		obs_properties_add_group(adjust, "manual_exposure", T("Manual"), OBS_GROUP_CHECKABLE, manual);
	obs_property_set_enabled(manual_group, manual_ok && controls_ok);
	obs_property_set_modified_callback(manual_group, manual_changed);
	obs_property_t *torch = obs_properties_add_button2(adjust, "torch", torch_ && live ? T("Torch.Off") : T("Torch.On"),
							   torch_clicked, this);
	obs_property_set_enabled(torch, live && flash_ok && controls_ok);
	obs_property_t *controls_group =
		obs_properties_add_group(props, "image_controls", T("Controls"), OBS_GROUP_NORMAL, adjust);
	obs_property_set_enabled(controls_group, controls_ok);

	obs_property_t *res = obs_properties_add_list(props, "resolution", T("Resolution"), OBS_COMBO_TYPE_EDITABLE,
						      OBS_COMBO_FORMAT_STRING);
	for (const char *r : {"3840x2160", "2560x1440", "1920x1080", "1280x720"})
		obs_property_list_add_string(res, r, r);

	obs_property_t *fps = obs_properties_add_list(props, "fps", T("FPS"), OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_INT);
	std::vector<int> rates{24, 30, 60};
	if (s.fps > 0 && std::find(rates.begin(), rates.end(), s.fps) == rates.end())
		rates.push_back(s.fps); // 폰에서 고른 값
	std::sort(rates.begin(), rates.end());
	for (int f : rates)
		obs_property_list_add_int(fps, std::to_string(f).c_str(), f);

	obs_property_t *codec = obs_properties_add_list(props, "codec", T("Codec"), OBS_COMBO_TYPE_LIST,
							OBS_COMBO_FORMAT_STRING);
	obs_property_list_add_string(codec, "H.264", "h264");
	obs_property_list_add_string(codec, "HEVC (H.265)", "hevc");

	obs_property_t *br = obs_properties_add_int_slider(props, "bitrate", T("Bitrate"), 2000, 100000, 1000);
	obs_property_int_set_suffix(br, " kbps");

	obs_property_t *stab = obs_properties_add_list(props, "stabilization", T("Stabilization"),
						       OBS_COMBO_TYPE_LIST, OBS_COMBO_FORMAT_STRING);
	obs_property_list_add_string(stab, T("Stabilization.Off"), "off");
	obs_property_list_add_string(stab, T("Stabilization.Ois"), "ois");
	obs_property_list_add_string(stab, T("Stabilization.Preview"), "preview");
	obs_property_list_add_string(stab, T("Stabilization.Video"), "video");
	add_tip(stab, T("Stabilization.Description"));

	obs_property_t *ois_eis = obs_properties_add_bool(props, "ois_with_eis", T("OisWithEis"));
	add_tip(ois_eis, T("OisWithEis.Description"));

	obs_property_t *color = obs_properties_add_list(props, "color", T("Color"), OBS_COMBO_TYPE_LIST,
							OBS_COMBO_FORMAT_STRING);
	obs_property_list_add_string(color, T("Color.709"), "bt709");
	obs_property_list_add_string(color, T("Color.Hlg"), "hlg");
	obs_property_list_add_string(color, T("Color.Pq"), "pq");
	if (colors_known) {
		// 지금 고른 렌즈가 못 내는 색은 고를 수 없게 한다
		obs_property_list_item_disable(color, 1, !has_hlg && s.color != "hlg");
		obs_property_list_item_disable(color, 2, !has_pq && s.color != "pq");
	}
	add_tip(color, T("Color.Description"));

	obs_property_t *range = obs_properties_add_list(props, "range", T("Range"), OBS_COMBO_TYPE_LIST,
							OBS_COMBO_FORMAT_STRING);
	obs_property_list_add_string(range, T("Range.Limited"), "limited");
	obs_property_list_add_string(range, T("Range.Full"), "full");
	add_tip(range, T("Range.Description"));

	obs_property_t *read_range = obs_properties_add_list(props, "read_range", T("ReadRange"), OBS_COMBO_TYPE_LIST,
							     OBS_COMBO_FORMAT_STRING);
	obs_property_list_add_string(read_range, T("ReadRange.Auto"), "auto");
	obs_property_list_add_string(read_range, "Limited", "limited");
	obs_property_list_add_string(read_range, "Full", "full");
	add_tip(read_range, T("ReadRange.Description"));

	obs_property_t *mic = obs_properties_add_bool(props, "phone_mic", T("PhoneMic"));
	add_tip(mic, T("PhoneMic.Description"));
	obs_property_t *av = obs_properties_add_int_slider(props, "av_offset", T("AvOffset"), -300, 300, 5);
	obs_property_int_set_suffix(av, " ms");
	add_tip(av, T("AvOffset.Description"));
	obs_property_t *hw = obs_properties_add_bool(props, "hw_decode", T("HwDecode"));
	add_tip(hw, T("HwDecode.Description"));

	obs_properties_add_path(props, "adb_path", T("AdbPath"), OBS_PATH_FILE, "adb (adb adb.exe)", nullptr);
	obs_properties_add_int(props, "port", T("Port"), 1024, 65535, 1);
	obs_properties_add_button2(props, "reconnect", T("Reconnect"), reconnect_clicked, this);
	return props;
}

} // namespace

// ------------------------------------------------------------------ obs_source_info

static const char *lb_get_name(void *)
{
	return T("LensBridge");
}

static void *lb_create(obs_data_t *settings, obs_source_t *source)
{
	// 예전 버전의 "10비트 HLG" 체크 → 색 공간 목록으로 옮긴다
	if (!obs_data_has_user_value(settings, "color") && obs_data_get_bool(settings, "hdr"))
		obs_data_set_string(settings, "color", "hlg");
	return new LensBridgeSource(settings, source);
}

static void lb_destroy(void *data)
{
	delete static_cast<LensBridgeSource *>(data);
}

static void lb_update(void *data, obs_data_t *settings)
{
	static_cast<LensBridgeSource *>(data)->update(settings);
}

static obs_properties_t *lb_properties(void *data)
{
	return static_cast<LensBridgeSource *>(data)->properties();
}

static void lb_defaults(obs_data_t *settings)
{
	obs_data_set_default_string(settings, "adb_path", ""); // 비우면 동봉 adb
	obs_data_set_default_string(settings, "serial", "");
	obs_data_set_default_int(settings, "port", kDefaultPort);
	obs_data_set_default_string(settings, "camera_id", "0");
	obs_data_set_default_double(settings, "zoom", 1.0);
	obs_data_set_default_string(settings, "white_balance", "auto");
	obs_data_set_default_double(settings, "ev", 0.0);
	obs_data_set_default_bool(settings, "manual_exposure", false);
	obs_data_set_default_int(settings, "iso", 400);
	obs_data_set_default_int(settings, "shutter", 60);
	obs_data_set_default_string(settings, "resolution", "1920x1080");
	obs_data_set_default_int(settings, "fps", 30);
	obs_data_set_default_string(settings, "codec", "h264");
	obs_data_set_default_int(settings, "bitrate", 30000);
	obs_data_set_default_string(settings, "stabilization", "preview");
	obs_data_set_default_bool(settings, "ois_with_eis", true);
	obs_data_set_default_string(settings, "color", "bt709");
	obs_data_set_default_string(settings, "range", "limited");
	obs_data_set_default_string(settings, "read_range", "auto");
	obs_data_set_default_bool(settings, "hw_decode", true);
	obs_data_set_default_bool(settings, "phone_mic", true);
	obs_data_set_default_int(settings, "av_offset", 0);
}

void lensbridge_register_source()
{
	obs_source_info info = {};
	info.id = "lensbridge_source";
	info.type = OBS_SOURCE_TYPE_INPUT;
	info.output_flags = OBS_SOURCE_ASYNC_VIDEO | OBS_SOURCE_AUDIO | OBS_SOURCE_DO_NOT_DUPLICATE;
	info.icon_type = OBS_ICON_TYPE_CAMERA;
	info.get_name = lb_get_name;
	info.create = lb_create;
	info.destroy = lb_destroy;
	info.update = lb_update;
	info.get_properties = lb_properties;
	info.get_defaults = lb_defaults;
	obs_register_source(&info);
}
