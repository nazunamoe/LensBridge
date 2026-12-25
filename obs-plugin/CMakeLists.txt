cmake_minimum_required(VERSION 3.22)
project(lensbridge VERSION 0.1.0 LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# 소스에 한글 문자열이 있으므로 MSVC는 UTF-8로 읽게 한다
if(MSVC)
  add_compile_options(/utf-8)
endif()

option(LENSBRIDGE_BUILD_TESTS "프로토콜 단위 테스트 빌드 (OBS 불필요)" ON)
option(LENSBRIDGE_BUILD_PLUGIN "OBS 플러그인 빌드 (libobs, FFmpeg 필요)" ON)

# ---------------------------------------------------------------- 테스트
if(LENSBRIDGE_BUILD_TESTS)
  enable_testing()
  add_executable(lensbridge_protocol_test tests/protocol_test.cpp src/adb.cpp)
  target_include_directories(lensbridge_protocol_test PRIVATE src)
  add_test(NAME protocol COMMAND lensbridge_protocol_test)
endif()

# ---------------------------------------------------------------- 플러그인
if(LENSBRIDGE_BUILD_PLUGIN)
  # libobs 찾기, 두 가지 방법:
  #  1) LIBOBS_INCLUDE_DIR + LIBOBS_LIB 직접 지정 (CI의 Windows 빌드: OBS 소스 헤더 + obs.dll에서 만든 import lib)
  #  2) find_package(libobs) — obs-studio 빌드 트리, obs-plugintemplate .deps, 리눅스 libobs-dev
  set(LIBOBS_INCLUDE_DIR "" CACHE PATH "obs-studio/libobs 헤더 경로 (선택)")
  set(LIBOBS_LIB "" CACHE FILEPATH "obs.lib / libobs.so 경로 (선택)")
  set(LENSBRIDGE_EXTRA_INCLUDE "" CACHE PATH "obsconfig.h 같은 생성 헤더 경로 (선택)")
  if(LIBOBS_INCLUDE_DIR AND LIBOBS_LIB)
    add_library(lensbridge_libobs INTERFACE)
    target_include_directories(lensbridge_libobs INTERFACE "${LIBOBS_INCLUDE_DIR}")
    if(LENSBRIDGE_EXTRA_INCLUDE)
      target_include_directories(lensbridge_libobs INTERFACE "${LENSBRIDGE_EXTRA_INCLUDE}")
    endif()
    target_link_libraries(lensbridge_libobs INTERFACE "${LIBOBS_LIB}")
    add_library(OBS::libobs ALIAS lensbridge_libobs)
  else()
    find_package(libobs REQUIRED)
  endif()

  # FFmpeg: Windows는 obs-deps 의 FFmpeg(헤더+import lib)를 FFMPEG_ROOT 로 지정,
  # macOS/Linux는 pkg-config.
  if(WIN32)
    set(FFMPEG_ROOT "" CACHE PATH "FFmpeg 루트 (include/, lib/ 포함; obs-deps 사용 권장)")
    if(NOT FFMPEG_ROOT)
      message(FATAL_ERROR "FFMPEG_ROOT 를 지정하세요 (예: -DFFMPEG_ROOT=C:/obs-deps)")
    endif()
    add_library(lensbridge_ffmpeg INTERFACE)
    target_include_directories(lensbridge_ffmpeg INTERFACE "${FFMPEG_ROOT}/include")
    target_link_libraries(lensbridge_ffmpeg INTERFACE
      "${FFMPEG_ROOT}/lib/avcodec.lib" "${FFMPEG_ROOT}/lib/avutil.lib")
  else()
    find_package(PkgConfig REQUIRED)
    pkg_check_modules(FFMPEG REQUIRED IMPORTED_TARGET libavcodec libavutil)
    add_library(lensbridge_ffmpeg INTERFACE)
    target_link_libraries(lensbridge_ffmpeg INTERFACE PkgConfig::FFMPEG)
  endif()

  # 도움말 창: OBS에 들어 있는 Qt를 그대로 쓴다 (Windows는 CMAKE_PREFIX_PATH 로 obs-deps 의 Qt6 지정)
  find_package(Qt6 REQUIRED COMPONENTS Widgets)

  add_library(lensbridge MODULE
    src/plugin-main.cpp
    src/lensbridge-source.cpp
    src/help-window.cpp
    src/diag-log.cpp
    src/decoder.cpp
    src/net.cpp
    src/adb.cpp)
  # 태그 배포 때는 CI가 태그 버전(예: 0.2.0)을 넘긴다. OBS 로그의 "plugin loaded (version …)" 에 찍힌다.
  set(LENSBRIDGE_VERSION_STRING "${PROJECT_VERSION}" CACHE STRING "플러그인 버전 문자열")
  target_compile_definitions(lensbridge PRIVATE LENSBRIDGE_VERSION="${LENSBRIDGE_VERSION_STRING}")
  target_link_libraries(lensbridge PRIVATE OBS::libobs lensbridge_ffmpeg Qt6::Widgets)
  if(WIN32)
    target_link_libraries(lensbridge PRIVATE ws2_32 user32 advapi32)
    target_compile_definitions(lensbridge PRIVATE NOMINMAX _CRT_SECURE_NO_WARNINGS __STDC_CONSTANT_MACROS)
  endif()
  set_target_properties(lensbridge PROPERTIES PREFIX "")

  # 설치 레이아웃: <prefix>/obs-plugins/64bit/lensbridge.(dll|so), <prefix>/data/obs-plugins/lensbridge/locale
  if(WIN32)
    install(TARGETS lensbridge LIBRARY DESTINATION obs-plugins/64bit RUNTIME DESTINATION obs-plugins/64bit)
    install(DIRECTORY data/ DESTINATION data/obs-plugins/lensbridge)
  elseif(APPLE)
    install(TARGETS lensbridge LIBRARY DESTINATION lensbridge.plugin/Contents/MacOS)
    install(DIRECTORY data/ DESTINATION lensbridge.plugin/Contents/Resources)
  else()
    install(TARGETS lensbridge LIBRARY DESTINATION lib/obs-plugins)
    install(DIRECTORY data/ DESTINATION share/obs/obs-plugins/lensbridge)
  endif()
endif()
