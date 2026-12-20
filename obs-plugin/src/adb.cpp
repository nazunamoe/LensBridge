#include "adb.hpp"
#include "protocol.hpp"

#include <sstream>

#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#else
#include <cerrno>
#include <chrono>
#include <csignal>
#include <fcntl.h>
#include <poll.h>
#include <sys/wait.h>
#include <unistd.h>
#endif

namespace lensbridge {

/** adb 명령 하나의 최대 시간. 넘으면 프로세스를 끝낸다 (OBS 스레드가 막히지 않게). */
constexpr int kRunTimeoutMs = 15000;

std::vector<AdbDevice> parse_adb_devices(const std::string &output)
{
	std::vector<AdbDevice> result;
	std::istringstream in(output);
	std::string line;
	while (std::getline(in, line)) {
		if (!line.empty() && line.back() == '\r')
			line.pop_back();
		if (line.empty() || line.rfind("List of devices", 0) == 0 || line[0] == '*')
			continue;

		std::istringstream fields(line);
		AdbDevice dev;
		if (!(fields >> dev.serial >> dev.state))
			continue;
		std::string token;
		while (fields >> token) {
			if (token.rfind("model:", 0) == 0)
				dev.model = token.substr(6);
		}
		result.push_back(std::move(dev));
	}
	return result;
}

Adb::Adb(std::string path) : path_(path.empty() ? "adb" : std::move(path)) {}

std::string Adb::version()
{
	std::string out;
	if (run({"version"}, &out) != 0)
		return {};
	const size_t nl = out.find('\n');
	std::string first = out.substr(0, nl);
	if (!first.empty() && first.back() == '\r')
		first.pop_back();
	return first;
}

std::vector<AdbDevice> Adb::devices()
{
	std::string out;
	if (run({"devices", "-l"}, &out) != 0)
		return {};
	return parse_adb_devices(out);
}

bool Adb::forward(const std::string &serial, uint16_t local_port)
{
	return run({"-s", serial, "forward", "tcp:" + std::to_string(local_port),
		    std::string("localabstract:") + kSocketName},
		   nullptr) == 0;
}

bool Adb::remove_forward(const std::string &serial, uint16_t local_port)
{
	return run({"-s", serial, "forward", "--remove", "tcp:" + std::to_string(local_port)}, nullptr) == 0;
}

bool Adb::start_app(const std::string &serial)
{
	return run({"-s", serial, "shell", "am", "start", "-n", kAndroidActivity, "-a", kAndroidStartAction},
		   nullptr) == 0;
}

bool Adb::is_app_installed(const std::string &serial)
{
	std::string out;
	if (run({"-s", serial, "shell", "pm", "path", kAndroidPackage}, &out) != 0)
		return false;
	return out.find("package:") != std::string::npos;
}

#ifdef _WIN32

static std::wstring widen(const std::string &s)
{
	if (s.empty())
		return {};
	const int n = MultiByteToWideChar(CP_UTF8, 0, s.data(), int(s.size()), nullptr, 0);
	std::wstring w(size_t(n), L'\0');
	MultiByteToWideChar(CP_UTF8, 0, s.data(), int(s.size()), w.data(), n);
	return w;
}

static std::wstring quote_arg(const std::wstring &arg)
{
	if (!arg.empty() && arg.find_first_of(L" \t\"") == std::wstring::npos)
		return arg;
	std::wstring q = L"\"";
	for (wchar_t c : arg) {
		if (c == L'"')
			q += L'\\';
		q += c;
	}
	q += L'"';
	return q;
}

int Adb::run(const std::vector<std::string> &args, std::string *out)
{
	last_output_.clear();
	std::wstring cmd = quote_arg(widen(path_));
	for (const auto &a : args)
		cmd += L" " + quote_arg(widen(a));

	SECURITY_ATTRIBUTES sa{sizeof(sa), nullptr, TRUE};
	HANDLE read_end = nullptr, write_end = nullptr;
	if (!CreatePipe(&read_end, &write_end, &sa, 0))
		return -1;
	SetHandleInformation(read_end, HANDLE_FLAG_INHERIT, 0);

	STARTUPINFOW si{};
	si.cb = sizeof(si);
	si.dwFlags = STARTF_USESTDHANDLES;
	si.hStdOutput = write_end;
	si.hStdError = write_end;
	si.hStdInput = GetStdHandle(STD_INPUT_HANDLE);
	PROCESS_INFORMATION pi{};

	// CREATE_NO_WINDOW: OBS에서 adb를 부를 때 콘솔 창이 번쩍이지 않게
	const BOOL ok = CreateProcessW(nullptr, cmd.data(), nullptr, nullptr, TRUE, CREATE_NO_WINDOW, nullptr,
				       nullptr, &si, &pi);
	CloseHandle(write_end);
	if (!ok) {
		CloseHandle(read_end);
		return -1;
	}

	// 출력을 읽되 시간 제한을 둔다. adb가 멈추거나(기기 응답 없음), adb가 띄운 서버가 파이프를 물려받아
	// EOF가 오지 않아도 OBS 스레드가 영원히 막히지 않게 한다.
	const ULONGLONG deadline = GetTickCount64() + kRunTimeoutMs;
	char buf[4096];
	bool timed_out = false;
	auto drain = [&] {
		DWORD avail = 0;
		while (PeekNamedPipe(read_end, nullptr, 0, nullptr, &avail, nullptr) && avail > 0) {
			DWORD n = 0;
			if (!ReadFile(read_end, buf, avail < sizeof(buf) ? avail : DWORD(sizeof(buf)), &n, nullptr) || n == 0)
				return false;
			last_output_.append(buf, n);
		}
		return PeekNamedPipe(read_end, nullptr, 0, nullptr, &avail, nullptr) != 0; // false = 쓰는 쪽이 모두 닫힘
	};
	for (;;) {
		if (!drain())
			break;
		if (WaitForSingleObject(pi.hProcess, 10) == WAIT_OBJECT_0) {
			drain(); // 끝났다. 남은 출력만 읽는다
			break;
		}
		if (GetTickCount64() > deadline) {
			TerminateProcess(pi.hProcess, 1);
			timed_out = true;
			break;
		}
	}
	CloseHandle(read_end);

	WaitForSingleObject(pi.hProcess, 1000);
	DWORD code = 1;
	GetExitCodeProcess(pi.hProcess, &code);
	if (timed_out) {
		last_output_ += "\n(adb 응답 시간 초과)";
		code = DWORD(-1);
	}
	CloseHandle(pi.hProcess);
	CloseHandle(pi.hThread);
	if (out)
		*out = last_output_;
	return int(code);
}

#else

int Adb::run(const std::vector<std::string> &args, std::string *out)
{
	last_output_.clear();
	int fds[2];
	if (pipe(fds) != 0)
		return -1;
	std::vector<std::string> argv_s;
	argv_s.push_back(path_);
	argv_s.insert(argv_s.end(), args.begin(), args.end());
	std::vector<char *> argv;
	for (auto &a : argv_s)
		argv.push_back(a.data());
	argv.push_back(nullptr);

	// 셸을 거치지 않고 바로 실행한다 (인자 따옴표 문제·셸 해석이 없다)
	const pid_t pid = fork();
	if (pid < 0) {
		close(fds[0]);
		close(fds[1]);
		return -1;
	}
	if (pid == 0) {
		dup2(fds[1], STDOUT_FILENO);
		dup2(fds[1], STDERR_FILENO);
		close(fds[0]);
		close(fds[1]);
		execvp(argv[0], argv.data());
		_exit(127);
	}
	close(fds[1]);
	fcntl(fds[0], F_SETFL, fcntl(fds[0], F_GETFL, 0) | O_NONBLOCK);

	// 출력을 읽되 시간 제한을 둔다 (adb가 멈추거나, adb가 띄운 서버가 파이프를 물려받아 EOF가 안 와도)
	const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(kRunTimeoutMs);
	char buf[4096];
	int status = 0;
	bool exited = false, timed_out = false;
	for (;;) {
		pollfd p{fds[0], POLLIN, 0};
		if (poll(&p, 1, 10) > 0) {
			const ssize_t n = read(fds[0], buf, sizeof(buf));
			if (n > 0) {
				last_output_.append(buf, size_t(n));
				continue;
			}
			if (n == 0 && exited)
				break;
		}
		if (exited)
			break; // 끝났고 지금 읽을 것이 없다
		if (waitpid(pid, &status, WNOHANG) == pid) {
			exited = true;
			continue; // 남은 출력만 마저 읽는다
		}
		if (std::chrono::steady_clock::now() > deadline) {
			kill(pid, SIGKILL);
			waitpid(pid, &status, 0);
			timed_out = true;
			break;
		}
	}
	close(fds[0]);
	if (out)
		*out = last_output_;
	if (timed_out) {
		last_output_ += "\n(adb 응답 시간 초과)";
		return -1;
	}
	return WIFEXITED(status) ? WEXITSTATUS(status) : -1;
}

#endif

} // namespace lensbridge
