cmake_minimum_required(VERSION 3.22)
project(lensbridge VERSION 0.1.0 LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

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
  # obs-studio 빌드/설치 트리 또는 obs-plugintemplate의 .deps 가 CMAKE_PREFIX_PATH 에 있어야 한다
  find_package(libobs REQUIRED)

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

  add_library(lensbridge MODULE
    src/plugin-main.cpp
    src/lensbridge-source.cpp
    src/decoder.cpp
    src/net.cpp
    src/adb.cpp)
  target_compile_definitions(lensbridge PRIVATE LENSBRIDGE_VERSION="${PROJECT_VERSION}")
  target_link_libraries(lensbridge PRIVATE OBS::libobs lensbridge_ffmpeg)
  if(WIN32)
    target_link_libraries(lensbridge PRIVATE ws2_32)
    target_compile_definitions(lensbridge PRIVATE NOMINMAX _CRT_SECURE_NO_WARNINGS)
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
