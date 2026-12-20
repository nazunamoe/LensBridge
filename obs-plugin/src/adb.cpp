#include "adb.hpp"
#include "protocol.hpp"

#include <sstream>

#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#else
#include <cstdio>
#include <sys/wait.h>
#endif

namespace lensbridge {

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

	char buf[4096];
	DWORD n = 0;
	while (ReadFile(read_end, buf, sizeof(buf), &n, nullptr) && n > 0)
		last_output_.append(buf, n);
	CloseHandle(read_end);

	WaitForSingleObject(pi.hProcess, 15000);
	DWORD code = 1;
	GetExitCodeProcess(pi.hProcess, &code);
	CloseHandle(pi.hProcess);
	CloseHandle(pi.hThread);
	if (out)
		*out = last_output_;
	return int(code);
}

#else

static std::string shell_quote(const std::string &s)
{
	std::string q = "'";
	for (char c : s) {
		if (c == '\'')
			q += "'\\''";
		else
			q += c;
	}
	q += "'";
	return q;
}

int Adb::run(const std::vector<std::string> &args, std::string *out)
{
	last_output_.clear();
	std::string cmd = shell_quote(path_);
	for (const auto &a : args)
		cmd += " " + shell_quote(a);
	cmd += " 2>&1";

	FILE *pipe = popen(cmd.c_str(), "r");
	if (!pipe)
		return -1;
	char buf[4096];
	size_t n;
	while ((n = fread(buf, 1, sizeof(buf), pipe)) > 0)
		last_output_.append(buf, n);
	const int status = pclose(pipe);
	if (out)
		*out = last_output_;
	if (status == -1)
		return -1;
	return WIFEXITED(status) ? WEXITSTATUS(status) : -1;
}

#endif

} // namespace lensbridge
