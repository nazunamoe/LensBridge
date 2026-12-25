#include "diag-log.hpp"

#include <obs-module.h>
#include <util/platform.h>

#include <QApplication>
#include <QDateTime>
#include <QDir>
#include <QFile>
#include <QFileDialog>
#include <QMessageBox>
#include <QStandardPaths>
#include <QSysInfo>

#include <cstdarg>
#include <cstdio>
#include <deque>
#include <mutex>
#include <vector>

#ifdef _WIN32
#include <windows.h>
#endif

namespace lensbridge {

namespace {

constexpr size_t kMaxLines = 4000; // 5초마다 한 줄이면 5시간 분량

std::mutex g_mutex;
std::deque<std::string> g_lines;
std::vector<std::string> g_secrets;

QString gpu_names()
{
#ifdef _WIN32
	QStringList names;
	DISPLAY_DEVICEW d = {};
	d.cb = sizeof(d);
	for (DWORD i = 0; EnumDisplayDevicesW(nullptr, i, &d, 0); i++) {
		const QString name = QString::fromWCharArray(d.DeviceString);
		if (!names.contains(name))
			names << name;
	}
	return names.join(", ");
#else
	return "-";
#endif
}

QString cpu_name()
{
#ifdef _WIN32
	wchar_t name[256] = {};
	DWORD size = sizeof(name);
	if (RegGetValueW(HKEY_LOCAL_MACHINE, L"HARDWARE\\DESCRIPTION\\System\\CentralProcessor\\0", L"ProcessorNameString",
			 RRF_RT_REG_SZ, nullptr, name, &size) == ERROR_SUCCESS)
		return QString::fromWCharArray(name).trimmed();
#endif
	return QSysInfo::currentCpuArchitecture();
}

} // namespace

void diag_add(const std::string &line)
{
	const std::string stamped = QDateTime::currentDateTime().toString("MM-dd HH:mm:ss.zzz ").toStdString() + line;
	std::lock_guard<std::mutex> lock(g_mutex);
	g_lines.push_back(stamped);
	while (g_lines.size() > kMaxLines)
		g_lines.pop_front();
}

void diag_mask(const std::string &secret)
{
	if (secret.size() < 4)
		return;
	std::lock_guard<std::mutex> lock(g_mutex);
	for (const auto &s : g_secrets)
		if (s == secret)
			return;
	g_secrets.push_back(secret);
}

void diag_log(int level, const char *format, ...)
{
	char buf[4096];
	va_list args;
	va_start(args, format);
	vsnprintf(buf, sizeof(buf), format, args);
	va_end(args);
	blog(level, "[LensBridge] %s", buf);
	if (level <= LOG_INFO)
		diag_add((level <= LOG_WARNING ? "! " : "  ") + std::string(buf));
}

void save_diag_log(const std::string &summary)
{
	QWidget *parent = QApplication::activeWindow();
	const QString dir = QStandardPaths::writableLocation(QStandardPaths::DesktopLocation);
	const QString name = "LensBridge-log-" + QDateTime::currentDateTime().toString("yyyyMMdd-HHmm") + ".txt";
	const QString path = QFileDialog::getSaveFileName(parent, QString::fromUtf8(obs_module_text("SaveLog")),
							  QDir(dir).filePath(name), "Text (*.txt)");
	if (path.isEmpty())
		return;

	std::string text = "LensBridge 진단 로그\n플러그인 " LENSBRIDGE_VERSION ", OBS " + std::string(obs_get_version_string()) + "\n";
	text += "OS: " + QSysInfo::prettyProductName().toStdString() + "\n";
	text += "CPU: " + cpu_name().toStdString() + " (" + std::to_string(os_get_physical_cores()) + "코어 " +
		std::to_string(os_get_logical_cores()) + "스레드)\n";
	text += "GPU: " + gpu_names().toStdString() + "\n";
	obs_video_info ovi = {};
	if (obs_get_video_info(&ovi))
		text += "OBS 화면: " + std::to_string(ovi.base_width) + "x" + std::to_string(ovi.base_height) + " → " +
			std::to_string(ovi.output_width) + "x" + std::to_string(ovi.output_height) + ", " +
			std::to_string(ovi.fps_den ? double(ovi.fps_num) / ovi.fps_den : 0.0) + " fps\n";
	text += summary + "\n";
	{
		std::lock_guard<std::mutex> lock(g_mutex);
		for (const auto &l : g_lines)
			text += l + "\n";
		for (const auto &s : g_secrets)
			for (size_t at = 0; (at = text.find(s, at)) != std::string::npos;)
				text.replace(at, s.size(), "****");
	}
	// 오류 줄에 섞인 경로로 Windows 사용자 이름이 나가지 않게 한다
	QString out = QString::fromUtf8(text.c_str());
	const QString home = QDir::homePath();
	if (home.size() > 3) {
		out.replace(home, "~", Qt::CaseInsensitive);
		out.replace(QDir::toNativeSeparators(home), "~", Qt::CaseInsensitive);
	}

	QFile file(path);
	const QByteArray bytes = "\xEF\xBB\xBF" + out.toUtf8();
	if (!file.open(QIODevice::WriteOnly) || file.write(bytes) != bytes.size() || !file.flush())
		QMessageBox::warning(parent, "LensBridge", QString::fromUtf8(obs_module_text("SaveLog.Failed")));
}

} // namespace lensbridge
