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
| `A` (0x41) | audio | 폰 → PC | (예약, Phase 2) |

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

## control 메시지

### PC → 폰

```json
{"type":"hello","version":1,"client":"obs-plugin/0.1"}
{"type":"start","cameraId":"0","width":1920,"height":1080,"fps":60,
 "codec":"hevc","bitrateKbps":30000,"stabilization":"preview","hdr":false}
{"type":"stop"}
{"type":"requestKeyframe"}
{"type":"setBitrate","bitrateKbps":20000}
{"type":"ping","t":123456789}
```

`stabilization`: `off` | `ois` | `preview` | `video`

### 폰 → PC

```json
{"type":"capabilities","protocol":1,"device":{...},"cameras":[...],"encoders":[...]}
{"type":"started","applied":{"cameraId":"0","width":1920,"height":1080,"fps":60,
 "codec":"hevc","stabilization":"preview","hdr":false}}
{"type":"stabilization","ois":true,"videoMode":"preview"}
{"type":"status","thermal":0,"battery":87,"charging":true,"bitrateKbps":30000}
{"type":"pong","t":123456789,"deviceUs":987654321}
{"type":"error","message":"..."}
{"type":"stopped"}
```

`stabilization` 메시지는 첫 `CaptureResult` 와, 적용 값이 바뀔 때마다 보낸다.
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
  "zoomRange": [0.6, 10.0],
  "timestampSource": "realtime",
  "focalLengths": [6.7],
  "oisSamples": false
}
```

## meta 채널

프레임마다 한 줄:

```json
{"type":"frame","ptsUs":123456,"exposureNs":8000000,"rollingShutterSkewNs":12000000,
 "ois":1,"videoStab":2,"zoom":1.0}
```

Phase 3에서 `{"type":"gyro","samples":[[tUs,x,y,z],...]}`, `{"type":"oisSamples",...}` 추가 예정.

## 시계 동기화

PC는 `ping` 에 자기 시간 `t` 를 넣어 보내고, 폰은 같은 `t` 와 자신의 PTS 시계
(`SystemClock.elapsedRealtimeNanos()/1000`, 카메라 타임스탬프 소스가 REALTIME일 때 PTS와 같은 기준)를
`deviceUs` 로 돌려준다. PC는 왕복 시간의 절반을 빼서 `PTS → PC 시계` 오프셋을 추정한다.
