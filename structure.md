# STT Streaming Harness - Architecture & Lifecycle

## 1. Project Structure

```
streaming-harness/
├── src/main/java/com/stt/harness/
│   ├── StreamingHarnessApplication.java           # Spring Boot entry point
│   ├── config/
│   │   ├── AudioProperties.java                   # 오디오 설정 (16kHz, mono, LINEAR16)
│   │   ├── VendorProperties.java                  # 벤더별 API 키 & 설정
│   │   └── WebSocketConfig.java                   # /ws/audio, /ws/dashboard 엔드포인트 등록
│   ├── model/
│   │   ├── TranscriptionSegment.java              # record(start, end, speaker, text)
│   │   ├── TranscriptionSession.java              # record(sessionId, audioFile, duration, segments)
│   │   ├── WebSocketMessage.java                  # Server→Dashboard 메시지 (7종)
│   │   ├── ControlMessage.java                    # Dashboard→Server 제어 (START/STOP)
│   │   └── VendorResult.java                      # 벤더별 세션 결과 래퍼
│   ├── vendor/
│   │   ├── VendorAdapter.java                     # 공통 인터페이스
│   │   ├── soniox/SonioxAdapter.java              # Soniox WebSocket 클라이언트
│   │   ├── deepgram/DeepgramAdapter.java          # Deepgram Nova-3 WebSocket 클라이언트
│   │   ├── azure/AzureAdapter.java                # Azure ConversationTranscriber SDK
│   │   └── rtzr/                                  # RTZR STT + Deepgram 화자분리 합성
│   │       ├── RtzrDiartAdapter.java              # 오케스트레이터 (병렬 STT + 화자 병합)
│   │       ├── RtzrClient.java                    # RTZR WebSocket 클라이언트
│   │       ├── RtzrAuthManager.java               # RTZR OAuth 토큰 관리
│   │       ├── DeepgramSpeakerClient.java         # Deepgram 화자 전용 클라이언트
│   │       └── SpeakerMergeEngine.java            # RTZR 텍스트 + Deepgram 화자 라벨 병합
│   ├── audio/
│   │   └── AudioStreamDistributor.java            # Virtual Thread로 모든 어댑터에 오디오 분배
│   ├── session/
│   │   └── SessionManager.java                    # 세션 생명주기, 세그먼트 수집, JSON 출력
│   └── websocket/
│       ├── AudioWebSocketHandler.java             # /ws/audio (바이너리 오디오 + 제어 메시지)
│       └── DashboardWebSocketHandler.java         # /ws/dashboard (전사 결과 브로드캐스트)
├── src/main/resources/
│   ├── application.yml                            # 서버 & 벤더 설정
│   └── static/
│       ├── index.html                             # 4분할 대시보드 레이아웃
│       ├── css/style.css                          # 다크 테마 스타일
│       └── js/app.js                              # 마이크 캡처 & WebSocket 통신 & UI 렌더링
└── output/                                        # 세션 종료 시 생성되는 JSON 결과
    └── {session_id}_{vendor}.json
```

---

## 2. Audio Preprocessing (Client-Side)

현재 오디오 전처리는 **브라우저(클라이언트)**에서 수행된다.
`app.js`의 `downsample()` 함수가 담당하며, 서버는 변환된 바이너리를 그대로 벤더에 전달한다.

### 변환 파이프라인

```
① 마이크 입력 (아날로그 음성)
    │
    ▼
② getUserMedia() → MediaStream
    │  브라우저가 하드웨어 마이크 신호를 디지털로 캡처
    │  옵션: channelCount=1, echoCancellation=true, noiseSuppression=true
    │
    ▼
③ AudioContext → ScriptProcessor(bufferSize=4096)
    │  브라우저 네이티브 샘플레이트 (44.1kHz 또는 48kHz)
    │  onaudioprocess 이벤트 → Float32Array
    │  값 범위: -1.0 ~ +1.0 (정규화된 부동소수점)
    │
    ▼
④ downsample(Float32, 44100/48000, 16000) → Int16Array
    │
    │  두 가지 변환을 동시에 수행:
    │
    │  [리샘플링]  44.1kHz/48kHz → 16kHz
    │    ratio = fromRate / toRate (예: 48000/16000 = 3)
    │    3개 샘플당 1개만 선택 → 데이터량 1/3로 감소
    │
    │  [인코딩 변환]  Float32 → Int16 (LINEAR16)
    │    sample * 32767 → 반올림 → clamp(-32768, 32767)
    │    값 범위: -32768 ~ +32767 (16-bit 정수)
    │    바이트 크기: 샘플당 4bytes → 2bytes
    │
    ▼
⑤ audioWs.send(pcm16.buffer)
    │  Int16Array의 ArrayBuffer를 Binary WebSocket 프레임으로 전송
    │  청크 크기: ~200ms 분량 ≈ 6,400 bytes (16000 × 2bytes × 0.2sec)
    │
    ▼
⑥ Server (AudioWebSocketHandler)
    │  byte[] 그대로 수신 → 추가 변환 없음
    │
    ▼
⑦ AudioStreamDistributor → 각 벤더 어댑터에 원본 byte[] 분배
```

### 클라이언트 vs 서버 전처리 비교

현재 구조는 **클라이언트 전처리**이며, 이 프로젝트에서는 적합한 선택이다.

| 기준 | Client-Side (현재) | Server-Side |
|------|-------------------|-------------|
| **서버 부하** | 서버는 바이너리 패스스루만 수행, 부하 최소 | 클라이언트 수 × 리샘플링 연산이 서버에 집중 |
| **네트워크 대역폭** | 16kHz로 줄인 후 전송 → **트래픽 1/3~1/6** | 48kHz Float32 원본 전송 → 대역폭 낭비 |
| **레이턴시** | 변환 후 바로 전송 → 낮은 지연 | 서버 수신 → 변환 → 벤더 전달 (추가 hop) |
| **구현 복잡도** | WebAudio API로 간단 | Java AudioSystem 또는 외부 라이브러리 필요 |
| **확장성** | 클라이언트 수 늘어도 서버 무관 | 동시 사용자 증가 시 CPU 병목 |
| **일관성 제어** | 브라우저/OS마다 미세한 차이 가능 | 서버에서 균일한 품질 보장 가능 |
| **유연성** | 벤더별 다른 포맷 요구 시 대응 어려움 | 벤더마다 다른 포맷으로 변환 가능 |

**결론: 클라이언트 전처리가 유리한 이유**

이 프로젝트는 **모든 벤더가 동일한 포맷(16kHz mono LINEAR16)**을 요구하므로,
클라이언트에서 한 번 변환하면 서버는 단순 분배만 하면 된다.
서버에서 전처리할 경우 48kHz Float32 원본이 네트워크를 타게 되어
대역폭이 약 6배 증가하고(2bytes×16k vs 4bytes×48k), 서버에 불필요한 연산 부하가 생긴다.

> **서버 전처리가 나은 경우:** 벤더마다 요구 포맷이 다르거나(예: 8kHz, Opus 코덱 등),
> 오디오 전처리에 노이즈 제거/AGC 같은 고급 DSP가 필요하거나,
> 브라우저 환경이 아닌 다양한 클라이언트(모바일 앱, IoT 등)를 지원해야 할 때.

---

## 3. Audio Data Flow (End-to-End)

```
Browser (Microphone)
    │
    │  getUserMedia() → AudioContext → ScriptProcessor(4096)
    │  Float32 → downsample → Int16 PCM (16kHz mono)
    │
    ▼
/ws/audio  [Binary WebSocket]
    │
    │  AudioWebSocketHandler.handleBinaryMessage()
    │
    ▼
AudioStreamDistributor.distribute(audioData)
    │
    │  Virtual Thread per adapter (Java 21)
    │
    ├──────────────────┬──────────────────┬──────────────────┐
    ▼                  ▼                  ▼                  ▼
 Soniox            Deepgram            Azure           RTZR-Diart
 WebSocket         WebSocket           SDK             (2개 병렬 스트림)
 wss://stt-rt      wss://api           PushAudio       ├─ RtzrClient (STT)
 .soniox.com       .deepgram.com       InputStream     └─ DeepgramSpeaker (화자)
    │                  │                  │                  │
    │  tokens          │  Results         │  transcribed     │  SpeakerMergeEngine
    │  (is_final)      │  (is_final)      │  event           │  (1초 주기 병합)
    ▼                  ▼                  ▼                  ▼
segmentCallback.accept(TranscriptionSegment)
    │
    ▼
SessionManager.addSegment(sessionId, vendor, segment)
    │
    ├─ sessionData에 저장 (ConcurrentHashMap)
    │
    ▼
DashboardWebSocketHandler.broadcast(WebSocketMessage)
    │
    ▼
/ws/dashboard  [Text WebSocket]
    │
    ▼
Browser (Dashboard UI)
    └─ 벤더별 패널에 실시간 세그먼트 렌더링
```

---

## 4. WebSocket Lifecycle

### 4.1 Client ↔ Server (2개 채널)

#### Channel A: `/ws/audio` (오디오 스트림)

| Phase | Direction | Payload | Description |
|-------|-----------|---------|-------------|
| **Connect** | Client→Server | TCP Handshake | `new WebSocket('/ws/audio')` |
| **Start** | Client→Server | `{"type":"START","session_id":"debate_001"}` | 세션 시작 신호 |
| **Stream** | Client→Server | Binary (PCM 16-bit LE, 3200 bytes/chunk) | ~200ms 간격, ~20msg/sec |
| **Stop** | Client→Server | `{"type":"STOP","session_id":"debate_001"}` | 세션 종료 신호 |
| **Disconnect** | Client→Server | WebSocket close frame | 오디오 캡처 중단 후 연결 종료 |

```
시작 버튼 클릭
    │
    ▼
connectAudioWs()
    │  new WebSocket('/ws/audio')
    │  binaryType = 'arraybuffer'
    │
    ├─ onopen → send(JSON: {type: START, session_id})
    │              │
    │              ▼ (Server)
    │         AudioWebSocketHandler.handleTextMessage()
    │              │
    │              ▼
    │         SessionManager.startSession()
    │              ├─ 각 adapter.startStreaming()
    │              ├─ distributor.register(adapter)
    │              └─ dashboard.broadcast(SESSION_START)
    │
    ├─ [반복] onaudioprocess → downsample → send(Binary: PCM)
    │              │
    │              ▼ (Server)
    │         AudioWebSocketHandler.handleBinaryMessage()
    │              │
    │              ▼
    │         distributor.distribute(audioData)
    │              └─ Virtual Thread × N adapters
    │
    ├─ 종료 버튼 클릭
    │  send(JSON: {type: STOP, session_id})
    │  close()
    │  mediaStream.getTracks().stop()
    │
    └─ (Server) afterConnectionClosed()
              │
              ▼
         SessionManager.stopSession()
              ├─ 각 adapter.stopStreaming()
              ├─ distributor.clear()
              ├─ finalizeSession() → output/ JSON 생성
              └─ dashboard.broadcast(SESSION_END)
```

#### Channel B: `/ws/dashboard` (전사 결과)

| Phase | Direction | Payload | Description |
|-------|-----------|---------|-------------|
| **Connect** | Client→Server | TCP Handshake | 오디오 전에 먼저 연결 |
| **Receive** | Server→Client | JSON (WebSocketMessage) | FINAL, VENDOR_STATUS, SESSION_START/END |
| **Reconnect** | Client→Server | TCP Handshake | 끊김 시 3초 간격, 최대 5회 재시도 |

**메시지 타입:**
```json
// 전사 세그먼트
{"vendor":"deepgram", "session_id":"debate_001", "type":"FINAL",
 "segment":{"start":2.5, "end":4.8, "speaker":"Speaker_0", "text":"안녕하세요"}}

// 벤더 상태
{"vendor":"soniox", "session_id":"debate_001", "type":"VENDOR_STATUS",
 "status":"connected"}

// 세션 제어
{"session_id":"debate_001", "type":"SESSION_START"}
{"session_id":"debate_001", "type":"SESSION_END"}
```

---

### 4.2 Server ↔ Vendor (벤더별 상세)

#### Soniox

```
startStreaming()
    │
    ▼
new WebSocketClient("wss://stt-rt.soniox.com/transcribe-websocket")
    │
    ├─ onOpen()
    │     └─ sendConfigMessage()
    │        {api_key, model:"stt-rt-v4", enable_speaker_diarization:true, ...}
    │
    ├─ [반복] sendAudioChunk(pcmData)
    │     └─ client.send(ByteBuffer.wrap(pcmData))
    │
    ├─ [반복] onMessage(response)
    │     └─ {"tokens":[{text, is_final, speaker, start_ms, end_ms}], "finished":false}
    │     └─ 토큰 병합 → 화자 변경 or 2초 침묵 시 세그먼트 flush
    │
    ├─ stopStreaming()
    │     └─ client.send("") → sleep(1000) → client.close()
    │
    └─ onClose()
          └─ 원격 끊김 시 최대 3회 재연결 시도
```

#### Deepgram

```
startStreaming()
    │
    ▼
new WebSocketClient("wss://api.deepgram.com/v1/listen?model=nova-3&language=ko&diarize=true&...")
    │  Header: Authorization: Token {api-key}
    │
    ├─ onOpen() → connected.set(true)
    │
    ├─ [반복] sendAudioChunk(pcmData)
    │     └─ client.send(ByteBuffer.wrap(pcmData))
    │
    ├─ [반복] onMessage(response)
    │     └─ {"type":"Results","is_final":true,"channel":{"alternatives":[{
    │            "transcript":"안녕하세요",
    │            "words":[{word,speaker,start,end}]}]}}
    │     └─ 단어 병합 → 화자 변경 or 2초 침묵 시 세그먼트 flush
    │
    ├─ stopStreaming()
    │     └─ send(empty ByteBuffer) → sleep(500) → close()
    │
    └─ onClose()
          └─ 원격 끊김 시 최대 3회 재연결 시도
```

#### Azure

```
startStreaming()
    │
    ▼
SpeechConfig.fromSubscription(key, "koreacentral")
    │
    ├─ PushAudioInputStream 생성
    ├─ ConversationTranscriber 생성 + 이벤트 리스너 등록
    │     ├─ transcribed → (text, speakerId, offset, duration) → callback
    │     ├─ transcribing → 부분 결과 (로깅용)
    │     └─ sessionStarted / sessionStopped
    │
    ├─ transcriber.startTranscribingAsync()
    │
    ├─ [반복] sendAudioChunk(pcmData)
    │     └─ pushStream.write(pcmData)  (블로킹 I/O)
    │
    └─ stopStreaming()
          └─ transcriber.stopTranscribingAsync() → cleanup()
```

#### RTZR-Diart (2개 병렬 스트림)

```
startStreaming()
    │
    ├─────────────────────────────────────┐
    ▼                                     ▼
RtzrClient                          DeepgramSpeakerClient
wss://openapi.vito.ai/              wss://api.deepgram.com/v1/listen
v1/transcribe:streaming              ?diarize=true (화자만 추출)
    │                                     │
    │ {final, text, words[]}              │ {words[{speaker, start, end}]}
    │                                     │
    └──────────┬──────────────────────────┘
               │
               ▼
      SpeakerMergeEngine (1초 주기 스케줄러)
               │
               │  RTZR 단어 타임스탬프 × Deepgram 화자 라벨
               │  → 겹치는 구간의 화자 할당
               │  → 10초 타임아웃 시 Speaker_0 폴백
               │
               ▼
      TranscriptionSegment → segmentCallback
```

---

## 5. VendorAdapter Interface

```java
interface VendorAdapter {
    String getVendorName();
    void startStreaming(String sessionId, Consumer<TranscriptionSegment> onSegment);
    void sendAudioChunk(byte[] pcmData);   // PCM 16-bit LE, 16kHz, mono
    void stopStreaming();
    boolean isConnected();
}
```

| Vendor | Protocol | Endpoint | Model | 화자분리 | 재연결 |
|--------|----------|----------|-------|---------|--------|
| Soniox | WebSocket | wss://stt-rt.soniox.com | stt-rt-v4 | Native | 최대 3회 |
| Deepgram | WebSocket | wss://api.deepgram.com | nova-3 | Native | 최대 3회 |
| Azure | SDK | ConversationTranscriber | - | Native | 없음 |
| RTZR-Diart | WebSocket x2 | vito.ai + deepgram | - | Deepgram 오버레이 | 없음 |

---

## 6. Concurrency Model

```
Audio Receive Thread (Tomcat)
    │
    ▼
AudioStreamDistributor.distribute()
    │
    ├─ Thread.startVirtualThread() → Soniox.sendAudioChunk()
    ├─ Thread.startVirtualThread() → Deepgram.sendAudioChunk()
    ├─ Thread.startVirtualThread() → Azure.sendAudioChunk()
    └─ Thread.startVirtualThread() → RtzrDiart.sendAudioChunk()

동기화:
  - DashboardWebSocketHandler.broadcast() → synchronized(session)
  - SessionManager.sessionData → ConcurrentHashMap
  - 벤더별 세그먼트 리스트 → CopyOnWriteArrayList
```

---

## 7. Session Output

세션 종료 시 `output/{session_id}_{vendor}.json` 파일 생성:

```json
{
  "session_id": "debate_001",
  "audio_file": "debate_001.wav",
  "duration": 45.2,
  "segments": [
    {"start": 0.0, "end": 2.3, "speaker": "Speaker_0", "text": "안녕하세요"},
    {"start": 2.5, "end": 5.8, "speaker": "Speaker_1", "text": "반갑습니다"}
  ]
}
```

---

## 8. Error Handling & Resilience

| Component | 장애 유형 | 복구 전략 |
|-----------|----------|----------|
| Soniox WS | 원격 끊김 | 최대 3회 재연결 (지수 백오프) |
| Soniox WS | 402 (잔액 부족) | 재연결 차단 |
| Deepgram WS | 원격 끊김 | 최대 3회 재연결 |
| Azure SDK | Transcriber 오류 | 로그 기록, 세션 계속 |
| RTZR WS | 인증 실패 | 시작 실패 (재시도 없음) |
| Dashboard WS (Client) | 끊김 | 3초 간격, 최대 5회 자동 재연결 |
| 오디오 WS 비정상 종료 | 연결 유실 | afterConnectionClosed() → 정리 루틴 실행 |
