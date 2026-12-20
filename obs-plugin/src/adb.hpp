// adb 실행 래퍼. 기기 목록, 포트 포워딩, 앱 실행.
#pragma once

#include <cstdint>
#include <string>
#include <vector>

namespace lensbridge {

struct AdbDevice {
	std::string serial;
	std::string state; // device, unauthorized, offline ...
	std::string model; // `adb devices -l` 의 model: 값
};

/** `adb devices -l` 출력 파싱 (테스트 가능하도록 분리). */
std::vector<AdbDevice> parse_adb_devices(const std::string &output);

class Adb {
public:
	explicit Adb(std::string path = "adb");

	/** "Android Debug Bridge version 1.0.41" 줄. 실행 실패 시 빈 문자열. */
	std::string version();
	std::vector<AdbDevice> devices();
	bool forward(const std::string &serial, uint16_t local_port);
	bool remove_forward(const std::string &serial, uint16_t local_port);
	/** MainActivity를 START 액션으로 띄운다 → 앱이 포그라운드 서비스를 시작한다. */
	bool start_app(const std::string &serial);
	bool is_app_installed(const std::string &serial);

	const std::string &last_output() const { return last_output_; }

private:
	int run(const std::vector<std::string> &args, std::string *out);

	std::string path_;
	std::string last_output_;
};

} // namespace lensbridge
