// 최소 TCP 클라이언트 (Winsock / BSD 소켓 공용).
#pragma once

#include <cstddef>
#include <cstdint>
#include <string>

namespace lensbridge {

class TcpSocket {
public:
	TcpSocket() = default;
	~TcpSocket();
	TcpSocket(const TcpSocket &) = delete;
	TcpSocket &operator=(const TcpSocket &) = delete;

	bool connect(const std::string &host, uint16_t port, int timeout_ms);
	bool send_all(const void *data, size_t len);
	bool send_line(const std::string &line); // '\n' 을 붙여 보낸다
	/** 정확히 len 바이트를 받는다. 끊기거나 타임아웃이면 false. */
	bool recv_exact(void *data, size_t len);
	/** >0 받은 바이트 수, 0 상대가 닫음, -1 오류, -2 타임아웃 */
	int recv_some(void *data, size_t len);
	void set_recv_timeout(int ms);
	void set_nodelay();
	/** connect 전에 부르면 받기 버퍼 크기를 정한다 (큰 키프레임이 몰려도 폰 쪽 쓰기가 막히지 않게). */
	void set_recv_buffer(int bytes) { recv_buffer_ = bytes; }
	/** 다른 스레드에서 막혀 있는 recv를 깨운다. */
	void shutdown();
	void close();
	bool valid() const;

private:
	intptr_t fd_ = -1;
	int recv_buffer_ = 0;
};

} // namespace lensbridge
