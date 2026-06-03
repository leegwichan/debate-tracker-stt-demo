# STT Streaming API Documentation

> Azure Speech-to-Text 실시간 토론 전사 서비스 WebSocket API 문서
> 
> **서버**: Java 21 + Spring Boot 3 | **포트**: 8080 | **프로토콜**: WebSocket

---

## 목차

1. [아키텍처 개요](#1-아키텍처-개요)
2. [WebSocket 엔드포인트](#2-websocket-엔드포인트)
3. [오디오 스펙](#3-오디오-스펙)
4. [메시지 레퍼런스](#4-메시지-레퍼런스)
5. [토론 세션 라이프사이클](#5-토론-세션-라이프사이클)
6. [메시지 타입 상세](#6-메시지-타입-상세)
7. [Azure 원본 응답 참조](#7-azure-원본-응답-참조)
8. [에러 핸들링](#8-에러-핸들링)
9. [React 구현 가이드](#9-react-구현-가이드)
10. [화자 식별](#10-화자-식별)
11. [향후 확장: 다중 채널 + Pub/Sub](#11-향후-확장-다중-채널--pubsub)

---

## 1. 아키텍처 개요

```
┌──────────────┐                  ┌──────────────┐              ┌───────────┐
│              │  Binary PCM ▶    │              │  Audio Push  │           │
│   Browser    │──────────────────│  Spring Boot │ ───────────▶ │ Azure STT │
│   (React)    │  ◀ JSON Text     │   Server     │              │(ConvTrans)│
│              │──────────────────│   :8080      │ ◀─────────── │           │
│              │   /ws/stt        │              │              └───────────┘
└──────────────┘  (단일 채널)     │              │
                                  │              │──── LLM ────▶ 보정 결과
                                  └──────────────┘              (REFINED)
```

- **단일 WebSocket 채널** (`/ws/stt`)로 오디오 업스트림 + 전사 결과 다운스트림을 모두 처리
- 서버는 Azure `ConversationTranscriber`의 `transcribed` 이벤트(확정 결과)만 클라이언트에 전달
- 주기적으로 LLM이 보정한 `REFINED_TRANSCRIPTION`을 전송하여 기존 세그먼트를 덮어쓰기
- `debateId`는 서버가 auto_increment로 발급 (숫자)

---

## 2. WebSocket 엔드포인트

| 엔드포인트 | 용도 | 프로토콜 |
|---|---|---|
| `ws://{host}:8080/ws/stt` | 오디오 전송 + 토론 제어 + 전사/보정 결과 수신 | WebSocket |

### 메시지 방향

| 방향 | 메시지 형식 | 내용 |
|---|---|---|
| **Client → Server** | Text (JSON) | 토론 제어 (`START`, `STOP`) |
| **Client → Server** | Binary | PCM 오디오 청크 |
| **Server → Client** | Text (JSON) | 토론 이벤트, 전사 결과, LLM 보정 결과, 에러 |

---

## 3. 오디오 스펙

| 항목 | 값 | 비고 |
|---|---|---|
| Sample Rate | **16,000 Hz** (16kHz) | 브라우저 native rate에서 다운샘플 필요 |
| Bit Depth | **16-bit signed integer** | Little Endian |
| Channels | **1** (Mono) | |
| Encoding | **LINEAR16** (raw PCM) | 헤더 없음, WAV 아님 |
| Chunk Size | **~6,400 bytes** | 200ms 분량 (16000 × 2 × 0.2) |

### 브라우저 오디오 캡처 요구사항

```
getUserMedia → AudioContext → ScriptProcessorNode → downsample to 16kHz → Int16Array → ws.send()
```

- `getUserMedia` 옵션: `{ audio: { channelCount: 1, echoCancellation: true, noiseSuppression: true } }`
- Float32 [-1.0, 1.0] → Int16 [-32768, 32767] 변환 필요
- 브라우저 sample rate가 16kHz가 아닌 경우 리샘플링 필요 (대부분 44.1kHz 또는 48kHz)

---

## 4. 메시지 레퍼런스

> 모든 JSON 필드명은 **camelCase** 입니다.

### 4.1 Client → Server: `ControlMessage`

토론 시작/종료를 제어합니다. Text 메시지로 전송합니다.

```typescript
interface ControlMessage {
  type: "START" | "STOP";
}
```

| 필드 | 타입 | 필수 | 설명 |
|---|---|---|---|
| `type` | `string` | O | `"START"` 또는 `"STOP"` |

> `debateId`는 클라이언트가 지정하지 않습니다. `START` 시 서버가 auto_increment로 발급하여 `DEBATE_START` 응답에 포함합니다.

### 4.2 Server → Client: `WebSocketMessage`

서버가 전송하는 모든 메시지의 공통 구조입니다.

```typescript
interface WebSocketMessage {
  debateId: number;          // 토론 ID (서버 발급, auto_increment)
  type: MessageType;         // 메시지 타입
  data: TranscriptionSegment // TRANSCRIPTION일 때
     | RefinedSegments        // REFINED_TRANSCRIPTION일 때
     | ErrorData              // ERROR일 때
     | null;                  // DEBATE_START, DEBATE_END일 때
}

type MessageType =
  | "DEBATE_START"           // 토론 시작 (Azure 연결 완료 확인 후)
  | "TRANSCRIPTION"          // 확정 전사 결과
  | "REFINED_TRANSCRIPTION"  // LLM 보정 전사 결과
  | "ERROR"                  // 에러 발생
  | "DEBATE_END";            // 토론 종료
```

### 4.3 `TranscriptionSegment`

DB 스키마에 대응하는 전사 세그먼트입니다.

```sql
CREATE TABLE `segment` (
    `id`        BIGINT          NOT NULL,   -- Snowflake ID
    `content`   TEXT            NULL,
    `speaker`   VARCHAR(255)    NULL,
    `start_at`  DECIMAL(10,3)   NULL,
    `end_at`    DECIMAL(10,3)   NULL
);
```

```typescript
interface TranscriptionSegment {
  id: string;         // Snowflake ID (64-bit, JSON에서는 문자열로 전달)
  content: string;    // 전사 텍스트
  speaker: string;    // 화자 ID (예: "Guest_1")
  startAt: number;    // 발화 시작 시각 (초, 소수점 3자리)
  endAt: number;      // 발화 종료 시각 (초, 소수점 3자리)
}
```

| 필드 | 타입 | 설명 | 예시 |
|---|---|---|---|
| `id` | `string` | Snowflake ID. JavaScript에서 정밀도 손실 방지를 위해 문자열로 전달 | `"7202948293847291904"` |
| `content` | `string` | 전사된 텍스트 | `"안녕하세요 오늘 토론 주제는"` |
| `speaker` | `string` | Azure `getSpeakerId()` 원본 그대로 사용 | `"Guest_1"` |
| `startAt` | `number` | 발화 시작 시각 (초). 소수점 3자리 | `1.200` |
| `endAt` | `number` | 발화 종료 시각 (초). 소수점 3자리 | `4.800` |

> **Snowflake ID**: 서버가 세그먼트 생성 시 발급하는 분산 고유 ID (64-bit). `TRANSCRIPTION`과 `REFINED_TRANSCRIPTION`이 같은 `id`를 공유하므로, 프론트엔드는 `id` 기준으로 기존 세그먼트를 덮어씁니다.

### 4.4 `RefinedSegments`

LLM 보정 결과를 래핑하는 객체입니다. `REFINED_TRANSCRIPTION` 메시지의 `data`에 담깁니다.

```typescript
interface RefinedSegments {
  segments: TranscriptionSegment[];  // 보정된 세그먼트 배열
}
```

| 필드 | 타입 | 설명 |
|---|---|---|
| `segments` | `TranscriptionSegment[]` | 보정된 세그먼트 배열. 각 세그먼트는 기존 `TRANSCRIPTION`과 같은 `id`를 가짐 |

### 4.5 `ErrorData`

에러 발생 시 `data` 필드에 담기는 구조입니다.

```typescript
interface ErrorData {
  code: string;       // 에러 코드 (대문자 SNAKE_CASE)
  status: number;     // HTTP 상태 코드
  message: string;    // 사람이 읽을 수 있는 에러 설명
}
```

| 필드 | 타입 | 설명 | 예시 |
|---|---|---|---|
| `code` | `string` | 에러 식별 코드 | `"AZURE_AUTH_FAILED"` |
| `status` | `number` | HTTP 상태 코드 | `401` |
| `message` | `string` | 에러 설명 | `"Azure 구독 키가 유효하지 않습니다"` |

### 4.6 메시지 타입별 `data` 필드 요약

| type | data 타입 | 설명 |
|---|---|---|
| `DEBATE_START` | `null` | Azure 연결 완료, 오디오 전송 가능 |
| `TRANSCRIPTION` | `TranscriptionSegment` | 확정 전사 세그먼트 1건 (append) |
| `REFINED_TRANSCRIPTION` | `RefinedSegments` | LLM 보정 세그먼트 래퍼 (`segments` 배열로 id 기준 덮어쓰기) |
| `ERROR` | `ErrorData` | 에러 정보 |
| `DEBATE_END` | `null` | 토론 정상 종료 |

---

## 5. 토론 세션 라이프사이클

### 시퀀스 다이어그램

```
Browser                          Server                         Azure STT
  │                                │                                │
  │──── WS Connect /ws/stt ───────▶│                                │
  │◀─── Connection Established ────│                                │
  │                                │                                │
  │──── {"type":"START"}           │                                │
  │      (Text) ──────────────────▶│  debateId = auto_increment     │
  │                                │──── Start ConvTranscriber ────▶│
  │                                │◀─── sessionStarted ────────────│
  │                                │                                │
  │◀─── DEBATE_START ──────────────│  {debateId: 1, data: null}    │
  │     "오디오 전송 가능"         │                                │
  │                                │                                │
  │──── Binary PCM (반복) ────────▶│──── pushStream.write() ───────▶│
  │     (~200ms 간격)              │                                │
  │                                │                                │
  │◀─── TRANSCRIPTION ─────────────│◀─── transcribed ───────────────│
  │     {data: {id, content,       │     (RecognizedSpeech)         │
  │      speaker, startAt,         │                                │
  │      endAt}}                   │                                │
  │                                │                                │
  │  ... TRANSCRIPTION 반복 ...    │                                │
  │                                │                                │
  │◀─── REFINED_TRANSCRIPTION ─────│  (주기적 LLM 보정)             │
  │     {data: {segments: [...]}}  │                                │
  │                                │                                │
  │  ... TRANSCRIPTION + REFINED   │                                │
  │      반복 ...                  │                                │
  │                                │                                │
  │──── {"type":"STOP"}            │                                │
  │      (Text) ──────────────────▶│                                │
  │                                │──── pushStream.close()         │
  │                                │──── stopTranscribingAsync() ──▶│
  │                                │◀─── sessionStopped ────────────│
  │                                │                                │
  │◀─── DEBATE_END ────────────────│                                │
  │                                │                                │
  │──── WS Close ─────────────────▶│                                │
  │                                │                                │
```

### 에러 시퀀스 (Azure 연결 실패)

```
Browser                          Server                         Azure STT
  │                                │                                │
  │──── WS Connect /ws/stt ───────▶│                                │
  │◀─── Connection Established ────│                                │
  │                                │                                │
  │──── {"type":"START"} ─────────▶│                                │
  │                                │──── Start ConvTranscriber ────▶│
  │                                │◀─── ERROR (인증 실패 등) ──────│
  │                                │                                │
  │◀─── ERROR ─────────────────────│  (DEBATE_START 대신 ERROR)     │
  │     {data: {code: "...",       │                                │
  │      status: 401,              │                                │
  │      message: "..."}}          │                                │
  │                                │                                │
```

### 상태 흐름

```
                    ┌──── ERROR ──▶ [error] ──(재시도)──┐
                    │                                    │
[idle] ──START──▶ [connecting] ──DEBATE_START──▶ [recording] ──STOP──▶ [done] ──▶ [idle]
```

### 메시지 수신 순서 (보장)

```
DEBATE_START → TRANSCRIPTION / REFINED_TRANSCRIPTION (0회 이상 반복) → DEBATE_END
```

- `DEBATE_START`: Azure 연결 성공 후에만 전송. 이 메시지에 `debateId`가 포함됨. 받아야 오디오 전송 시작
- `TRANSCRIPTION`: Azure가 발화를 인식할 때마다 (무음 구간에는 없음)
- `REFINED_TRANSCRIPTION`: 주기적으로 LLM이 보정한 결과. `TRANSCRIPTION` 사이에 끼어들 수 있음
- `DEBATE_END`: 항상 마지막
- `ERROR`: 어느 시점에서든 발생 가능

---

## 6. 메시지 타입 상세

### 6.1 `DEBATE_START`

서버가 Azure `ConversationTranscriber` 연결을 확인한 후 전송합니다. **이 메시지를 받기 전에는 오디오를 보내지 마세요.** `debateId`는 이 응답에서 처음 확인합니다.

```json
{
  "debateId": 1,
  "type": "DEBATE_START",
  "data": null
}
```

**수신 시 처리**: `debateId` 저장, UI 초기화, 이전 전사 결과 클리어, 상태를 "recording"으로 변경, 오디오 캡처 시작

### 6.2 `TRANSCRIPTION`

Azure에서 확정된 전사 결과 1건입니다. 더 이상 변경되지 않습니다 (단, 이후 `REFINED_TRANSCRIPTION`으로 보정될 수 있음).

```json
{
  "debateId": 1,
  "type": "TRANSCRIPTION",
  "data": {
    "id": "7202948293847291904",
    "content": "안녕하세요 오늘 토론 주제는 인공지능 규제입니다",
    "speaker": "Guest_1",
    "startAt": 1.200,
    "endAt": 4.800
  }
}
```

**수신 시 처리**: 세그먼트를 전사 리스트에 **추가** (append by `id`), 패널 자동 스크롤

### 6.3 `REFINED_TRANSCRIPTION`

LLM이 주기적으로 보정한 전사 결과입니다. `data`는 `RefinedSegments` 래퍼 객체이며, 내부 `segments` 배열의 각 세그먼트가 기존 `TRANSCRIPTION`과 **같은 `id`를 공유**하므로 프론트엔드는 `id` 기준으로 기존 세그먼트를 **덮어씁니다**.

```json
{
  "debateId": 1,
  "type": "REFINED_TRANSCRIPTION",
  "data": {
    "segments": [
      {
        "id": "7202948293847291904",
        "content": "안녕하세요. 오늘 토론 주제는 인공지능 규제입니다.",
        "speaker": "Guest_1",
        "startAt": 1.200,
        "endAt": 4.800
      },
      {
        "id": "7202948293847291905",
        "content": "네, 저는 규제가 필요하다고 생각합니다.",
        "speaker": "Guest_2",
        "startAt": 5.100,
        "endAt": 8.300
      }
    ]
  }
}
```

**보정 내용 예시:**
- 맞춤법/띄어쓰기 교정 (`"인공지능규제" → "인공지능 규제"`)
- 문장 부호 추가 (`"안녕하세요 오늘" → "안녕하세요. 오늘"`)
- 오인식 단어 교정 (`"인공 지농" → "인공지능"`)
- 화자 오분류 교정 (`speaker` 변경)

**수신 시 처리**:
1. `data.segments` 배열의 각 세그먼트에 대해 `id`로 기존 세그먼트를 찾음
2. 존재하면 **덮어쓰기** (content, speaker, startAt, endAt 모두 교체)
3. 존재하지 않으면 **무시** (비정상 케이스)

### 6.4 `ERROR`

에러 발생 시 전송됩니다. `data`에 구조화된 에러 정보가 포함됩니다.

```json
{
  "debateId": 1,
  "type": "ERROR",
  "data": {
    "code": "AZURE_AUTH_FAILED",
    "status": 401,
    "message": "Azure 구독 키가 유효하지 않습니다"
  }
}
```

**에러 코드 목록:**

| code | status | 설명 |
|---|---|---|
| `AZURE_AUTH_FAILED` | `401` | Azure 구독 키 인증 실패 |
| `AZURE_CONNECTION_REFUSED` | `503` | Azure 리전 접근 불가 |
| `AZURE_QUOTA_EXCEEDED` | `429` | Azure 사용량 초과 |
| `AZURE_RECOGNITION_CANCELED` | `500` | 전사 중 Azure 세션 끊김 |
| `DEBATE_ALREADY_ACTIVE` | `409` | 이미 진행 중인 토론이 있음 |
| `MEMBER_ID_MISMATCH` | `400` | 멤버 ID 불일치 |

**수신 시 처리**: 
- 토론 시작 전 에러 (`DEBATE_START` 수신 전) → 에러 메시지 표시, 재시도 버튼 제공
- 전사 중 에러 → 에러 표시, 기존 전사 결과는 유지

### 6.5 `DEBATE_END`

토론이 정상 종료되면 전송됩니다.

```json
{
  "debateId": 1,
  "type": "DEBATE_END",
  "data": null
}
```

**수신 시 처리**: 상태를 "done"으로 변경, 녹음 타이머 정지

---

## 7. Azure 원본 응답 참조

서버는 Azure `ConversationTranscriber`의 `transcribed` 이벤트에서 데이터를 추출하여 클라이언트에 전달합니다.

### 7.1 Azure `transcribed` 이벤트 원본 (`OutputFormat.Detailed`)

```
ConversationTranscriptionEventArgs e
├── e.getResult()
│   ├── getReason()       → ResultReason.RecognizedSpeech
│   ├── getText()         → "안녕하세요 오늘 토론 주제는 인공지능 규제입니다"
│   ├── getSpeakerId()    → "Guest_1"
│   ├── getOffset()       → BigInteger (100ns ticks, 예: 12000000 = 1.2초)
│   ├── getDuration()     → BigInteger (100ns ticks, 예: 36000000 = 3.6초)
│   └── getProperties()
│       └── getProperty(PropertyId.SpeechServiceResponse_JsonResult)
│           → JSON (아래 참조)
```

### 7.2 Azure Detailed JSON 원본 예시

`OutputFormat.Detailed` 설정 시, `SpeechServiceResponse_JsonResult` 프로퍼티로 다음과 같은 JSON을 받을 수 있습니다:

```json
{
  "SpeakerId": "Guest_1",
  "Id": "a1b2c3d4e5f6",
  "RecognitionStatus": "Success",
  "Offset": 12000000,
  "Duration": 36000000,
  "Channel": 0,
  "DisplayText": "안녕하세요 오늘 토론 주제는 인공지능 규제입니다.",
  "NBest": [
    {
      "Confidence": 0.9523,
      "Lexical": "안녕하세요 오늘 토론 주제는 인공지능 규제입니다",
      "ITN": "안녕하세요 오늘 토론 주제는 인공지능 규제입니다",
      "MaskedITN": "안녕하세요 오늘 토론 주제는 인공지능 규제입니다",
      "Display": "안녕하세요 오늘 토론 주제는 인공지능 규제입니다.",
      "Words": [
        { "Word": "안녕하세요", "Offset": 12000000, "Duration": 6000000 },
        { "Word": "오늘",       "Offset": 18500000, "Duration": 3000000 },
        { "Word": "토론",       "Offset": 22000000, "Duration": 3500000 },
        { "Word": "주제는",     "Offset": 26000000, "Duration": 4000000 },
        { "Word": "인공지능",   "Offset": 30500000, "Duration": 5000000 },
        { "Word": "규제입니다", "Offset": 36000000, "Duration": 12000000 }
      ]
    }
  ]
}
```

> **시간 단위**: Azure의 `Offset`/`Duration`은 **100나노초(ticks)** 단위입니다.  
> 초 변환: `seconds = ticks / 10,000,000`

### 7.3 서버 변환 매핑

Azure 원본에서 클라이언트 `TranscriptionSegment`로의 변환:

| Azure 원본 | 변환 | 클라이언트 필드 |
|---|---|---|
| (서버 생성) | Snowflake ID 발급 | `id` |
| `e.getResult().getText()` | 그대로 전달 | `content` |
| `e.getResult().getSpeakerId()` | 그대로 전달 (예: `"Guest_1"`) | `speaker` |
| `e.getResult().getOffset()` | `÷ 10,000,000` → 소수점 3자리 | `startAt` |
| `offset + duration` | `÷ 10,000,000` → 소수점 3자리 | `endAt` |

**변환 예시:**

```
Azure 원본:
  getText()     = "안녕하세요 오늘 토론 주제는 인공지능 규제입니다"
  getSpeakerId()= "Guest_1"
  getOffset()   = 12000000  (1.2초)
  getDuration() = 36000000  (3.6초)

서버 변환 후 (클라이언트 수신):
{
  "debateId": 1,
  "type": "TRANSCRIPTION",
  "data": {
    "id": "7202948293847291904",
    "content": "안녕하세요 오늘 토론 주제는 인공지능 규제입니다",
    "speaker": "Guest_1",
    "startAt": 1.200,
    "endAt": 4.800
  }
}
```

### 7.4 Azure가 TRANSCRIPTION을 보내는 시점

Azure `ConversationTranscriber`는 다음 조건에서 `transcribed` 이벤트를 발생시킵니다:

- **발화 종료 감지**: 화자가 말을 멈추고 설정된 무음 시간(`silenceTimeoutMs`: 500ms)이 경과
- **문장 경계 감지**: Azure 내부 모델이 문장 끝으로 판단
- **토론 종료 시**: `stopTranscribingAsync()` 호출 시 잔여 버퍼의 마지막 결과

일반적인 토론 환경에서 하나의 TRANSCRIPTION은 **한 화자의 1~3문장** 분량입니다.

---

## 8. 에러 핸들링

### 8.1 WebSocket 재연결

단일 채널이므로 연결이 끊기면 재연결 후 새 토론을 시작해야 합니다.

| 상황 | 처리 |
|---|---|
| 서버 재시작 | 재연결 후 START 메시지로 새 토론 시작 |
| 네트워크 일시 끊김 | 재연결 시도 (최대 5회, 3초 간격) |
| 재연결 실패 | UI에 연결 실패 상태 표시 |

### 8.2 에러 발생 시점별 처리

| 시점 | ERROR 메시지 이후 | 클라이언트 처리 |
|---|---|---|
| START 직후 (Azure 연결 실패) | DEBATE_START가 오지 않음 | `data.message` 표시, 재시도 UI |
| 전사 중 (Azure 세션 끊김) | DEBATE_END가 뒤따름 | 에러 표시, 기존 결과 유지 |

### 8.3 비정상 연결 종료

WebSocket이 STOP 메시지 없이 끊기면 서버가 자동으로 세션을 정리합니다 (Azure transcriber 중지, 리소스 해제).

---

## 9. React 구현 가이드

### 9.1 TypeScript 타입 정의

```typescript
// types/stt.ts

// --- Client → Server ---

export interface ControlMessage {
  type: "START" | "STOP";
}

// --- Server → Client ---

export interface TranscriptionSegment {
  id: string;            // Snowflake ID (문자열)
  content: string;       // 전사 텍스트
  speaker: string;       // 화자 ID (예: "Guest_1")
  startAt: number;       // 발화 시작 (초, 소수점 3자리)
  endAt: number;         // 발화 종료 (초, 소수점 3자리)
}

export interface RefinedSegments {
  segments: TranscriptionSegment[];  // 보정된 세그먼트 배열
}

export interface ErrorData {
  code: string;          // 에러 코드
  status: number;        // HTTP 상태 코드
  message: string;       // 에러 설명
}

export type MessageType =
  | "DEBATE_START"
  | "TRANSCRIPTION"
  | "REFINED_TRANSCRIPTION"
  | "ERROR"
  | "DEBATE_END";

export interface WebSocketMessage {
  debateId: number;
  type: MessageType;
  data: TranscriptionSegment   // TRANSCRIPTION
      | RefinedSegments         // REFINED_TRANSCRIPTION
      | ErrorData               // ERROR
      | null;                   // DEBATE_START, DEBATE_END
}
```

### 9.2 WebSocket 연결

```typescript
// hooks/useSTTWebSocket.ts

const WS_URL = `ws://${window.location.host}/ws/stt`;

let debateId: number | null = null;

const ws = new WebSocket(WS_URL);
ws.binaryType = "arraybuffer";

// WS 연결 후 START 전송 (debateId는 서버가 발급)
ws.onopen = () => {
  ws.send(JSON.stringify({ type: "START" }));
};

// 서버 메시지 수신
ws.onmessage = (event: MessageEvent) => {
  const msg: WebSocketMessage = JSON.parse(event.data);

  switch (msg.type) {
    case "DEBATE_START":
      debateId = msg.debateId;  // 서버가 발급한 ID 저장
      startAudioCapture(ws);
      break;

    case "TRANSCRIPTION":
      // 단일 세그먼트 append
      appendSegment(msg.data as TranscriptionSegment);
      break;

    case "REFINED_TRANSCRIPTION":
      // 래퍼 객체에서 segments 배열 추출 후 id 기준 덮어쓰기
      const { segments } = msg.data as RefinedSegments;
      segments.forEach(seg => upsertSegment(seg));
      break;

    case "ERROR":
      const error = msg.data as ErrorData;
      showError(error.code, error.message);
      break;

    case "DEBATE_END":
      stopAudioCapture();
      break;
  }
};

ws.onclose = () => {
  setTimeout(() => reconnect(), 3000);
};
```

### 9.3 마이크 캡처 + PCM 변환

```typescript
// hooks/useAudioCapture.ts

const TARGET_SAMPLE_RATE = 16000;

async function startAudioCapture(ws: WebSocket) {
  const stream = await navigator.mediaDevices.getUserMedia({
    audio: { channelCount: 1, echoCancellation: true, noiseSuppression: true },
  });

  const audioContext = new AudioContext();
  const source = audioContext.createMediaStreamSource(stream);
  const processor = audioContext.createScriptProcessor(4096, 1, 1);

  processor.onaudioprocess = (e: AudioProcessingEvent) => {
    if (ws.readyState !== WebSocket.OPEN) return;

    const inputData = e.inputBuffer.getChannelData(0);
    const pcm16 = downsampleToInt16(inputData, audioContext.sampleRate, TARGET_SAMPLE_RATE);
    ws.send(pcm16.buffer);
  };

  source.connect(processor);
  processor.connect(audioContext.destination);

  return { stream, audioContext, processor };
}

function downsampleToInt16(
  input: Float32Array,
  inputRate: number,
  outputRate: number
): Int16Array {
  if (inputRate === outputRate) {
    const output = new Int16Array(input.length);
    for (let i = 0; i < input.length; i++) {
      const s = Math.max(-1, Math.min(1, input[i]));
      output[i] = s < 0 ? s * 0x8000 : s * 0x7fff;
    }
    return output;
  }

  const ratio = inputRate / outputRate;
  const outputLength = Math.round(input.length / ratio);
  const output = new Int16Array(outputLength);

  for (let i = 0; i < outputLength; i++) {
    const srcIndex = i * ratio;
    const floor = Math.floor(srcIndex);
    const frac = srcIndex - floor;
    const sample =
      floor + 1 < input.length
        ? input[floor] * (1 - frac) + input[floor + 1] * frac
        : input[floor];
    const clamped = Math.max(-1, Math.min(1, sample));
    output[i] = clamped < 0 ? clamped * 0x8000 : clamped * 0x7fff;
  }

  return output;
}
```

### 9.4 토론 종료

```typescript
function stopDebate(ws: WebSocket) {
  ws.send(JSON.stringify({ type: "STOP" }));

  // 마이크 스트림 정리
  // stream.getTracks().forEach(track => track.stop());
  // audioContext.close();

  // DEBATE_END 수신 후 WS 닫기 (또는 다음 토론을 위해 유지)
}
```

### 9.5 세그먼트 상태 관리 패턴 (Map 기반)

```typescript
// TRANSCRIPTION은 append, REFINED_TRANSCRIPTION은 id 기준 덮어쓰기
// Map을 사용하여 O(1) upsert

type SegmentMap = Map<string, TranscriptionSegment>;  // key: segment.id

function appendSegment(map: SegmentMap, seg: TranscriptionSegment): SegmentMap {
  const next = new Map(map);
  next.set(seg.id, seg);
  return next;
}

function upsertSegments(map: SegmentMap, refined: RefinedSegments): SegmentMap {
  const next = new Map(map);
  for (const seg of refined.segments) {
    if (next.has(seg.id)) {
      next.set(seg.id, seg);  // 덮어쓰기
    }
  }
  return next;
}

// 렌더링 시 startAt 기준 정렬
function getSortedSegments(map: SegmentMap): TranscriptionSegment[] {
  return [...map.values()].sort((a, b) => a.startAt - b.startAt);
}
```

---

## 10. 화자 식별

Azure `ConversationTranscriber`가 화자를 자동으로 분리합니다. **Azure가 반환하는 Speaker ID를 그대로 사용합니다.**

### Speaker ID 형식

| Azure Speaker ID | 설명 |
|---|---|
| `Guest_1` | 첫 번째 화자 |
| `Guest_2` | 두 번째 화자 |
| `Guest_N` | N번째 화자 |
| `Unknown` | 식별 불가 화자 |

- 화자 수 제한 없음 (Azure가 감지하는 만큼)
- 세션 내에서 동일 화자는 일관된 ID 유지
- UI에서 화자별 색상을 매핑하여 시각적으로 구분 권장

### 화자 색상 매핑 예시

```typescript
const SPEAKER_COLORS: Record<string, string> = {
  Guest_1: "#4A90D9",
  Guest_2: "#E74C3C",
  Guest_3: "#2ECC71",
  Guest_4: "#F39C12",
  Guest_5: "#9B59B6",
  Guest_6: "#1ABC9C",
  Guest_7: "#E67E22",
  Guest_8: "#3498DB",
};

function getSpeakerColor(speaker: string): string {
  return SPEAKER_COLORS[speaker] ?? "#95A5A6"; // default gray
}
```

---

## 11. 향후 확장: 다중 채널 + Pub/Sub

현재 API는 단일 토론(1:1) 구조입니다. 향후 서버가 여러 토론 채널을 동시에 관리하고, 다수 클라이언트가 전사 결과를 구독하는 구조로 확장할 때의 API 재설계안입니다.

### 11.1 확장 아키텍처

```
 ┌─────────────┐        ┌─────────────┐        ┌─────────────┐
 │ Producer A  │        │ Producer B  │        │ Producer C  │
 │ (마이크)    │        │ (마이크)    │        │ (마이크)    │
 └──────┬──────┘        └──────┬──────┘        └──────┬──────┘
        │ /ws/stt              │ /ws/stt              │ /ws/stt
        ▼                      ▼                      ▼
 ┌─────────────────────────────────────────────────────────────┐
 │                        Server                               │
 │                                                             │
 │  ┌─────────────┐  ┌─────────────┐  ┌─────────────┐        │
 │  │ Debate #1   │  │ Debate #2   │  │ Debate #3   │        │
 │  │ ↔ Azure STT │  │ ↔ Azure STT │  │ ↔ Azure STT │        │
 │  └──────┬──────┘  └──────┬──────┘  └──────┬──────┘        │
 │         └─────────────────┼─────────────────┘               │
 │                           │ Pub/Sub                         │
 └───────────────────────────┼─────────────────────────────────┘
                             │
              ┌──────────────┼──────────────┐
              ▼              ▼              ▼
       ┌────────────┐ ┌────────────┐ ┌────────────┐
       │ Subscriber │ │ Subscriber │ │ Subscriber │
       │ (청취자 1) │ │ (청취자 2) │ │ (관리자)   │
       └────────────┘ └────────────┘ └────────────┘
         /ws/subscribe   /ws/subscribe   /ws/subscribe
```

### 11.2 역할 분리: Producer vs Subscriber

| 역할 | 엔드포인트 | 하는 일 |
|---|---|---|
| **Producer** | `/ws/stt` | 마이크 오디오 전송 + 토론 제어 (현재 API와 동일) |
| **Subscriber** | `/ws/subscribe` | 토론 구독/해제 + 전사/보정 결과 수신 (새 엔드포인트) |

Producer와 Subscriber를 분리하면:
- Producer는 현재 API를 그대로 사용 (하위 호환)
- Subscriber는 오디오를 보낼 필요 없이 Text JSON만 주고받음
- 한 토론에 여러 Subscriber가 붙을 수 있음 (1:N)

### 11.3 Subscriber 메시지

#### Client → Server: 구독 제어

```typescript
interface SubscribeMessage {
  type: "SUBSCRIBE" | "UNSUBSCRIBE";
  debateId: number;   // 구독할 토론 ID
}
```

**예시: 토론 구독**
```json
{ "type": "SUBSCRIBE", "debateId": 1 }
```

**예시: 여러 토론 동시 구독** (메시지를 순차 전송)
```json
{ "type": "SUBSCRIBE", "debateId": 1 }
{ "type": "SUBSCRIBE", "debateId": 2 }
```

#### Server → Client: 전사 결과 + 토론 이벤트

```typescript
interface ChannelMessage {
  debateId: number;
  type: ChannelMessageType;
  data: TranscriptionSegment
     | RefinedSegments
     | ErrorData
     | null;
}

type ChannelMessageType =
  | "SUBSCRIBED"              // 구독 성공
  | "DEBATE_START"            // 해당 토론에서 전사 시작됨
  | "TRANSCRIPTION"           // 확정 전사 결과
  | "REFINED_TRANSCRIPTION"   // LLM 보정 전사 결과
  | "DEBATE_END"              // 해당 토론에서 전사 종료됨
  | "ERROR";                  // 에러
```

**예시: 구독 후 전사 수신**
```json
{ "debateId": 1, "type": "SUBSCRIBED",     "data": null }
{ "debateId": 1, "type": "DEBATE_START",   "data": null }
{ "debateId": 1, "type": "TRANSCRIPTION",  "data": {"id":"7202948293847291904", "content":"...", "speaker":"Guest_1", "startAt":1.200, "endAt":4.800} }
{ "debateId": 2, "type": "TRANSCRIPTION",  "data": {"id":"7202948293847291910", "content":"...", "speaker":"Guest_2", "startAt":0.500, "endAt":2.100} }
{ "debateId": 1, "type": "REFINED_TRANSCRIPTION", "data": {"segments":[{"id":"7202948293847291904", "content":"보정된 텍스트", "speaker":"Guest_1", "startAt":1.200, "endAt":4.800}]} }
{ "debateId": 1, "type": "DEBATE_END",     "data": null }
```

### 11.4 다중 채널 시퀀스

```
Subscriber                       Server                    Producer A
  │                                │                           │
  │── SUBSCRIBE {debateId: 1} ────▶│                           │
  │◀─ SUBSCRIBED {debateId: 1} ────│                           │
  │                                │◀── START ─────────────────│
  │                                │    (서버가 debateId=1 발급)
  │◀─ DEBATE_START {debateId: 1} ──│                           │
  │                                │◀── Binary PCM ────────────│
  │◀─ TRANSCRIPTION ───────────────│◀── (Azure transcribed) ───│
  │◀─ REFINED_TRANSCRIPTION ───────│    (LLM 보정 주기)        │
  │◀─ TRANSCRIPTION ───────────────│                           │
  │                                │◀── STOP ──────────────────│
  │◀─ DEBATE_END {debateId: 1} ────│                           │
  │                                │                           │
  │── UNSUBSCRIBE {debateId: 1} ──▶│                           │
  │                                │                           │
```

### 11.5 토론 목록 조회 (REST)

활성 토론 목록은 REST API로 제공하면 WebSocket 복잡도를 낮출 수 있습니다.

```
GET /api/debates
```

```json
{
  "debates": [
    {
      "debateId": 1,
      "status": "recording",
      "startedAt": "2026-05-29T14:30:00Z",
      "speakerCount": 3
    },
    {
      "debateId": 2,
      "status": "idle",
      "startedAt": null,
      "speakerCount": 0
    }
  ]
}
```

### 11.6 현재 API → 확장 API 마이그레이션 요약

| 항목 | 현재 (v1) | 확장 (v2) |
|---|---|---|
| Producer 엔드포인트 | `/ws/stt` | `/ws/stt` (변경 없음) |
| Subscriber 엔드포인트 | 없음 | `/ws/subscribe` (신규) |
| 토론 목록 | 없음 | `GET /api/debates` (신규) |
| 토론 식별 | `debateId` (auto_increment) | 동일 |
| 메시지 구조 | `WebSocketMessage` | Producer: 동일 / Subscriber: `ChannelMessage` |
| 동시 토론 수 | 1 | N (서버 리소스에 따라) |
| 결과 공유 | 불가 | Subscriber로 N명 구독 가능 |
