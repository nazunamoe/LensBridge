# LensBridge 전송 프로토콜 v1

폰 앱이 abstract 유닉스 소켓 `localabstract:lensbridge` 를 열고, PC는
`adb forward tcp:<포트> localabstract:lensbridge` 로 연결한다. 기본 포트는 `27183`.

## 채널 구분

PC는 채널마다 **별도 TCP 연결**을 맺고, 연결 직후 1바이트로 채널 종류를 보낸다.

| 첫 바이트 | 채널 | 방향 | 형식 |
| --- | --- | --- | --- |
| `C` (0x43) | control | 양방향 | UTF-8 JSON, 한 줄에 메시지 하나 (`\n` 구분) |
| `V` (0x56) | video | 폰 → PC | 바이너리 패킷 (아래) |
| `M` (0x4D) | meta | 폰 → PC | UTF-8 JSON 줄 |
| `A` (0x41) | audio | 폰 → PC | 바이너리 패킷 (영상과 같은 12바이트 헤더 + PCM) |

control 채널이 먼저 연결돼야 하며, control이 끊기면 폰은 세션을 정리한다.
`V` 채널은 `start` 메시지 전후 어느 때나 연결해도 된다. 연결 시점 이후의 첫 패킷은
항상 config 패킷이고, 그다음은 키프레임이다.

## 비디오 패킷

```
 0               8              12
 +---------------+--------------+------------------+
 | pts_flags u64 | size u32     | payload[size]    |
 +---------------+--------------+------------------+
 빅엔디언
 pts_flags bit 63 = CONFIG   (VPS/SPS/PPS 등 코덱 설정, pts 무의미)
           bit 62 = KEYFRAME
           bit 0..61 = PTS (마이크로초, 카메라 SENSOR_TIMESTAMP 기준)
```

payload는 MediaCodec 출력 그대로의 **Annex-B** 바이트열(시작 코드 포함)이다.

## 오디오 패킷 (폰 마이크)

영상과 같은 12바이트 헤더(플래그 없음) + **PCM s16le, 48 kHz, 모노**, 10 ms(480샘플, 960바이트)씩.
PTS는 덩어리 첫 샘플의 녹음 시각으로, 영상과 같은 시계다 (`AudioRecord.getTimestamp(TIMEBASE_BOOTTIME)`).
압축하지 않는다: 96 KB/s 라 USB에 부담이 없고 인코더 지연이 없다.

- PC가 `A` 채널을 열 때만 폰이 마이크를 켠다 (OBS 속성 "폰 마이크"). control이 끊기면 마이크도 끈다.
- 폰은 control로 `{"type":"audio","running":true,"sampleRate":48000,"channels":1,"format":"s16le"}` 를 보낸다.
  권한이 없거나 마이크를 못 열면 `running:false` + `reason` (`permission` | `open`) 과 `notice`.
- `capabilities.audio` = `{"permission":bool,"sampleRate":48000,"channels":1,"format":"s16le"}`.
- OBS 플러그인은 소리 PTS를 **영상이 정한 기준점**으로 OBS 시계에 옮긴다. 영상은 버퍼 없이 도착 즉시 보여 주므로,
  소리 타임스탬프가 영상 지연만큼 뒤로 잡혀 OBS가 그만큼 늦게 내보낸다 → 입 모양과 소리가 맞는다.

## control 메시지

### PC → 폰

```json
{"type":"hello","version":1,"client":"obs-plugin/0.1"}
{"type":"start","cameraId":"0","width":1920,"height":1080,"fps":60,
 "codec":"hevc","bitrateKbps":30000,"stabilization":"preview","hdr":false,
 "color":"bt709","range":"limited","zoom":1.0,"physicalCameraId":null,
 "controls":{"wb":"auto","ev":0.0,"manual":false,"iso":400,"shutter":60}}
{"type":"stop"}
{"type":"requestKeyframe"}
{"type":"setBitrate","bitrateKbps":20000}
{"type":"reconfigure","cameraId":"0","physicalCameraId":"","zoom":1.0,"width":3840,"height":2160,"fps":30,
 "codec":"h264","bitrateKbps":50000,"stabilization":"video","oisWithEis":true,"hdr":false}
{"type":"setZoom","zoom":0.6}
{"type":"ping","t":123456789}
{"type":"getLogs","epoch":1734650000000,"after":42}
{"type":"setFocus","x":0.5,"y":0.4,"lock":false}
{"type":"setAeAfLock","lock":true}
{"type":"setAeAfLock","toggle":true}
{"type":"resetFocus"}
{"type":"latency","ms":62}
{"type":"setControls","wb":"lock"}
{"type":"setControls","manual":true,"iso":400,"shutter":60}
{"type":"setControls","torch":true}
```

`stabilization`: `off` | `ois` | `preview` | `video`

색:
- `color`: `bt709` (SDR) | `hlg` (BT.2020 HLG) | `pq` (BT.2020 PQ, HDR10). HDR은 10비트 HEVC에서만 된다.
  `color` 가 없고 `hdr:true` 면 `hlg` 로 본다 (예전 플러그인). `hdr` 는 `color != bt709` 와 같다.
- `range`: `limited` | `full`. HDR에서는 항상 `limited`.
- **폰 설정 화면에서 색을 직접 고르면 폰 값이 이긴다.** `started.applied` 의 `color`·`range` 가 실제로 쓴 값이다.
- 렌즈·코덱이 그 색을 못 내거나 카메라가 거부하면 폰은 송출을 끊지 않고 `bt709` 로 보내고 `notice` 로 이유를 알린다.
- OBS 플러그인은 요청한 색이 아니라 **영상에 표시된 색**(SPS VUI)으로 화면을 만든다. 인코더가 범위 표시를 잘못하는
  폰은 OBS 속성 "색 범위 읽기" 로 바로잡는다.
- 카메라별로 낼 수 있는 색: `capabilities.cameras[].colorModes` (`["bt709","hlg","pq"]`), 스칼라 값 `hlg`·`pq`.

`latency`: PC가 잰 센서→OBS 평균 지연. `capabilities.pcLatency` 가 true일 때만 5초마다 보내고, 폰 화면 정보 표시에 쓴다.

렌즈 선택:
- `zoom`: 줌 배율. 논리 카메라는 배율에 따라 광각·메인·망원을 스스로 바꾼다 (`CONTROL_ZOOM_RATIO`, API 30+;
  그 아래는 크롭 디지털 줌, 1배 미만 불가). `setZoom` 으로 스트리밍 중 세션을 끊지 않고 바꾼다.
- `physicalCameraId`: 논리 카메라 `cameraId` 안의 물리 렌즈로 고정 (`OutputConfiguration.setPhysicalCameraId`).
  기기가 거부하면 고정 없이 다시 열고 `notice` 로 알린다. 고정 중에는 줌을 바꾸지 않는다.
  `physicalCameraId` 가 `cameraId` 에 속한 렌즈가 아니면(다른 폰에서 고른 렌즈 등) 다른 카메라를 찾지 않고
  `cameraId` 를 자동 렌즈로 열며 `notice` 로 알린다.

### 폰 → PC

```json
{"type":"capabilities","protocol":1,"device":{...},"app":{"versionName":"0.1.0+abc1234","versionCode":57,"logEpoch":1734650000000},"cameras":[...],"encoders":[...]}
{"type":"started","applied":{"cameraId":"0","width":1920,"height":1080,"fps":60,
 "codec":"hevc","stabilization":"preview","hdr":false}}
{"type":"stabilization","ois":true,"videoMode":"preview"}
{"type":"status","thermal":0,"battery":87,"charging":true,"bitrateKbps":30000}
{"type":"lens","cameraId":"0","activePhysicalId":"2","fixed":false,"zoom":0.6}
{"type":"notice","message":"..."}
{"type":"pong","t":123456789,"deviceUs":987654321}
{"type":"error","message":"..."}
{"type":"stopped"}
{"type":"logs","epoch":1734650000000,"lines":[{"seq":43,"line":"LB.Session: 송출 시작 요청 ..."}]}
{"type":"log","epoch":1734650000000,"seq":44,"line":"LB.Camera: 카메라 0 열림 (210ms)"}
{"type":"focus","locked":true,"x":0.5,"y":0.4}
{"type":"video","width":1920,"height":1080,"fps":30,"bitrateKbps":15000}
{"type":"controls","wb":"auto","ev":0.0,"manual":false,"iso":400,"shutter":60,"torch":false}
```

초점·노출: `setFocus` 의 x·y는 출력 영상 기준 0~1. 그 지점에 초점을 한 번 맞춘 뒤 그 지점 기준 연속 AF·노출을 이어 가고,
`lock` 이면 초점을 그 자리에 두고 노출이 자리 잡으면 고정한다(AE_LOCK). `setAeAfLock` 은 지금 상태 그대로 고정·해제,
`resetFocus` 는 화면 전체 자동으로 되돌린다. 폰은 바뀔 때마다 `focus` 로 알린다(x·y가 없으면 자동).
렌즈를 바꾸거나 카메라를 다시 열어도 지점·고정을 이어 간다 (고정은 새 렌즈의 노출이 자리 잡은 뒤).

렌즈·줌은 PC와 폰 양쪽에서 바꿀 수 있고 마지막에 바꾼 쪽이 이긴다. PC는 `lens` 로 받은 값을 기억해 두었다가
`reconfigure` 와 다시 연결할 때의 `start` 에 그대로 넣는다 (OBS에서 렌즈·줌을 직접 바꿨을 때만 OBS 값을 보낸다).

`video`: 지금 해상도·FPS와 사용자가 정한 비트레이트(발열로 낮추기 전 값). `started` 뒤와 비트레이트가 바뀔 때마다 온다.
PC는 렌즈·줌처럼 기억해 두고 `reconfigure`·`start` 에 넣는다.

화면 조정 (`capabilities.imageControls` 가 true일 때):
- `wb`: `auto` | `lock`(자동으로 맞춘 지금 색을 붙잡음, AWB_LOCK) | `incandescent` | `fluorescent` | `daylight` | `cloudy`.
- `ev`: 노출 보정(EV). 카메라의 가장 가까운 단계로 적용한다. 수동 노출 중에는 쓰지 않는다.
- `manual`: 수동 노출(AE_MODE_OFF). `iso`, `shutter`(1/n초의 n). 한 프레임보다 긴 셔터는 쓰지 않는다.
  `manual` 만 켜고 `iso`·`shutter` 를 안 보내면 폰이 자동 노출이 쓰던 값에 맞춰 정한다.
- `torch`: 플래시를 계속 켠다. `start` 에서는 무시하고 항상 꺼진 채 시작한다. 발열 단계가 SEVERE 이상이면 폰이 끈다.
- `setControls` 에는 바꿀 항목만 넣는다. 폰은 받을 때마다, 폰에서 바꿀 때마다, 카메라를 새로 열 때마다 `controls` 로
  실제 값을 알린다. 렌즈·줌처럼 마지막에 바꾼 쪽이 이긴다. `reconfigure` 는 이 값을 건드리지 않는다.
- 카메라별 지원 범위: `capabilities.cameras[]` 의 `wbModes`(쉼표로 이은 문자열), `evMin`·`evMax`·`evStep`,
  `manualExposure`, `isoMin`·`isoMax`, `flash`. 물리 렌즈를 고정해도 논리 카메라의 값을 본다.

재구성: `capabilities.liveReconfig` 가 true면 PC는 해상도·FPS·비트레이트·안정화·HDR이 바뀔 때 다시 연결하지 않고
`reconfigure` 를 보낸다. 폰은 비트레이트만 바뀌었으면 바로 적용하고, 나머지는 연결을 유지한 채 인코더·카메라만 새로 만든다
(새 SPS/PPS → 키프레임 순서로 보내고, 첫 프레임이 나오면 `started` 를 다시 보낸다). 코덱을 바꾸려면 다시 연결한다.

진단 로그: 폰 앱은 최근 로그 300줄을 메모리에 둔다. `epoch` 는 앱 프로세스가 시작된 시각(ms)으로,
바뀌면 줄 번호(`seq`)가 1부터 다시 시작한다. PC는 연결할 때 지난번에 받은 `epoch`·`seq` 를 `getLogs` 로
보내 끊겨 있던 동안의 로그를 받고(`logs`), 그 뒤로는 한 줄씩(`log`) 받는다.

연결 감시: PC는 2초마다 `ping` 을 보내고 8초 동안 `pong` 이 없으면 다시 연결한다. 영상은 평소 8초,
시작·렌즈 전환 중(`started`·`lens` 를 받기 전)과 `notice` 를 받은 뒤(폰이 스스로 복구 중일 수 있음)에는
20초 동안 오지 않으면 다시 연결한다.

`stabilization`, `lens` 메시지는 첫 `CaptureResult` 와, 적용 값이 바뀔 때마다 보낸다.
`lens.activePhysicalId` 는 `LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID` (지금 실제로 찍고 있는 렌즈).
요청한 모드가 아니라 **실제로 적용된 모드**다.

### capabilities.cameras[] 항목

```json
{
  "id": "0",
  "facing": "back",
  "logical": true,
  "physicalIds": ["2","3","4"],
  "ois": true,
  "videoStabilization": ["off","on","preview"],
  "fpsRanges": [[15,30],[30,30],[60,60]],
  "sizes": [[3840,2160],[1920,1080]],
  "tenBit": true,
  "zoomRange": [0.6, 10.0], "zoomMin": 0.6, "zoomMax": 10.0,
  "timestampSource": "realtime",
  "focalLengths": [6.7], "focalLength": 6.7,
  "fovH": 84.5, "focal35": 24,   // 16:9 영상 가로 화각(°), 35mm 환산 초점거리 (센서 크기를 알 때만)
  "oisSamples": false
}
```

## meta 채널

프레임마다 한 줄:

```json
{"type":"frame","ptsUs":123456,"exposureNs":8000000,"rollingShutterSkewNs":12000000,
 "ois":1,"videoStab":2,"zoom":1.0,"physicalId":"4"}
```

Phase 3에서 `{"type":"gyro","samples":[[tUs,x,y,z],...]}`, `{"type":"oisSamples",...}` 추가 예정.

## 시계 동기화와 지연 측정

PC는 `ping` 에 자기 시각 `t`(µs)를 넣어 보내고, 폰은 같은 `t` 와 자신의 시각 `deviceUs`
(`SystemClock.elapsedRealtimeNanos()/1000`)를 돌려준다. 카메라 타임스탬프 소스가 REALTIME이면 영상 PTS와 같은 시계다.

- 오프셋 = `deviceUs − (t + RTT/2)`. 최근 30개 표본 중 **RTT가 가장 짧은 표본**을 쓴다 (오차 ≤ RTT/2).
- 지연 = (PC가 프레임을 OBS에 넘긴 시각) − (센서가 찍은 시각 = PTS − 오프셋). 인코딩 + USB + 디코딩이 모두 들어간다.
- OBS 상태 줄에 `지연 48 ms (41~63)` (최근 120프레임 평균·최소·최대), OBS 로그에 30초마다 기록한다.
- `tools/lb_receive.py` 는 디코딩 전(수신 시점)까지의 지연을 1초마다 보여 준다. 안정화 모드별 비교에 쓴다.
- 값이 0 미만이거나 5초를 넘으면 그 카메라의 타임스탬프 기준이 다른 것으로 보고 재지 않는다.

## 송출 중 렌즈 전환

`capabilities.liveLens == true`인 경우 제어 채널에서 아래 요청을 보낸다.
기존 영상 소켓과 인코더는 유지된다. 구버전 앱은 기존 재연결 방식을 사용한다.

```json
{"type":"setLens","cameraId":"0","physicalCameraId":"2","zoom":1.0}
{"type":"setLens","cameraId":"0","physicalCameraId":"","zoom":1.0}
```

빈 물리 ID는 자동 렌즈로 복귀한다. 카메라 전환 중에는 프레임이 잠시 멈출 수 있다.
첫 캡처 결과에서 실제 렌즈를 확인해 lens 및 started 메시지를 보낸다.
고정 실패 시 notice와 함께 자동 모드로 돌아가며, 전환 실패 시 마지막 정상 설정으로 한 번 복구를 시도한다.

## 보안

- **폰 쪽 접속 제한**: `localabstract:lensbridge` 는 이름만 알면 폰의 다른 앱도 접속할 수 있는 소켓이다.
  앱은 접속한 쪽의 uid를 확인해 adbd(shell, 2000)·root(0)·앱 자신만 받는다. 다른 앱은 카메라 영상을 받거나
  control 메시지를 보낼 수 없다.
- **입력 검사**: 폰은 PC가 보낸 값을 그대로 쓰지 않는다. control 한 줄은 64 KB까지, 카메라 ID는 `[A-Za-z0-9_.-]{1,32}`,
  해상도 64–8192(짝수), FPS 1–240, 비트레이트 500–200000 kbps, 코덱은 h264/hevc, 줌·초점 좌표는 유한한 값만 받는다.
  PC는 영상 패킷 32 MB, control 한 줄 1 MB까지 받고, 폰이 보낸 로그·알림은 제어 문자를 지우고 길이를 잘라 기록한다.
- **PC 쪽**: `adb forward` 는 127.0.0.1에만 열린다. 같은 PC에서 도는 다른 프로그램은 그 포트에 접속할 수 있으므로
  PC 자체는 믿을 수 있다고 가정한다.
- **서명**: 디버그 APK는 저장소에 공개된 디버그 키로 서명한다 (개발용, 지우지 않고 업데이트하려고 고정).
  배포용 APK는 저장소 시크릿에만 있는 키로 서명하고 디버깅을 끈다 (`.github/workflows/android.yml`).
  디버그 키로 서명한 앱 위에 배포용 앱을 설치하려면 한 번 지우고 설치해야 한다.
