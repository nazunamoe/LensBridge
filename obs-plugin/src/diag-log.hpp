// 진단 로그: 플러그인 로그와 몇 초마다 잰 수신·디코딩 상태를 메모리에 모아 두었다가 파일 하나로 저장한다.
#pragma once

#include <string>

namespace lensbridge {

/** 기록에 한 줄 넣는다. 어느 스레드에서 불러도 된다. 오래된 줄부터 지워진다. */
void diag_add(const std::string &line);
/** 저장할 때 가릴 글자 (폰 일련번호 등). */
void diag_mask(const std::string &secret);
/** blog + diag_add */
#if defined(__GNUC__)
__attribute__((format(printf, 2, 3)))
#endif
void diag_log(int level, const char *format, ...);
/** 저장 위치를 물어보고 파일로 쓴다. OBS UI 스레드에서만 부른다. */
void save_diag_log(const std::string &summary);

} // namespace lensbridge
