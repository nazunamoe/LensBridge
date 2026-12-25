# LensBridge

[![Android](https://github.com/nazunamoe/LensBridge/actions/workflows/android.yml/badge.svg)](https://github.com/nazunamoe/LensBridge/actions/workflows/android.yml)
[![OBS plugin & tools](https://github.com/nazunamoe/LensBridge/actions/workflows/obs-plugin.yml/badge.svg)](https://github.com/nazunamoe/LensBridge/actions/workflows/obs-plugin.yml)

안드로이드 폰 카메라를 **USB 디버깅(ADB)** 으로 OBS에 연결하는 개인용 카메라 앱.
DroidCam이 쓰지 않는 **OIS / EIS(손떨림 보정)** 를 켜고, 폰 하드웨어 인코더로 만든
고비트레이트 HEVC 영상을 OBS 소스로 바로 가져오는 것이 목표다.

> 상태: **초안(Phase 0~1)**. 구조와 프로토콜을 잡은 단계이며 실기기 검증 전이다.

## 구성

```
LensBridge/
├── android/      폰 앱 (Kotlin, Camera2, MediaCodec)
├── obs-plugin/   OBS 소스 플러그인 (C++17, libobs, FFmpeg)
├── tools/        검증용 PC 수신기 (Python, OBS 없이 스트림 확인)
└── docs/         프로토콜 명세
```

```
[폰] Camera2 ──surface──▶ MediaCodec(HEVC) ──▶ LocalServerSocket "lensbridge"
                                                  │  adb forward tcp:27183 localabstract:lensbridge
[PC] OBS 플러그인 ◀── TCP 127.0.0.1:27183 ◀───────┘
       └─ FFmpeg 디코드 ─▶ obs_source_output_video
```

## 안정화 모드

| 모드 | 값 | 내용 |
| --- | --- | --- |
| 끔 | `off` | 삼각대·짐벌용. 지연·크롭 없음 |
| OIS만 | `ois` | `LENS_OPTICAL_STABILIZATION_MODE_ON` |
| OIS + 프리뷰 EIS | `preview` | Android 13+, `CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION` |
| OIS + 비디오 EIS | `video` | `CONTROL_VIDEO_STABILIZATION_MODE_ON` (지연 증가) |

기기가 지원하지 않는 모드는 자동으로 한 단계 낮춰 적용하고, 실제 적용 결과(`CaptureResult`)를
제어 채널로 PC에 알려 준다.

## 배포 (GitHub Release)

```bash
git tag v0.2.0 && git push origin v0.2.0      # 미리보기 배포는 v0.3.0-beta1 처럼
```

태그를 push하면 `Release` 워크플로가 APK, Windows 설치기·zip, Linux 플러그인을 빌드해 **Releases** 페이지에 올린다
(SHA256SUMS 포함). Actions 탭에서 `Release` → Run workflow 로 태그 이름만 넣어 돌려도 된다.
APK는 저장소 시크릿 `LB_RELEASE_KEYSTORE_BASE64`, `LB_RELEASE_STORE_PASSWORD`, `LB_RELEASE_KEY_ALIAS`,
`LB_RELEASE_KEY_PASSWORD` 가 있으면 배포용 키로 서명되고, 없으면 디버그 서명 APK가 `-debug` 이름으로 올라간다.

## 빌드 결과 받기 (GitHub Actions)

`main`에 push하면 자동으로 빌드된다. **Actions 탭 → 최신 실행 → Artifacts** 에서 받는다.

| 워크플로 | 산출물 | 내용 |
| --- | --- | --- |
| Android | `LensBridge-debug-apk` | 폰에 바로 설치할 디버그 APK, `lint-report` |
| OBS plugin & tools | `LensBridge-OBS-Windows-Setup` | **Windows 설치기** `LensBridge-OBS-<버전>-Setup.exe` (권장) |
| OBS plugin & tools | `LensBridge-OBS-33.0.3-Windows-x64` | **Windows 설치용**: `lensbridge.dll` + 로케일 + adb 동봉, `설치방법.txt` |
| OBS plugin & tools | `lensbridge-obs-plugin-linux` | Linux용 `lensbridge.so` + 로케일 |

### Windows OBS에 설치

**설치기(권장):** `LensBridge-OBS-Windows-Setup` 의 `Setup.exe` 실행 → OBS 설치 폴더를 자동으로 찾아 설치한다.
제거는 Windows 설정 → 앱에서 "LensBridge for OBS". 서명되지 않은 exe라 SmartScreen 경고가 뜨면 "추가 정보 → 실행".

**수동(zip):**

1. Actions에서 `LensBridge-OBS-…-Windows-x64` 를 받아 압축을 푼다.
2. OBS를 끄고, 안의 `obs-plugins`, `data` 폴더를 OBS 설치 폴더(기본 `C:\Program Files\obs-studio`)에 덮어쓴다.
3. OBS → 소스 추가 → **LensBridge (안드로이드 USB 카메라)**.

adb는 플러그인에 들어 있으므로 따로 설치할 필요가 없다(속성의 adb 경로를 비워 두면 동봉 adb 사용).
OBS 33.0.3 기준으로 빌드하며, CI가 플러그인이 요구하는 DLL(`obs.dll`, FFmpeg)이 그 배포판에 모두 있는지 검사한다.
다른 OBS 메이저 버전에서는 `.github/workflows/obs-plugin.yml` 의 `OBS_VERSION` 을 바꿔 다시 빌드하면 된다.

## 빠른 시작 (Phase 0 검증)

1. Actions의 `LensBridge-debug-apk` 를 받아 설치하거나(`adb install app-debug.apk`) `android/` 를 Android Studio로 열어 설치하고, 앱을 한 번 실행해 카메라 권한을 허용한다.
2. PC에 platform-tools(adb)와 Python 3를 준비한다.
3. 폰을 USB로 연결하고 USB 디버깅을 켠 뒤:

```bash
python tools/lb_receive.py --probe                 # 카메라별 OIS/EIS 지원 목록만 출력
python tools/lb_receive.py --stab preview -o test.h265 --seconds 10
ffplay test.h265                                   # 흔들림 비교
```

`--stab off / ois / preview / video` 로 바꿔 가며 같은 동작을 찍어 비교하면 된다.
EIS를 켤 때 OIS를 같이 켤지 여부는 `--no-ois-with-eis` 로 비교한다(Camera2 문서는 둘 중 하나만 켜기를 권한다).

폰 없이 프로토콜만 시험하려면 가짜 기기를 쓴다:

```bash
python tools/fake_device.py --port 27183 &
python tools/lb_receive.py --no-adb --seconds 3 -o /tmp/fake.bin --meta /tmp/meta.jsonl
```

## OBS 플러그인 빌드

[obs-plugintemplate](https://github.com/obsproject/obs-plugintemplate) 방식의 CMake 프로젝트다.
자세한 내용은 [`obs-plugin/README.md`](obs-plugin/README.md).

## 로드맵

- [x] Phase 0: 기능 탐지 + 안정화 모드별 스트림 (Python 수신기로 확인)
- [ ] Phase 1: OBS 소스 플러그인 MVP (1080p60 HEVC, 자동 adb 연결)
- [x] Phase 2: 렌즈 전환·줌·초점·노출 원격 제어, 폰 미리보기, 폰 마이크(48 kHz), 지연 측정 표시
- [ ] Phase 2+: 4K30 / 10비트 HLG 실기기 검증
- [ ] Phase 3: PC측 자이로 보정 필터 (meta 채널의 자이로·OIS 샘플 사용)
- [ ] Phase 4: 와이파이 연결, 멀티 폰

설계 문서: Claude Docs "LensBridge — 안드로이드 고화질 OBS 카메라 앱 설계"

## 폰 설정 화면

미리보기 화면의 **설정** 버튼으로 연다. 바꾸는 즉시 저장되고 송출 중에도 적용된다.

| 묶음 | 설정 |
| --- | --- |
| 카메라 | 깜빡임 방지 (자동 / 60 Hz / 50 Hz / 끔) |
| 색 | 색 공간 (OBS 따름 / BT.709 / BT.2020 HLG / BT.2020 PQ), 색 범위 (OBS 따름 / Limited / Full) |
| 화면 | 미리보기 켜고 끄기, 자동으로 화면 가리기 (1·3·5·10분), 정보 표시, 상태 바 표시 |
| 진단 | 카메라 기능 보기, 진단 로그 공유·파일로 저장 |
| 앱 | 버전, 설정 초기화 |

색은 기본이 "OBS 설정 따름"이고, 폰에서 직접 고르면 폰 설정이 이긴다. HDR(HLG·PQ)은 10비트 카메라와 HEVC가 필요하며,
못 쓰는 조합이면 BT.709로 보내고 이유를 알려 준다. HDR로 녹화하려면 OBS 설정 → 고급에서 색상 형식 **P010**, 색 공간 **Rec. 2100**으로 맞춘다.

## 폰 미리보기와 렌즈 제어

새 APK와 OBS 플러그인을 함께 설치한다. OBS에서 송출을 시작하면 폰에 미리보기와 실제 렌즈 상태가 표시된다.
폰의 **렌즈 선택**에서 자동 카메라 또는 물리 렌즈를 선택한다. 줌 슬라이더는 자동 모드에서 동작한다.
폰에서 변경한 값은 현재 세션에 적용되고 재연결 시 OBS에 저장된 설정으로 시작한다.
구버전 OBS 설정에 표시 문구가 저장된 경우 장치와 렌즈를 다시 선택한다.

렌즈 전환 중 카메라가 다시 열리는 동안 잠시 화면이 멈출 수 있다.
미리보기와 송출을 동시에 지원하지 않는 구성에서는 송출을 우선하며 폰에 안내가 표시된다.
물리 렌즈 고정을 지원하지 않는 기기에서는 자동 모드와 줌을 사용한다.
가상 기기를 실행한 후 `python tools/test_live_lens.py`로 제어·영상 연결 유지 시나리오를 확인할 수 있다.

### 미리보기 위에서 영상 설정 바꾸기

OBS 연결 후 폰 미리보기 상단에서 해상도, 목표 FPS, 전송 화질(Mbps)을 누른다.
해상도는 16:9 녹화 모드 중 카메라와 인코더가 지원한다고 보고한 후보를 표시한다.
목록에서 해상도와 함께 적용할 FPS를 확인할 수 있다. 실제 FPS는 조명과 기기 상태에 따라 달라질 수 있다.
해상도·FPS 변경 시 같은 코덱으로 인코더를 다시 열기 때문에 영상이 잠시 멈출 수 있다.
설정 적용에 실패하면 직전 설정으로 한 번 복구를 시도한다.

화질은 폰에서 PC로 보내는 영상의 목표 비트레이트다. OBS 최종 방송 비트레이트는 별도로 설정한다.
화질만 바꿀 때는 인코더를 유지하고, 발열 제한 중에는 비트레이트를 높일 수 없다.
하단의 렌즈 버튼으로 카메라를 고르고 자동 모드에서는 배율 버튼이나 슬라이더로 줌을 조절한다.
위쪽 **조정** 버튼으로 화이트밸런스·밝기·수동 노출·플래시를 영상을 보면서 바꾼다. OBS 속성의 "화면 조정"과 서로 맞춰진다.
폰에서 바꾼 렌즈·줌은 1~2초 뒤 OBS 속성 창에도 반영되고, OBS에서 해상도·색 등을 바꾸거나 다시 연결해도 유지된다.
폰 송출 화면에서 고른 해상도·FPS·화질도 마찬가지로 OBS에 반영되고 유지된다.
