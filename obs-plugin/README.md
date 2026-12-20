# LensBridge OBS 플러그인

폰의 LensBridge 앱에 adb로 접속해 HEVC/H.264 스트림을 받아 OBS 비동기 비디오 소스로 내보낸다.

## 동작 순서

1. `adb devices -l` 로 폰 선택 → 앱 설치 여부 확인 (`pm path app.lensbridge`)
2. `adb forward tcp:27183 localabstract:lensbridge`
3. control 채널 접속 → `hello` → `capabilities` 수신. 응답이 없으면 `am start` 로 앱을 띄우고 재시도
4. `start` 전송 → video 채널 접속 → FFmpeg 디코딩 → `obs_source_output_video`
5. 설정이 바뀌면 세션을 끊고 새 설정으로 다시 연결

OBS 쪽 버퍼링은 끈다(`obs_source_set_async_unbuffered`). 실제 적용된 안정화 모드는 OBS 로그에 남는다.

## 빌드

### 단위 테스트만 (OBS 불필요)

```bash
cmake -S . -B build -DLENSBRIDGE_BUILD_PLUGIN=OFF
cmake --build build && ctest --test-dir build
```

### 플러그인

[obs-plugintemplate](https://github.com/obsproject/obs-plugintemplate) 의 `.deps` (obs-studio + obs-deps) 를 쓰는 것이 가장 쉽다.

**Windows: CI 방식 (권장)**

`.github/scripts/build-windows.ps1` 이 하는 일: OBS 소스(같은 태그)의 `libobs` 헤더 + 공식 배포판 `obs.dll` 에서 만든 `obs.lib`
+ 그 OBS가 쓰는 obs-deps(FFmpeg)로 빌드하고, 플러그인이 요구하는 DLL이 배포판에 모두 있는지 검사한 뒤 adb를 동봉한다.
로컬에서도 VS 2022 + `gh` CLI가 있으면 `$env:OBS_VERSION='33.0.3'; ./.github/scripts/build-windows.ps1` 로 똑같이 돌릴 수 있다.

**Windows: obs-studio를 직접 빌드한 경우**

```powershell
cmake -S . -B build -G "Visual Studio 17 2022" -A x64 `
  -DCMAKE_PREFIX_PATH="C:/obs-studio/build_x64/libobs;C:/obs-deps" `
  -DFFMPEG_ROOT="C:/obs-deps"
cmake --build build --config RelWithDebInfo
cmake --install build --config RelWithDebInfo --prefix "C:/Program Files/obs-studio"
```

**Linux**

```bash
sudo apt install libobs-dev libavcodec-dev libavutil-dev pkg-config
cmake -S . -B build && cmake --build build
sudo cmake --install build --prefix /usr
```

## TODO

- [ ] 하드웨어 디코딩 (D3D11VA / NVDEC / VideoToolbox)
- [ ] capabilities 로 해상도·fps 선택지 동적 생성
- [ ] 시계 동기화(ping/pong)로 PTS → OBS 시계 오프셋 정밀 추정
- [ ] 폰 마이크 오디오 채널
- [ ] adb 버전 충돌 감지 (다른 도구의 adb 서버와 버전이 다르면 경고)
- [x] Windows 빌드 + adb 동봉 (CI)
