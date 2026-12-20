#include "net.hpp"

#include <cstring>

#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#include <winsock2.h>
#include <ws2tcpip.h>
using socket_t = SOCKET;
static const socket_t kInvalid = INVALID_SOCKET;
static int last_error() { return WSAGetLastError(); }
static bool is_timeout(int e) { return e == WSAETIMEDOUT || e == WSAEWOULDBLOCK; }
static void close_socket(socket_t s) { closesocket(s); }
#else
#include <arpa/inet.h>
#include <cerrno>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <sys/socket.h>
#include <unistd.h>
using socket_t = int;
static const socket_t kInvalid = -1;
static int last_error() { return errno; }
static bool is_timeout(int e) { return e == EAGAIN || e == EWOULDBLOCK; }
static void close_socket(socket_t s) { ::close(s); }
#endif

namespace lensbridge {

#ifdef _WIN32
namespace {
struct WinsockInit {
	WinsockInit()
	{
		WSADATA d;
		WSAStartup(MAKEWORD(2, 2), &d);
	}
	~WinsockInit() { WSACleanup(); }
};
WinsockInit &winsock()
{
	static WinsockInit init;
	return init;
}
} // namespace
#endif

TcpSocket::~TcpSocket()
{
	close();
}

bool TcpSocket::valid() const
{
	return fd_ != intptr_t(kInvalid);
}

bool TcpSocket::connect(const std::string &host, uint16_t port, int timeout_ms)
{
#ifdef _WIN32
	(void)winsock();
#endif
	close();
	socket_t s = ::socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
	if (s == kInvalid)
		return false;

	sockaddr_in addr{};
	addr.sin_family = AF_INET;
	addr.sin_port = htons(port);
	if (inet_pton(AF_INET, host.c_str(), &addr.sin_addr) != 1) {
		close_socket(s);
		return false;
	}

	// 논블로킹으로 접속해 타임아웃을 건 뒤 블로킹으로 되돌린다
	if (recv_buffer_ > 0)
		setsockopt(s, SOL_SOCKET, SO_RCVBUF, reinterpret_cast<const char *>(&recv_buffer_), sizeof(recv_buffer_));

#ifdef _WIN32
	u_long nb = 1;
	ioctlsocket(s, FIONBIO, &nb);
#else
	const int fl = fcntl(s, F_GETFL, 0);
	fcntl(s, F_SETFL, fl | O_NONBLOCK);
#endif

	int rc = ::connect(s, reinterpret_cast<sockaddr *>(&addr), sizeof(addr));
	bool ok = rc == 0;
	if (!ok) {
#ifdef _WIN32
		const bool pending = WSAGetLastError() == WSAEWOULDBLOCK;
#else
		const bool pending = errno == EINPROGRESS;
#endif
		if (pending) {
#ifdef _WIN32
			fd_set wfds;
			FD_ZERO(&wfds);
			FD_SET(s, &wfds);
			timeval tv{timeout_ms / 1000, (timeout_ms % 1000) * 1000};
			ok = select(0, nullptr, &wfds, nullptr, &tv) == 1;
#else
			pollfd p{s, POLLOUT, 0};
			ok = poll(&p, 1, timeout_ms) == 1;
#endif
			if (ok) {
				int err = 0;
				socklen_t len = sizeof(err);
				getsockopt(s, SOL_SOCKET, SO_ERROR, reinterpret_cast<char *>(&err), &len);
				ok = err == 0;
			}
		}
	}

#ifdef _WIN32
	nb = 0;
	ioctlsocket(s, FIONBIO, &nb);
#else
	fcntl(s, F_SETFL, fl);
#endif

	if (!ok) {
		close_socket(s);
		return false;
	}
	fd_ = intptr_t(s);
	set_nodelay();
	return true;
}

bool TcpSocket::send_all(const void *data, size_t len)
{
	if (!valid())
		return false;
	const char *p = static_cast<const char *>(data);
	while (len > 0) {
#ifdef _WIN32
		const int n = ::send(socket_t(fd_), p, int(len), 0);
#else
		const ssize_t n = ::send(socket_t(fd_), p, len, MSG_NOSIGNAL);
#endif
		if (n <= 0)
			return false;
		p += n;
		len -= size_t(n);
	}
	return true;
}

bool TcpSocket::send_line(const std::string &line)
{
	std::string buf = line;
	buf.push_back('\n');
	return send_all(buf.data(), buf.size());
}

int TcpSocket::recv_some(void *data, size_t len)
{
	if (!valid())
		return -1;
#ifdef _WIN32
	const int n = ::recv(socket_t(fd_), static_cast<char *>(data), int(len), 0);
#else
	const ssize_t n = ::recv(socket_t(fd_), data, len, 0);
#endif
	if (n > 0)
		return int(n);
	if (n == 0)
		return 0;
	return is_timeout(last_error()) ? -2 : -1;
}

bool TcpSocket::recv_exact(void *data, size_t len)
{
	char *p = static_cast<char *>(data);
	while (len > 0) {
		const int n = recv_some(p, len);
		if (n <= 0)
			return false;
		p += n;
		len -= size_t(n);
	}
	return true;
}

void TcpSocket::set_recv_timeout(int ms)
{
	if (!valid())
		return;
#ifdef _WIN32
	DWORD t = DWORD(ms);
	setsockopt(socket_t(fd_), SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<const char *>(&t), sizeof(t));
#else
	timeval tv{ms / 1000, (ms % 1000) * 1000};
	setsockopt(socket_t(fd_), SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
#endif
}

void TcpSocket::set_nodelay()
{
	if (!valid())
		return;
	int one = 1;
	setsockopt(socket_t(fd_), IPPROTO_TCP, TCP_NODELAY, reinterpret_cast<const char *>(&one), sizeof(one));
}

void TcpSocket::shutdown()
{
	if (!valid())
		return;
#ifdef _WIN32
	::shutdown(socket_t(fd_), SD_BOTH);
#else
	::shutdown(socket_t(fd_), SHUT_RDWR);
#endif
}

void TcpSocket::close()
{
	if (!valid())
		return;
	close_socket(socket_t(fd_));
	fd_ = intptr_t(kInvalid);
}

} // namespace lensbridge
